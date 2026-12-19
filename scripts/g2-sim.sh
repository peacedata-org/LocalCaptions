#!/usr/bin/env bash
# Launch the Even G2 Simulator + live WAV replay with synchronized PipeWire audio.
# Usage:
#   scripts/g2-sim.sh                  # plays 1.wav from 0:46 (4 min) with audio
#   scripts/g2-sim.sh 3                # plays 3.wav from 5:57 (4 min) with audio
#   scripts/g2-sim.sh 2                # plays 2.wav from 0:00 with audio
#   scripts/g2-sim.sh 1 --show-wearer  # extra flags forwarded to g2_sim_replay.py
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
EVEN_G2="${EVEN_G2_DIR:-/home/kirill/repos/even-g2}"
PYTHON="${SIM_PYTHON:-/home/kirill/repos/LocalCaptions/.worktrees/speaker-names/.venv-lab/bin/python}"

REC="${1:-1}"
shift || true

case "$REC" in
  1) WAV="$ROOT/eval-data/g2/real/1.wav"; START=46;  DUR=245 ;;
  2) WAV="$ROOT/eval-data/g2/real/2.wav"; START=0;   DUR=245 ;;
  3) WAV="$ROOT/eval-data/g2/real/3.wav"; START=357; DUR=245 ;;
  *) WAV="$REC";                          START=0;   DUR=0   ;;
esac

PIDS=()
cleanup() {
  for pid in "${PIDS[@]:-}"; do
    kill -- -"$pid" 2>/dev/null || kill "$pid" 2>/dev/null || true
  done
}
trap cleanup EXIT INT TERM

echo "==> Starting even-g2 dev server ($EVEN_G2)..."
setsid bash -c "cd \"$EVEN_G2\" && exec npm run dev" >/tmp/even-g2-dev.log 2>&1 &
PIDS+=($!)

for _ in $(seq 1 40); do
  if curl -sf http://localhost:5173 >/dev/null 2>&1; then break; fi
  sleep 0.25
done

echo "==> Launching Even G2 Simulator..."
setsid env DISPLAY="${DISPLAY:-:0}" GDK_BACKEND="${GDK_BACKEND:-x11}" WEBKIT_DISABLE_DMABUF_RENDERER=1 \
  npx @evenrealities/evenhub-simulator http://localhost:5173 --glow >/tmp/even-g2-sim.log 2>&1 &
PIDS+=($!)

echo "==> Streaming $(basename "$WAV") (start=${START}s, duration=${DUR}s) with synchronized audio..."
echo "    Press Ctrl+C to stop everything."
"$PYTHON" "$ROOT/tools/g2_sim_replay.py" \
  --wav "$WAV" --start "$START" --duration "$DUR" --speed 1.0 --wait 3 --play-audio "$@"
