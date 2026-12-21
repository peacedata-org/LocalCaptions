#!/usr/bin/env python3
"""Reproducible offline evaluation of ReDimNet2-B3 + HybridVoiceTracker on Even G2 recordings.

Reproduces the 3->1 (tuning) and 1->3 (held-out) cross-recording metrics on
eval-data/g2/real/{1.wav, 3.wav, razmetka-ochki.txt} using ReDimNet2-B3 ONNX:

  Model:   redimnet2-b3-vox2-lm.onnx (MIT)
  Source:  https://huggingface.co/soulmachine/evertranscript-redimnet2-b3-vox2-lm/resolve/main/redimnet2-b3-vox2-lm.onnx
  SHA-256: dcecdce7d52bbd4739b24d0874359ec564d43f4b3a392f0104f505593b566d41

Usage:
  python3 tools/g2_redimnet2_eval.py \\
      --data-dir eval-data/g2/real \\
      --model eval-data/models/redimnet2-b3-vox2-lm.onnx \\
      --floor 0.40 --pool-th 0.65 --seg-th 0.45
"""

from __future__ import annotations

import argparse
import pathlib
import pickle
import re
import wave

import numpy as np
import onnxruntime as ort

# Neutral speaker IDs aligned across recording 1 and recording 3 of razmetka-ochki.txt.
WHO = {
    "1": {"Я": "spk_a", "Собеседник 1": "spk_b", "Собеседник 2": "spk_c"},
    "3": {"Друг (в очках)": "spk_c", "Собеседник 1": "spk_a", "Собеседник 2": "spk_b"},
}
WEARER = {"1": "spk_a", "3": "spk_c"}
ALL_SPEAKERS = ["spk_a", "spk_b", "spk_c"]


def parse_time_ms(ts: str) -> int:
    minutes, seconds = ts.split(":")
    return int((int(minutes) * 60 + float(seconds)) * 1000)


def load_markup(markup_path: pathlib.Path) -> dict[str, list[tuple[int, int, str]]]:
    turns: dict[str, list[tuple[int, int, str]]] = {"1": [], "3": []}
    sec: str | None = None
    for line in markup_path.read_text(encoding="utf-8").splitlines():
        if line.startswith("# "):
            m = re.search(r"Запись (\d)", line)
            if m:
                sec = m[1]
        m = re.match(r"\[(\S+) – (\S+)\] ([^:]+): ", line)
        if m and sec in WHO and m[3] in WHO[sec]:
            turns[sec].append((parse_time_ms(m[1]), parse_time_ms(m[2]), WHO[sec][m[3]]))
    return turns


def load_wav_f32(path: pathlib.Path) -> np.ndarray:
    with wave.open(str(path), "rb") as w:
        assert w.getnchannels() == 1 and w.getsampwidth() == 2 and w.getframerate() == 16000, (
            f"Expected 16 kHz mono S16LE WAV: {path}"
        )
        raw = w.readframes(w.getnframes())
    return np.frombuffer(raw, np.int16).astype(np.float32) / 32768.0


def norm(v: np.ndarray) -> np.ndarray:
    n = np.linalg.norm(v, axis=-1, keepdims=True)
    return v / np.maximum(n, 1e-8)


