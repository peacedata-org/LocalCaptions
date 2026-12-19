#!/usr/bin/env python3
"""Live host WAV replay server for Even G2 / Even Hub Simulator (ws://127.0.0.1:17834).

Streams a mono 16 kHz WAV (e.g. 1.wav / 2.wav / 3.wav) through:
  - GigaAM-v4 streaming RNN-T (160 ms chunks, greedy Russian captions)
  - ReDimNet2-B3 (or CAM++) multi-scale Track-First speaker tracking
  - Adaptive near-vs-far wearer suppression (hides wearer captions by default)
  - Plain neutral labels for unknown guests ("Собеседник 1", "Собеседник 2", ...)

Speaks the exact G2Protocol.kt JSON snapshot schema on ws://127.0.0.1:17834 so an Even Hub
app running in `evenhub-simulator` can connect directly without an Android phone or glasses.

Example:
  .worktrees/speaker-names/.venv-lab/bin/python tools/g2_sim_replay.py \
      --wav eval-data/g2/real/1.wav --start 46 --speed 1.0
"""

from __future__ import annotations

import argparse
import asyncio
import base64
import hashlib
import json
import pathlib
import shutil
import struct
import subprocess
import time
import wave
from collections import deque

import numpy as np
import onnxruntime as ort

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
ROOT = pathlib.Path(__file__).resolve().parents[1]


def norm(v: np.ndarray) -> np.ndarray:
    n = float(np.linalg.norm(v))
    return v / max(n, 1e-8)


def make_ort_options(threads: int, arena: bool = True) -> ort.SessionOptions:
    so = ort.SessionOptions()
    so.intra_op_num_threads = max(1, threads)
    so.inter_op_num_threads = 1
    so.enable_cpu_mem_arena = arena
    so.add_session_config_entry("session.intra_op.allow_spinning", "0")
    return so


