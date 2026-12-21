#!/usr/bin/env bash
# One wallet synced by the iOS wallet's `umbra-sync` and by the Android wallet's command-line sync
# (scripts/umbra-sync.sh), one after the other, at the same height and valued at the same time, and their readings and
# requests compared (scripts/compare-readings.mjs). Both go through a stand-in server that pins the latest manifests at
# the height it read when it started (scripts/stand-in-server.mjs --pin) and records the requests it received.
#
#   NAME=PSS_MNEMONIC_A OUT=<folder> PORT=<free port above 10000> IOS_SYNC=<umbra-sync binary> \
#     SERVER=http://127.0.0.1:10620 [PADDING=pow2] [SYNCS=1] [NO_DUST=1] [UNSHIELDED=1] [RESTART=1 [SECOND_PIN=30]] \
#     scripts/compare-ios.sh
#
# UNSHIELDED=1 reads the unshielded tokens too (`--unshielded` on both sides): the stand-in gives each unshielded request
# the answer it gave the first time, so both read their rows at one height, and their unshielded parts are compared.
#
# RESTART=1 compares a restart: each side syncs once, its process ends, and a new process opens what the first stored
# (`--storage`, a folder of each side's own, deleted at the end) and syncs again at a later height, the stand-in's
# second pin (`--second-pin`, SECOND_PIN seconds after the first). The order is iOS, iOS again, Android, Android again;
# the syncs before the restart are compared, then the syncs after it.
#
# The mnemonic is in the environment variable NAME, set by the caller; nothing here prints it. Only the two syncs get it:
# every other process here (the stand-in, the checks, Node) runs with that variable removed, and Gradle runs with a few
# named variables only (scripts/umbra-sync.sh). Both scan on the CPU with 8 threads, so their reports name the same scan.
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
: "${NAME:?the environment variable that holds the mnemonic}" "${OUT:?a folder for the readings}" "${PORT:?a free port above 10000}"
: "${IOS_SYNC:?the umbra-sync binary of the iOS wallet}"
PADDING="${PADDING:-pow2}"
SERVER="${SERVER:-http://127.0.0.1:10620}"
SYNCS="${SYNCS:-1}"
RESTART="${RESTART:-}"
SECOND_PIN="${SECOND_PIN:-30}"
PIN_ARGS=(--pin)
if [[ -n "$RESTART" ]]; then PIN_ARGS=(--pin --second-pin "$SECOND_PIN"); SYNCS=1; fi
DUST_ARGS=()
if [[ -n "${NO_DUST:-}" ]]; then DUST_ARGS=(--no-dust); fi
LABEL="${LABEL:-$(echo "$NAME" | tr 'A-Z_' 'a-z-')-$PADDING}"
mkdir -p "$OUT"
# Runs a command with no test wallet's words in its environment; `only` with those of NAME alone (the two syncs).
plain() { env -u PSS_MNEMONIC_A -u PSS_MNEMONIC_B -u "$NAME" "$@"; }
only() {
  local drop=()
  for v in PSS_MNEMONIC_A PSS_MNEMONIC_B; do [[ "$v" == "$NAME" ]] || drop+=(-u "$v"); done
  env ${drop[@]+"${drop[@]}"} "$@"
}
if plain curl -s -o /dev/null "http://127.0.0.1:$PORT/"; then echo "port $PORT is already in use" >&2; exit 1; fi
# Compiled before the stand-in pins its height (the pin holds while the server keeps that height's calls).
plain "$HERE/scripts/umbra-sync.sh" --help > /dev/null 2>&1 || true

rm -f "$OUT/$LABEL-server.jsonl"
STORES=("$OUT/$LABEL-ios-store" "$OUT/$LABEL-android-store")
rm -rf "${STORES[@]}"
# Started without the function, so that $! is the stand-in's own process (env runs node in its place).
env -u PSS_MNEMONIC_A -u PSS_MNEMONIC_B -u "$NAME" node "$HERE/scripts/stand-in-server.mjs" --upstream "$SERVER" --port "$PORT" --log "$OUT/$LABEL-server.jsonl" "${PIN_ARGS[@]}" \
  > "$OUT/$LABEL-stand-in.log" 2>&1 &