def extract_or_load_embeddings(
    audio: dict[str, np.ndarray],
    turns: dict[str, list[tuple[int, int, str]]],
    model_path: pathlib.Path,
    cache_path: pathlib.Path | None,
    threads: int,
) -> tuple[dict[str, np.ndarray], dict[str, np.ndarray], dict[str, dict[str, np.ndarray]]]:
    if cache_path is not None and cache_path.exists():
        with cache_path.open("rb") as f:
            return pickle.load(f)

    so = ort.SessionOptions()
    so.intra_op_num_threads = threads
    so.add_session_config_entry("session.intra_op.allow_spinning", "0")
    sess = ort.InferenceSession(str(model_path), sess_options=so, providers=["CPUExecutionProvider"])
    in_name = sess.get_inputs()[0].name
    out_name = sess.get_outputs()[0].name

    def embed(seg: np.ndarray) -> np.ndarray:
        v = sess.run([out_name], {in_name: seg[None, :].astype(np.float32)})[0][0]
        return v / max(float(np.linalg.norm(v)), 1e-8)

    e1_map: dict[str, np.ndarray] = {}
    e2_map: dict[str, np.ndarray] = {}
    v_map: dict[str, dict[str, np.ndarray]] = {}

    for rec in ("1", "3"):
        n = turns[rec][-1][1] // 100
        e1 = np.full((n, 192), np.nan, np.float32)
        e2 = np.full((n, 192), np.nan, np.float32)
        x = audio[rec]
        # Sliding 1.0 s and 2.0 s windows centered at t * 100 ms, hop 500 ms (5 steps).
        for t in range(5, n - 5, 5):
            w1 = x[(t - 5) * 1600 : (t + 5) * 1600]
            if float(np.sqrt(np.mean(w1 * w1))) >= 0.003:
                e1[t] = embed(w1)
            if 10 <= t < n - 10:
                w2 = x[(t - 10) * 1600 : (t + 10) * 1600]
                if float(np.sqrt(np.mean(w2 * w2))) >= 0.003:
                    e2[t] = embed(w2)
        e1_map[rec] = e1
        e2_map[rec] = e2

        # Enrollment profiles: non-overlapping 3.0 s slices from labeled turns
        # starting at turn_start + 200 ms, ending at least 100 ms before turn_end (step 3000 ms).
        vs: dict[str, list[np.ndarray]] = {}
        for a, b, who in turns[rec]:
            for s_ms in range(a + 200, b - 3100, 3000):
                vs.setdefault(who, []).append(embed(x[s_ms * 16 : (s_ms + 3000) * 16]))
        v_map[rec] = {k: np.stack(vecs) for k, vecs in vs.items()}

    if cache_path is not None:
        cache_path.parent.mkdir(parents=True, exist_ok=True)
        with cache_path.open("wb") as f:
            pickle.dump((e1_map, e2_map, v_map), f)

    return e1_map, e2_map, v_map


