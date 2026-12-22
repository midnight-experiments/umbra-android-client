# umbra-android-client

UmbraDB PIR Wallet for Android: a wallet for Midnight that syncs its shielded tokens and Dust from an
[UmbraDB](https://github.com/midnightntwrk/umbradb) server by private information retrieval, and proves its transfers on
the device. It is the iOS wallet ([umbra-ios-client](https://github.com/midnight-experiments/umbra-ios-client) at
`70365fb`) ported to Kotlin and Jetpack Compose, over the same Rust library.

<img src="docs/wallet.png" width="300" alt="The Wallet screen of a synced Preprod test wallet: the bar of Wallet, Receive, Send, Details and Config, the Dust total, the shielded and unshielded tokens, the height at the top right">

- **Private sync**: the server never learns which coins are the wallet's.
- **Keys under the Android Keystore**: the wallet's words are kept encrypted with a key of the Android Keystore, and
  never sent.
- **Proofs made on the device**: a transfer is proved by the Midnight ledger's own prover inside the app, or at a proof
  server of the user's own.
- **Unshielded tokens by address**: read from a server that serves them, until a switch turns that off. That read is
  not private: it names the address, which is public on chain.
- **A dApp's wallet**: a dApp's page opened in the app reaches the wallet through the DApp Connector API 4.1.0.
- **Experimental**: built and tested on Midnight's Preprod network, on the Android emulator and on a Mac's JVM; not run
  on a phone yet, not audited, not for real funds.

## What it does

| | |
|---|---|
| Create or restore | 24 new words shown once, or a wallet restored from its mnemonic or a Zswap seed |
| Private sync | Shielded tokens and Dust, read at one block height and followed as new blocks arrive |
| Unshielded tokens | NIGHT and other unshielded tokens, read by the wallet's unshielded address |
| Receive | The shielded, unshielded and Dust addresses |
| Send | A shielded or an unshielded token to an address: reviewed, proved on the device, submitted to a Midnight node |
| Details | Each sync request by request, the scan, the transfers sent, the prover |
| Config | The servers, the prover, the network and the sync's settings; the dApps' addresses; Logout |
| dApps | A dApp's page opened in the app, with the connection and each transaction approved in the app |

## Quick start

Needs JDK 17, the Android SDK (platform 35, build tools 35.0.0, NDK 27.2.12479018), [rustup](https://rustup.rs) and
[cargo-ndk](https://github.com/bbqsrc/cargo-ndk); [docs/running.md](docs/running.md) has the Homebrew commands that
install them and create the emulator. The Rust library is built from its own repository, cloned beside this one:

```sh
git clone https://github.com/midnight-experiments/universal-gpu-reinspire-client
git clone https://github.com/midnight-experiments/umbra-android-client
(cd universal-gpu-reinspire-client/mobile && rustup toolchain install)   # the toolchain and Android targets it names
cd umbra-android-client
scripts/build-library.sh             # builds the Rust library and copies it in
emulator -avd ps-api35 &             # or a phone with USB debugging on
./gradlew :app:installDebug
adb shell am start -n local.umbradb.pirwallet/umbra.app.MainActivity
```

The defaults are public Preprod servers, so a wallet syncs with no address typed. [docs/running.md](docs/running.md)
also covers the build's outputs, the default addresses and a server of one's own.

## Configuration

Settings are changed on the Config screen and kept in the app's shared preferences. The ones changed first:

| Setting | Default | What it does |
|---|---|---|
| UmbraDB server | `https://preprod-umbradb.zkdojo.com` | The private-sync server |
| Midnight Node RPC | `wss://preprod-rpc.zkdojo.com` | Where a transfer is checked and submitted |
| Prover | In this app | Where a transfer is proved: in the app, or at a proof server of one's own |
| Proving material | `https://srs.midnight.network/` | Where the prover's 12 public files are downloaded from |
| Network | Preprod | Preprod, Preview, Mainnet or Undeployed |
| Wallet's start date | Off | A first sync reads the files from that day on |
| Padding of the PIR calls | `pow2` | The count each PIR call is padded to with dummy requests |

Every setting: [docs/configuration.md](docs/configuration.md).

## UmbraDB server configuration

The UmbraDB server the app reads from needs these modules in its configuration:

| Module | Needed for |
|---|---|
| `mod-shielded` | Shielded tokens |
| `mod-dust` | Dust, and so the fee of any transfer |
| `core-ledger-parameters` | The ledger parameters |
| `mod-unshielded` | Unshielded tokens; optional |

A part whose module the server lacks shows as not served, and the rest still syncs.
[docs/server.md](docs/server.md) lists the routes and topics the app uses, and UmbraDB's
[reaching-a-server.md](https://github.com/midnightntwrk/umbradb/blob/main/docs/private-sync/reaching-a-server.md) says
how to run a server.

## How the privacy works

The wallet downloads the same public files as every wallet, finds its own coins on the device, and reads their records
through PIR calls: encrypted requests the server cannot read, padded with dummies.

- **The server learns** the address and times of the requests, the heights read, how much of each file the wallet
  already held, and the padded count of each PIR call.
- **The server does not learn** the wallet's keys, its shielded and Dust addresses, which coins are the wallet's, its
  shielded and Dust balances, or whom it pays.
- **Unshielded tokens are not read privately**: reading them names the wallet's unshielded address to the server, until
  the switch of the Wallet screen's Unshielded tokens section turns that off.

Each kind of request and what it reveals: [docs/privacy.md](docs/privacy.md).

## Sending

Send takes a token, an address and an amount. The review shows the coins the transfer spends, the change and the
proofs it takes on this device. Send now then builds the transfer with its fee in Dust, checks its root against the
node, proves it on the device or at the proof server Config names, asks the node's verdict and submits it. Each step,
an unshielded transfer, the proving material, and what leaves the device: [docs/sending.md](docs/sending.md).

## dApps

Config's last section lists the dApp addresses added there, and a tap opens one in a modal over the app, in the system
WebView. The page finds the wallet in `window.midnight`, as the DApp Connector API 4.1.0 describes it. The user
approves the connection and each transaction in the app, and a dApp's circuits are proved where Config's Prover says.
The methods, the limits and what ends a session: [docs/dapps.md](docs/dapps.md).

## How it is built

Two Gradle modules (Android Gradle plugin 8.7.3, Kotlin 2.0.21, compileSdk 35, minSdk 26, JDK 17). `wallet` is an
Android library: the bindings of the Rust library of
[universal-gpu-reinspire-client](https://github.com/midnight-experiments/universal-gpu-reinspire-client), UmbraDB's
private-sync client library in Kotlin, and the wallet. `app` is the Compose screens, the Keystore store and the dApp
modal. [docs/library.md](docs/library.md) describes each part and where its files are.

## Benchmarks

On an Apple M4 Max, the wallet on the Mac's JVM; no figure is from a phone.

| | |
|---|---|
| A first sync of a Preprod test wallet | 25 requests, 5 PIR calls, 7.40 MB down |
| A transfer's 4 proofs, with 4 threads | 4.26 s |
| The test transfer's 3 proofs at a proof server | 3.08 s |

Every figure, with its date and what it ran against: [docs/measured.md](docs/measured.md).

## Tests

```sh
./gradlew :wallet:testDebugUnitTest    # the library's tests, on the JVM
./gradlew :app:testDebugUnitTest       # the app's tests, on the JVM
scripts/test.sh                        # the library from a clean checkout, then its tests on a device or emulator
```

Scripts also compare the wallet with the iOS and web wallets against a real UmbraDB server.
[docs/tests.md](docs/tests.md) lists each kind of test, its command, and the stand-ins it uses.

## Known issues

- **Experimental**: tested on Preprod only, on the emulator and a Mac's JVM; not audited, not run on a phone.
- **The memory needed for a proof** is not measured on a phone.
- **Defects shared with the iOS wallet**: the port keeps the iOS wallet's behaviour, defects included.
- **No cross-origin isolation in the WebView**: a dApp that needs threads sharing memory in its page is not expected
  to work in the app.

The full list: [docs/known-issues.md](docs/known-issues.md).

## Related repositories

| Repository | What it holds |
|---|---|
| [universal-gpu-reinspire-client](https://github.com/midnight-experiments/universal-gpu-reinspire-client) | The Rust library this app links: the IPIR+SP client, the keys, the scan, the ledger's functions, the prover |
| [umbra-ios-client](https://github.com/midnight-experiments/umbra-ios-client) | The iOS wallet, whose sync, screens and transfer this app ports |
| [umbra-web-client](https://github.com/midnight-experiments/umbra-web-client) | The web wallet, which the iOS wallet ports |
| [umbradb](https://github.com/midnightntwrk/umbradb) | UmbraDB: the server, the private-sync documents and the test vectors |

## Licence

Licensed under either of Apache License, Version 2.0 ([`LICENSE-APACHE`](LICENSE-APACHE)) or MIT license
([`LICENSE-MIT`](LICENSE-MIT)) at your option.

`wallet/src/main/kotlin/umbra/client/` is derived from Apache-2.0 work (UmbraDB's private-sync client, through the iOS
wallet's Swift port) and is licensed under Apache-2.0 only. [`NOTICE`](NOTICE) names it and what else the repository
holds or links of others.

Unless you explicitly state otherwise, any contribution intentionally submitted for inclusion in this work by you, as
defined in the Apache-2.0 license, shall be dual licensed as above, without any additional terms or conditions.
