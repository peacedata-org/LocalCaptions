#!/usr/bin/env bash
# Run Gradle inside the docker/ toolchain image. Usage: scripts/docker-gradle.sh :app:assembleDebug ...
# Gradle caches and HOME (~/.m2 for Robolectric android-all jars) live in the named volume "localcaptions-gradle".
set -euo pipefail
project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
image=localcaptions-build
docker image inspect "$image" >/dev/null 2>&1 || docker build -t "$image" "$project_dir/docker"
docker volume create localcaptions-gradle >/dev/null
mounts=()
if [[ -n "${ASR_EVAL_DATA:-}" ]]; then
  mounts+=(--mount "type=bind,source=$ASR_EVAL_DATA,target=/eval-data")
fi
if [[ -n "${ASR_EVAL_MODELS:-}" ]]; then
  mounts+=(--mount "type=bind,source=$ASR_EVAL_MODELS,target=/eval-models,readonly")
fi
# --network host: Gradle releases shared cache locks over localhost; isolated containers time out waiting on each other.
docker run --rm --network host "${mounts[@]}" -u "$(id -u):$(id -g)" \
  -v "$project_dir":/src -v localcaptions-gradle:/gradle-cache \
  -e HOME=/gradle-cache/home -e JAVA_TOOL_OPTIONS=-Duser.home=/gradle-cache/home -e GRADLE_OPTS="-Dorg.gradle.jvmargs=-Xmx4g" \
  "$image" ./gradlew --no-daemon "$@"
