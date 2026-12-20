#!/usr/bin/env bash
# The Android wallet's command-line sync on this Mac's JVM, with the host build of the Rust library: a port of the iOS
# wallet's `umbra-sync` (`umbra.sync` in the wallet's test sources), with its options and its `--out` JSON
# (`{ view, reports }`), the Metal scan left out (`--scan cpu` only). For comparisons with the iOS wallet
# (scripts/compare-ios.sh); the app is not involved.
#
#   scripts/umbra-sync.sh --server URL [--env NAME] [--syncs N] [--out FILE] [--at TIME] [--padding P] … (as umbra-sync)
#
# Gradle only compiles and writes the classpath, with an environment of a few named variables and nothing else, so no
# wallet's secret enters a Gradle process, whatever its variable is called; the program alone gets the caller's
# environment, reads the mnemonic from the variable `--env` names, and never prints or writes it.
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
keep=(HOME="$HOME" PATH="$PATH" JAVA_HOME="$JAVA_HOME")
for v in USER LOGNAME TMPDIR LANG LC_ALL TERM GRADLE_USER_HOME GRADLE_OPTS; do
  if [[ -n "${!v:-}" ]]; then keep+=("$v=${!v}"); fi
done
(cd "$HERE" && env -i "${keep[@]}" ./gradlew -q --max-workers=4 :wallet:umbraSyncClasspath) >&2
exec "$JAVA_HOME/bin/java" -Xmx4g -cp "$(cat "$HERE/wallet/build/umbra-sync.classpath")" umbra.sync.MainKt "$@"
