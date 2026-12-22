#!/usr/bin/env bash
# Runs Gradle inside a container image for anyone without a local JDK 25: by default the pinned gradle:jdk25 that the
# Dockerfile builds the app in.
# Usage: scripts/gradle.sh test   |   scripts/gradle.sh test --tests 'dev.andre.*Foo*'
#        HC_GRADLE_IMAGE=home-control-e2e:playwright-<version> scripts/gradle.sh e2eTest
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/container-runtime.sh"
IMAGE="${HC_GRADLE_IMAGE:-$(sed -n 's/^FROM \(gradle:[^ ]*\) AS build$/\1/p' "$ROOT/Dockerfile")}"
if [[ -z "$IMAGE" ]]; then
  echo "No Gradle image found in the Dockerfile's build stage; set HC_GRADLE_IMAGE." >&2
  exit 1
fi
mkdir -p "$HOME/.cache/hc-gradle"
exec "$HC_CONTAINER_ENGINE" run --rm --network host "${HC_CONTAINER_RUN_OPTIONS[@]}" -u "$(id -u):$(id -g)" \
  -e GRADLE_USER_HOME=/gradle-home -e HOME=/tmp \
  -v "$HOME/.cache/hc-gradle:/gradle-home" -v "$ROOT:$ROOT" -w "$ROOT" \
  "$IMAGE" ./gradlew --no-daemon -q "$@"
