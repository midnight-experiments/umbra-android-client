# umbra-android-client

UmbraDB PIR Wallet for Android: a wallet for Midnight that syncs its shielded tokens and Dust from an
[UmbraDB](https://github.com/midnightntwrk/umbradb) server by private information retrieval, and proves its transfers on
the device. It is the iOS wallet ([umbra-ios-client](https://github.com/midnight-experiments/umbra-ios-client) at
`70365fb`) ported to Kotlin and Jetpack Compose, over the same Rust library.

- **Private sync**: the wallet downloads the same public files as every wallet, finds its own coins on the device, and
  reads their records through padded PIR calls; the server never learns which coins are the wallet's.
- **Proofs made on the device**: a transfer is proved by the Midnight ledger's own prover inside the app; no secret key
  leaves the device. Config may instead name a proof server of the user's own, as the web wallet's Config does.
- **Experimental**: built and tested on Midnight's Preprod network, on the Android emulator and on a Mac's JVM; not run
  on a phone yet, not audited, not for real funds.

## What it does

| | |
|---|---|
| Create or restore | 24 new words shown once, or a wallet restored from its mnemonic (12 to 24 words) or a 32-byte Zswap seed in hex. The words are hidden as dots until the eye shows them, and are kept encrypted with a key of the Android Keystore only |
| Private sync | Shielded tokens and Dust synced from an UmbraDB server, every file read at one block height; new heights followed over the server's WebSocket |
| Unshielded tokens | NIGHT and other unshielded tokens, read by the wallet's unshielded address and followed over the same WebSocket. On from the first sync, until the switch of the Wallet screen's Unshielded tokens section turns it off: a read names that address to the server |
| Receive | The shielded, unshielded and Dust addresses, each with Copy |
| Send | A shielded token to a shielded address, typed or picked from the address book, or NIGHT or another unshielded token to an unshielded address while their reading is on; reviewed, proved on the device and submitted to a Midnight node |
| Details | Each sync phase by phase with every request the server received, the WebSocket, the scan, the ledger parameters, the transfers sent, the prover |
| Config | The servers, the network, the start date, the padding of the PIR calls, the following of new heights; Logout; the dApps' addresses |
| dApps | A dApp's page opened in the app, which reaches the wallet through the DApp Connector API 4.1.0: the connection and each transaction approved in the app, a dApp's fee paid in Dust and its circuits proved where Config's Prover says |

## Quick start

Needs JDK 17, the Android SDK with `platforms;android-35`, `build-tools;35.0.0`, `platform-tools` and the NDK
`27.2.12479018`, [rustup](https://rustup.rs) and [cargo-ndk](https://github.com/bbqsrc/cargo-ndk). On a Mac with
Homebrew:

```sh
brew install openjdk@17 && brew install --cask android-commandlinetools
yes | sdkmanager --licenses
sdkmanager "platform-tools" "platforms;android-35" "build-tools;35.0.0" "ndk;27.2.12479018" "emulator" \
  "system-images;android-35;google_apis;arm64-v8a"
cargo install cargo-ndk
avdmanager create avd -n ps-api35 -k "system-images;android-35;google_apis;arm64-v8a"
```

The Rust library is built from its own repository, cloned beside this one:

```sh
git clone https://github.com/midnight-experiments/universal-gpu-reinspire-client
git clone https://github.com/midnight-experiments/umbra-android-client
(cd universal-gpu-reinspire-client/mobile && rustup toolchain install)   # the toolchain and Android targets it names
cd umbra-android-client
scripts/build-library.sh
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

**The server's revision**: the app asks UmbraDB's routes and topics by area, as UmbraDB serves them from `07fe2633`
on: `/shielded/…`, `/dust/…`, `/unshielded/…`, `/chain/parameters`, and the topics `shielded.generations`,
`dust.generations` and `unshielded.changes`. A server that does not serve one of the three modules answers its routes
`404`: the app shows that part as not served and syncs the others. An earlier server, which named the routes by module
(`/mod-shielded/…`, `mod-shielded.generations`), answers every one of them `404`, so each part shows as not served and
nothing is synced from it.

A server of one's own is typed in Config, or set as a build's default (`UMBRA_DEFAULT_SERVER` and `UMBRA_DEFAULT_NODE`,
as Gradle properties or in the environment). Plain HTTP and WebSocket are allowed to local addresses only: loopback, the
emulator's host `10.0.2.2` (where the emulator reaches the computer it runs on), private and link-local networks, and
`.local` names. UmbraDB's
[reaching-a-server.md](https://github.com/midnightntwrk/umbradb/blob/main/docs/private-sync/reaching-a-server.md) says
how to run a server.

## How the privacy works

A sync reads every file at one block height T. The server answers three kinds of request:

- **Public files**, the same bytes for every wallet: the commitments and nullifier files, the Dust spend file, the
  first-coins map, the Merkle trees' group roots, the manifests. The wallet reads each from the bytes it already holds
  to the end, checks it against the server's `ETag` and the manifest, and scans it on the device: the scan of the
  commitments file with the wallet's key finds its coins, the nullifier file shows which are spent, the Dust spend file
  shows where each Dust chain goes. None of this sends anything of the wallet.
- **PIR calls** for the records the wallet needs (its coins, their Merkle paths, its Dust records): each call holds
  encrypted requests the server cannot read, the wallet's own padded with dummies to a count Config sets.
- **The WebSocket** of new heights, the same two topics for every wallet.

What the server learns from the private sync: the address and times of the requests, the heights read, how far into
each file the wallet already held (at a first sync with a start date, about that date), and how many requests each PIR
call carried (the padding hides the exact count, except with `none`). An update between syncs that finds nothing sends
no PIR call, so a call after an update shows that something was found; Config's delay moves that read later. What it
does not learn: the wallet's keys, its shielded and Dust addresses, which coins and records are the wallet's, its
shielded and Dust balances, and whom it pays. The unshielded tokens, read beside it, are another matter: the next
paragraph.

**Unshielded tokens are not read privately.** An unshielded address and its outputs are public on chain, and UmbraDB
serves them by address: `GET /unshielded/outputs?address=…`, `GET /unshielded/changes?address=…&since=…` and the topic
`unshielded.changes`, filtered by address, each name the wallet's unshielded address in the clear. The wallet reads
them from its first sync, until the switch of the Wallet screen's Unshielded tokens section turns that off. While it is
on, the server learns the wallet's unshielded address in the clear, and with it that the device at this network
address, making these private-sync requests at these times, holds that address and its public outputs. It learns
nothing more of the shielded tokens or the Dust: none of them is in those requests. A wallet created or restored names
its unshielded address at its first sync, before the switch can be reached. Turned off, the wallet asks nothing about
the address from then on, and no request names any address of the wallet; the server keeps what it learned. The switch
stays as it is set over Restore Default Settings and a move to another server at Save Changes; Logout puts it back on,
so the next wallet opened reads its unshielded tokens from its first sync.

The wallet's secret (its mnemonic or Zswap seed) is kept in one file of the app's no-backup folder, encrypted with an
AES-256 key that the device's Android Keystore holds and never gives out, usable only while the device is unlocked
(Android 9 and later); the app allows no backup. What a sync reads is public chain data, kept in the no-backup folder
too. Logout deletes the key, the file and what was synced; uninstalling the app deletes them with it. While a new
wallet's words show, or Restore's field holds words, the window is marked secure: no screenshot, recording or recent
apps' thumbnail of it. The recent apps' screenshot is off on Android 13 and later, and while the app is not in the
foreground a plain cover hides the screen.

UmbraDB's [private-sync documents](https://github.com/midnightntwrk/umbradb/blob/main/docs/private-sync/README.md)
describe the files, the calls and what each one reveals.

## Configuration

Config's settings are kept in the app's shared preferences; Save Changes applies them (with a wallet open, Save Changes
and Sync), and Restore Default Settings brings the defaults back. Nothing in them is secret.

| Setting | Default | What it does |
|---|---|---|
| UmbraDB server (base URL) | `https://preprod-umbradb.zkdojo.com` | The private-sync server. Test asks it, as typed, whether it answers |
| Midnight Node RPC | `wss://preprod-rpc.zkdojo.com` | Where a transfer's root is checked and the transfer submitted. Empty: nothing can be sent. Test as above |
| Prover | In this app | In this app, or External proof server: a transfer is proved at the server's base URL, given below it, with the requests the web wallet sends, and the app's memory check before a proof does not apply. The server is given the coins' secret keys and the Dust secret key: it should be the user's own, run without its verbose logging, which writes each request to its log. Plain `http://` only to a local address. Test asks its version and whether it takes jobs |
| Proving material (base URL) | `https://srs.midnight.network/` | Where the prover's 12 public files are downloaded from |
| Network | Preprod | Preprod, Preview, Mainnet or Undeployed: the addresses' prefix, and the genesis it brings |
| Genesis expected | Preprod's | A manifest that names another genesis is refused. Empty takes the server's |
| Wallet's start date | Off | A first sync reads the files from that day (UTC) on. Off reads every file from its start |
| Padding of the PIR calls | `pow2` | `full` (always 32 requests), `pad8` (8 or 32), `pad4` (4, 16 or 32), `pow2` (the next power of two), `none` (the exact count) |
| Keep what is synced | On | The synced files kept on the device (never the key), so the next sync reads only what is new |
| Follow new heights | On | The server's WebSocket of new heights, while the app is in the foreground |
| Read what is found after N blocks | 0 | The delay before an update reads privately what it found; 0 reads it at once |

Whether the wallet reads its unshielded tokens is set on the Wallet screen, on by default, and saved with these
settings; Restore Default Settings and a move to another server leave it as it is, and Logout puts it back on. The scan
of the commitments file runs on the CPU's cores. The prover's thread count is set in Details, Prover. Logout, in Config
under the wallet's identifier, asks first, stops what runs, and deletes the wallet's key and everything synced for it;
the settings stay.

## How it is built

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

## Sending and proving

Send takes a shielded token, an address (typed, pasted or picked from the address book) and an amount (a dot or a
comma as its decimal separator). Opening Send starts a sync, and Review waits for it; the review shows the coins the
transfer spends, the change, the root it states, and the proofs it takes on this device. **Send now** then runs:

1. **Sync**, only when the last sync is more than 3 minutes old;
2. **Build**: the coins and their Merkle paths, the payment and the change, the fee in Dust from the most valuable
   Dust chain that can pay now, as an unproved transaction;
3. **Root against the node**: the node's genesis is the wallet's, and its Zswap root at the last sync's block is the one
   the coins' paths lead to;
4. **Prove**, on the device, or at the proof server Config names: one proof a coin spent, one a new coin, one for the
   Dust spend;
5. **Node's verdict**, asked without submitting;
6. **Submit**, followed into a block and to finality.

Each step shows its state and its time. A node that does not answer within 20 seconds fails its step. A root that
expired is said, and the transfer is synced, built and proved again, twice at most. A proof cannot be stopped: Cancel
discards its result. The transfer's record is kept from before the transaction goes to the node, so the app ended while
it waits still holds it; the coins spent show "sent, not seen yet" until a sync sees them spent, and the record stays in
Details, Transfers sent.

**An unshielded transfer** (NIGHT or another unshielded token, offered while the Wallet screen's switch has the wallet
read them; Send never turns it on) goes to an unshielded address, with no address book. It spends the outputs no
transfer sent is spending, the smallest that holds the amount or else the largest first, each signed with the wallet's
unshielded key, in the app: the key stays in the Rust library. Three steps differ: **Chain against the node** compares
the genesis alone, since no shielded path is involved; **Prove** makes one proof, the Dust spend's, on the device or at
the proof server Config names, which is then given the Dust secret key and not the unshielded key; **Check**, after it,
is the ledger's check of the finished transaction (the Rust library's `checkWellFormed`, as the web wallet checks it),
on the device, before the node is asked. A NIGHT transfer of several outputs that costs more to dismiss than the ledger
allows is refused earlier, by the draft at Build, before any proof: under Preprod's parameters a transfer can spend one
output with change, or two without. The outcome gives the draft's reason, which says what one transfer can send, and
nothing is proved or submitted; the Check stays as the last guard. The record is kept as a shielded transfer's, from
before the transaction goes to the node, with its kind and the outputs it spends. The outputs spent show "sent, not seen
yet" until a read of the unshielded routes sees them spent, or finds them unspent past the transfer's limit.

**The proving material** is 12 public files (29.9 MB): the Zswap spend and output circuits, the Dust spend circuit and
their parameters. The review downloads them once from Config's source, each checked against the SHA-256 the ledger
expects; they stay in the no-backup folder, and Logout leaves them. Before a proof the app checks the memory Android
reports as available and refuses below 798 MiB, the app's peak while proving on the emulator. A proof under way when the
app leaves the foreground goes on for as long as Android keeps the process; if the system ends it, the proof is lost and
nothing was submitted.

**At a proof server** (Config's Prover set to External proof server): the app sends one `POST <base>/prove` a proof,
`application/octet-stream`, all at once, with the body the web wallet's ledger package makes for that proof
(`createProvingPayload`: the proof's input, no key material, the Dust spend's binding input), and binds the proofs the
server answers into the transaction, as the prover in the app does. No proving material is needed, and the memory
check does not apply. Each request is sent once: no redirect is followed and nothing is sent again, and plain `http://`
(to a local address only) goes through no proxy. A refusal names the circuit, the status and the server's text when it
is text (an answer that is not text is named by its size); an answer over 1 MiB is refused; Cancel ends the requests at
once. The proofs are verified by the node, at its verdict before the submission, as those made in the app. Each
proof's input holds the secret keys of the coins it spends, or the Dust secret key: the server must be the user's own,
and run without its verbose logging (`--verbose`, `MIDNIGHT_PROOF_SERVER_VERBOSE`), which writes each request in hex to
its log.

**What leaves the device**: to the node, its genesis and root questions and the proved transaction (for its verdict,
then the submission); to the material's source, the requests for its 12 files; to the UmbraDB server, the sync's
requests; with a proof server set, to that server, the proofs' inputs. The unproved transaction holds the secret keys
the proofs need: it is never written or sent, the proofs' inputs made from it go to the proof server Config names
alone, and it is cleared when the proof ends.

## dApps

Config's last section, dApps, lists the dApp addresses added there: an `https` address, or plain `http` for an address
of this device or the local network. A tap opens one in a modal over the app, the page in the system WebView over the
whole screen and a bar at the bottom with its address and Close. The page finds the wallet in `window.midnight` under
the wallet's own key, as the DApp Connector API 4.1.0 describes it, with the iOS and web wallets' methods, refusals and
approvals:

- `connect` and each transaction ask for the user's approval, in the app, one at a time, naming the page's origin; a
  refusal answers `Rejected`;
- `makeTransfer` and `balanceUnsealedTransaction` hand a transaction back unsubmitted, its fee paid in Dust from the
  wallet and proved where Config's Prover says; the coins or the Dust chain it spends are held until a sync sees them
  spent or the chain stops taking it;
- `submitTransaction` sends bytes this connection was handed without a second approval, and asks before any other;
- a dApp's circuits are checked and proved from the page's own key material, never the wallet's own circuits, within
  2^15 rows, ZKIR 4 MiB, prover key 32 MiB, verifier key 1 MiB, proof input 16 MiB, 64 MiB of key material per page
  and 4 circuits at a time;
- with Config's Prover at a proof server, a dApp's fee, its transfer and its circuits are proved there and its checks
  made there (`/check`), the page's key material sent in the requests, and the app reads no proving material and
  fetches no circuit's parameters;
- `getUnshieldedBalances`, `getTxHistory`, `signData`, `balanceSealedTransaction` and `makeIntent` are refused as not
  implemented.

The bridge is `androidx.webkit`'s: a script added at every document's start gives the entry to the top frame only, and
a message listener takes the page's calls, each with an id, answered through the document's reply proxy; the app asks
the page for a circuit's key material the same way. A call from a frame, from another origin, through an earlier
document's proxy, or after the session ended is refused. A navigation of the main frame ends the page's calls,
approvals and connection; Close, Back (unless an approval shows), a logout, another wallet, network or server end the
session; when the WebView's renderer ends, a new WebView loads the dApp's address and the page connects again. A turn
of the screen, a keyboard or night mode keeps the page and its session. Plain `http` to an address that is not local is
refused, for a page and for each resource it loads, by the rule the dApps' list takes an address with (a `.localhost`
name is local here, unlike for the app's own requests). The page keeps its storage in the WebView's default profile, across
launches and logouts. A device whose system WebView lacks the script at a document's start or the message listener
opens no dApp, and the dApps screen says so.

## Measured

On an Apple M4 Max, the wallet on the Mac's JVM over the Mac's build of the Rust library; no figure is from a phone.

- **A first sync** of the Preprod test wallet A: 25 requests, 5 PIR calls, 4.74 MB up, 7.40 MB down, the same requests
  as the iOS wallet's at the same height; after a restart, 18 requests from the stored state (2026-12-19, against a
  local server).
- **A transfer built and proved, not submitted**: 1 base unit from test wallet A to itself, 4 proofs in 4.26 s on 4
  threads, and the Preprod node's verdict that it would take it (2026-12-19).
- **The test transactions at a proof server** (`midnightntwrk/proof-server:9.0.2` on the same Mac): the Zswap
  transfer's 3 proofs in 3.08 s, sent at once, and the Dust spend's in 0.38 s; the ledger crate verifies both proved
  transactions (2026-12-20).
- **The IPIR+SP round trip** on the emulator (API 35, arm64-v8a), against the native test server:
  [platform-results-2026-11-25.md](https://github.com/midnight-experiments/universal-gpu-reinspire-client/blob/main/docs/platform-results-2026-11-25.md).

## Tests

The library's tests run on the JVM with `./gradlew :wallet:testDebugUnitTest`, over the Mac's build of the library;
`scripts/test.sh` builds the library from a clean checkout, runs those, and runs the tests on a device or emulator
against the Rust repository's test server. They check the Kotlin code against UmbraDB's vectors and against the iOS and
web wallets' own answers. The app's tests run on the JVM with `./gradlew :app:testDebugUnitTest`: the models', and the
screens' under Robolectric. Scripts compare the Android wallet's sync with the iOS wallet's against a real server,
request by request and coin by coin, also across a restart (`compare-ios.sh`); its node client with the web wallet's,
against a stand-in node and the public Preprod node (`compare-node.sh`); send malformed answers through a stand-in
server (`malformed-answers.sh`); and run the screen tests that need stand-ins of the UmbraDB server, the Midnight node
and the proving material's source (`app-stand-in-tests.sh`). Every stand-in listens on `127.0.0.1` only. No test types
a test wallet's words: a live test reads them from an environment variable it is given the name of, and never prints
them.

The dApp connection is tested in two places. `DappSessionTests`, under Robolectric, gives a session the messages a
WebView would, through made-up reply proxies: a frame, another origin, an earlier document's proxy, a call and an ask
whose document ended, a session ended; `DappProofServerTests` does the same on the transfer fixture with Config's
Prover at a stand-in proof server, which proves the example dApp counter's fee and circuit and answers its check, with
no material on the device. `DappUITests`, instrumented tests on the emulator, open Android's copy of the
stand-in dApp page (`stand-in-dapp.mjs`) and the example dApp, served apart, in the modal, the page's lines read and
its buttons clicked through the WebView's JavaScript; `scripts/dapp-tests.sh` builds the app from clean, starts the
stand-in page, node and material on `127.0.0.1`, reverses their ports to the emulator (`adb reverse`), runs the tests and
removes the reverses. They start the app from nothing (its wallet, settings and material deleted on that emulator).

`ProofServerTests` holds the requests to a stand-in proof server to the web wallet's, body by body
(`proof-server-requests.mjs` makes them with the web wallet's ledger package), and `ProofServerDappTests` a dApp
circuit's `/check` and `/prove` with the example dApp counter's bodies; `ProofServerLiveTests` proves the test
transactions at a real proof server when `UMBRA_PROOF_SERVER` names one, and `verify-proved.mjs` and the Rust
library's `tests/prove_server.rs` verify what it proved. The spec's SC-005, one shielded transfer from the library on
the Mac's JVM, runs in two steps: `scripts/sc005.sh`, without the words, compiles the program (Gradle with no daemon)
and writes the JVM's arguments to `wallet/build/sc005.args`; then that JVM alone runs it, with the words in its
environment, under the variable its `--env` names. Without `--submit` it stops before the submission, every connection
to the node refusing a submission's method; `--submit` with a `--record` file that does not exist yet submits once.

Spec 00104's SC-005, the example dApp's counter deployed and called on Preprod through the app on the emulator, runs
with `scripts/dapp-preprod-run.sh send <variable>`, the test wallet's words in that variable of its environment. It
builds the app from clean with the local Preprod UmbraDB and the Preprod node as its defaults, starts the emulator with
its data wiped (no other device may be connected; every `adb` command goes to it), and types the words into Restore
wallet through `adb` (`scripts/type-words.sh`, from its standard input: never a command line on the Mac, a file or a
log, and on the emulator the argument of `input text` while it types; neither script runs under `bash -x`). It then runs `DappUITests#testExampleDappOnPreprod`, which checks the app's server and
node before any sheet and each sheet's lines before it approves it, and on any ending clears the app's data, uninstalls
it and wipes the emulator again, each step checked. `rehearse` runs the same steps with another wallet's words against
the stand-in node, which refuses every submission.

## Known issues

- **Experimental**: tested on Preprod only, on the emulator and a Mac's JVM; not audited, not run on a phone.
- **The memory needed for a proof** is not measured on a phone; the check before a proof uses the emulator's 798 MiB.
- **Defects shared with the iOS wallet**: the port keeps the iOS wallet's behaviour, defects included. Among them:
  secrets that cross the Rust boundary (a transfer's unproved transaction, the words, and on Android the proof
  server's request bodies) are left in freed native buffers uncleared, and the bodies in OkHttp's buffers too; a WebSocket frame's height counts as seen before the frame is accepted, so a server can shorten the delay
  before a private read; a coin is taken in before its path's root check; a process ended between two of a sync's
  writes can leave a spent coin unspent after the restart; Cancel pressed while a transfer waits for the wallet's turn
  does not stop its submission.
- **No cross-origin isolation in the WebView**: Android's WebView gives a page neither `crossOriginIsolated` nor
  `SharedArrayBuffer`, even when it is served with the headers that isolate it in a browser. A dApp that needs threads
  sharing memory in its page is not expected to work in the app; the example dApp needs neither.
- **A dApp page's WebSocket connections** are not seen by `shouldInterceptRequest`: a plain `ws://` connection to an
  address that is not local is not refused, where a page or a resource over plain `http` is.
- **A redirect of a dApp page's resource** is not seen by `shouldInterceptRequest` either: a resource asked of a local
  address over plain `http` that redirects to plain `http` at an address that is not local is loaded from there.
- **A dApp's key material crosses the bridge as text**: a 32 MiB prover key as base64 inside JSON (about 43 MiB, 542 ms
  on the emulator), held a few times over in the app's memory while it is read. An `ArrayBuffer` message crossed the
  same 32 MiB in 26 to 44 ms on the emulator.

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
