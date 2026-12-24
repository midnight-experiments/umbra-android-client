# How the privacy works

Each kind of request a sync sends, what the server learns from it, how the unshielded tokens differ, and where the
wallet's secret and its synced data are kept.

A sync reads every file at one block height T. The server answers three kinds of request:

- **Public files**, the same bytes for every wallet: the commitments and nullifier files, the Dust spend file, the
  first-coins map, the Merkle trees' group roots, the manifests. The wallet reads each from the bytes it already holds
  to the end, checks it against the server's `ETag` and the manifest, and scans it on the device: the scan of the
  commitments file with the wallet's key finds its coins, the nullifier file shows which are spent, the Dust spend file
  shows where each Dust chain goes. None of this sends anything of the wallet.
- **PIR calls** for the records the wallet needs (its coins, their Merkle paths, its Dust records): each call holds
  encrypted requests the server cannot read, the wallet's own padded with dummies to a count Config sets. A call the
  server is too busy to answer (`503 server-busy`) is sent again with the same bytes, which tells it nothing more.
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
nothing more of the shielded tokens or the Dust: none of them is in those requests. A wallet created, or restored from
its words, names its unshielded address at its first sync, before the switch can be reached; one restored from a Zswap
seed has no unshielded address. Turned off, the wallet asks nothing about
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
