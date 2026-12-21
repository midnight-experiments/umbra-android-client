#!/usr/bin/env bash
# The app's screen tests that need stand-ins, on this Mac's JVM under Robolectric, as the iOS wallet's
# scripts/ui-test.sh runs its UI tests on a simulator. Starts, each on 127.0.0.1 only and a free port above 10000:
#   - the stand-in server in front of UPSTREAM (scripts/stand-in-server.mjs): its topics' WebSocket relayed, made-up
#     frames between the server's, and its control routes, through which a test holds or fails requests and marks its
#     log (OUT/stand-in.jsonl). It only reads from UPSTREAM;
#   - the stand-in node on the transfer fixture's made-up chain (scripts/stand-in-node.mjs): its genesis, its Zswap root
#     at its height; it keeps the transactions it is sent in OUT/node-kept/, logs to OUT/node.jsonl and sends nothing
#     anywhere;
#   - the proving material's stand-in source (scripts/stand-in-material.mjs), over the folder MATERIAL.
# Then runs the classes named (or one test), and prints each class's counts and the lines its tests print for the
# record (a line that starts with a word in capitals, such as KILLED or LOGOUT). The stand-ins stop with the script.
#
#   OUT=<folder> MATERIAL=<folder of the material's 12 files> [UPSTREAM=http://127.0.0.1:10620]
#     [NODE=wss://preprod-rpc.zkdojo.com] [CLASSES="LogoutUITests …", by default every class with a stand-in test]
#     [ONLY_TEST=<class>.<test>] [MATERIAL_PUBLIC=1]
#     scripts/app-stand-in-tests.sh
#
# The tests read STAND_IN, CLOSED_PORT (a port where nothing listens), NODE (a node the Config tests reach),
# NODE_STAND_IN, NODE_LOG and MATERIAL_STAND_IN, and SHOTS and CHECKS when the caller sets them. A skipped test fails the
# run, but for the tests that run only when the caller asks (GATED, by default the download of the material from
# Midnight's data provider, 29.9 MB, which MATERIAL_PUBLIC=1 asks for): their skip is printed and passes. Nothing secret is
# passed: Gradle and the stand-ins run without the test wallets' variables, and no test types a test wallet's words
# (the phrases the tests type are public).
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
: "${OUT:?OUT: the folder for the logs and results}"
: "${MATERIAL:?MATERIAL: the folder of the 12 files of the proving material}"
UPSTREAM="${UPSTREAM:-http://127.0.0.1:10620}"
NODE="${NODE:-wss://preprod-rpc.zkdojo.com}"
ALL_CLASSES="UmbraWalletAppUITests FirstSyncUITests UnshieldedUITests StatusUITests OpenChecksUITests LogoutUITests
  LogoutDuringSyncUITests NoRequestUITests SavedReportsUITests ProverUITests SendUITests UnshieldedSendUITests
  KillDuringSubmissionUITests ProofServerUITests"
CLASSES="${CLASSES:-$ALL_CLASSES}"
GATED="${GATED:-testMaterialFromTheDataProvider}"
mkdir -p "$OUT"
# Absolute: the tests run in app/, and read NODE_LOG from there.
OUT="$(cd "$OUT" && pwd)"
CLEAN=(env -u PSS_MNEMONIC_A -u PSS_MNEMONIC_B)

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
pick; SERVER_PORT="$PICKED"
pick; CLOSED_PORT="$PICKED"
pick; NODE_PORT="$PICKED"
pick; MATERIAL_PORT="$PICKED"

FIXTURE="$HERE/app/src/debug/resources/umbra/app/transfer-web-wallet.json"
read -r GENESIS HEIGHT ROOT <<< "$(node -e '
  const m = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8")).sync.shielded.manifest;
  console.log(`${m.genesis} ${m.height} ${m.names.paths.root}`)' "$FIXTURE")"

SERVER_PID=""; NODE_PID=""; MATERIAL_PID=""
cleanup() {
  for pid in $SERVER_PID $NODE_PID $MATERIAL_PID; do kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; done
}
trap cleanup EXIT
"${CLEAN[@]}" node "$HERE/scripts/stand-in-server.mjs" --upstream "$UPSTREAM" --port "$SERVER_PORT" \
  --log "$OUT/stand-in.jsonl" --topics --made-up-frames --control > "$OUT/stand-in.log" 2>&1 &
