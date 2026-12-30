#!/usr/bin/env bash
# Keeps the ~/.konan bucket that ci.yml's two iOS jobs restore worth restoring.
#
# The bucket carries the Kotlin/Native toolchain and, inside it, one precompiled static cache per
# iOS dependency (~330MB). With those caches the test binary links in 1-2m on a CI Mac; without
# them every link rebuilds all of them first and takes 5-12m.
#
# The trap: the Kotlin Gradle plugin decides whether to use static caches while Gradle
# *configures*, by reading konan.properties out of the toolchain. On a runner with no toolchain
# that file is not there yet (the download is a task, and runs later), so the whole build gets
# "no caches" and writes none. A bucket saved from such a run looks fine, is an exact key hit for
# every later run, and so is never replaced. That is what tripled the iOS jobs in December 2026.
#
#   konan-cache.sh provision   install the toolchain in its own Gradle call if it is missing, so
#                              that the build after it is configured with one in place
#   konan-cache.sh check       write complete=true|false to $GITHUB_OUTPUT: does the toolchain
#                              carry the static caches, i.e. is this ~/.konan worth saving?
set -euo pipefail

cd "$(dirname "$0")/../.."

KONAN_DIR="${KONAN_DATA_DIR:-$HOME/.konan}"

# A full set is ~330MB and an unusable one is 0, so the threshold only has to tell those apart. It
# sits well below 330 so that dropping a dependency does not trip it.
MIN_CACHE_MB=100

KOTLIN_VERSION="$(sed -n 's/^kotlin\.version=//p' gradle.properties)"
test -n "$KOTLIN_VERSION" || { echo "No kotlin.version in gradle.properties"; exit 1; }

# The exact version, not any toolchain: after a Kotlin bump the restore-key brings back the
# previous version's bucket, which is as good as no toolchain at all.
TOOLCHAIN=""
for candidate in "$KONAN_DIR"/kotlin-native-prebuilt-*-"$KOTLIN_VERSION"; do
  if [ -f "$candidate/konan/konan.properties" ]; then
    TOOLCHAIN="$candidate"
  fi
done

case "${1:-}" in
  provision)
    if [ -n "$TOOLCHAIN" ]; then
      echo "Kotlin/Native $KOTLIN_VERSION is already in $KONAN_DIR."
    else
      echo "No Kotlin/Native $KOTLIN_VERSION in $KONAN_DIR; installing it before the build."
      ./gradlew :ampere-core:downloadKotlinNativeDistribution
    fi
    ;;

  check)
    size=0
    if [ -n "$TOOLCHAIN" ]; then
      for caches in "$TOOLCHAIN"/klib/cache/ios_simulator_arm64-gSTATIC-user*; do
        if [ -d "$caches" ]; then
          size=$((size + $(du -sm "$caches" | cut -f1)))
        fi
      done
    fi

    echo "Kotlin/Native $KOTLIN_VERSION static caches for iosSimulatorArm64: ${size}MB"
    if [ "$size" -ge "$MIN_CACHE_MB" ]; then
      complete=true
    else
      complete=false
      # Not a failure: the tests are fine, only the bucket is not worth keeping.
      echo "::warning title=Incomplete Konan bucket::Expected at least ${MIN_CACHE_MB}MB of static caches, found ${size}MB. Not saving this bucket; see .github/scripts/konan-cache.sh."
    fi
    echo "complete=$complete" >> "${GITHUB_OUTPUT:-/dev/stdout}"
    ;;

  *)
    echo "Usage: $0 provision|check" >&2
    exit 2
    ;;
esac