def eval_hybrid(
    e1_map: dict[str, np.ndarray],
    e2_map: dict[str, np.ndarray],
    v_map: dict[str, dict[str, np.ndarray]],
    audio: dict[str, np.ndarray],
    turns: dict[str, list[tuple[int, int, str]]],
    rec: str,
    enrol_rec: str,
    known: list[str],
    *,
    floor: float = 0.40,
    pool_th: float = 0.65,
    seg_th: float = 0.45,
) -> tuple[float, float, float, float, float, float]:
    e1, e2, x_rec = e1_map[rec], e2_map[rec], audio[rec]
    n = len(e1)
    k = len(known)
    rms = np.array(
        [
            float(np.sqrt(np.mean(x_rec[t * 1600 : (t + 1) * 1600] ** 2)))
            if (t + 1) * 1600 <= len(x_rec)
            else 0.0
            for t in range(n)
        ]
    )
    rms_db = 20.0 * np.log10(rms + 1e-8)

    cvecs = [v_map[enrol_rec][c] for c in known]
    ccents = np.stack([norm(v.mean(0)) for v in cvecs])
    wearer_id = WEARER[rec]
    owner_idx = known.index(wearer_id) if wearer_id in known else -1

    tracks: list[dict] = []
    ev = np.ones((n, k + 1))
    w_llr = np.zeros(n)

    def adaptive_cut() -> tuple[float, float]:
        meds = [float(np.median(tr["rms"])) for tr in tracks if len(tr["vecs"]) >= 2]
        if len(meds) >= 2:
            hi = max(meds)
            far = [m for m in meds if m < hi - 6.0]
            if far:
                lo = float(np.median(far))
                if hi - lo >= 8.0:
                    mid = 0.65 * hi + 0.35 * lo
                    return float(np.clip(mid + 0.5, -20.0, -15.5)), float(np.clip(mid, -20.0, -16.0))
        return -17.0, -17.5

    for t in range(5, n):
        # 1) 2.0 s purity-gated online track builder (causal: window ends at t -> center idx2 = t - 10)
        idx2 = t - 10
        if idx2 >= 10 and idx2 % 5 == 0 and not np.isnan(e2[idx2, 0]) and rms[idx2] >= 0.003:
            v2 = e2[idx2]
            prev_ok = idx2 >= 15 and not np.isnan(e2[idx2 - 5, 0])
            is_pure = (not prev_ok) or (float(v2 @ e2[idx2 - 5]) >= 0.40)
            win_rms = float(np.median(rms_db[max(0, idx2 - 10) : min(n, idx2 + 10)]))

            best_tr, best_sim = -1, -1.0
            for ti, tr in enumerate(tracks):
                s = float(v2 @ tr["cent"])
                if s > best_sim:
                    best_sim, best_tr = s, ti

            if best_tr >= 0 and best_sim >= 0.45:
                tr_id = best_tr
                tr = tracks[tr_id]
                if is_pure and (not tr["times"] or idx2 - tr["times"][-1] >= 15):
                    tr["vecs"].append(v2)
                    tr["times"].append(idx2)
                    tr["cent"] = norm(np.mean(tr["vecs"], axis=0))
                    tr["rms"].append(win_rms)
            elif is_pure and len(tracks) < 16:
                tr_id = len(tracks)
                tracks.append(
                    dict(vecs=[v2], times=[idx2], cent=v2.copy(), bound=-1, rms=[win_rms], is_wearer=False)
                )
            else:
                tr_id = -1

            # Update wearer track flags
            w_tr_cut, _ = adaptive_cut()
            for tr in tracks:
                med_r = float(np.median(tr["rms"]))
                w_voice = (
                    owner_idx >= 0
                    and len(tr["vecs"]) >= 2
                    and float(
                        0.5 * (ccents[owner_idx] @ tr["cent"]) + 0.5 * (cvecs[owner_idx] @ tr["cent"]).max()
                    )
                    >= 0.50
                )
                tr["is_wearer"] = (med_r >= w_tr_cut) or (med_r >= w_tr_cut - 4.0 and w_voice)

            # Frozen-anchor multi-turn track-to-contact binding
            if tr_id >= 0 and not tracks[tr_id]["is_wearer"] and k > 0:
                tr = tracks[tr_id]
                if tr["bound"] == -1 and len(tr["vecs"]) >= 3:
                    c_tr = tr["cent"]
                    v_tr = np.stack(tr["vecs"])
                    sc = 0.5 * (ccents @ c_tr) + 0.5 * np.array([(cv @ c_tr).max() for cv in cvecs])
                    order = np.argsort(sc)
                    top = int(order[-1])
                    if top != owner_idx:
                        top_sc = float(sc[top])
                        sec_sc = float(sc[order[-2]]) if k >= 2 else 0.0
                        seg_scores = np.stack([(v_tr @ cv.T).max(1) for cv in cvecs], axis=1)
                        seg_med = float(np.median(seg_scores[:, top]))
                        seg_agree = float((seg_scores.argmax(1) == top).mean())
                        other_sc = max(
                            [
                                float(
                                    0.5 * (ccents[top] @ o["cent"])
                                    + 0.5 * (cvecs[top] @ o["cent"]).max()
                                )
                                for oi, o in enumerate(tracks)
                                if oi != tr_id and len(o["vecs"]) >= 2 and not o["is_wearer"]
                            ],
                            default=0.0,
                        )
                        if (
                            top_sc >= pool_th
                            and seg_med >= seg_th
                            and seg_agree >= 0.80
                            and top_sc - sec_sc >= 0.12
                            and top_sc - other_sc >= 0.08
                        ):
                            tr["bound"] = top

        # 2) 1.0 s fast HMM evidence (causal: window ends at t -> center idx1 = t - 5)
        idx1 = t - 5
        if idx1 % 5 == 0 and not np.isnan(e1[idx1, 0]) and rms[idx1] >= 0.003:
            v1 = e1[idx1]
            direct = np.array([(cv @ v1).max() for cv in cvecs])
            tr_scores = np.full(k, -1.0)
            other_tr_max = -1.0
            w_tr = -1.0
            g_tr = -1.0
            for tr in tracks:
                if len(tr["vecs"]) < 2:
                    continue
                s = float(v1 @ tr["cent"])
                if tr["is_wearer"]:
                    w_tr = max(w_tr, s)
                else:
                    g_tr = max(g_tr, s)
                    if tr["bound"] >= 0:
                        tr_scores[tr["bound"]] = max(tr_scores[tr["bound"]], s)
                    else:
                        other_tr_max = max(other_tr_max, s)

            eff = direct.copy()
            for ci in range(k):
                if tr_scores[ci] > 0 and direct[ci] >= 0.30:
                    comp = max(
                        other_tr_max,
                        max((tr_scores[cj] for cj in range(k) if cj != ci), default=-1.0),
                    )
                    if tr_scores[ci] >= comp + 0.06:
                        eff[ci] = max(direct[ci], 0.5 * direct[ci] + 0.5 * tr_scores[ci])

            for ci in range(k):
                if ci == owner_idx:
                    ev[idx1, ci] = 1e-4
                else:
                    ev[idx1, ci] = float(np.exp(np.clip(20.0 * (eff[ci] - floor), -25.0, 25.0)))

            _, w_rms_mid = adaptive_cut()
            e_ev = float(np.clip((rms_db[idx1] - w_rms_mid) * 0.35, -3.0, 3.0))
            v_ev = float(np.clip((w_tr - max(0.32, g_tr)) * 12.0, -4.0, 4.0)) if w_tr > -0.5 else 0.0
            w_llr[idx1] = e_ev + v_ev

    # Fixed-lag HMM smoother for guest contacts (lag = 800 ms, stay = 0.995)
    stay = 0.995
    move = (1.0 - stay) / k
    a_mat = np.full((k + 1, k + 1), move)
    np.fill_diagonal(a_mat, stay)
    f_mat = np.zeros((n, k + 1))
    f_vec = np.full(k + 1, 1.0 / (k + 1))
    for t in range(n):
        f_vec = (f_vec @ a_mat) * ev[t]
        f_vec /= f_vec.sum()
        f_mat[t] = f_vec
    b_mat = np.ones((n, k + 1))
    for d in range(8, 0, -1):
        ahead = np.ones((n, k + 1))
        ahead[: n - d] = ev[d:] * b_mat[: n - d]
        b_mat = ahead @ a_mat.T
        b_mat /= b_mat.sum(1, keepdims=True)
    p_mat = f_mat * b_mat
    p_mat /= p_mat.sum(1, keepdims=True)
    live = np.where(p_mat[:, :k].max(1) >= 0.99, p_mat[:, :k].argmax(1), -1)
    early = np.where(f_mat[:, :k].max(1) >= 0.997, f_mat[:, :k].argmax(1), -1)
    live[rms < 0.003] = -1
    early[rms < 0.003] = -1

    # 2-state wearer HMM (lag = 300 ms, stay = 0.97, posterior >= 0.85)
    a_w = np.array([[0.97, 0.03], [0.03, 0.97]])
    fw_mat = np.zeros((n, 2))
    fw = np.array([0.6, 0.4])
    for t in range(n):
        ew = np.array([1.0, float(np.exp(np.clip(w_llr[t], -10.0, 10.0)))])
        fw = (fw @ a_w) * ew
        fw /= fw.sum()
        fw_mat[t] = fw
    bw_mat = np.ones((n, 2))
    for d in range(3, 0, -1):
        ahead = np.ones((n, 2))
        ahead[: n - d] = (
            np.column_stack([np.ones(n - d), np.exp(np.clip(w_llr[d:], -10.0, 10.0))]) * bw_mat[: n - d]
        )
        bw_mat = ahead @ a_w.T
        bw_mat /= bw_mat.sum(1, keepdims=True)
    pw_mat = fw_mat * bw_mat
    pw_mat /= pw_mat.sum(1, keepdims=True)
    wmask = pw_mat[:, 1] >= 0.85
    live[wmask] = -1
    early[wmask] = -1

    # Score T1 (precision), T2 (coverage), T3 (<=5s turn hit rate), wait, W_sup, G_loss
    who = known + sorted({w for *_, w in turns[rec]} - set(known))
    ref = np.zeros((n, len(who)))
    w_ref = np.zeros(n, dtype=bool)
    g_ref = np.zeros(n, dtype=bool)
    for a, b, w in turns[rec]:
        for t in range(a // 100, min(n, b // 100 + 1)):
            ov = max(0, min(b, (t + 1) * 100) - max(a, t * 100))
            ref[t, who.index(w)] += ov
            if ov > 0:
                if w == wearer_id:
                    w_ref[t] = True
                else:
                    g_ref[t] = True

    named_t = right_t = speech_t = cov_t = 0.0
    for t in range(n):
        if live[t] >= 0:
            s = float(ref[t].sum())
            if s > 0:
                named_t += s
                right_t += float(ref[t, live[t]])
    for gi, c in enumerate(known):
        if c == wearer_id:
            continue
        speech_t += float(ref[:, gi].sum())
        cov_t += float(ref[live == gi, gi].sum())

    turns_n = prompt_n = 0
    waits: list[float] = []
    for a, b, w in turns[rec]:
        if w in known and w != wearer_id and b - a >= 1500:
            turns_n += 1
            gi = known.index(w)
            hits = np.flatnonzero(live[a // 100 : min(n, b // 100 + 1)] == gi)
            ehits = np.flatnonzero(early[a // 100 : min(n, b // 100 + 1)] == gi)
            if len(hits):
                w_ms = min(hits[0] * 100 + 1300, ehits[0] * 100 + 500 if len(ehits) else 99999)
                waits.append(float(w_ms))
                if w_ms <= 5000:
                    prompt_n += 1

    w_act = w_ref & (rms_db > -35.0)
    g_act = g_ref & (rms_db > -35.0)
    return (
        100.0 * right_t / max(1.0, named_t),
        100.0 * cov_t / max(1.0, speech_t),
        100.0 * prompt_n / max(1.0, turns_n),
        float(np.mean(waits)) if waits else 0.0,
        100.0 * float((w_act & wmask).sum()) / max(1, int(w_act.sum())),
        100.0 * float((g_act & wmask).sum()) / max(1, int(g_act.sum())),
    )


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--data-dir", type=pathlib.Path, default=pathlib.Path("eval-data/g2/real"))
    parser.add_argument(
        "--model",
        type=pathlib.Path,
        default=pathlib.Path("eval-data/models/redimnet2-b3-vox2-lm.onnx"),
    )
    parser.add_argument("--cache", type=pathlib.Path, default=None, help="Optional .pkl cache for embeddings")
    parser.add_argument("--floor", type=float, default=0.40, help="HMM cosine floor (default: 0.40)")
    parser.add_argument("--pool-th", type=float, default=0.65, help="Track centroid binding threshold")
    parser.add_argument("--seg-th", type=float, default=0.45, help="Track segment median binding threshold")
    parser.add_argument("--threads", type=int, default=4, help="ONNX Runtime intra-op threads")
    args = parser.parse_args()

    turns = load_markup(args.data_dir / "razmetka-ochki.txt")
    audio = {rec: load_wav_f32(args.data_dir / f"{rec}.wav") for rec in ("1", "3")}
    e1_map, e2_map, v_map = extract_or_load_embeddings(audio, turns, args.model, args.cache, args.threads)

    print(
        f"Enrollment slices (3.0 s): "
        + ", ".join(
            f"rec{r}=" + str({k: len(v) for k, v in v_map[r].items()}) for r in ("1", "3")
        )
    )
    print(f"=== ReDimNet2-B3 floor={args.floor:.2f} pool_th={args.pool_th:.2f} seg_th={args.seg_th:.2f} ===")
    for enrol_rec, rec, split in (("3", "1", "TUNING"), ("1", "3", "HELD-OUT")):
        guests = [c for c in ALL_SPEAKERS if c != WEARER[rec]]
        r_all = eval_hybrid(
            e1_map, e2_map, v_map, audio, turns, rec, enrol_rec, ALL_SPEAKERS,
            floor=args.floor, pool_th=args.pool_th, seg_th=args.seg_th,
        )
        r_str = eval_hybrid(
            e1_map, e2_map, v_map, audio, turns, rec, enrol_rec, [WEARER[rec], guests[0]],
            floor=args.floor, pool_th=args.pool_th, seg_th=args.seg_th,
        )
        print(
            f"  [{split:8s}] {enrol_rec}->{rec} ALL3 : "
            f"T1={r_all[0]:6.2f}%  T2={r_all[1]:5.1f}%  T3={r_all[2]:5.1f}%  "
            f"wait={r_all[3]:4.0f}ms  W_sup={r_all[4]:4.1f}%  G_loss={r_all[5]:4.2f}%"
        )
        print(
            f"  [{split:8s}] {enrol_rec}->{rec} 1STR : "
            f"T1={r_str[0]:6.2f}%  T2={r_str[1]:5.1f}%  T3={r_str[2]:5.1f}%  wait={r_str[3]:4.0f}ms"
        )


if __name__ == "__main__":
    main()
