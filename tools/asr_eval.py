#!/usr/bin/env python3
"""ASR quality evaluation on public labelled Russian corpora (Golos test). Standard library only.

  prep   Build a deterministic subset from Golos test.tar into eval-data/<set>/ (WAV + refs.jsonl + list.txt).
  run    Run GigaAM on the PC (--host), or push the subset to a phone and pull hypotheses back.
  score  Compute WER/CER per domain, store a result file, compare with the previous one.

Audio and hypotheses stay in gitignored eval-data/. See docs/evaluation.md.
"""
import argparse
import array
import hashlib
import json
import math
import os
import re
import subprocess
import sys
import tarfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DATA = ROOT / "eval-data"
PACKAGE = "org.localcaptions"
# App-internal storage: files adb-pushed into /sdcard/Android/data are not readable by the app (EACCES).
DEVICE_BASE = f"/data/user/0/{PACKAGE}/files/eval"
RUNNER = "org.localcaptions.test/androidx.test.runner.AndroidJUnitRunner"
TEST = "org.localcaptions.ml.AsrEvalBenchmark"


# ---------- prep ----------

def pcm16(wav):
    """Golos farfield is IEEE-float WAV; the device reader takes mono PCM16 16 kHz only. Convert, keep others as-is."""
    if wav[20:22] != b"\x03\x00":
        return wav
    data = wav.index(b"data") + 8
    floats = array.array("f", wav[data:data + int.from_bytes(wav[data - 4:data], "little")])
    pcm = array.array("h", (max(-32768, min(32767, round(x * 32767))) for x in floats)).tobytes()
    header = (b"RIFF" + (36 + len(pcm)).to_bytes(4, "little") + b"WAVEfmt " + (16).to_bytes(4, "little")
              + (1).to_bytes(2, "little") + (1).to_bytes(2, "little") + (16000).to_bytes(4, "little")
              + (32000).to_bytes(4, "little") + (2).to_bytes(2, "little") + (16).to_bytes(2, "little")
              + b"data" + len(pcm).to_bytes(4, "little"))
    return header + pcm


def prep(args):
    tar_path = Path(args.tar)
    quotas = {"crowd": args.crowd, "farfield": args.farfield}
    out = DATA / args.set
    out.mkdir(parents=True, exist_ok=True)
    with tarfile.open(tar_path) as tar:
        manifests = {}
        for domain in quotas:
            member = tar.getmember(f"test/{domain}/manifest.jsonl")
            rows = [json.loads(line) for line in tar.extractfile(member).read().decode().splitlines() if line.strip()]
            rows = [r for r in rows if r["text"].strip()]  # a few clips have empty references (noise only)
            # Deterministic, content-independent sample: order by hash of the clip id.
            rows.sort(key=lambda r: hashlib.sha256(r["id"].encode()).hexdigest())
            limit = quotas[domain]
            manifests[domain] = {r["audio_filepath"]: r for r in (rows if limit < 0 else rows[:limit])}
        wanted = {f"test/{d}/{p}": (d, r) for d, m in manifests.items() for p, r in m.items()}
        refs = []
        for member in tar:  # single sequential pass over the 1.3 GB archive
            hit = wanted.get(member.name)
            if not hit or not member.isfile():
                continue
            domain, row = hit
            name = f"{domain}-{row['id']}.wav"
            (out / name).write_bytes(pcm16(tar.extractfile(member).read()))
            refs.append({"id": name, "domain": domain, "text": row["text"], "duration": row["duration"]})
    refs.sort(key=lambda r: r["id"])
    with (out / "refs.jsonl").open("w") as f:
        for r in refs:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
    (out / "list.txt").write_text("".join(r["id"] + "\n" for r in refs))
    hours = sum(r["duration"] for r in refs) / 3600
    print(f"{args.set}: {len(refs)} clips, {hours:.2f} h -> {out}")


# ---------- run ----------

def adb(serial, *cmd, **kw):
    base = ["adb"] + (["-s", serial] if serial else [])
    return subprocess.run(base + list(cmd), check=True, text=True, **kw)


