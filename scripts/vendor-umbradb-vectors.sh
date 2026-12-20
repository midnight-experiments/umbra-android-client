#!/usr/bin/env bash
# Copies, unchanged, UmbraDB's private-sync test vectors that a client runs against its own code into
# vendor/umbradb/test/private-sync/vectors/, with UmbraDB's licence, and records the commit they come from in
# vendor/umbradb/COMMIT. Vectors only: no TypeScript is copied, the Kotlin code of this repository is written against
# the vectors. As the iOS wallet's script of the same name.
#
#   scripts/vendor-umbradb-vectors.sh <path to a clone of UmbraDB> <commit>
#
# The files are read from the commit itself (git archive), not from the clone's working files, so what is copied is
# what the commit holds. The server's own vectors (table-follow/, answer-at-a-height/), which no client reads, are
# left out.
set -euo pipefail
REPO="$(cd "$1" && pwd)"
COMMIT="$(git -C "$REPO" rev-parse --verify "$2^{commit}")"
HERE="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$HERE/vendor/umbradb"
VECTORS="test/private-sync/vectors"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
git -C "$REPO" archive "$COMMIT" "$VECTORS" LICENSE | tar -x -C "$TMP"
rm -rf "$TMP/$VECTORS/table-follow" "$TMP/$VECTORS/answer-at-a-height"
rm -rf "$OUT"
mkdir -p "$OUT/test/private-sync"
cp -R "$TMP/$VECTORS" "$OUT/$VECTORS"
cp "$TMP/LICENSE" "$OUT/LICENSE"
printf '%s\n' "$COMMIT" > "$OUT/COMMIT"
echo "vendored the vectors of UmbraDB $COMMIT into $OUT/$VECTORS ($(find "$OUT/$VECTORS" -type f | wc -l | tr -d ' ') files)"
