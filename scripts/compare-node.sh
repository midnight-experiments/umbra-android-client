#!/usr/bin/env bash
# The node's client in Kotlin (wallet/src/main/kotlin/umbra/wallet/send/Node.kt) against the web wallet's
# (src/send/node.ts), over real WebSockets: starts the stand-in node (scripts/stand-in-node.mjs, 127.0.0.1 only), runs
# the web wallet's client against it (scripts/node-web-wallet.mts live), then NodeLiveTests on the JVM, which
# makes the same calls and compares each result with the web wallet's; the stand-in's log then shows the extrinsic each
# client sent. With PREPROD (the public node) and SERVER (an UmbraDB server of the same chain), both also read the
# public node: its genesis, its Zswap root at the server's latest height, compared with the server's manifest, and the
# extrinsic from its metadata. Nothing is validated or submitted on the public node; submissions go to the stand-in
# only, which sends them nowhere.
#
#   OUT=<folder> PORT=<free port above 10000> UNREACHABLE=<another free port> WEB_WALLET=<web wallet clone> \
#     [TRANSACTION=wallet/src/test/resources/fixtures/transfer-proved.bin] [PREPROD=wss://preprod-rpc.zkdojo.com \
#     SERVER=http://127.0.0.1:10620] scripts/compare-node.sh
#
# The transaction is a made-up wallet's proved transaction (public). The web wallet's clone is only read.
# Ported from the iOS wallet's scripts/compare-node.sh.
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
: "${OUT:?a folder for the logs}" "${PORT:?a free port above 10000}" "${UNREACHABLE:?a free port where nothing listens}" "${WEB_WALLET:?the clone of the web wallet}"
FIXTURES="$HERE/wallet/src/test/resources/fixtures"
TRANSACTION="${TRANSACTION:-$FIXTURES/transfer-proved.bin}"
mkdir -p "$OUT/tmp"
for p in "$PORT" "$UNREACHABLE"; do
  if lsof -nP -iTCP:"$p" -sTCP:LISTEN > /dev/null 2>&1; then echo "port $p is in use" >&2; exit 1; fi
done

node "$HERE/scripts/stand-in-node.mjs" --port "$PORT" --metadata "$FIXTURES/preprod-metadata.bin" \
  --log "$OUT/stand-in-node.jsonl" > "$OUT/stand-in-node.log" 2>&1 &
STAND_IN=$!
cleanup() { kill "$STAND_IN" 2>/dev/null || true; wait "$STAND_IN" 2>/dev/null || true; rm -rf "$OUT/tmp"; }
trap cleanup EXIT
for _ in $(seq 1 100); do grep -q "stand-in node on" "$OUT/stand-in-node.log" 2>/dev/null && break; sleep 0.1; done
cat "$OUT/stand-in-node.log"

PREPROD_ARGS=()
if [[ -n "${PREPROD:-}" ]]; then PREPROD_ARGS=(--preprod "$PREPROD" --server "${SERVER:?SERVER with PREPROD}"); fi
(cd "$WEB_WALLET" && TMPDIR="$OUT/tmp" nice -n 10 node --import tsx "$HERE/scripts/node-web-wallet.mts" "$WEB_WALLET" live \
  --stand-in "ws://127.0.0.1:$PORT" --unreachable "ws://127.0.0.1:$UNREACHABLE" --transaction "$TRANSACTION" \
  --out "$OUT/node-web-wallet.json" ${PREPROD_ARGS[@]+"${PREPROD_ARGS[@]}"}) > "$OUT/node-web-wallet.log" 2>&1
cat "$OUT/node-web-wallet.log"
WEB_REQUESTS=$(wc -l < "$OUT/stand-in-node.jsonl" | tr -d ' ')

cd "$HERE"
TEST_ENV=(UMBRA_STAND_IN_NODE="ws://127.0.0.1:$PORT" UMBRA_NODE_UNREACHABLE="ws://127.0.0.1:$UNREACHABLE" UMBRA_NODE_TRANSACTION="$TRANSACTION"
  UMBRA_NODE_WEB_WALLET="$OUT/node-web-wallet.json")
if [[ -n "${PREPROD:-}" ]]; then TEST_ENV+=(UMBRA_PREPROD_NODE="$PREPROD" UMBRA_ROOT_SERVER="$SERVER"); fi
env "${TEST_ENV[@]}" nice -n 10 ./gradlew --max-workers=4 -q :wallet:testDebugUnitTest --tests 'umbra.wallet.NodeLiveTests' --rerun \
  > "$OUT/node-live-tests.log" 2>&1 || { tail -40 "$OUT/node-live-tests.log" >&2; exit 1; }
RESULT="$HERE/wallet/build/test-results/testDebugUnitTest/TEST-umbra.wallet.NodeLiveTests.xml"
cp "$RESULT" "$OUT/"
node -e '
  const xml = require("fs").readFileSync(process.argv[1], "utf8");
  const [, tests, skipped, failures, errors] = xml.match(/tests="(\d+)" skipped="(\d+)" failures="(\d+)" errors="(\d+)"/);
  for (const line of new Set(xml.split("\n").filter((l) => /^NODE-/.test(l)))) console.log(line);
  console.log(`NodeLiveTests: ${tests} tests, ${failures} failures, ${errors} errors, ${skipped} skipped`);
  process.exit(Number(tests) > 0 && Number(failures) + Number(errors) + Number(skipped) === 0 ? 0 : 1);' "$RESULT"

# The stand-in's log: every extrinsic both clients sent is the same one.
node -e '
  const fs = require("fs");
  const lines = fs.readFileSync(process.argv[1], "utf8").trim().split("\n").map((l) => JSON.parse(l));
  const split = Number(process.argv[2]);
  const sent = (part) => part.filter((l) => l.extrinsicSha256 !== undefined).map((l) => `${l.path} ${l.method} ${l.extrinsicSha256}`);
  const web = sent(lines.slice(0, split)), kotlin = sent(lines.slice(split));
  const same = JSON.stringify(web) === JSON.stringify(kotlin) && new Set(web.map((l) => l.split(" ")[2])).size === 1;
  console.log(`the stand-in received ${split} requests from the web wallet and ${lines.length - split} from Kotlin; ` +
    `${web.length} and ${kotlin.length} carried an extrinsic: ${same ? "the same calls, one extrinsic" : "DIFFERENT"}`);
  process.exit(same ? 0 : 1);' "$OUT/stand-in-node.jsonl" "$WEB_REQUESTS"
