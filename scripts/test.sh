#!/usr/bin/env bash
# The library's tests from a clean checkout: builds the Rust library and copies it in (scripts/build-library.sh), builds
# the test server in the Rust repository (RUST_CLIENT, default ../universal-gpu-reinspire-client), runs the tests on
# the JVM (`testDebugUnitTest`, over the host build of the library), then starts the test server and runs the
# instrumentation tests on a connected device or emulator: the IPIR+SP round trip (`RoundTripTest`), every function of
# the bindings (`BindingsTest`) and, when MATERIAL names a folder of the proving material's 12 files, one proof of each
# test transaction (`ProveTest`, on the JVM too). With no device connected and AVD set, it starts that emulator
# headless first, and stops it at the end; a device already connected is left as it was. Every process it starts is
# stopped when it ends, however it ends. The last line says whether the proof ran: with no MATERIAL it was skipped, and
# the run proves nothing of proving.
#
#   [RUST_CLIENT=<Rust repository>] [SKIP_BUILD=1] [MATERIAL=<folder>] [AVD=<name>] scripts/test.sh
#
#   ANDROID_HOME, ANDROID_NDK_HOME, JAVA_HOME (17)   default to the Homebrew paths used when this was written
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
RUST="$(cd "${RUST_CLIENT:-$HERE/../universal-gpu-reinspire-client}" && pwd)"
PORT="${PORT:-8787}"
MATERIAL_PORT="${MATERIAL_PORT:-8788}"
BASE="http://127.0.0.1:$PORT"
export ANDROID_HOME="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/27.2.12479018}"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
ADB="$ANDROID_HOME/platform-tools/adb"
GRADLE=(./gradlew --no-daemon --max-workers="${WORKERS:-4}")
# The processes this script starts, stopped when it ends; the emulator too when this script started it.
PIDS=()
EMULATOR=""
EMULATOR_PID=""
cleanup() {
  for p in ${PIDS[@]+"${PIDS[@]}"}; do kill "$p" 2>/dev/null || true; wait "$p" 2>/dev/null || true; done
  if [[ -n "$EMULATOR_PID" ]]; then
    [[ -z "$EMULATOR" ]] || "$ADB" -s "$EMULATOR" emu kill > /dev/null 2>&1 || true
    for _ in $(seq 1 30); do kill -0 "$EMULATOR_PID" 2>/dev/null || break; sleep 1; done
    kill "$EMULATOR_PID" 2>/dev/null || true
  fi
}
trap cleanup EXIT

RUST_CLIENT="$RUST" SKIP_BUILD="${SKIP_BUILD:-0}" "$HERE/scripts/build-library.sh"
"$RUST/scripts/build-server.sh"
mkdir -p "$HERE/results"
cd "$HERE"
UMBRA_MATERIAL="${MATERIAL:-}" nice -n 10 "${GRADLE[@]}" :wallet:testDebugUnitTest > results/jvm.log 2>&1 \
  || { tail -40 results/jvm.log >&2; exit 1; }
grep -h -o '<testsuite [^>]*>' wallet/build/test-results/testDebugUnitTest/*.xml \
  | sed -E 's/.*name="([^"]*)".*tests="([0-9]+)".*skipped="([0-9]+)".*failures="([0-9]+)".*errors="([0-9]+)".*/JVM \1: \2 tests, \3 skipped, \4 failed, \5 errors/'

if ! "$ADB" get-state >/dev/null 2>&1; then
  [[ -n "${AVD:-}" ]] || { echo "no device connected; connect one or set AVD=<name> to start an emulator" >&2; exit 1; }
  nohup "$ANDROID_HOME/emulator/emulator" -avd "$AVD" -no-window -no-audio -no-boot-anim -no-snapshot \
    > "$HERE/results/emulator.log" 2>&1 &
  EMULATOR_PID=$!
  "$ADB" wait-for-device
  EMULATOR="$("$ADB" get-serialno | tr -d '\r')"
fi
for _ in $(seq 1 120); do [[ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]] && break; sleep 2; done

REPORTS="$HERE/results/reports.jsonl"
: > "$REPORTS"
if curl -s -o /dev/null "$BASE/tables"; then echo "port $PORT is already in use" >&2; exit 1; fi
"$RUST/target/release/ps-server" --port "$PORT" --reports "$REPORTS" \
  --table 2048x2048 --table 8192x4096 --table 32768x2048 > "$HERE/results/server.log" 2>&1 &
PIDS+=($!)
ARGS=(-Pandroid.testInstrumentationRunnerArguments.server="http://10.0.2.2:$PORT")
if [[ -n "${MATERIAL:-}" ]]; then
  # The emulator reaches the host's loopback at 10.0.2.2: the material is served on 127.0.0.1 only.
  python3 -m http.server "$MATERIAL_PORT" --bind 127.0.0.1 --directory "$MATERIAL" > "$HERE/results/material.log" 2>&1 &
  PIDS+=($!)
  ARGS+=(-Pandroid.testInstrumentationRunnerArguments.material="http://10.0.2.2:$MATERIAL_PORT")
fi
for _ in $(seq 1 120); do curl -s -o /dev/null "$BASE/tables" && break; sleep 0.5; done

"$ADB" logcat -c
nice -n 10 "${GRADLE[@]}" :wallet:connectedDebugAndroidTest "${ARGS[@]}" > results/device.log 2>&1 \
  || { tail -40 results/device.log >&2; exit 1; }
grep -E "Starting|Finished|BUILD" results/device.log || true
PROVED="$("$ADB" logcat -d -s System.out:I | grep -o 'PROVE .*' || true)"
[[ -z "$PROVED" ]] || echo "$PROVED"
cat "$REPORTS"
[[ "$(grep -c '"android-emulator"' "$REPORTS")" -eq 3 ]] || { echo "expected 3 reports" >&2; exit 1; }
if grep -q '"match":false' "$REPORTS"; then echo "FAIL: a decoded row differs" >&2; exit 1; fi
if [[ -n "${MATERIAL:-}" && -z "$PROVED" ]]; then echo "FAIL: MATERIAL was given and no proof ran on the device" >&2; exit 1; fi
if [[ -n "$PROVED" ]]; then
  echo "PASS: the JVM tests, the round trip (every decoded row equals the table's row), the instrumentation tests and the proofs"
else
  echo "PASS: the JVM tests, the round trip (every decoded row equals the table's row) and the instrumentation tests; the proof test SKIPPED (no MATERIAL)"
fi
