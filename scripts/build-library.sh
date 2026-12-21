#!/usr/bin/env bash
# Builds the Rust library the wallet links, in the Rust repository (RUST_CLIENT, default ../universal-gpu-reinspire-client;
# its scripts/build-android.sh: crate `mobile/`, arm64-v8a and x86_64, the features `prover` and `proof-server`), and
# copies its outputs into the library module, none of them committed:
#   wallet/src/main/jniLibs/{arm64-v8a,x86_64}/libps_client.so
#   wallet/src/main/kotlin/uniffi/ps_client/ps_client.kt               the UniFFI Kotlin bindings
#   wallet/src/test/resources/darwin-aarch64/libps_client.dylib       the host library, for the tests on the JVM
#   wallet/src/main/assets/rust-commit.txt                             the Rust commit built
#
#   [RUST_CLIENT=<Rust repository>] [JOBS=4] [SKIP_BUILD=1] scripts/build-library.sh
#
# SKIP_BUILD=1 copies what the Rust repository's dist/android already holds. ANDROID_NDK_HOME defaults to the
# Homebrew path of docs/running.md.
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
RUST="$(cd "${RUST_CLIENT:-$HERE/../universal-gpu-reinspire-client}" && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/27.2.12479018}"
DIST="$RUST/dist/android"

if [[ "${SKIP_BUILD:-0}" != "1" ]]; then
  (cd "$RUST" && FEATURES=prover,proof-server JOBS="${JOBS:-4}" DIST=dist/android scripts/build-android.sh)
fi
if ! grep -q 'fun `prove`(' "$DIST/kotlin/uniffi/ps_client/ps_client.kt"; then
  echo "the bindings have no prove(): the library was not built with the feature prover" >&2
  exit 1
fi
if ! grep -q 'class ProofServerRequests' "$DIST/kotlin/uniffi/ps_client/ps_client.kt"; then
  echo "the bindings have no ProofServerRequests: the library was not built with the feature proof-server" >&2
  exit 1
fi
W="$HERE/wallet/src"
rm -rf "$W/main/jniLibs" "$W/main/kotlin/uniffi" "$W/test/resources/darwin-aarch64" "$W/main/assets/rust-commit.txt"
mkdir -p "$W/main/kotlin" "$W/test/resources" "$W/main/assets"
cp -R "$DIST/jniLibs" "$W/main/jniLibs"
cp -R "$DIST/kotlin/uniffi" "$W/main/kotlin/uniffi"
cp -R "$DIST/host/darwin-aarch64" "$W/test/resources/darwin-aarch64"
cp "$DIST/rust-commit.txt" "$W/main/assets/rust-commit.txt"
echo "wallet/src: jniLibs, kotlin/uniffi, the host library and rust-commit.txt from $RUST at $(cat "$DIST/rust-commit.txt")"
