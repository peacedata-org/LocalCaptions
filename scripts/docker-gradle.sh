#!/usr/bin/env bash
# Run Gradle inside the docker/ toolchain image. Usage: scripts/docker-gradle.sh :app:assembleDebug ...
# Gradle caches live in the named volume "localcaptions-gradle"; build outputs land in the checkout as usual.
set -euo pipefail
project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
image=localcaptions-build
docker image inspect "$image" >/dev/null 2>&1 || docker build -t "$image" "$project_dir/docker"
docker volume create localcaptions-gradle >/dev/null
docker run --rm -u "$(id -u):$(id -g)" \
  -v "$project_dir":/src -v localcaptions-gradle:/gradle-cache \
  -e GRADLE_OPTS="-Dorg.gradle.jvmargs=-Xmx4g" \
  "$image" ./gradlew --no-daemon "$@"
