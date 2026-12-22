# Sending and proving

A transfer step by step, an unshielded transfer, the proving material, a proof server, and what leaves the device.

Send takes a shielded token, an address (typed, pasted or picked from the address book) and an amount (a dot or a
comma as its decimal separator). Opening Send starts a sync, and Review waits for it; the review shows the coins the
transfer spends, the change, the root it states, and the proofs it takes on this device. **Send now** then runs:

1. **Sync**, only when the last sync is more than 3 minutes old;
2. **Paths**, only when a coin or a Dust chain the transfer uses has no path at the last sync's height: up to 3 syncs
   for those paths, then a refusal that names what could not be synced;
3. **Build**: the coins and their Merkle paths, the payment and the change, the fee in Dust from the chains that can
   pay now, taken as midnight-wallet takes them (the smallest worth more than 0 first), as an unproved transaction;
4. **Root against the node**: the node's genesis is the wallet's, and its Zswap root at the last sync's block is the one
   the coins' paths lead to;
5. **Prove**, on the device, or at the proof server Config names: one proof a coin spent, one a new coin, one a Dust
   spend;
6. **Node's verdict**, asked without submitting;
7. **Submit**, followed into a block and to finality.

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
