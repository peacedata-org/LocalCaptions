#!/usr/bin/env bash
# Local CI. Build/test toolchain runs in Docker (docker/Dockerfile); only adb runs on the host.
#
#   scripts/ci.sh                 # check: model artifacts, unit tests, lint, debug APK + androidTest APK
#   scripts/ci.sh device SERIAL   # check + install both APKs + instrumented tests on the phone
#   scripts/ci.sh eval SERIAL     # install + Golos WER/CER for T-one and GigaAM-v4 (docs/evaluation.md)
#
# SERIAL: adb serial, e.g. 192.168.50.31:43935 (see `adb devices`).
set -euo pipefail
cd "$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
stage="${1:-check}"
serial="${2:-}"
apk=app/build/outputs/apk/debug/app-debug.apk
test_apk=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

step() { printf '\n\033[1m==> %s\033[0m\n' "$*"; }

# Worktrees share the gitignored model weights of the main checkout (btrfs/xfs reflink: no extra space).
sync_models() {
  local main; main="$(dirname "$(git rev-parse --path-format=absolute --git-common-dir)")"
  [[ "$main" != "$PWD" && -d "$main/app/src/main/assets/models" ]] || return 0
  cp -rn --reflink=auto "$main/app/src/main/assets/models/." app/src/main/assets/models/
}

check() {
  sync_models
  step "Version and release notes"
  python3 tools/release.py
  step "Model artifacts (SHA-256)"
  python3 tools/provision_models.py >/dev/null
  step "Voice benchmark scoring (no corpus required)"
  python3 -m unittest discover -s tools -p 'test_voice_bench.py'
  step "Device bridge and opt-in release client only (bind address covered by G2ProtocolTest)"
  if grep -REn --include='*.kt' --include='*.java' --exclude-dir=g2 \
      'https?://|wss?://|OkHttp|Retrofit|HttpClient|URLConnection|java.net.URL|Socket(Channel)?\b|openConnection\(' \
      app/src/main/java core/src/main asr/src/main | \
      grep -v '^app/src/main/java/org/localcaptions/GitHubRelease\.kt:'; then
    echo "Network code outside device bridge or release client" >&2; exit 1
  fi
  step "Unit tests, lint, APKs (Docker)"
  scripts/docker-gradle.sh :core:test :asr:test :eval:classes :app:testDebugUnitTest :app:lintDebug \
    :app:assembleDebug :app:assembleDebugAndroidTest --max-workers=2
  step "Merged debug manifest"
  python3 - <<'PY'
import xml.etree.ElementTree as ET
m = ET.parse('app/build/intermediates/merged_manifest/debug/processDebugMainManifest/AndroidManifest.xml')
a = '{http://schemas.android.com/apk/res/android}'
permissions = {p.get(a+'name') for p in m.findall('uses-permission')}
for name in ('INTERNET', 'FOREGROUND_SERVICE', 'FOREGROUND_SERVICE_MICROPHONE'):
    assert 'android.permission.' + name in permissions, name
assert 'android.permission.ACCESS_NETWORK_STATE' not in permissions
service = next(s for s in m.findall('application/service') if s.get(a+'name') == 'org.localcaptions.CaptionService')
assert service.get(a+'exported') == 'false' and service.get(a+'foregroundServiceType') == 'microphone'
PY
}

install() {
  [[ -n "$serial" ]] || { echo "usage: scripts/ci.sh $stage SERIAL" >&2; exit 2; }
  step "Install on $serial"
  adb -s "$serial" install -r "$apk"
  adb -s "$serial" install -r "$test_apk"
  # Launch once so the app verifies and installs its bundled models.
  adb -s "$serial" shell am start -W -n org.localcaptions/.MainActivity >/dev/null
}

device_tests() {
  step "Instrumented tests"
  mkdir -p artifacts
  adb -s "$serial" shell am instrument -w -r org.localcaptions.test/androidx.test.runner.AndroidJUnitRunner \
    | tee artifacts/device-tests.txt | grep -E '^(OK|FAILURES|Tests run)' || true
  grep -q 'OK (' artifacts/device-tests.txt && ! grep -qE 'FAILURES!!!|Process crashed' artifacts/device-tests.txt
}

case "$stage" in
  check) check ;;
  device) check; install; device_tests ;;
  eval)
    [[ -f "$apk" && -f "$test_apk" ]] || check
    install
    [[ -d eval-data/golos-quick ]] || python3 tools/asr_eval.py prep --set golos-quick
    step "ASR evaluation (Golos)"
    python3 tools/asr_eval.py run --set golos-quick --serial "$serial" --label "ci $(git rev-parse --short HEAD)"
    ;;
  *) sed -n '2,9p' "$0"; exit 2 ;;
esac
step "Done: $stage"
