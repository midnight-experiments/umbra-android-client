#!/usr/bin/env bash
# SC-003 of spec 00104, the real unshielded transfers, from the Android wallet library on this Mac's JVM with the host
# build of the Rust library (`umbra.sc003` in the wallet's test sources; its header has the options). In two steps, so
# that no shell and no Gradle process holds a wallet's words:
#
# 1. This script, run without the words and with no argument: compiles the program (Gradle with no daemon and the
#    Kotlin compiler in its process, so nothing is left running, with an environment of a few named variables), writes
#    the JVM's arguments (its memory, the classpath and the main class) to `wallet/build/sc003.args`, and prints the
#    JVM to run, with that file.
# 2. That JVM, executed directly by what puts one wallet's words in its environment, with the program's options:
#
#      <java> @wallet/build/sc003.args --env NAME --server URL --list
#      <java> @wallet/build/sc003.args --env NAME --server URL --receiver --token HEX [--expect VALUE]
#      <java> @wallet/build/sc003.args --env NAME --server URL --node URL --material DIR --to ADDRESS --token HEX
#             --amount N [--submit --record FILE]
#
# Without `--submit` nothing is submitted: every connection to the node refuses a submission's method. `--submit` is
# the go-ahead for one transfer, and `--record` a file that must not exist yet, created before the submission, so the
# same command run twice submits once. The program reads the words from the variable `--env` names, and never prints or
# writes them. Spec 00100's `scripts/sc005.sh` is its model.
set -euo pipefail
if [[ $# -gt 0 ]]; then
  echo "sc003.sh takes no argument: it prepares the program, which the JVM it prints then runs (see its header)" >&2
  exit 2
fi
HERE="$(cd "$(dirname "$0")/.." && pwd)"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
keep=(HOME="$HOME" PATH="$PATH" JAVA_HOME="$JAVA_HOME")
for v in USER LOGNAME TMPDIR LANG LC_ALL TERM GRADLE_USER_HOME GRADLE_OPTS; do
  if [[ -n "${!v:-}" ]]; then keep+=("$v=${!v}"); fi
done
(cd "$HERE" && env -i "${keep[@]}" ./gradlew -q --no-daemon -Pkotlin.compiler.execution.strategy=in-process --max-workers=4 :wallet:umbraSyncClasspath) >&2
classpath="$(cat "$HERE/wallet/build/umbra-sync.classpath")"
case "$classpath" in *'"'*|*'\'*) echo "sc003.sh: the classpath holds a quote or a backslash" >&2; exit 1 ;; esac
args="$HERE/wallet/build/sc003.args"
printf '%s\n' "-Xmx4g" "-cp" "\"$classpath\"" "umbra.sc003.MainKt" > "$args"
echo "$JAVA_HOME/bin/java @$args"
