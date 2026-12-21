#!/usr/bin/env bash
# Types a wallet's words into the app's Restore wallet on the emulator, through adb (spec 00104, Decision 2: the one
# exception to spec 00100's FR-007, for SC-005 after a go-ahead, and for its rehearsal with another wallet's words). The
# words come on this script's standard input and reach the emulator's shell on adb's standard input (printf is a shell
# builtin): never a command line of this Mac, a file, a log or this script's output. On the emulator they are the
# argument of its `input text` while it types.
#
#   printf '%s' "$WORDS" | scripts/type-words.sh
#
# The app must show its first screen (Create new wallet, Restore wallet) on the one emulator connected, and no other
# device may be. The screen is read (uiautomator) only before a word is typed: the Restore wallet button, then the
# words' field, focused, and OK, whose place the hidden field (one line of dots) does not move. After OK the app empties
# the field and opens the wallet; this script then checks, from the app's files and not its screen, that a wallet was
# opened (its secret, sealed by the Keystore, written). It prints the number of words typed, never a word. It runs
# untraced (a trace would print the words); with ANDROID_SERIAL set, the one device must be that one.
set -euo pipefail
case "$-" in *x*) set +x; echo "type-words.sh: refused under bash -x: its trace would print the words" >&2; exit 2 ;; esac
ADB="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}/platform-tools/adb"
PACKAGE=local.umbradb.pirwallet
# Unset first: an inherited, exported `WORDS` would hand its export to what this reads into it.
unset WORDS
IFS= read -r -d '' WORDS || true
WORDS="${WORDS%$'\n'}"
[[ "$WORDS" =~ ^[a-z]+(\ [a-z]+){11,23}$ ]] || { echo "type-words.sh: the standard input is not 12 to 24 words of lowercase letters" >&2; exit 2; }
# Counted in this shell (the words are letters only, so no pattern is expanded).
set -f; COUNTED=($WORDS); set +f; N=${#COUNTED[@]}; COUNTED=()
DEVICES="$("$ADB" devices | awk 'NR > 1 && $2 == "device" { print $1 }')"
[[ "$(grep -c . <<< "$DEVICES")" == 1 && "$DEVICES" == emulator-* && "$DEVICES" == "${ANDROID_SERIAL:-$DEVICES}" ]] \
  || { echo "type-words.sh: one emulator, and no other device, must be connected" >&2; exit 2; }

# The centre of the first node of the screen's dump that has `attribute="value"`; empty when there is none.
centre() {
  python3 -I -c '
import re, sys, xml.etree.ElementTree as E
attribute, value = sys.argv[1], sys.argv[2]
root = E.fromstring(sys.stdin.read())
for node in root.iter("node"):
    if node.get(attribute) == value:
        a = [int(x) for x in re.findall(r"-?\d+", node.get("bounds", ""))]
        if len(a) == 4:
            print((a[0] + a[2]) // 2, (a[1] + a[3]) // 2)
            break' "$1" "$2"
}
dump() {
  "$ADB" shell uiautomator dump /data/local/tmp/umbra-ui.xml > /dev/null 2>&1 || true
  "$ADB" exec-out cat /data/local/tmp/umbra-ui.xml 2>/dev/null || true
  "$ADB" shell rm -f /data/local/tmp/umbra-ui.xml > /dev/null 2>&1 || true
}

SCREEN="$(dump)"
RESTORE="$(centre text "Restore wallet" <<< "$SCREEN")"
[[ -n "$RESTORE" ]] || { echo "type-words.sh: the app's first screen (Restore wallet) is not shown" >&2; exit 1; }
"$ADB" shell input tap $RESTORE
# The field takes the focus and the keyboard comes up: the screen read once both are settled, before any word.
sleep 3
SCREEN="$(dump)"
FIELD="$(centre content-desc "Mnemonic" <<< "$SCREEN")"
OK="$(centre text "OK" <<< "$SCREEN")"
[[ -n "$FIELD" && -n "$OK" ]] || { echo "type-words.sh: Restore wallet shows no words' field or no OK" >&2; exit 1; }
"$ADB" shell input tap $FIELD
sleep 1
printf 'input text %s\nexit\n' "${WORDS// /%s}" | "$ADB" shell > /dev/null 2>&1
WORDS=""
sleep 1
"$ADB" shell input tap $OK
# The wallet opened: its Keystore-sealed secret in the app's files (the screen is not read while words may be in the field).
for _ in $(seq 1 60); do
  if "$ADB" shell run-as "$PACKAGE" ls no_backup/wallet-secret.bin > /dev/null 2>&1; then
    echo "type-words.sh: $N words typed; a wallet opened"
    exit 0
  fi
  sleep 1
done
echo "type-words.sh: $N words typed; no wallet opened in 60 s" >&2
exit 1