def host(args):
    if args.serial or args.engine not in (None, ["gigaam-v4"]):
        sys.exit("--host supports only gigaam-v4, without --serial")
    tag = args.tag or "gigaam-v4-host"
    local = DATA / args.set
    models = Path(args.model_dir).resolve() if args.model_dir else ROOT / "app/src/main/assets/models/gigaam-v4"
    if not args.model_dir and not (models / "rnnt_dynamic_stream_step.onnx").exists():
        main = subprocess.check_output(["git", "rev-parse", "--path-format=absolute", "--git-common-dir"], cwd=ROOT, text=True).strip()
        models = Path(main).parent / "app/src/main/assets/models/gigaam-v4"
    if not models.is_dir() or not (local / "list.txt").is_file():
        sys.exit("Missing model directory or prepared eval set")
    # Container paths are fixed so symlinked worktree data and external weights work too.
    if not re.fullmatch(r"[\w.-]+", tag):
        sys.exit("Invalid tag")
    env = dict(os.environ, ASR_EVAL_DATA=str(local.resolve()), ASR_EVAL_MODELS=str(models.resolve()))
    cli_args = f"/eval-data {tag} /eval-models" + (f" {args.limit}" if args.limit is not None else "")
    started = time.monotonic()
    subprocess.run([str(ROOT / "scripts/docker-gradle.sh"), ":eval:run", f"--args={cli_args}"], cwd=ROOT, env=env, check=True)
    print(f"  host done in {time.monotonic() - started:.0f} s")
    score_one(args.set, tag, label=args.label)


def app_shell(serial, script, **kw):
    return adb(serial, "exec-out", "run-as", PACKAGE, "sh", "-c", script, **kw)


def push_files(serial, files, remote):
    """Stream files into app-internal storage as the app user (tar over adb exec-in)."""
    files = list(files)
    for i in range(0, len(files), 200):
        batch = files[i:i + 200]
        tar = subprocess.run(["tar", "-c", "-C", str(batch[0].parent), *[f.name for f in batch]], check=True, capture_output=True).stdout
        base = ["adb"] + (["-s", serial] if serial else [])
        subprocess.run(base + ["exec-in", "run-as", PACKAGE, "sh", "-c", f"mkdir -p {remote} && tar -x -C {remote}"], input=tar, check=True)


def pull_file(serial, remote, local):
    local.write_bytes(adb_bytes(serial, "exec-out", "run-as", PACKAGE, "cat", remote))


def adb_bytes(serial, *cmd):
    return subprocess.run(["adb"] + (["-s", serial] if serial else []) + list(cmd), check=True, capture_output=True).stdout


def run(args):
    if args.host:
        return host(args)
    args.engine = args.engine or ["gigaam-v4"]
    local = DATA / args.set
    remote = f"{DEVICE_BASE}/{args.set}"
    names = (local / "list.txt").read_text().split()
    have = app_shell(args.serial, f"ls {remote} 2>/dev/null || true", capture_output=True).stdout.split()
    missing = [n for n in names + ["list.txt"] if n not in have]
    if missing:
        print(f"pushing {len(missing)} files to {remote}")
        push_files(args.serial, [local / n for n in missing if n != "list.txt"], remote)
    push_files(args.serial, [local / "list.txt"], remote)
    model_remote = None
    if args.model_dir:
        if len(args.engine) != 1 or not args.tag:
            sys.exit("--model-dir needs exactly one --engine and a --tag")
        model_remote = f"{DEVICE_BASE}/models/{args.tag}"
        print(f"pushing {args.model_dir} -> {model_remote}")
        app_shell(args.serial, f"rm -rf {model_remote}")
        push_files(args.serial, [f for f in sorted(Path(args.model_dir).iterdir()) if f.is_file()], model_remote)
    for engine in args.engine:
        tag = args.tag or engine
        print(f"running {tag} ({engine}) on {len(names)} clips ...", flush=True)
        started = time.time()
        cmd = ["shell", "am", "instrument", "-w", "-r", "-e", "class", TEST, "-e", "asrEvalEngine", engine,
               "-e", "asrEvalDir", remote]
        if model_remote:
            cmd += ["-e", "asrEvalModelDir", model_remote]
        if args.tag:
            cmd += ["-e", "asrEvalTag", tag]
        if args.limit:
            cmd += ["-e", "asrEvalLimit", str(args.limit)]
        log = adb(args.serial, *cmd, RUNNER, capture_output=True).stdout
        if "OK (" not in log:
            sys.exit(f"instrumentation failed:\n{log[-3000:]}")
        for name in (f"hyp-{tag}.jsonl", f"summary-{tag}.json"):
            pull_file(args.serial, f"{remote}/{name}", local / name)
        print(f"  done in {time.time() - started:.0f} s")
        score_one(args.set, tag, label=args.label)


# ---------- score ----------

def normalize(text):
    text = text.lower().replace("ё", "е")
    text = re.sub(r"[^\w\s]|_", " ", text)
    return text.split()


