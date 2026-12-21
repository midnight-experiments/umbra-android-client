# The library

The two Gradle modules, what each part holds, and where the files are.

Two Gradle modules (Android Gradle plugin 8.7.3, Kotlin 2.0.21, compileSdk 35, minSdk 26, JDK 17):

- **`wallet`**, an Android library:
  - **`uniffi.ps_client`**: the generated bindings of the Rust library of
    [universal-gpu-reinspire-client](https://github.com/midnight-experiments/universal-gpu-reinspire-client) (crate
    `mobile/`, over JNA): the IPIR+SP client, the wallet's keys, the scan, the ledger's functions, the transfer's draft
    and the prover.
  - **`umbra.client`**: UmbraDB's private-sync client library: the table layout, the manifest, the record formats, the
    date map, the Merkle paths, the IPIR+SP sizes.
  - **`umbra.wallet`**: the wallet: the shielded and Dust syncs, the unshielded outputs, the following of new heights,
    storage, the transfer, the node's client, the prover, and the dApp connector's values, gate and approvals. `scripts/umbra-sync.sh` runs one sync of a wallet on the
    Mac's JVM and writes its reading as JSON, as the iOS wallet's `umbra-sync` does.
- **`app`**: the Compose screens, the Keystore store, the configuration, the transfer's model and the dApp modal with
  its WebView bridge, over `wallet`.

| Path | What |
|---|---|
| `settings.gradle.kts`, `build.gradle.kts`, `gradlew` | The two modules; the Gradle wrapper (8.10.2) |
| `wallet/src/main/kotlin/umbra/client/` | UmbraDB's private-sync client library in Kotlin |
| `wallet/src/main/kotlin/umbra/wallet/` | The wallet: `sync/`, `Follow.kt`, `net/`, `pir/`, `storage/`, `send/`, `prover/`, `connector/` |
| `wallet/src/main/jniLibs/`, `wallet/src/main/kotlin/uniffi/` | The Rust library and its bindings, copied in by `scripts/build-library.sh` (not committed) |
| `wallet/src/test/` | The library's tests on the JVM; `resources/fixtures/` holds recorded and made-up data only |
| `wallet/src/androidTest/` | The library's tests on a device or emulator |
| `app/src/main/kotlin/umbra/app/` | The app: `model/` (the wallet's model, the Keystore store, the configuration, the transfer), `views/` and `connector/` (the dApps) |
| `app/src/main/resources/umbra/app/` | The script the dApp modal adds to every page |
| `app/src/debug/` | The screen tests' fixtures, in debug builds only |
| `app/src/test/` | The app's tests on the JVM: the models', and the screens' under Robolectric |
| `app/src/androidTest/` | The app's tests on a device or emulator: the Keystore's, and the dApps' |
| `vendor/umbradb/` | UmbraDB's private-sync test vectors, their licence and the commit they come from |
| `scripts/` | Building, the tests, the comparisons with the iOS and web wallets, and the stand-in servers the tests use |
| `LICENSE-APACHE`, `LICENSE-MIT`, `NOTICE` | The two licences, and what the repository holds or links of others |