class GigaAmStreaming:
    """Minimal Python port of GigaAmEngine.java (4 ONNX graphs, 160 ms streaming chunks)."""

    def __init__(self, model_dir: pathlib.Path, threads: int = 2) -> None:
        with open(model_dir / "gigaam-mobile.bin", "rb") as f:
            magic, ver = struct.unpack(">II", f.read(8))
            if magic != 0x47494734 or ver != 1:
                raise ValueError("Unsupported gigaam-mobile.bin")
            nw = struct.unpack(">I", f.read(4))[0]
            self.window = np.frombuffer(f.read(nw * 4), ">f4").astype(np.float32)
            nb = struct.unpack(">I", f.read(4))[0]
            self.bank = np.frombuffer(f.read(nb * 4), ">f4").astype(np.float32).reshape(161, 64)
            npieces = struct.unpack(">I", f.read(4))[0]
            self.pieces: list[str] = []
            for _ in range(npieces):
                slen = struct.unpack(">I", f.read(4))[0]
                self.pieces.append(f.read(slen).decode("utf-8"))
                struct.unpack(">I", f.read(4))

        so_small = make_ort_options(1, arena=False)
        so_enc = make_ort_options(threads, arena=True)
        self.front = ort.InferenceSession(str(model_dir / "rnnt_dynamic_stream_frontend.onnx"), so_small, providers=["CPUExecutionProvider"])
        self.enc = ort.InferenceSession(str(model_dir / "rnnt_dynamic_stream_step.onnx"), so_enc, providers=["CPUExecutionProvider"])
        self.dec = ort.InferenceSession(str(model_dir / "rnnt_dynamic_e2e_decoder.onnx"), so_small, providers=["CPUExecutionProvider"])
        self.joint = ort.InferenceSession(str(model_dir / "rnnt_dynamic_e2e_joint.onnx"), so_small, providers=["CPUExecutionProvider"])

        self.f_in = [(i.name, [d if isinstance(d, int) else 0 for d in i.shape]) for i in self.front.get_inputs()]
        self.e_in = [(i.name, [d if isinstance(d, int) else 0 for d in i.shape]) for i in self.enc.get_inputs()]
        self.d_in = [i.name for i in self.dec.get_inputs()]
        self.j_in = [i.name for i in self.joint.get_inputs()]
        self.reset()

    def reset(self) -> None:
        self.wave = np.zeros(0, np.float32)
        self.pending: list[np.ndarray] = []
        self.f_states = [np.zeros(sh, np.float32) for _, sh in self.f_in[2:]]
        self.e_states = [np.zeros(sh, np.float32) for _, sh in self.e_in[5:]]
        self.pos = np.array([0], np.int64)
        self.cval = np.array([0], np.int64)
        self.ctx = np.array([4], np.int64)
        self.h = np.zeros((1, 1, 320), np.float32)
        self.c = np.zeros((1, 1, 320), np.float32)
        self.prev_tok = 1024
        self.pred = None
        self.frame_offset = 0
        self.last_l1: np.ndarray | None = None

    def _run_decoder(self, tok: int) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
        out = self.dec.run(None, {
            self.d_in[0]: np.array([[tok]], np.int64),
            self.d_in[1]: self.h,
            self.d_in[2]: self.c,
        })
        return out[0].transpose(0, 2, 1), out[1], out[2]

    def accept(self, pcm: np.ndarray) -> list[tuple[int, str]]:
        """Feed 16 kHz float32 PCM; returns newly emitted (frame_ms, piece_text) pairs."""
        self.wave = np.concatenate([self.wave, pcm])
        n_frames = 0 if len(self.wave) < 320 else (len(self.wave) - 320) // 160 + 1
        if n_frames > 0:
            idx = np.arange(320)[None, :] + np.arange(n_frames)[:, None] * 160
            frames = self.wave[idx] * self.window[None, :]
            power = np.abs(np.fft.rfft(frames, axis=1)) ** 2
            mel = np.log(np.clip(power @ self.bank, 1e-9, 1e9)).astype(np.float32)
            for row in mel:
                self.pending.append(row)
            self.wave = self.wave[n_frames * 160 :]

        emitted: list[tuple[int, str]] = []
        while len(self.pending) >= 16:
            chunk = np.stack(self.pending[:16], axis=1)[None, :, :]
            del self.pending[:16]
            feed_f = {self.f_in[0][0]: chunk, self.f_in[1][0]: np.array([16], np.int64)}
            for i, (nm, _) in enumerate(self.f_in[2:]):
                feed_f[nm] = self.f_states[i]
            out_f = self.front.run(None, feed_f)
            f_feat, f_len = out_f[0], out_f[1]
            self.f_states = out_f[2:]

            feed_e = {
                self.e_in[0][0]: f_feat,
                self.e_in[1][0]: f_len,
                self.e_in[2][0]: self.ctx,
                self.e_in[3][0]: self.pos,
                self.e_in[4][0]: self.cval,
            }
            for i, (nm, _) in enumerate(self.e_in[5:]):
                feed_e[nm] = self.e_states[i]
            out_e = self.enc.run(None, feed_e)
            enc_out, enc_len, self.pos, self.cval = out_e[0], out_e[1], out_e[2], out_e[3]
            self.e_states = out_e[4:]
            self.last_l1 = self.e_states[4][0, -4:].mean(0)

            n_enc = int(enc_len[0])
            if self.pred is None:
                self.pred, self.h, self.c = self._run_decoder(1024)
            for t in range(n_enc):
                enc_t = enc_out[:, :, t : t + 1]
                for _ in range(10):
                    logits = self.joint.run(None, {self.j_in[0]: enc_t, self.j_in[1]: self.pred})[0]
                    tok = int(np.argmax(logits))
                    if tok == 1024:
                        break
                    piece = self.pieces[tok].replace("\u2581", " ")
                    emitted.append(((self.frame_offset + t) * 40, piece))
                    self.prev_tok = tok
                    self.pred, self.h, self.c = self._run_decoder(tok)
            self.frame_offset += n_enc
        return emitted


class ReDimNet2:
    def __init__(self, path: pathlib.Path, threads: int = 2) -> None:
        self.sess = ort.InferenceSession(str(path), make_ort_options(threads), providers=["CPUExecutionProvider"])
        self.inp = self.sess.get_inputs()[0].name
        self.out = self.sess.get_outputs()[0].name

    def embed(self, pcm: np.ndarray) -> np.ndarray:
        v = self.sess.run([self.out], {self.inp: pcm[None, :].astype(np.float32)})[0][0]
        return norm(v)