def edits(ref, hyp):
    prev = list(range(len(hyp) + 1))
    for i, r in enumerate(ref, 1):
        cur = [i] + [0] * len(hyp)
        for j, h in enumerate(hyp, 1):
            cur[j] = min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (r != h))
        prev = cur
    return prev[-1]


def git_rev():
    try:
        rev = subprocess.run(["git", "-C", str(ROOT), "rev-parse", "--short", "HEAD"], capture_output=True, text=True).stdout.strip()
        dirty = subprocess.run(["git", "-C", str(ROOT), "status", "--porcelain", "--untracked-files=no"], capture_output=True, text=True).stdout.strip()
        return rev + ("-dirty" if dirty else "")
    except OSError:
        return "unknown"


def caption_metrics(hyps):
    """Audio-clock speech-end latency and visible suffix rewrites."""
    partial, final, first_word = [], [], []
    unfinished = no_speech = 0
    rewrites = words = chars = duration = sentences = punct = capital = 0
    for h in hyps:
        if "events" not in h or "speechEndMs" not in h:
            continue
        duration += h["durationMs"]
        previous, finals = {}, []
        for e in h["events"]:
            segment, text = e["segment"], e["text"]
            old = previous.get(segment, "")
            prefix = len(os.path.commonprefix([old, text]))
            rewrites += len(old) - prefix
            # Count previously displayed words touched by a rewrite, not new suffixes.
            words += sum(m.end() > prefix for m in re.finditer(r"\w+", old)) if prefix < len(old) else 0
            previous[segment] = text
            if e["final"]:
                finals.append(e)
                chars += len(text)
                sentences += 1
                punct += bool(re.search(r"[.!?…][\"'»”)]*$", text.strip()))
                capital += next((c.isupper() for c in text if c.isalpha()), False)
        speech_start, speech_end = h.get("speechStartMs"), h.get("speechEndMs")
        no_speech += speech_end is None
        first = next((e for e in h["events"] if normalize(e["text"])), None)
        if first is not None and speech_start is not None:
            first_word.append(first["ms"] - speech_start)
        if not finals or set(previous) - {e["segment"] for e in finals}:
            unfinished += 1
        elif speech_end is not None:
            last = finals[-1]
            final.append(last["ms"] - speech_end)
            tokens = normalize(last["text"])
            if tokens:
                first = next((e for e in h["events"] if not e["final"] and e["segment"] == last["segment"]
                              and len(normalize(e["text"])) >= len(tokens)
                              and normalize(e["text"])[len(tokens) - 1] == tokens[-1]), None)
                if first is not None:
                    partial.append(first["ms"] - speech_end)
    if not duration:
        return {}
    def percentile(values, q):
        if not values:
            return None
        return sorted(values)[math.ceil(q * len(values)) - 1]
    return {"partialMedianMs": percentile(partial, .5), "partialP90Ms": percentile(partial, .9),
            "finalMedianMs": percentile(final, .5), "finalP90Ms": percentile(final, .9),
            "partialClips": len(partial), "finalClips": len(final), "unfinishedClips": unfinished, "noSpeechBoundsClips": no_speech,
            "firstWordMedianMs": percentile(first_word, .5), "firstWordP90Ms": percentile(first_word, .9),
            "firstWordClips": len(first_word),
            "rewrittenCharsPerSec": round(rewrites * 1000 / duration, 3),
            "rewrittenWords": words, "rewritePercent": round(100 * rewrites / max(chars, 1), 2),
            "terminalPunctuationPercent": round(100 * punct / sentences, 2) if sentences else None,
            "capitalStartPercent": round(100 * capital / sentences, 2) if sentences else None}


