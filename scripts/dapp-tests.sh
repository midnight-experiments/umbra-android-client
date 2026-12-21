#!/usr/bin/env bash
# Runs the app's dApp tests (app/src/androidTest/kotlin/umbra/app/DappUITests.kt, spec 00104, Part 4) on the connected
# emulator or test device, as instrumented tests: the iOS wallet's `scripts/ui-test.sh tests` with `DAPP=1`, for
# Android. It starts, on 127.0.0.1 and free ports above 10000:
#   - the stand-in dApp page (scripts/stand-in-dapp.mjs), holding the example dApp's counter on the transfer fixture's
#     chain (wallet/src/test/resources/fixtures/dapp-counter.json); its log goes to OUT/dapp.jsonl;
#   - the stand-in node on the transfer fixture's made-up chain (scripts/stand-in-node.mjs): it keeps the transactions
#     it is sent in OUT/node-kept/, logs to OUT/node.jsonl, which the tests read through its `/__stand-in/log`, and
#     sends nothing anywhere;
#   - the proving material's stand-in source (scripts/stand-in-material.mjs), over the folder MATERIAL: the wallet's 12
#     files, and the parameters of the counter's circuit (2^6 rows, `bls_midnight_2p6`, which the Rust library's
#     `tests/circuits/` holds), which a counter's proof in the app fetches;
# and `adb reverse`s each of their ports, so the device reaches them at the same 127.0.0.1 address (a secure context
# for the page, which 10.0.2.2, a private address, is not). The reverses are removed and the stand-ins stopped at the
# end, whatever happens.
#
#   OUT=<folder> MATERIAL=<folder of the material's 12 files and bls_midnight_2p6> scripts/dapp-tests.sh
#     [ONLY_TEST=<test>] [SKIP_BUILD=1] [DAPP_EXAMPLE=<address> [DAPP_COUNTER=<contract address>]] [REVERSE="<port> …"]
#
# DAPP_EXAMPLE is the example dApp of spec 00102, served apart, for the one test that opens it on the fixture wallet (it
# reads UmbraDB from its own settings and is never handed a transaction to submit), and DAPP_COUNTER the counter
# contract it attaches to; REVERSE lists other ports of this Mac the device reaches at 127.0.0.1 (the example dApp's
# own, and the UmbraDB it reads). Without DAPP_EXAMPLE that test is skipped, and the run says so.
#
# The tests start the app from nothing (`-UmbraUITestReset`): the device's wallet, configuration and proving material
# are deleted, so run them before a test wallet is restored there. Nothing secret is passed here: the tests open the
# fixture wallets only. What the tests read goes to OUT/checks/ (dapp.txt, dapp-example.txt); the instrumentation's
# output to OUT/instrument.log and the device's log of the run to OUT/logcat.txt. Gradle runs as the lanes' rules say
# (JAVA_HOME and GRADLE_OPTS set by the caller, at most 4 workers).
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
: "${OUT:?OUT: the folder for the logs and results}"
: "${MATERIAL:?MATERIAL: the folder of the 12 files of the proving material and bls_midnight_2p6}"
# The counter's proof in the app fetches its circuit's parameters from MATERIAL: refused before anything starts without them.
[[ -f "$MATERIAL/bls_midnight_2p6" ]] || { echo "MATERIAL ($MATERIAL) has no bls_midnight_2p6, which the counter's circuit needs" >&2; exit 1; }
ADB="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}/platform-tools/adb"
PACKAGE=local.umbradb.pirwallet
mkdir -p "$OUT/checks"
OUT="$(cd "$OUT" && pwd)"
CLEAN=(env -u PSS_MNEMONIC_A -u PSS_MNEMONIC_B)
[[ "$("$ADB" get-state 2>/dev/null)" == device ]] || { echo "no emulator or device connected (adb get-state)" >&2; exit 1; }

