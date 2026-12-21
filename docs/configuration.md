# Configuration

Every setting of the Config screen, and Logout.

Config's settings are kept in the app's shared preferences; Save Changes applies them (with a wallet open, Save Changes
and Sync), and Restore Default Settings brings the defaults back. Nothing in them is secret.

| Setting | Default | What it does |
|---|---|---|
| UmbraDB server (base URL) | `https://preprod-umbradb.zkdojo.com` | The private-sync server. Test asks it, as typed, whether it answers |
| Midnight Node RPC | `wss://preprod-rpc.zkdojo.com` | Where a transfer's root is checked and the transfer submitted. Empty: nothing can be sent. Test as above |
| Prover | In this app | In this app, or External proof server: a transfer is proved at the server's base URL, given below it, with the requests the web wallet sends, and the app's memory check before a proof does not apply. The server is given the coins' secret keys and the Dust secret key: it should be the user's own, run without its verbose logging, which writes each request to its log. Plain `http://` only to a local address. Test asks its version and whether it takes jobs |
| Proving material (base URL) | `https://srs.midnight.network/` | Where the prover's 12 public files are downloaded from |
| Network | Preprod | Preprod, Preview, Mainnet or Undeployed: the addresses' prefix, and for Preprod the genesis it brings |
| Genesis expected | Preprod's | A manifest that names another genesis is refused. Empty takes the server's |
| Wallet's start date | Off | A first sync reads the files from that day (UTC) on. Off reads every file from its start |
| Padding of the PIR calls | `pow2` | To each table of a call, whose full count is 32 while the name has one table: `full` (always the full count), `pad8` (8, or the full count), `pad4` (4, 16, or the full count), `pow2` (the next power of two), `none` (the exact count) |
| Keep what is synced | On | The synced files kept on the device (never the key), so the next sync reads only what is new |
| Follow new heights | On | The server's WebSocket of new heights, while the app is in the foreground |
| Read what is found after N blocks | 0 | The delay before an update reads privately what it found; 0 reads it at once |

Whether the wallet reads its unshielded tokens is set on the Wallet screen, on by default, and saved with these
settings; Restore Default Settings and a move to another server leave it as it is, and Logout puts it back on. The scan
of the commitments file runs on the CPU's cores. The prover's thread count is set in Details, Prover. Logout, in Config
under the wallet's identifier, asks first, stops what runs, and deletes the wallet's key and everything synced for it;
the settings stay.
