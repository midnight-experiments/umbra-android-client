# Tests

Each kind of test, its command, the stand-ins it uses, and how a test wallet's words are passed.

The library's tests run on the JVM with `./gradlew :wallet:testDebugUnitTest`, over the Mac's build of the library;
`scripts/test.sh` builds the library from a clean checkout, runs those, and runs the tests on a device or emulator
against the Rust repository's test server. They check the Kotlin code against UmbraDB's vectors and against the iOS and
web wallets' own answers. The app's tests run on the JVM with `./gradlew :app:testDebugUnitTest`: the models', and the
screens' under Robolectric. Scripts compare the Android wallet's sync with the iOS wallet's against a real server,
request by request and coin by coin, also across a restart (`compare-ios.sh`); its node client with the web wallet's,
against a stand-in node and the public Preprod node (`compare-node.sh`); send malformed answers through a stand-in
server (`malformed-answers.sh`); and run the screen tests that need stand-ins of the UmbraDB server, the Midnight node
and the proving material's source (`app-stand-in-tests.sh`). Every stand-in listens on `127.0.0.1` only. No test types
a test wallet's words, except the Preprod run of the example dApp described below, which types them into the emulator
through `adb`: a live test reads them from an environment variable it is given the name of, and never prints them.

The dApp connection is tested in two places. `DappSessionTests`, under Robolectric, gives a session the messages a
WebView would, through made-up reply proxies: a frame, another origin, an earlier document's proxy, a call and an ask
whose document ended, a session ended; `DappProofServerTests` does the same on the transfer fixture with Config's
Prover at a stand-in proof server, which proves the example dApp counter's fee and circuit and answers its check, with
no material on the device; `DappCarriedFeeTests` does it with deploys whose own Dust pays part or all of their fee: the
approval's words, a fee balanced with nothing proved, and one drafted while the Dust's paths wait. `DappUITests`, instrumented tests on the emulator, open Android's copy of the
stand-in dApp page (`stand-in-dapp.mjs`) and the example dApp, served apart, in the modal, the page's lines read and
its buttons clicked through the WebView's JavaScript; `scripts/dapp-tests.sh` builds the app from clean, starts the
stand-in page, node and material on `127.0.0.1`, reverses their ports to the emulator (`adb reverse`), runs the tests and
removes the reverses. They start the app from nothing (its wallet, settings and material deleted on that emulator).

`BusyTests` has the stand-in server of `PathsWorld.kt` refuse PIR calls: `503 server-busy`, the same bytes sent again at
the same height until answered, or ended after 11 refusals with one error that names it; `503 height-busy`, the sync
moved to the latest height.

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
with `scripts/dapp-preprod-run.sh send PSS_MNEMONIC_A`, test wallet A's words in that variable of its environment (the
only one `send` takes), and with `OUT`, `MATERIAL` and `DAPP_EXAMPLE` set as the script's header says. It builds the
app from clean with the local Preprod UmbraDB and the Preprod node as its defaults, starts the emulator `umbra-00100`
(an AVD of its own, which must exist; not the quick start's `ps-api35`) with its data wiped (no other device may be
connected; every `adb` command goes to it), and types the words into Restore
wallet through `adb` (`scripts/type-words.sh`, from its standard input: never a command line on the Mac, a file or a
log, and on the emulator the argument of `input text` while it types; neither script runs under `bash -x`). It then runs `DappUITests#testExampleDappOnPreprod`, which checks the app's server and
node before any sheet and each sheet's lines before it approves it, and on any ending clears the app's data, uninstalls
it and wipes the emulator again, each step checked. `rehearse` runs the same steps with another wallet's words against
the stand-in node, which refuses every submission.
