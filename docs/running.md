# Running the app

What the build needs, the library's build, the emulator or a phone, the default servers and a server of one's own. Every
setting is in [configuration.md](configuration.md).

On a Mac with Homebrew, what the build needs is installed with:

```sh
brew install openjdk@17 && brew install --cask android-commandlinetools
yes | sdkmanager --licenses
sdkmanager "platform-tools" "platforms;android-35" "build-tools;35.0.0" "ndk;27.2.12479018" "emulator" \
  "system-images;android-35;google_apis;arm64-v8a"
cargo install cargo-ndk
avdmanager create avd -n ps-api35 -k "system-images;android-35;google_apis;arm64-v8a"
```

`scripts/build-library.sh` builds the library with its prover for `arm64-v8a` and `x86_64`, and for the Mac itself
(the JVM tests load it), generates the Kotlin bindings, and copies them in: `wallet/src/main/jniLibs/`,
`wallet/src/main/kotlin/uniffi/ps_client/ps_client.kt` and `wallet/src/test/resources/darwin-aarch64/`. None is
committed. `RUST_CLIENT` names another clone.

**On the emulator or a phone** (USB debugging on), a debug build:

```sh
emulator -avd ps-api35 &
./gradlew :app:installDebug
adb shell am start -n local.umbradb.pirwallet/umbra.app.MainActivity
```

**The default servers** are public Preprod servers, over TLS, so a wallet syncs with no address typed:

| | Default |
|---|---|
| UmbraDB server | `https://preprod-umbradb.zkdojo.com` |
| Midnight node | `wss://preprod-rpc.zkdojo.com` |
| Proving material | `https://srs.midnight.network/` |

A server of one's own is typed in Config, or set as a build's default (`UMBRA_DEFAULT_SERVER` and `UMBRA_DEFAULT_NODE`,
as Gradle properties or in the environment). Plain HTTP and WebSocket are allowed to local addresses only: loopback, the
emulator's host `10.0.2.2` (where the emulator reaches the computer it runs on), private and link-local networks, and
`.local` names. UmbraDB's
[reaching-a-server.md](https://github.com/midnightntwrk/umbradb/blob/main/docs/private-sync/reaching-a-server.md) says
how to run a server.
