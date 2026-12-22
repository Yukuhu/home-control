#!/usr/bin/env bash
# Runs the Playwright browser tests inside gradle:jdk25 + browsers (no local JDK or browsers needed).
# For local runs only: CI's jobs e2e-chromium, e2e-firefox and e2e-webkit have a JDK of their own, and
# run `./gradlew installPlaywrightBrowsers` and `./gradlew e2eTest`, each for its one browser.
# Usage: scripts/e2e.sh                      # Chromium, Firefox and WebKit
#        scripts/e2e.sh -Pe2eBrowsers=chromium --tests '*PlaySheet*'
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/container-runtime.sh"
VERSION="$(sed -n 's/^playwright = "\(.*\)"$/\1/p' "$ROOT/gradle/libs.versions.toml")"
if [[ -z "$VERSION" ]]; then
  echo "playwright version not found in gradle/libs.versions.toml" >&2
  exit 1
fi

# The checksum that Gradle verifies a jar of Playwright with. The image downloads two of them without Gradle.
checksum() {
  local jar="$1" sum
  sum="$(sed -n "/<artifact name=\"$jar\">/,/<\/artifact>/s/.*<sha256 value=\"\([0-9a-f]*\)\".*/\1/p" \
    "$ROOT/gradle/verification-metadata.xml")"
  if [[ -z "$sum" ]]; then
    echo "no checksum of $jar in gradle/verification-metadata.xml" >&2
    exit 1
  fi
  echo "$sum"
}

IMAGE="home-control-e2e:playwright-$VERSION"
if ! "$HC_CONTAINER_ENGINE" image inspect "$IMAGE" >/dev/null 2>&1; then
  DRIVER_SHA256="$(checksum "driver-$VERSION.jar")"
  DRIVER_BUNDLE_SHA256="$(checksum "driver-bundle-$VERSION.jar")"
  "$HC_CONTAINER_ENGINE" build -t "$IMAGE" --build-arg "PLAYWRIGHT_VERSION=$VERSION" \
    --build-arg "DRIVER_SHA256=$DRIVER_SHA256" --build-arg "DRIVER_BUNDLE_SHA256=$DRIVER_BUNDLE_SHA256" \
    -f "$ROOT/scripts/e2e.Dockerfile" "$ROOT/scripts"
fi
HC_GRADLE_IMAGE="$IMAGE" exec "$ROOT/scripts/gradle.sh" e2eTest "$@"
