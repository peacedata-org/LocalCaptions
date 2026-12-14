#!/usr/bin/env bash
# GPU vs AOT HTP on an SM8850 phone (OnePlus 15): cold start, then FULL endurance with current and temperature.
#
#   scripts/hexagon-device.sh SERIAL WAV [SECONDS=300]
#
# WAV: mono PCM16 16 kHz public recording (e.g. the Golos concatenation in docs/hexagon-spike.md); it is copied into
# app-private storage only. Builds the GPU-only control and the SM8850 APK (needs scripts/hexagon-aot.sh).
# Each endurance run starts once the battery has cooled to COOL_C (default 33 °C). Results: artifacts/hexagon-<time>/.
set -euo pipefail
cd "$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
serial="${1:?usage: scripts/hexagon-device.sh SERIAL WAV [SECONDS]}"; wav="${2:?WAV}"; seconds="${3:-300}"
out="artifacts/hexagon-$(date +%Y%m%d-%H%M%S)"; mkdir -p "$out"
exec 9>"/tmp/localcaptions-device-${serial//[:\/]/_}.lock"; flock 9   # one measurement per phone at a time
a() { adb -s "$serial" "$@"; }
trap 'a shell settings put global stay_on_while_plugged_in 0' EXIT
a shell settings put global stay_on_while_plugged_in 7
instrument() { a shell am instrument -w -r "$@" org.localcaptions.test/androidx.test.runner.AndroidJUnitRunner | tee -a "$out/instrument.txt"; }
cool() {
  for _ in $(seq 120); do
    local t; t=$(a shell dumpsys battery | awk '/temperature/ {print $2 / 10; exit}')
    awk -v t="$t" -v c="${COOL_C:-33}" 'BEGIN { exit !(t <= c) }' && { echo "battery ${t} °C"; return; }
    sleep 10
  done
  echo "battery still above ${COOL_C:-33} °C; measuring anyway" >&2
}
run() { # label, gradle flags...
  local label=$1; shift
  scripts/docker-gradle.sh "$@" :app:assembleDebug :app:assembleDebugAndroidTest --max-workers=2
  stat -c "%s $label APK" app/build/outputs/apk/debug/app-debug.apk | tee -a "$out/summary.txt"
  a install -r app/build/outputs/apk/debug/app-debug.apk
  a install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
  a shell am start -W -n org.localcaptions/.MainActivity >/dev/null; sleep 20   # bundled models install once
  a exec-in run-as org.localcaptions sh -c 'mkdir -p files && cat > files/hexagon.wav' < "$wav"
  local path=/data/user/0/org.localcaptions/files/hexagon.wav
  a logcat -c
  [[ $label == htp ]] && instrument -e class org.localcaptions.ml.HexagonSpikeTest -e hexagonSpike true
  a shell am force-stop org.localcaptions
  instrument -e class org.localcaptions.ml.DiarizationDiagnosticTest -e diarizationWavPath "$path" -e hexagonSpike "$([[ $label == htp ]] && echo true || echo false)"
  a exec-out run-as org.localcaptions cat no_backup/diagnostics/diarization-private.json > "$out/$label-diarization.json"
  cool
  a shell am force-stop org.localcaptions
  ( # Retain backend selection and any GPU retry even if Android rotates its log buffer.
    adb -s "$serial" logcat -T 1 -s NemotronBackend:I > "$out/$label-backend.txt" & logger=$!
    trap 'kill "$logger" 2>/dev/null || true' EXIT
    instrument -e class org.localcaptions.audio.PipelineEnduranceBenchmark -e runPipelineEndurance true -e durationSeconds "$seconds" \
      -e benchmarkMode FULL -e benchmarkAsr gigaam-v4 -e benchmarkWavPath "$path"
  )
  a exec-out run-as org.localcaptions cat "no_backup/benchmarks/pipeline-ui-gigaam-v4-full-$seconds.json" > "$out/$label-endurance.json"
  a logcat -d -s NemotronBackend:* HexagonSpike:* PipelineBenchmark:I LiteRt:* Pipeline.speaker:* Pipeline.asr:* Pipeline.full:* > "$out/$label-logcat.txt" || true
  a exec-out run-as org.localcaptions rm -f files/hexagon.wav
}
sha256sum app/src/hexagon/sm8850/assets/models/nemotron-htp/*.tflite | tee -a "$out/summary.txt"
run gpu
run htp -Psoc=sm8850
python3 - "$out" <<'EOF' | tee -a "$out/summary.txt"
import json, re, statistics, sys
from pathlib import Path
out = Path(sys.argv[1])
print('backend  load_ms  pipeline_startup_ms  diar_rtf  fell_back  rtf_final  rtf_max  errors  dropped_blocks  current_median_uA  temp_C(start->end)  thermal_max')
for label in ('gpu', 'htp'):
    d, e = (json.loads((out / f'{label}-{k}.json').read_text()) for k in ('diarization', 'endurance'))
    obs = [o for o in e['observations'] if o['elapsedSeconds'] >= 15]
    cur = [o['batteryCurrentMicroamps'] for o in obs if o['batteryCurrentMicroamps'] is not None]
    temp = [o['batteryTemperatureC'] for o in obs if o['batteryTemperatureC'] is not None]
    startup = re.findall(r'startupMs=(\d+)', (out / f'{label}-logcat.txt').read_text())
    print(label, d['modelLoadMs'], startup[-1] if startup else None, round(d['rtf'], 3), e['modeEverFellBack'], round(e['rtfFinal'], 3),
          round(e['rtfMaximumCumulative'], 3), e['engineErrors'], e['droppedAudioBlocks'], statistics.median(cur) if cur else None,
          f'{temp[0]}->{temp[-1]}' if temp else None, e['thermalStatusMax'], sep='  ')
    for message in e.get('engineErrorMessages', []): print(f'  {label} error {message}')
    if any(o.get('chargingPlug') for o in obs): print(f'  {label}: charging during the run, battery current is not a drain measurement')
EOF