class LiveGuestTracker:
    """Online multi-scale tracker: hides wearer, labels unknown guests as Собеседник 1, 2, ..."""

    def __init__(self, embedder: ReDimNet2, hide_wearer: bool = True) -> None:
        self.embedder = embedder
        self.hide_wearer = hide_wearer
        self.buf = np.zeros(32_000, np.float32)
        self.filled = 0
        self.since_hop = 0
        self.hop_count = 0
        self.tracks: list[dict] = []
        self.prev2: np.ndarray | None = None
        self.current_label = "Собеседник"
        self.current_id = "g2:guest:0"
        self.current_track: dict | None = None
        self.current_is_wearer = False
        self.borderline_wearer = False
        self.loud_streak = 0
        self.next_guest_num = 1
        self.pending_track: dict | None = None
        self.pending_streak = 0
        self.after_pause = True

    def _adaptive_cut(self) -> float:
        meds = [float(np.median(tr["rms"])) for tr in self.tracks if len(tr["vecs"]) >= 2]
        if len(meds) >= 2:
            hi = max(meds)
            far = [m for m in meds if m < hi - 6.0]
            if far:
                lo = float(np.median(far))
                if hi - lo >= 8.0:
                    return float(np.clip(0.65 * hi + 0.35 * lo + 0.5, -20.0, -15.5))
        return -17.0

    def _merge_tracks(self) -> None:
        i = 0
        while i < len(self.tracks):
            j = i + 1
            while j < len(self.tracks):
                a, b = self.tracks[i], self.tracks[j]
                if a["wearer"] == b["wearer"] and float(a["cent"] @ b["cent"]) >= 0.56:
                    # Keep the older / already-numbered track.
                    if a["guest_num"] is None and b["guest_num"] is not None:
                        a, b = b, a
                        self.tracks[i], self.tracks[j] = a, b
                    for v in b["vecs"]:
                        a["vecs"].append(v)
                    for r in b["rms"]:
                        a["rms"].append(r)
                    a["hits"] += b["hits"]
                    a["cent"] = norm(np.mean(a["vecs"], axis=0))
                    if self.current_track is b:
                        self.current_track = a
                    if self.pending_track is b:
                        self.pending_track = a
                    self.tracks.pop(j)
                else:
                    j += 1
            i += 1

    def _assign_guest(self, vec: np.ndarray, rms1_db: float, cut: float) -> None:
        promoted = [tr for tr in self.tracks if not tr["wearer"] and tr["guest_num"] is not None]
        if not promoted:
            self.current_is_wearer = rms1_db >= cut
            return

        # Check if vec matches a wearer track strongly.
        best_w = max((float(vec @ tr["cent"]) for tr in self.tracks if tr["wearer"]), default=-1.0)
        best_tr, best_s = None, -1.0
        for tr in promoted:
            s = float(vec @ tr["cent"])
            if s > best_s:
                best_tr, best_s = tr, s

        if best_w > best_s + 0.06 and rms1_db >= cut - 3.0:
            self.current_is_wearer = True
            return
        self.current_is_wearer = rms1_db >= cut + 2.0
        if self.current_is_wearer or best_tr is None or best_s < 0.36:
            return

        # Temporal hysteresis + switch margin to prevent mid-sentence flickering.
        if self.current_track is None or not any(tr is self.current_track for tr in promoted):
            self.current_track = best_tr
            self.pending_track = None
            self.pending_streak = 0
        elif best_tr is self.current_track:
            self.pending_track = None
            self.pending_streak = 0
        else:
            cur_s = float(vec @ self.current_track["cent"])
            margin = 0.07 if self.after_pause else 0.11
            if best_s >= cur_s + margin:
                if self.pending_track is best_tr:
                    self.pending_streak += 1
                else:
                    self.pending_track = best_tr
                    self.pending_streak = 1
                needed = 1 if (self.after_pause or best_s >= cur_s + 0.22) else 2
                if self.pending_streak >= needed:
                    self.current_track = best_tr
                    self.pending_track = None
                    self.pending_streak = 0
            else:
                self.pending_track = None
                self.pending_streak = 0

        num = self.current_track["guest_num"]
        self.current_id = f"g2:guest:{num}"
        self.current_label = f"Собеседник {num}"
        self.after_pause = False

    def accept(self, pcm: np.ndarray) -> None:
        n = len(pcm)
        if n >= 32_000:
            self.buf[:] = pcm[-32_000:]
            self.filled = 32_000
        else:
            self.buf[:-n] = self.buf[n:]
            self.buf[-n:] = pcm
            self.filled = min(32_000, self.filled + n)
        self.since_hop += n

        # Instant 160 ms wearer exit/entry check so guest replies are never clipped by the 1.0 s RMS tail.
        chunk_rms = float(np.sqrt(np.mean(pcm * pcm)))
        chunk_db = 20.0 * np.log10(chunk_rms + 1e-8)
        if chunk_rms < 0.003:
            self.after_pause = True
        cut_now = self._adaptive_cut()
        self.borderline_wearer = (chunk_db >= cut_now - 4.0) or (self.loud_streak > 0)
        if chunk_db >= cut_now + 2.5 and any(tr["wearer"] for tr in self.tracks):
            self.loud_streak += 1
            if self.loud_streak >= 2:  # >= 320 ms sustained loud energy (ignores brief breaths/chuckles)
                self.current_is_wearer = True
        else:
            self.loud_streak = 0
            if self.current_is_wearer and chunk_db < cut_now - 2.0:
                self.current_is_wearer = False

        if self.since_hop < 8_000 or self.filled < 16_000:
            return
        self.since_hop = 0
        self.hop_count += 1

        w1 = self.buf[-16_000:]
        rms1 = float(np.sqrt(np.mean(w1 * w1)))
        rms1_db = 20.0 * np.log10(rms1 + 1e-8)
        if rms1_db < -38.0:
            self.after_pause = True
            return

        cut = self._adaptive_cut()
        # Fast wearer gate: if clearly loud wearer speech and wearer track exists, skip ReDimNet2 entirely.
        if rms1_db >= cut + 2.5 and any(tr["wearer"] for tr in self.tracks):
            self.current_is_wearer = True
            return

        # Update tracks every 0.5 s during fast bootstrap (<2 guests), then every 1.0 s.
        promoted_count = sum(1 for tr in self.tracks if tr["guest_num"] is not None)
        used_long = False
        if self.filled >= 24_000 and (promoted_count < 2 or self.hop_count % 2 == 0):
            w_long = self.buf if self.filled >= 32_000 else self.buf[-24_000:]
            # If the older 0.5 s tail is silent or wearer-loud, trim to the clean 1.5 s window.
            if len(w_long) == 32_000:
                head_db = 20.0 * np.log10(float(np.sqrt(np.mean(w_long[:8_000] ** 2))) + 1e-8)
                if head_db < -45.0 or (rms1_db < cut and head_db >= cut + 1.0):
                    w_long = self.buf[-24_000:]
            rms_long_db = 20.0 * np.log10(float(np.sqrt(np.mean(w_long * w_long))) + 1e-8)
            if rms_long_db < -36.0:
                return
            v2 = self.embedder.embed(w_long)
            is_pure = self.prev2 is None or float(v2 @ self.prev2) >= 0.38
            self.prev2 = v2

            best_i, best_s = -1, -1.0
            for i, tr in enumerate(self.tracks):
                s = float(v2 @ tr["cent"])
                if s > best_s:
                    best_i, best_s = i, s

            if best_i >= 0 and best_s >= 0.48:
                tr = self.tracks[best_i]
                tr["vecs"].append(v2)
                tr["rms"].append(rms_long_db)
                tr["hits"] += 1
                tr["cent"] = norm(np.mean(tr["vecs"], axis=0))
            elif best_s < 0.34 and (is_pure or len(self.tracks) < 2):
                # Evict stale 1-hit candidate if full.
                if len(self.tracks) >= 10:
                    stale = next((k for k, t in enumerate(self.tracks) if t["guest_num"] is None and t["hits"] == 1), None)
                    if stale is not None:
                        self.tracks.pop(stale)
                if len(self.tracks) < 10:
                    self.tracks.append({
                        "vecs": deque([v2], maxlen=40),
                        "rms": deque([rms_long_db], maxlen=40),
                        "cent": v2.copy(),
                        "wearer": False,
                        "hits": 1,
                        "guest_num": None,
                    })
            # 0.34 <= best_s < 0.48: dead-zone — neither corrupts centroids nor spawns phantom speakers.

            cut = self._adaptive_cut()
            for tr in self.tracks:
                tr["wearer"] = float(np.median(tr["rms"])) >= cut
                if tr["wearer"]:
                    tr["guest_num"] = None
            used_nums = {tr["guest_num"] for tr in self.tracks if tr["guest_num"] is not None}
            for tr in self.tracks:
                med_rms = float(np.median(tr["rms"]))
                needed_hits = 2 if (-36.0 <= med_rms < -22.0 and len(used_nums) < 2) else 3
                if not tr["wearer"] and tr["guest_num"] is None and tr["hits"] >= needed_hits:
                    # Wait until adaptive cut has seen at least 2 tracks before numbering borderline loud speech.
                    if med_rms >= -21.0 and len(self.tracks) < 2:
                        continue
                    num = 1
                    while num in used_nums:
                        num += 1
                    tr["guest_num"] = num
                    used_nums.add(num)

            self._merge_tracks()
            self._assign_guest(v2, rms1_db, cut)
            used_long = True

        if used_long:
            return

        v1 = self.embedder.embed(w1)
        self._assign_guest(v1, rms1_db, cut)

    def probe_burst(self, burst: np.ndarray) -> tuple[str | None, str | None, bool]:
        """Tight speech-only probe for short 1-2 word backchannels (0.5-1.0 s).
        Returns (speaker_id, speaker_label, is_wearer). (None, None, False) means ambiguous."""
        if len(burst) < 6_400:  # < 0.4 s
            return (None, None, False)
        burst_db = 20.0 * np.log10(float(np.sqrt(np.mean(burst * burst))) + 1e-8)
        cut = self._adaptive_cut()
        if burst_db >= cut + 2.0:
            return (None, None, True)
        promoted = [tr for tr in self.tracks if not tr["wearer"] and tr["guest_num"] is not None]
        if not promoted:
            return (None, None, False)
        vec = self.embedder.embed(burst)
        best_w = max((float(vec @ tr["cent"]) for tr in self.tracks if tr["wearer"]), default=-1.0)
        scored = sorted(((float(vec @ tr["cent"]), tr) for tr in promoted), key=lambda x: x[0], reverse=True)
        best_s, best_tr = scored[0]
        second_s = scored[1][0] if len(scored) > 1 else -1.0
        if best_w > best_s + 0.06 and burst_db >= cut - 3.5:
            return (None, None, True)
        if best_s >= 0.38 and (len(scored) == 1 or best_s >= second_s + 0.10):
            num = best_tr["guest_num"]
            return (f"g2:guest:{num}", f"Собеседник {num}", False)
        return (None, None, False)

    @property
    def guest_numbers(self) -> list[int]:
        return [tr["guest_num"] for tr in self.tracks if tr["guest_num"] is not None]