SERVER_PID=$!
"${CLEAN[@]}" node "$HERE/scripts/stand-in-node.mjs" --port "$NODE_PORT" \
  --metadata "$HERE/wallet/src/test/resources/fixtures/preprod-metadata.bin" --log "$OUT/node.jsonl" \
  --genesis "$GENESIS" --best "$HEIGHT" --root "$HEIGHT:$ROOT" --keep "$OUT/node-kept" > "$OUT/node.log" 2>&1 &
NODE_PID=$!
"${CLEAN[@]}" node "$HERE/scripts/stand-in-material.mjs" --material "$MATERIAL" --port "$MATERIAL_PORT" \
  --log "$OUT/material.jsonl" > "$OUT/material.log" 2>&1 &
MATERIAL_PID=$!
for _ in $(seq 1 100); do
  grep -q "stand-in on" "$OUT/stand-in.log" 2>/dev/null && grep -q "stand-in node on" "$OUT/node.log" 2>/dev/null \
    && grep -q "stand-in material on" "$OUT/material.log" 2>/dev/null && break
  sleep 0.1
done
cat "$OUT/stand-in.log" "$OUT/node.log" "$OUT/material.log"

TESTS=()
if [[ -n "${ONLY_TEST:-}" ]]; then
  TESTS+=(--tests "umbra.app.$ONLY_TEST"); CLASSES="${ONLY_TEST%%.*}"
else
  for class in $CLASSES; do TESTS+=(--tests "umbra.app.$class"); done
fi
status=0
(cd "$HERE" && "${CLEAN[@]}" STAND_IN="http://127.0.0.1:$SERVER_PORT" CLOSED_PORT="$CLOSED_PORT" NODE="$NODE" \
  NODE_STAND_IN="ws://127.0.0.1:$NODE_PORT" NODE_LOG="$OUT/node.jsonl" MATERIAL_STAND_IN="http://127.0.0.1:$MATERIAL_PORT" \
  MATERIAL_PUBLIC="${MATERIAL_PUBLIC:-}" \
  nice -n 10 ./gradlew --max-workers=4 -q :app:testDebugUnitTest "${TESTS[@]}" --rerun > "$OUT/gradle.log" 2>&1) || status=$?
for class in $CLASSES; do
  RESULT="$HERE/app/build/test-results/testDebugUnitTest/TEST-umbra.app.$class.xml"
  [[ -f "$RESULT" ]] || { echo "$class: no result" >&2; tail -40 "$OUT/gradle.log" >&2; status=1; continue; }
  cp "$RESULT" "$OUT/"
  node -e '
    const xml = require("fs").readFileSync(process.argv[1], "utf8");
    const [, tests, skipped, failures, errors] = xml.match(/tests="(\d+)" skipped="(\d+)" failures="(\d+)" errors="(\d+)"/);
    for (const line of xml.replace(/<!\[CDATA\[/g, "\n").split("\n").filter((l) => /^[A-Z][A-Z-]{3,} /.test(l))) console.log(line);
    const gated = process.argv[3].split(/\s+/).filter(Boolean);
    let unasked = 0;
    for (const m of xml.matchAll(/<testcase name="([^"]+)"[^>]*>\s*<(failure|skipped)( message="([^"]*)")?/g)) {
      const asked = m[2] === "skipped" && gated.includes(m[1]);
      if (m[2] === "skipped" && !asked) unasked += 1;
      console.log(`${m[2].toUpperCase()}${asked ? " (run only when asked)" : ""}: ${m[1]}: ${(m[4] ?? "").slice(0, 600)}`);
    }
    console.log(`${process.argv[2]}: ${tests} tests, ${failures} failures, ${errors} errors, ${skipped} skipped`);
    process.exit(Number(tests) > 0 && Number(failures) + Number(errors) + unasked === 0 ? 0 : 1);' "$RESULT" "$class" "$GATED" \
    || status=1
done
exit $status
