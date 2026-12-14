#!/usr/bin/env bash
# Build offline debug APKs from precompiled FP16 graphs (scripts/hexagon-aot.sh).
set -euo pipefail
cd "$(dirname "$0")/.."
out=artifacts/apks; mkdir -p "$out"
if ! sha256sum -c scripts/hexagon/fp16.sha256; then
  scripts/hexagon-aot.sh fp16
  sha256sum -c scripts/hexagon/fp16.sha256
fi
for soc in universal sm8850 sm8650 sm8550 sm8750; do
  # Incremental APK packaging can leave a hole as large as the previous SoC graph.
  scripts/docker-gradle.sh -Psoc="$soc" :app:clean :app:assembleDebug --max-workers=2
  apk="$out/ryadom-$soc.apk"
  cp --reflink=auto app/build/outputs/apk/debug/app-debug.apk "$apk"
  stat -c '%n %s bytes' "$apk"; sha256sum "$apk"
done
