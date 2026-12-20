#!/usr/bin/env bash
# What the key store does when the screen lock changes, on a connected emulator or test device whose screen lock this
# may change and remove: a secret saved with no lock, read with a PIN set, read with the PIN removed; a secret saved with
# a PIN set, read with the PIN removed, read again; then deleted, the PIN removed. Prints each step's KEYSTORE-STEP line.
#
#   scripts/keystore-lock.sh    (after ./gradlew :app:installDebug :app:installDebugAndroidTest)
set -euo pipefail
ADB="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}/platform-tools/adb"
step() {
  "$ADB" logcat -c
  "$ADB" shell am instrument -w -e keystoreStep "$1" -e class "umbra.app.KeyStoreLockSteps#${1%%-*}" \
    local.umbradb.pirwallet.test/androidx.test.runner.AndroidJUnitRunner > /dev/null
  "$ADB" logcat -d -s System.out:I | grep -o 'KEYSTORE-STEP .*' || echo "KEYSTORE-STEP $1 printed nothing"
}
"$ADB" shell locksettings clear --old 1234 > /dev/null 2>&1 || true
step save-no-lock
"$ADB" shell locksettings set-pin 1234 > /dev/null
step load-pin-set
"$ADB" shell locksettings clear --old 1234 > /dev/null
step load-pin-removed
"$ADB" shell locksettings set-pin 1234 > /dev/null
step save-pin-set
step load-pin-set-again
"$ADB" shell locksettings clear --old 1234 > /dev/null
step load-pin-removed-again
step delete-at-end