# Ports this Mac's servers use or keep, never taken here, and those taken already by this script.
TAKEN=" 10540 10550 10560 10600 10610 10620 10640 10641 "
pick() {
  PICKED=""
  for _ in $(seq 1 100); do
    local c=$((10000 + RANDOM % 30000))
    [[ "$TAKEN" == *" $c "* ]] && continue
    nc -z 127.0.0.1 "$c" 2>/dev/null && continue
    TAKEN="$TAKEN$c "; PICKED="$c"; return
  done
  echo "no free port" >&2; exit 1
}
pick; DAPP_PORT="$PICKED"
pick; NODE_PORT="$PICKED"
pick; MATERIAL_PORT="$PICKED"
# A port where nothing listens, on this Mac or on the device (it is not reversed).
pick; CLOSED_PORT="$PICKED"

FIXTURE="$HERE/app/src/debug/resources/umbra/app/transfer-web-wallet.json"
read -r GENESIS HEIGHT ROOT <<< "$(node -e '
  const m = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8")).sync.shielded.manifest;
  console.log(`${m.genesis} ${m.height} ${m.names.paths.root}`)' "$FIXTURE")"

DAPP_PID=""; NODE_PID=""; MATERIAL_PID=""
REVERSED=""
cleanup() {
  for port in $REVERSED; do "$ADB" reverse --remove "tcp:$port" > /dev/null 2>&1 || true; done
  for pid in $DAPP_PID $NODE_PID $MATERIAL_PID; do kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; done
}
trap cleanup EXIT
"${CLEAN[@]}" node "$HERE/scripts/stand-in-dapp.mjs" --port "$DAPP_PORT" --fixture "$HERE/wallet/src/test/resources/fixtures/dapp-counter.json" \
  --log "$OUT/dapp.jsonl" > "$OUT/dapp.log" 2>&1 &
DAPP_PID=$!
"${CLEAN[@]}" node "$HERE/scripts/stand-in-node.mjs" --port "$NODE_PORT" \
  --metadata "$HERE/wallet/src/test/resources/fixtures/preprod-metadata.bin" --log "$OUT/node.jsonl" \
  --genesis "$GENESIS" --best "$HEIGHT" --root "$HEIGHT:$ROOT" --keep "$OUT/node-kept" > "$OUT/node.log" 2>&1 &
NODE_PID=$!
"${CLEAN[@]}" node "$HERE/scripts/stand-in-material.mjs" --material "$MATERIAL" --port "$MATERIAL_PORT" \
  --log "$OUT/material.jsonl" > "$OUT/material.log" 2>&1 &
MATERIAL_PID=$!
for _ in $(seq 1 100); do
  grep -q "stand-in dApp on" "$OUT/dapp.log" 2>/dev/null && grep -q "stand-in node on" "$OUT/node.log" 2>/dev/null \
    && grep -q "stand-in material on" "$OUT/material.log" 2>/dev/null && break
  sleep 0.1
done
cat "$OUT/dapp.log" "$OUT/node.log" "$OUT/material.log"

for port in $DAPP_PORT $NODE_PORT $MATERIAL_PORT ${REVERSE:-}; do
  "$ADB" reverse "tcp:$port" "tcp:$port" > /dev/null
  REVERSED="$REVERSED $port"
done

if [[ "${SKIP_BUILD:-0}" != 1 ]]; then
  # From clean: Kotlin inlines BuildConfig's constants, and an incremental build would keep the defaults of a build made
  # with other ones (dapp-preprod-run.sh's, say).
  (cd "$HERE" && nice -n 10 ./gradlew --max-workers=4 -q :app:clean :app:installDebug :app:installDebugAndroidTest) > "$OUT/gradle.log" 2>&1 \
    || { tail -40 "$OUT/gradle.log" >&2; exit 1; }
fi

"$ADB" shell run-as "$PACKAGE" rm -rf files/checks > /dev/null 2>&1 || true
"$ADB" logcat -c || true
ARGS=(-e DAPP_STAND_IN "http://127.0.0.1:$DAPP_PORT" -e NODE_STAND_IN "ws://127.0.0.1:$NODE_PORT"
  -e NODE_LOG_URL "http://127.0.0.1:$NODE_PORT/__stand-in/log" -e MATERIAL_STAND_IN "http://127.0.0.1:$MATERIAL_PORT"
  -e CLOSED_PORT "$CLOSED_PORT")