def score_one(set_name, engine, label=None):
    local = DATA / set_name
    refs = {r["id"]: r for r in map(json.loads, (local / "refs.jsonl").read_text().splitlines())}
    hyps = {h["id"]: h for h in map(json.loads, (local / f"hyp-{engine}.jsonl").read_text().splitlines())}
    groups = {}
    worst = []
    for cid, h in hyps.items():
        r = refs[cid]
        rw, hw = normalize(r["text"]), normalize(h["text"])
        rc, hc = " ".join(rw), " ".join(hw)
        we, ce = edits(rw, hw), edits(rc, hc)
        # Golos spells numbers out; GigaAM writes digits. "nodigits" scores only clips without that format mismatch.
        for g in ("all", r["domain"], "digits" if any(c.isdigit() for c in hc) else "nodigits"):
            s = groups.setdefault(g, {"clips": 0, "words": 0, "wordErrors": 0, "chars": 0, "charErrors": 0, "empty": 0, "digits": 0})
            s["clips"] += 1; s["words"] += len(rw); s["wordErrors"] += we
            s["chars"] += len(rc); s["charErrors"] += ce
            s["empty"] += not hw; s["digits"] += any(c.isdigit() for c in hc)
        worst.append((we / max(len(rw), 1), cid, rc, hc))
    for s in groups.values():
        s["wer"] = round(100 * s["wordErrors"] / max(s["words"], 1), 2)
        s["cer"] = round(100 * s["charErrors"] / max(s["chars"], 1), 2)
    summary_path = local / f"summary-{engine}.json"
    device = json.loads(summary_path.read_text()) if summary_path.exists() else {}
    result = {"set": set_name, "engine": engine, "rev": git_rev(), "label": label,
              "time": time.strftime("%Y-%m-%dT%H:%M:%S"), "rtf": device.get("rtf"),
              "modelLoadMs": device.get("modelLoadMs"), "peakRssBytes": device.get("peakRssBytes"),
              "modelBytes": device.get("modelBytes"), "caption": caption_metrics(hyps.values()), "groups": groups}
    results_dir = DATA / "results"
    results_dir.mkdir(parents=True, exist_ok=True)
    previous = sorted(results_dir.glob(f"{set_name}--{engine}--*.json"))
    out = results_dir / f"{set_name}--{engine}--{result['time'].replace(':', '')}.json"
    out.write_text(json.dumps(result, ensure_ascii=False, indent=2))
    worst.sort(reverse=True)
    (local / f"worst-{engine}.txt").write_text("".join(f"{w:.2f}\t{cid}\nREF: {r}\nHYP: {h}\n\n" for w, cid, r, h in worst[:100]))
    base = json.loads(previous[-1].read_text()) if previous else None
    print(f"\n{engine} on {set_name} @ {result['rev']}  RTF={result['rtf'] and round(result['rtf'], 3)}")
    print(f"{'group':10} {'clips':>6} {'WER%':>7} {'CER%':>7} {'empty':>6} {'digits':>6}" + ("   ΔWER   ΔCER" if base else ""))
    for g, s in sorted(groups.items()):
        line = f"{g:10} {s['clips']:>6} {s['wer']:>7.2f} {s['cer']:>7.2f} {s['empty']:>6} {s['digits']:>6}"
        if base and g in base["groups"]:
            b = base["groups"][g]
            line += f" {s['wer'] - b['wer']:+6.2f} {s['cer'] - b['cer']:+6.2f}"
        print(line)
    print(f"\n{'metric':30} {'value':>14} {'Δ':>14}")
    metrics = {**{k: result.get(k) for k in ("rtf", "modelLoadMs", "peakRssBytes", "modelBytes")}, **result["caption"]}
    old_metrics = {**(base or {}), **(base or {}).get("caption", {})}
    for key, value in metrics.items():
        old = old_metrics.get(key)
        delta = f"{value - old:+.3f}" if value is not None and old is not None else "—"
        print(f"{key:30} {str(round(value, 3)) if value is not None else '—':>14} {delta:>14}")
    if base:
        print(f"(Δ vs {previous[-1].name})")
    print(f"worst clips: {local / f'worst-{engine}.txt'}")
    return result


def score(args):
    for tag in ([args.tag] if args.tag else args.engine):
        score_one(args.set, tag, label=args.label)


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    a = sub.add_parser("prep"); a.set_defaults(fn=prep)
    a.add_argument("--tar", default=str(DATA / "golos/test.tar"))
    a.add_argument("--set", default="golos-quick")
    a.add_argument("--crowd", type=int, default=300, help="clips from crowd test (-1 = all 9994)")
    a.add_argument("--farfield", type=int, default=300, help="clips from farfield test (-1 = all 1916)")
    for name, fn in (("run", run), ("score", score)):
        a = sub.add_parser(name); a.set_defaults(fn=fn)
        a.add_argument("--set", default="golos-quick")
        a.add_argument("--engine", nargs="+", default=None if name == "run" else ["gigaam-v4"], choices=["tone", "gigaam-v4"])
        a.add_argument("--label", help="free-form note stored with the result, e.g. 'int8 encoder'")
        a.add_argument("--tag", help="result name for a variant, e.g. gigaam-v4-int8 (default: engine id)")
        if name == "run":
            a.add_argument("--host", action="store_true", help="run GigaAM on the PC in Docker (no phone)")
            a.add_argument("--serial", help="adb serial, e.g. 192.168.50.31:43935")
            a.add_argument("--limit", type=int)
            a.add_argument("--model-dir", help="local dir with experimental weights to push and use instead of installed ones")
    args = p.parse_args()
    args.fn(args)


if __name__ == "__main__":
    main()