def ws_encode_text(payload: str) -> bytes:
    data = payload.encode("utf-8")
    n = len(data)
    if n < 126:
        header = struct.pack("!BB", 0x81, n)
    elif n < 65536:
        header = struct.pack("!BBH", 0x81, 126, n)
    else:
        header = struct.pack("!BBQ", 0x81, 127, n)
    return header + data


class WsHub:
    """Zero-dependency RFC 6455 WebSocket broadcaster on 127.0.0.1:17834."""

    def __init__(self) -> None:
        self.clients: set[asyncio.StreamWriter] = set()
        self.latest_snapshot = json.dumps({"version": 1, "captions": []}, ensure_ascii=False)

    async def handle(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        try:
            req = await reader.readuntil(b"\r\n\r\n")
            headers = {}
            for line in req.decode("utf-8", errors="ignore").split("\r\n")[1:]:
                if ":" in line:
                    k, v = line.split(":", 1)
                    headers[k.strip().lower()] = v.strip()
            key = headers.get("sec-websocket-key")
            if not key:
                writer.close()
                return
            accept = base64.b64encode(hashlib.sha1((key + WS_GUID).encode()).digest()).decode()
            resp = (
                "HTTP/1.1 101 Switching Protocols\r\n"
                "Upgrade: websocket\r\n"
                "Connection: Upgrade\r\n"
                f"Sec-WebSocket-Accept: {accept}\r\n\r\n"
            )
            writer.write(resp.encode())
            await writer.drain()
            self.clients.add(writer)
            writer.write(ws_encode_text(self.latest_snapshot))
            await writer.drain()
            while True:
                head = await reader.readexactly(2)
                opcode = head[0] & 0x0F
                masked = (head[1] & 0x80) != 0
                length = head[1] & 0x7F
                if length == 126:
                    length = struct.unpack("!H", await reader.readexactly(2))[0]
                elif length == 127:
                    length = struct.unpack("!Q", await reader.readexactly(8))[0]
                if masked:
                    await reader.readexactly(4)
                if length:
                    await reader.readexactly(length)
                if opcode == 0x8:
                    break
        except Exception:
            pass
        finally:
            self.clients.discard(writer)
            try:
                writer.close()
            except Exception:
                pass

    async def close_all(self) -> None:
        for w in list(self.clients):
            try:
                w.close()
            except Exception:
                pass
        self.clients.clear()

    async def broadcast(self, snapshot: dict) -> None:
        text = json.dumps(snapshot, ensure_ascii=False)
        self.latest_snapshot = text
        frame = ws_encode_text(text)
        dead = []
        for w in list(self.clients):
            try:
                w.write(frame)
                await w.drain()
            except Exception:
                dead.append(w)
        for w in dead:
            self.clients.discard(w)


def load_direction_sidecar(wav_path: pathlib.Path, explicit_path: str | None) -> list[tuple[int, int]]:
    """Load (startSample, direction_deg) entries from a .direction.jsonl sidecar if present."""
    p = pathlib.Path(explicit_path) if explicit_path else wav_path.with_suffix(".direction.jsonl")
    if not p.exists():
        return []
    out: list[tuple[int, int]] = []
    for line in p.read_text(encoding="utf-8", errors="ignore").splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            obj = json.loads(line)
            d = obj.get("direction")
            s = obj.get("startSample")
            if isinstance(d, (int, float)) and -90 <= d <= 90 and isinstance(s, int):
                out.append((s, int(round(d))))
        except Exception:
            continue
    return out


def lookup_direction(sidecar: list[tuple[int, int]], abs_sample: int) -> int | None:
    if not sidecar:
        return None
    # Binary search for latest entry <= abs_sample within 1.0 s.
    lo, hi = 0, len(sidecar) - 1
    best = -1
    while lo <= hi:
        mid = (lo + hi) // 2
        if sidecar[mid][0] <= abs_sample:
            best = mid
            lo = mid + 1
        else:
            hi = mid - 1
    if best >= 0 and abs_sample - sidecar[best][0] <= 16_000:
        return sidecar[best][1]
    return None


async def run_replay(args: argparse.Namespace) -> None:
    wav_path = pathlib.Path(args.wav)
    with wave.open(str(wav_path)) as w:
        assert w.getnchannels() == 1 and w.getsampwidth() == 2 and w.getframerate() == 16000
        pcm = np.frombuffer(w.readframes(w.getnframes()), np.int16).astype(np.float32) / 32768.0

    sidecar = load_direction_sidecar(wav_path, args.direction_file)
    demo_angles = {"g2:guest:1": -40, "g2:guest:2": 40, "g2:guest:3": 0}

    start_idx = int(args.start * 16_000)
    end_idx = len(pcm) if args.duration <= 0 else min(len(pcm), start_idx + int(args.duration * 16_000))
    pcm = pcm[start_idx:end_idx]

    asr = GigaAmStreaming(ROOT / "app/src/main/assets/models/gigaam-v4", threads=args.threads)
    emb = ReDimNet2(ROOT / "eval-data/models/redimnet2-b3-vox2-lm.onnx", threads=args.threads)
    tracker = LiveGuestTracker(emb, hide_wearer=not args.show_wearer)

    hub = WsHub()
    server = None
    if not args.dry_run:
        server = await asyncio.start_server(hub.handle, "127.0.0.1", args.port)
        print(f"G2 replay WebSocket listening on ws://127.0.0.1:{args.port} (waiting {args.wait}s for simulator)...")
        if args.wait > 0:
            await asyncio.sleep(args.wait)

    captions: deque[dict] = deque(maxlen=6)
    cur_text = ""
    cur_speaker_id = ""
    turn_id = 0
    turn_start_sample = 0
    turn_held = False
    hold_samples = int(args.hold_ms * 16)
    silent_chunks = 0
    hidden_chunks = 0
    shown_updates = 0
    relabels = 0
    retracted = 0
    retrofits = 0
    suppressed_flashes = 0
    wearer_streak = 0
    wearer_tail = 0
    last_short_turn: dict | None = None  # (row, end_sample) for continuation retrofit
    chunk_samples = 2560  # 160 ms

    player: subprocess.Popen[bytes] | None = None
    if args.play_audio and not args.dry_run:
        if shutil.which("ffplay"):
            cmd = ["ffplay", "-nodisp", "-autoexit", "-loglevel", "error", "-ss", str(args.start)]
            if args.duration > 0:
                cmd += ["-t", str(args.duration)]
            cmd.append(str(wav_path))
            player = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    t0 = time.monotonic()
    try:
      for offset in range(0, len(pcm) - chunk_samples + 1, chunk_samples):
        chunk = pcm[offset : offset + chunk_samples]
        tracker.accept(chunk)
        if tracker.current_is_wearer:
            wearer_streak += 1
            # Only arm the 320 ms acoustic tail after sustained wearer speech (>= 320 ms),
            # so a brief chuckle/laugh/breath never blacks out a guest's words.
            if wearer_streak >= 2:
                wearer_tail = 2
        else:
            wearer_streak = 0
            if wearer_tail > 0:
                wearer_tail -= 1

        # Keep GigaAM-v4 warm continuously (matches CaptionPipeline.kt) so sentence-starting words
        # are never lost to cold-start resets; suppress emitted pieces from sustained wearer speech.
        pieces = asr.accept(chunk)

        if tracker.hide_wearer and (tracker.current_is_wearer or wearer_tail > 0):
            if pieces:
                hidden_chunks += 1
            # Only retract a young turn after >= 480 ms of sustained wearer speech (never on a brief laugh/breath).
            if wearer_streak == 3 and cur_text and (offset - turn_start_sample) / 16_000.0 <= 1.2:
                if captions and captions[-1]["turnId"] == f"sim:{turn_id}":
                    captions.pop()
                    if turn_held:
                        suppressed_flashes += 1
                    else:
                        retracted += 1
                        if not args.dry_run:
                            await hub.broadcast({"version": 1, "captions": list(captions)})
                turn_id += 1
                cur_text = ""
                cur_speaker_id = ""
                turn_held = False
            elif wearer_streak >= 3 and cur_text:
                turn_id += 1
                cur_text = ""
                cur_speaker_id = ""
                turn_held = False
            if args.speed > 0 and not args.dry_run:
                target = (offset + chunk_samples) / 16_000.0 / args.speed
                delay = target - (time.monotonic() - t0)
                if delay > 0:
                    await asyncio.sleep(delay)
            continue

        # Retroactively relabel only a freshly-started turn (<= 1.3 s old) when the tracker switches speakers.
        if cur_text and cur_speaker_id and cur_speaker_id != tracker.current_id:
            turn_age_s = (offset - turn_start_sample) / 16_000.0
            if turn_age_s <= 1.3 and captions and captions[-1]["turnId"] == f"sim:{turn_id}":
                captions[-1]["speakerName"] = tracker.current_label
                captions[-1]["speaker"] = {"id": tracker.current_id, "kind": "voice"}
                cur_speaker_id = tracker.current_id
                if turn_held:
                    suppressed_flashes += 1
                else:
                    relabels += 1
                    if not pieces and not args.dry_run:
                        await hub.broadcast({"version": 1, "captions": list(captions)})
            elif pieces:
                turn_id += 1
                cur_text = ""
                turn_held = False

        # Release a held uncertain turn once the hold window elapses.
        if turn_held and cur_text and (offset - turn_start_sample) >= hold_samples:
            turn_held = False
            if not pieces and not args.dry_run:
                await hub.broadcast({"version": 1, "captions": list(captions)})

        if pieces:
            silent_chunks = 0
            cur_speaker_id = tracker.current_id
            for _, piece in pieces:
                # Never start a brand-new turn with bare punctuation (e.g. "." or ",").
                if not cur_text.strip() and not any(ch.isalnum() for ch in piece):
                    if captions and captions[-1]["speaker"]["id"] == tracker.current_id:
                        captions[-1]["text"] = (captions[-1]["text"] + piece).strip()
                    continue
                # Keep turns bounded only for very long monologues (the G2 2-line HUD handles rolling).
                if cur_text.strip() and len(cur_text.strip()) >= 240 and piece.startswith(" "):
                    if captions and captions[-1]["turnId"] == f"sim:{turn_id}":
                        captions[-1]["isFinal"] = True
                    turn_id += 1
                    cur_text = ""
                    turn_held = False
                if not cur_text.strip():
                    turn_start_sample = offset
                    # Hold only uncertain turn starts (after pause or borderline wearer energy).
                    turn_held = hold_samples > 0 and (tracker.after_pause or tracker.borderline_wearer)
                cur_text += piece
                clean = cur_text.strip()
                if not clean:
                    continue
                is_final = any(p in piece for p in (".", "!", "?")) and len(clean) >= 6
                dir_deg = lookup_direction(sidecar, start_idx + offset)
                if dir_deg is None and args.demo_directions:
                    dir_deg = demo_angles.get(tracker.current_id)
                row = {
                    "turnId": f"sim:{turn_id}",
                    "speakerName": tracker.current_label,
                    "speaker": {"id": tracker.current_id, "kind": "voice"},
                    "text": clean,
                    "isFinal": is_final,
                    "overlap": False,
                    "uncertain": False,
                    "speakerChange": False,
                    "muted": False,
                }
                if dir_deg is not None:
                    row["direction"] = dir_deg
                if captions and captions[-1]["turnId"] == row["turnId"]:
                    captions[-1] = row
                else:
                    captions.append(row)
                shown_updates += 1
                if is_final:
                    # If a short 1-2 word backchannel just ended, run a tight burst probe to retrofit its speaker.
                    if len(clean) <= 18 and (offset - turn_start_sample) <= 19_200:
                        b_start = max(0, turn_start_sample - 1_600)
                        b_end = min(len(pcm), offset + chunk_samples)
                        sid, slbl, is_w = tracker.probe_burst(pcm[b_start:b_end])
                        if tracker.hide_wearer and is_w:
                            if captions and captions[-1]["turnId"] == row["turnId"]:
                                captions.pop()
                                retracted += 1
                        elif sid and slbl and row["speaker"]["id"] != sid:
                            row["speakerName"] = slbl
                            row["speaker"] = {"id": sid, "kind": "voice"}
                            retrofits += 1
                        else:
                            last_short_turn = {"row": row, "end_sample": offset}
                    turn_id += 1
                    cur_text = ""
                    turn_held = False
            # If a preceding ambiguous short backchannel happened <= 1.5 s before this confirmed turn, snap it too.
            if last_short_turn is not None and (offset - last_short_turn["end_sample"]) <= 24_000:
                prev_row = last_short_turn["row"]
                if prev_row["speaker"]["id"] != tracker.current_id and tracker.current_id != "g2:guest:0":
                    prev_row["speakerName"] = tracker.current_label
                    prev_row["speaker"] = {"id": tracker.current_id, "kind": "voice"}
                    retrofits += 1
                last_short_turn = None
            if not args.dry_run and not turn_held:
                await hub.broadcast({"version": 1, "captions": list(captions)})
        else:
            silent_chunks += 1
            # Short 1-2 word backchannels close after ~0.5 s pause (3 chunks) and get tight-burst retrofitted.
            clean_cur = cur_text.strip()
            is_short_pause = bool(clean_cur) and len(clean_cur) <= 18 and silent_chunks == 3
            if is_short_pause or (cur_text and silent_chunks >= 7):
                if captions and captions[-1]["turnId"] == f"sim:{turn_id}":
                    row = captions[-1]
                    row["isFinal"] = True
                    changed = turn_held
                    if is_short_pause:
                        b_start = max(0, turn_start_sample - 1_600)
                        b_end = min(len(pcm), offset)
                        sid, slbl, is_w = tracker.probe_burst(pcm[b_start:b_end])
                        if tracker.hide_wearer and is_w:
                            captions.pop()
                            if turn_held:
                                suppressed_flashes += 1
                                changed = False
                            else:
                                retracted += 1
                                changed = True
                        elif sid and slbl and row["speaker"]["id"] != sid:
                            row["speakerName"] = slbl
                            row["speaker"] = {"id": sid, "kind": "voice"}
                            retrofits += 1
                            changed = True
                        elif sid is None:
                            last_short_turn = {"row": row, "end_sample": offset}
                    if changed and not args.dry_run:
                        await hub.broadcast({"version": 1, "captions": list(captions)})
                turn_id += 1
                cur_text = ""
                cur_speaker_id = ""
                turn_held = False

        if args.speed > 0 and not args.dry_run:
            target = (offset + chunk_samples) / 16_000.0 / args.speed
            delay = target - (time.monotonic() - t0)
            if delay > 0:
                await asyncio.sleep(delay)
    finally:
        if player is not None:
            try:
                player.terminate()
            except Exception:
                pass

    elapsed = time.monotonic() - t0
    dur_s = len(pcm) / 16_000.0
    print(
        f"Replay finished: {dur_s:.1f}s audio in {elapsed:.1f}s (RTF={elapsed/max(dur_s,0.1):.2f}) | "
        f"caption_updates={shown_updates}, turns={turn_id}, relabels={relabels}, retrofits={retrofits}, "
        f"retracted={retracted}, suppressed_flashes={suppressed_flashes}, "
        f"wearer_chunks_hidden={hidden_chunks}, guests_detected={len(tracker.guest_numbers)}"
    )
    if server is not None:
        await hub.close_all()
        server.close()
        await server.wait_closed()


def main() -> None:
    p = argparse.ArgumentParser(description="Live host WAV replay WebSocket server for Even G2 Simulator")
    p.add_argument("--wav", required=True, help="Path to mono 16 kHz WAV (e.g. eval-data/g2/real/1.wav)")
    p.add_argument("--start", type=float, default=0.0, help="Start offset in seconds")
    p.add_argument("--duration", type=float, default=0.0, help="Duration in seconds (0 = full file)")
    p.add_argument("--speed", type=float, default=1.0, help="Playback speed (1.0 = realtime, 0 = max speed)")
    p.add_argument("--port", type=int, default=17834, help="Loopback WebSocket port (default 17834)")
    p.add_argument("--wait", type=float, default=0.0, help="Seconds to wait before starting stream")
    p.add_argument("--threads", type=int, default=2, help="ONNX Runtime CPU threads")
    p.add_argument("--hold-ms", type=int, default=550, help="Hold uncertain new turns before displaying (ms, 0=off)")
    p.add_argument("--direction-file", default=None, help="Optional .direction.jsonl sidecar (auto-detected next to WAV)")
    p.add_argument("--demo-directions", action="store_true", help="Assign demo azimuth angles (-40/40/0 deg) to preview G2 arrows")
    p.add_argument("--show-wearer", action="store_true", help="Do not hide wearer captions")
    p.add_argument("--play-audio", action="store_true", help="Play audio through PipeWire/PulseAudio in sync with model input")
    p.add_argument("--dry-run", action="store_true", help="Run pipeline without opening WebSocket")
    asyncio.run(run_replay(p.parse_args()))


if __name__ == "__main__":
    main()
