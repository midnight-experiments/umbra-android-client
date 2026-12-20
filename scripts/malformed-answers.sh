#!/usr/bin/env bash
# Malformed answers over OkHttp (wallet/src/test/kotlin/umbra/wallet/MalformedAnswerLiveTests.kt): starts the stand-in
# server (scripts/stand-in-server.mjs --pin --control, on 127.0.0.1 only) in front of an UmbraDB server, runs that test
# against it on this Mac's JVM, and prints each case's MALFORMED line.
#
#   NAME=PSS_MNEMONIC_A OUT=<folder> PORT=<free port above 10000> [SERVER=http://127.0.0.1:10620] scripts/malformed-answers.sh
#
# The test wallet's words are in the environment variable NAME, set by the caller; nothing here prints them. The test's
# JVM gets them through Gradle, with NAME named to it and the other test wallet's variable removed; the compile, the
# stand-in and the checks run with neither wallet's variable.
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
: "${NAME:?the environment variable that holds the mnemonic}" "${OUT:?a folder for the logs}" "${PORT:?a free port above 10000}"
SERVER="${SERVER:-http://127.0.0.1:10620}"
# Runs a command with no test wallet's words in its environment; `only` with those of NAME alone.
plain() { env -u PSS_MNEMONIC_A -u PSS_MNEMONIC_B -u "$NAME" "$@"; }
only() {
  local drop=()
  for v in PSS_MNEMONIC_A PSS_MNEMONIC_B; do [[ "$v" == "$NAME" ]] || drop+=(-u "$v"); done
  env ${drop[@]+"${drop[@]}"} "$@"
}
mkdir -p "$OUT"
if lsof -nP -iTCP:"$PORT" -sTCP:LISTEN > /dev/null 2>&1; then echo "port $PORT is in use" >&2; exit 1; fi

# Compiled before the stand-in pins its height (the pin holds while the server keeps that height's calls).
(cd "$HERE" && plain nice -n 10 ./gradlew --max-workers=4 -q :wallet:compileDebugUnitTestKotlin > "$OUT/malformed-compile.log" 2>&1)

# Started through env itself, so that $! is the stand-in's own process.
env -u PSS_MNEMONIC_A -u PSS_MNEMONIC_B -u "$NAME" node "$HERE/scripts/stand-in-server.mjs" --upstream "$SERVER" --port "$PORT" --log "$OUT/malformed-server.jsonl" \
  --pin --control > "$OUT/malformed-stand-in.log" 2>&1 &
STAND_IN=$!
cleanup() { kill "$STAND_IN" 2>/dev/null || true; wait "$STAND_IN" 2>/dev/null || true; }
trap cleanup EXIT
for _ in $(seq 1 100); do grep -q "stand-in on" "$OUT/malformed-stand-in.log" 2>/dev/null && break; sleep 0.1; done
cat "$OUT/malformed-stand-in.log"

status=0
(cd "$HERE" && UMBRA_MALFORMED_STAND_IN="http://127.0.0.1:$PORT" UMBRA_MALFORMED_WALLET="$NAME" only nice -n 10 ./gradlew --max-workers=4 -q :wallet:testDebugUnitTest \
  --tests 'umbra.wallet.MalformedAnswerLiveTests' --rerun > "$OUT/malformed-tests.log" 2>&1) || status=$?
RESULT="$HERE/wallet/build/test-results/testDebugUnitTest/TEST-umbra.wallet.MalformedAnswerLiveTests.xml"
[[ -f "$RESULT" ]] || { tail -40 "$OUT/malformed-tests.log" >&2; exit 1; }
cp "$RESULT" "$OUT/"
plain node -e '
  const xml = require("fs").readFileSync(process.argv[1], "utf8");
  const [, tests, skipped, failures, errors] = xml.match(/tests="(\d+)" skipped="(\d+)" failures="(\d+)" errors="(\d+)"/);
  for (const line of xml.replace(/<!\[CDATA\[/g, "\n").split("\n").filter((l) => /^MALFORMED /.test(l))) console.log(line);
  for (const m of xml.matchAll(/<failure message="([^"]*)"/g)) console.log(`FAILURE: ${m[1].slice(0, 400)}`);
  console.log(`MalformedAnswerLiveTests: ${tests} tests, ${failures} failures, ${errors} errors, ${skipped} skipped`);
  process.exit(Number(tests) > 0 && Number(failures) + Number(errors) + Number(skipped) === 0 ? 0 : 1);' "$RESULT" || status=1
exit $status