STAND_IN=$!
cleanup() { kill "$STAND_IN" 2>/dev/null || true; wait "$STAND_IN" 2>/dev/null || true; rm -rf "${STORES[@]}"; }
trap cleanup EXIT
for _ in $(seq 1 100); do grep -q "stand-in on" "$OUT/$LABEL-stand-in.log" 2>/dev/null && break; sleep 0.1; done
cat "$OUT/$LABEL-stand-in.log"
AT="$(plain node -e 'console.log(new Date().toISOString())')"
COMMON=(--server "http://127.0.0.1:$PORT" --env "$NAME" --padding "$PADDING" --syncs "$SYNCS" --scan cpu --scan-threads 8 --at "$AT")
if [[ -n "${UNSHIELDED:-}" ]]; then COMMON+=(--unshielded); fi

count() { wc -l < "$OUT/$LABEL-server.jsonl" | tr -d ' '; }
if [[ -n "$RESTART" ]]; then
  ios() { only "$IOS_SYNC" ${DUST_ARGS[@]+"${DUST_ARGS[@]}"} "${COMMON[@]}" --storage "${STORES[0]}" --out "$OUT/$LABEL-ios-$1.json" > "$OUT/$LABEL-ios-$1.log" 2>&1; }
  android() { only "$HERE/scripts/umbra-sync.sh" ${DUST_ARGS[@]+"${DUST_ARGS[@]}"} "${COMMON[@]}" --storage "${STORES[1]}" --out "$OUT/$LABEL-android-$1.json" > "$OUT/$LABEL-android-$1.log" 2>&1; }
  ios 1
  A=$(count)
  for _ in $(seq 1 $((SECOND_PIN * 10 + 600))); do grep -q "pinned again" "$OUT/$LABEL-stand-in.log" && break; sleep 0.1; done
  grep "pinned again" "$OUT/$LABEL-stand-in.log" || { echo "the stand-in pinned no second height" >&2; exit 1; }
  ios 2
  B=$(count)
  android 1
  C=$(count)
  android 2
  D=$(count)
  # Each pair's requests, the iOS side's first, as compare-readings.mjs reads a log.
  { sed -n "1,${A}p" "$OUT/$LABEL-server.jsonl"; sed -n "$((B + 1)),${C}p" "$OUT/$LABEL-server.jsonl"; } > "$OUT/$LABEL-server-1.jsonl"
  { sed -n "$((A + 1)),${B}p" "$OUT/$LABEL-server.jsonl"; sed -n "$((C + 1)),${D}p" "$OUT/$LABEL-server.jsonl"; } > "$OUT/$LABEL-server-2.jsonl"
  echo "before the restart: iOS $A requests, Android $((C - B)); after it: iOS $((B - A)), Android $((D - C)); valued at $AT"
  echo "== before the restart"
  status=0
  plain node "$HERE/scripts/compare-readings.mjs" "$OUT/$LABEL-ios-1.json" "$OUT/$LABEL-android-1.json" "$OUT/$LABEL-server-1.jsonl" "$A" || status=1
  echo "== after the restart"
  plain node "$HERE/scripts/compare-readings.mjs" "$OUT/$LABEL-ios-2.json" "$OUT/$LABEL-android-2.json" "$OUT/$LABEL-server-2.jsonl" "$((B - A))" || status=1
  exit $status
fi
start=$(date +%s)
only "$IOS_SYNC" ${DUST_ARGS[@]+"${DUST_ARGS[@]}"} "${COMMON[@]}" --out "$OUT/$LABEL-ios.json" > "$OUT/$LABEL-ios.log" 2>&1
IOS_REQUESTS=$(wc -l < "$OUT/$LABEL-server.jsonl" | tr -d ' ')
middle=$(date +%s)
only "$HERE/scripts/umbra-sync.sh" ${DUST_ARGS[@]+"${DUST_ARGS[@]}"} "${COMMON[@]}" --out "$OUT/$LABEL-android.json" > "$OUT/$LABEL-android.log" 2>&1
ALL_REQUESTS=$(wc -l < "$OUT/$LABEL-server.jsonl" | tr -d ' ')
end=$(date +%s)
echo "iOS: $IOS_REQUESTS requests in $((middle - start)) s; Android: $((ALL_REQUESTS - IOS_REQUESTS)) requests in $((end - middle)) s; valued at $AT"
plain node "$HERE/scripts/compare-readings.mjs" "$OUT/$LABEL-ios.json" "$OUT/$LABEL-android.json" "$OUT/$LABEL-server.jsonl" "$IOS_REQUESTS"