if [[ -n "${DAPP_EXAMPLE:-}" ]]; then ARGS+=(-e DAPP_EXAMPLE "$DAPP_EXAMPLE"); fi
if [[ -n "${DAPP_COUNTER:-}" ]]; then ARGS+=(-e DAPP_COUNTER "$DAPP_COUNTER"); fi
status=0
"$ADB" shell am instrument -w -r "${ARGS[@]}" -e class "umbra.app.DappUITests${ONLY_TEST:+#$ONLY_TEST}" \
  "$PACKAGE.test/androidx.test.runner.AndroidJUnitRunner" > "$OUT/instrument.log" 2>&1 || status=$?
"$ADB" logcat -d -v time > "$OUT/logcat.txt" 2>&1 || true
for name in dapp.txt dapp-example.txt; do
  "$ADB" exec-out run-as "$PACKAGE" cat "files/checks/$name" > "$OUT/checks/$name" 2>/dev/null || rm -f "$OUT/checks/$name"
done

# Each test's outcome, from the instrumentation's status blocks: 0 passed, -2 failed, -3 ignored, -4 skipped (an
# assumption not met); a failure with the first lines of its stack. The run passes only when the instrumentation
# finished (`INSTRUMENTATION_CODE: -1`, no `shortMsg`, which a crashed process leaves) with no test failed, and, with
# ONLY_TEST, when that test ran and was not skipped.
node -e '
  const text = require("fs").readFileSync(process.argv[1], "utf8");
  const only = process.argv[2] || "";
  const names = { "0": "PASSED", "-1": "ERROR", "-2": "FAILED", "-3": "IGNORED", "-4": "SKIPPED" };
  const count = {};
  const outcomes = {};
  let fields = {}, last = "", failed = 0;
  for (const line of text.split("\n")) {
    const status = line.match(/^INSTRUMENTATION_STATUS: (\w+)=(.*)$/);
    const code = line.match(/^INSTRUMENTATION_STATUS_CODE: (-?\d+)/);
    if (status) {
      [, last] = status;
      fields[last] = status[2];
    } else if (code) {
      if (code[1] !== "1") {
        const name = names[code[1]] ?? `CODE ${code[1]}`;
        count[name] = (count[name] ?? 0) + 1;
        if (code[1] === "-1" || code[1] === "-2") failed += 1;
        const why = (fields.stack ?? "").split("\n").filter((l) => l.trim()).slice(0, 3).join(" / ").slice(0, 600);
        console.log(`${name}: ${fields.test}${why ? ": " + why : ""}`);
        outcomes[fields.test] = name;
      }
      fields = {};
      last = "";
    } else if (last && !line.startsWith("INSTRUMENTATION_")) {
      fields[last] += "\n" + line;
    }
  }
  const result = text.match(/INSTRUMENTATION_CODE: (-?\d+)/);
  const finished = result !== null && result[1] === "-1" && !/shortMsg=/.test(text);
  const crash = (text.match(/shortMsg=(.*)/) ?? [])[1];
  const summary = Object.entries(count).map(([k, v]) => `${v} ${k.toLowerCase()}`).join(", ");
  const onlyRan = only === "" || outcomes[only] === "PASSED";
  console.log(`DappUITests: ${summary || "no test ran"}${finished ? "" : ` (the instrumentation did not finish: ${crash ?? (result ? "code " + result[1] : "no result")})`}` +
    `${onlyRan ? "" : ` (${only} ${outcomes[only] ? "was " + outcomes[only].toLowerCase() : "did not run"})`}`);
  process.exit(failed === 0 && finished && summary && onlyRan ? 0 : 1);' "$OUT/instrument.log" "${ONLY_TEST:-}" || status=1
exit $status
