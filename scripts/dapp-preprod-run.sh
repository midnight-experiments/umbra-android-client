#!/usr/bin/env bash
# Spec 00104's SC-005 (Decision 2): the example dApp's deploy and `increment` on Preprod, through the app on the
# emulator, with test wallet A's words typed into Restore wallet through adb; and its rehearsal, with another wallet's
# words, against a stand-in node that refuses every submission and sends nothing anywhere. The test is DappUITests'
# `testExampleDappOnPreprod`; the words never reach it, a file, a log, or a command line of this Mac.
#
#   The run, after a go-ahead (two transactions, their fees in wallet A's Dust):
#     ~/todo/Umbra/resources/00100-android-native-wallet/with-wallet.sh PSS_MNEMONIC_A \
#       env OUT=<folder> MATERIAL=<folder> DAPP_EXAMPLE=http://127.0.0.1:<port>/ scripts/dapp-preprod-run.sh send PSS_MNEMONIC_A
#   The rehearsal (nothing reaches a real node), with the words of a wallet that is not A or B, in the variable named:
#     env WORDS=<12 to 24 words> OUT=<folder> MATERIAL=<folder> DAPP_EXAMPLE=http://127.0.0.1:<port>/ \
#       DAPP_COUNTER=<a Preprod counter, 64 hex digits> scripts/dapp-preprod-run.sh rehearse WORDS
#
# MATERIAL holds the proving material's 12 files and the counter's `bls_midnight_2p6`; DAPP_EXAMPLE is the example dApp
# of spec 00102, served apart on this Mac. The app is built with the local Preprod UmbraDB (http://127.0.0.1:10620) as
# its server and, for the run, the public Preprod node (wss://preprod-rpc.zkdojo.com), for the rehearsal the stand-in
# (`/refuse`), as its node; Config's Prover stays in the app. The emulator (AVD umbra-00100) starts here with its data
# wiped and no snapshot, and at the end, whatever happens, the app's data is cleared, the app and its tests are
# uninstalled, the emulator is shut down and its data wiped once more, the reverses removed and the stand-ins stopped.
# What the test read goes to OUT/checks/, the instrumentation's output to OUT/instrument.log, the device's log to
# OUT/logcat.txt; OUT is then searched for any three of the words in a row, and only the count is printed. The run
# fails when the test fails, when a step of the cleanup fails, or when a file of OUT holds three of the words in a row.
#
# It runs untraced (a trace would print the words), with no device connected before it starts; every adb command goes
# to its emulator alone (ANDROID_SERIAL). The test checks, before any approval, that the app's server and node are
# UMBRADB and NODE as given here (for the rehearsal, the stand-in's `/refuse`).
set -euo pipefail
case "$-" in *x*) set +x; echo "dapp-preprod-run.sh: refused under bash -x: its trace would print the words" >&2; exit 2 ;; esac
MODE="${1:-}"; VAR="${2:-}"
case "$MODE" in send|rehearse) ;; *) echo "dapp-preprod-run.sh: send or rehearse, then the words' variable" >&2; exit 2 ;; esac
[[ "$VAR" =~ ^[A-Z_][A-Z0-9_]{0,63}$ ]] || { echo "dapp-preprod-run.sh: the words' variable's name" >&2; exit 2; }
# The words held in this shell only, in a variable never exported (unset first, so an inherited `HELD` brings no export
# with it): taken out of the environment before any other process starts. Only builtins run before this.
unset HELD
HELD="${!VAR:-}"
unset "$VAR"
HERE="$(cd "$(dirname "$0")/.." && pwd)"
[[ "$HELD" =~ ^[a-z]+(\ [a-z]+){11,23}$ ]] || { echo "dapp-preprod-run.sh: $VAR does not hold 12 to 24 words" >&2; exit 2; }
if [[ "$MODE" == send && "$VAR" != PSS_MNEMONIC_A ]]; then echo "dapp-preprod-run.sh: the run is test wallet A's" >&2; exit 2; fi
if [[ "$MODE" == rehearse && "$VAR" == PSS_MNEMONIC_* ]]; then echo "dapp-preprod-run.sh: the rehearsal is not a test wallet's" >&2; exit 2; fi
if [[ "$MODE" == rehearse && ! "${DAPP_COUNTER:-}" =~ ^[0-9a-f]{64}$ ]]; then echo "dapp-preprod-run.sh: the rehearsal attaches DAPP_COUNTER" >&2; exit 2; fi
: "${OUT:?OUT: the folder for the record}"
: "${MATERIAL:?MATERIAL: the folder of the 12 files and bls_midnight_2p6}"
: "${DAPP_EXAMPLE:?DAPP_EXAMPLE: the address of the example dApp, http://127.0.0.1:<port>/}"
[[ "$DAPP_EXAMPLE" =~ ^http://127\.0\.0\.1:([0-9]{4,5})/$ ]] || { echo "dapp-preprod-run.sh: DAPP_EXAMPLE is http://127.0.0.1:<port>/" >&2; exit 2; }
PAGE_PORT="${BASH_REMATCH[1]}"
[[ -z "${DAPP_COUNTER:-}" || "$DAPP_COUNTER" =~ ^[0-9a-f]{64}$ ]] || { echo "dapp-preprod-run.sh: DAPP_COUNTER is 64 hex digits" >&2; exit 2; }
[[ -f "$MATERIAL/bls_midnight_2p6" && -f "$MATERIAL/dust/10/spend.prover" ]] \
  || { echo "dapp-preprod-run.sh: MATERIAL has not the 12 files and bls_midnight_2p6" >&2; exit 2; }
SDK="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
# Gradle 8.10 runs on Java 17; the Mac's default java is newer.
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
ADB="$SDK/platform-tools/adb"
EMULATOR="$SDK/emulator/emulator"
AVD=umbra-00100
PACKAGE=local.umbradb.pirwallet
SERVER=http://127.0.0.1:10620
mkdir -p "$OUT/checks"
OUT="$(cd "$OUT" && pwd)"
if pgrep -x xcodebuild > /dev/null; then echo "dapp-preprod-run.sh: an xcodebuild runs; try again when it ends" >&2; exit 1; fi
# An emulator's process, by its path (a shell whose command names "qemu-system" is not one), or any device adb sees:
# the run's adb commands go to its own emulator only, on console port 5580.
if pgrep -f "emulator/qemu/darwin-aarch64/qemu-system" > /dev/null; then echo "dapp-preprod-run.sh: an emulator runs already" >&2; exit 1; fi
if [[ -n "$("$ADB" devices | awk 'NR > 1 && NF')" ]]; then echo "dapp-preprod-run.sh: a device is connected; disconnect it first" >&2; exit 1; fi
CONSOLE=5580
export ANDROID_SERIAL="emulator-$CONSOLE"
[[ "$(curl -s -o /dev/null -w "%{http_code}" --max-time 10 "$SERVER/" || true)" != 000 ]] || { echo "dapp-preprod-run.sh: no UmbraDB at $SERVER" >&2; exit 1; }
curl -s -f -o /dev/null --max-time 10 "$DAPP_EXAMPLE" || { echo "dapp-preprod-run.sh: the example dApp does not answer at $DAPP_EXAMPLE" >&2; exit 1; }

# The search of OUT for three of the words in a row, the words on its standard input: it prints a count, and names each
# file that holds them on descriptor 3.
IFS= read -r -d '' SCAN <<'PY' || true
import os, sys
words = sys.stdin.read().split()
runs = {" ".join(words[i:i + 3]).encode() for i in range(len(words) - 2)}
hits = unread = 0
named = os.fdopen(3, "w")  # the names of the files that hold them; its errors (2) are not shown
for root, _, files in os.walk(sys.argv[1]):
    for name in files:
        try:
            data = open(os.path.join(root, name), "rb").read().lower()
        except OSError:
            unread += 1
            continue
        flat = b" ".join(data.replace(b"%s", b" ").split())
        if any(r in flat for r in runs):
            hits += 1
            named.write("dapp-preprod-run.sh: holds three of the words in a row, delete it: " + os.path.join(root, name) + "\n")
print(hits if unread == 0 else "%d, and %d files not read" % (hits, unread))
PY
TAKEN=" 10540 10550 10560 10600 10610 10620 10640 10641 $PAGE_PORT "
pick() {
  PICKED=""
  for _ in $(seq 1 100); do
    local c=$((10000 + RANDOM % 30000))
    [[ "$TAKEN" == *" $c "* ]] && continue
    nc -z 127.0.0.1 "$c" 2>/dev/null && continue
    TAKEN="$TAKEN$c "; PICKED="$c"; return
  done
  echo "dapp-preprod-run.sh: no free port" >&2; exit 1
}
pick; MATERIAL_PORT="$PICKED"
NODE_PORT=""
# The rehearsal's node: the stand-in on Preprod's genesis, on its path that refuses any submission.
if [[ "$MODE" == rehearse ]]; then pick; NODE_PORT="$PICKED"; NODE="ws://127.0.0.1:$NODE_PORT/refuse"; else NODE=wss://preprod-rpc.zkdojo.com; fi

PIDS=""; REVERSED=""; EMULATOR_PID=""; INSTALLED=0
# Each step of the cleanup checked; what failed is named at the end, and fails the run.
cleanup() {
  local code=$? failed="" booted=0 wipe found
  set +e
  if [[ -n "$EMULATOR_PID" ]]; then
    if [[ "$INSTALLED" == 1 ]]; then
      [[ "$("$ADB" shell pm clear "$PACKAGE" 2>&1 | tr -d '\r')" == Success ]] || failed="$failed; the app's data not cleared"
      "$ADB" uninstall "$PACKAGE.test" > /dev/null 2>&1
      "$ADB" uninstall "$PACKAGE" > /dev/null 2>&1
      [[ -z "$("$ADB" shell pm list packages "$PACKAGE" 2>&1 | tr -d '\r')" ]] || failed="$failed; the app or its tests still installed"
    fi
    for port in $REVERSED; do "$ADB" reverse --remove "tcp:$port" > /dev/null 2>&1; done
    "$ADB" emu kill > /dev/null 2>&1
    for _ in $(seq 1 60); do kill -0 "$EMULATOR_PID" 2>/dev/null || break; sleep 1; done
    kill "$EMULATOR_PID" 2>/dev/null
    sleep 2
    if kill -0 "$EMULATOR_PID" 2>/dev/null; then
      # A second emulator on the same port could not start, and the first would answer for it: no wipe.
      failed="$failed; the emulator still runs, so the AVD's data was not wiped once more"
    else
      # Its data wiped once more, so nothing of the run stays on the AVD's disk.
      "$EMULATOR" -avd "$AVD" -port "$CONSOLE" -no-window -no-audio -no-boot-anim -no-snapshot -wipe-data > "$OUT/emulator-wipe.log" 2>&1 &
      wipe=$!
      for _ in $(seq 1 120); do
        kill -0 "$wipe" 2>/dev/null || break
        [[ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]] && { booted=1; break; }
        sleep 2
      done
      [[ "$booted" == 1 ]] || failed="$failed; the AVD's data not wiped once more"
      "$ADB" emu kill > /dev/null 2>&1
      for _ in $(seq 1 60); do kill -0 "$wipe" 2>/dev/null || break; sleep 1; done
      kill "$wipe" 2>/dev/null
      sleep 2
      kill -0 "$wipe" 2>/dev/null && failed="$failed; the wiping emulator still runs"
    fi
  fi
  for pid in $PIDS; do kill "$pid" 2>/dev/null; done
  for pid in $PIDS; do
    for _ in $(seq 1 20); do kill -0 "$pid" 2>/dev/null || break; sleep 0.5; done
    kill -0 "$pid" 2>/dev/null && { kill -9 "$pid" 2>/dev/null; sleep 1; }
    kill -0 "$pid" 2>/dev/null && failed="$failed; a stand-in still runs"
  done
  # OUT searched for any three of the words in a row; only the count is printed.
  found=$(printf '%s' "$HELD" | python3 -I -c "$SCAN" "$OUT" 3>&2 2>/dev/null || echo "not searched")
  HELD=""
  echo "dapp-preprod-run.sh: files of $OUT holding three of the words in a row: $found"
  [[ "$found" == 0 ]] || failed="$failed; files holding the words: $found"
  # The record, shown once the search found nothing in it.
  if [[ "$found" == 0 && -s "$OUT/checks/preprod-run.txt" ]]; then
    echo "dapp-preprod-run.sh: the record ($OUT/checks/preprod-run.txt):"
    cat "$OUT/checks/preprod-run.txt"
  fi
  if [[ -n "$failed" ]]; then
    echo "dapp-preprod-run.sh: $MODE: FAILED: the cleanup${failed}" >&2
    exit 1
  fi
  if [[ "$code" == 0 ]]; then echo "dapp-preprod-run.sh: $MODE: passed; the cleanup done"; else echo "dapp-preprod-run.sh: $MODE: FAILED; the cleanup done" >&2; fi
  exit "$code"
}
trap cleanup EXIT

node "$HERE/scripts/stand-in-material.mjs" --material "$MATERIAL" --port "$MATERIAL_PORT" --log "$OUT/material.jsonl" > "$OUT/material.log" 2>&1 &
PIDS="$PIDS $!"
if [[ -n "$NODE_PORT" ]]; then
  node "$HERE/scripts/stand-in-node.mjs" --port "$NODE_PORT" --metadata "$HERE/wallet/src/test/resources/fixtures/preprod-metadata.bin" \
    --log "$OUT/node.jsonl" --keep "$OUT/node-kept" > "$OUT/node.log" 2>&1 &
  PIDS="$PIDS $!"
fi
for _ in $(seq 1 100); do
  grep -q "stand-in material on" "$OUT/material.log" 2>/dev/null && { [[ -z "$NODE_PORT" ]] || grep -q "stand-in node on" "$OUT/node.log" 2>/dev/null; } && break
  sleep 0.1
done

# The app with the local Preprod UmbraDB and the node as its defaults, and its tests.
# Given as project properties too, which come before any gradle.properties' and the environment's in the build; the app
# built from clean, since Kotlin inlines BuildConfig's constants and an incremental build can keep an earlier build's.
(cd "$HERE" && UMBRA_DEFAULT_SERVER="$SERVER" UMBRA_DEFAULT_NODE="$NODE" nice -n 10 ./gradlew -q --no-daemon \
  -PUMBRA_DEFAULT_SERVER="$SERVER" -PUMBRA_DEFAULT_NODE="$NODE" \
  -Pkotlin.compiler.execution.strategy=in-process --max-workers=4 :app:clean :app:assembleDebug :app:assembleDebugAndroidTest) \
  > "$OUT/gradle.log" 2>&1 || { tail -40 "$OUT/gradle.log" >&2; exit 1; }

"$EMULATOR" -avd "$AVD" -port "$CONSOLE" -no-window -no-audio -no-boot-anim -no-snapshot -wipe-data > "$OUT/emulator.log" 2>&1 &
EMULATOR_PID=$!
for _ in $(seq 1 150); do [[ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]] && break; sleep 2; done
[[ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]] || { echo "dapp-preprod-run.sh: the emulator did not boot" >&2; exit 1; }
[[ "$("$ADB" devices | awk 'NR > 1 && NF { print $1 }')" == "$ANDROID_SERIAL" ]] \
  || { echo "dapp-preprod-run.sh: a device other than $ANDROID_SERIAL is connected" >&2; exit 1; }
[[ "$("$ADB" emu avd name 2>/dev/null | head -1 | tr -d '\r')" == "$AVD" ]] \
  || { echo "dapp-preprod-run.sh: the emulator on $ANDROID_SERIAL is not $AVD" >&2; exit 1; }
for port in 10620 "$PAGE_PORT" "$MATERIAL_PORT" $NODE_PORT; do
  "$ADB" reverse "tcp:$port" "tcp:$port" > /dev/null
  REVERSED="$REVERSED $port"
done
INSTALLED=1
"$ADB" install -r -t "$HERE/app/build/outputs/apk/debug/app-debug.apk" > /dev/null
"$ADB" install -r -t "$HERE/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk" > /dev/null
"$ADB" logcat -c || true
"$ADB" shell am start -W -n "$PACKAGE/umbra.app.MainActivity" > /dev/null
sleep 5

# The words, typed into Restore wallet; then the wallet's first sync and the dApp, in the test.
printf '%s' "$HELD" | "$HERE/scripts/type-words.sh"
EXPECT=node-refuses
[[ "$MODE" == send ]] && EXPECT=send
ARGS=(-e RUN_PREPROD 1 -e RUN_EXPECT "$EXPECT" -e DAPP_EXAMPLE "$DAPP_EXAMPLE" -e UMBRADB "$SERVER" -e NODE "$NODE"
  -e MATERIAL_STAND_IN "http://127.0.0.1:$MATERIAL_PORT")
[[ -n "${DAPP_COUNTER:-}" ]] && ARGS+=(-e DAPP_COUNTER "$DAPP_COUNTER")
[[ -n "$NODE_PORT" ]] && ARGS+=(-e NODE_LOG_URL "http://127.0.0.1:$NODE_PORT/__stand-in/log")
status=0
"$ADB" shell am instrument -w -r "${ARGS[@]}" -e class "umbra.app.DappUITests#testExampleDappOnPreprod" \
  "$PACKAGE.test/androidx.test.runner.AndroidJUnitRunner" > "$OUT/instrument.log" 2>&1 || status=$?
"$ADB" logcat -d -v time > "$OUT/logcat.txt" 2>&1 || true
for name in preprod-run.txt dapp.txt; do
  "$ADB" exec-out run-as "$PACKAGE" cat "files/checks/$name" > "$OUT/checks/$name" 2>/dev/null || true
done
grep -q "INSTRUMENTATION_CODE: -1" "$OUT/instrument.log" && ! grep -q "shortMsg=" "$OUT/instrument.log" \
  && grep -q "^OK (1 test)" "$OUT/instrument.log" || status=1
[[ -s "$OUT/checks/preprod-run.txt" ]] || status=1
RESULT=FAILED
[[ "$status" == 0 ]] && RESULT=passed
echo "dapp-preprod-run.sh: $MODE: the test $RESULT"
exit $status
