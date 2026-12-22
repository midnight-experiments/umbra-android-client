# dApps

A dApp's page opened in the app: how it reaches the wallet, what is approved, the limits, and what ends a session.

Config's last section, dApps, lists the dApp addresses added there: an `https` address, or plain `http` for an address
of this device or the local network. A tap opens one in a modal over the app, the page in the system WebView over the
whole screen and a bar at the bottom with its address and Close. The page finds the wallet in `window.midnight` under
the wallet's own key, as the DApp Connector API 4.1.0 describes it, with the iOS and web wallets' methods, refusals and
approvals:

- `connect` and each transaction ask for the user's approval, in the app, one at a time, naming the page's origin; a
  refusal answers `Rejected`;
- `makeTransfer` and `balanceUnsealedTransaction` hand a transaction back unsubmitted, its fee paid in Dust from the
  wallet and proved where Config's Prover says (nothing to prove when the Dust the transaction carries pays the whole
  fee); the coins or the Dust chains it spends are held until a sync sees them spent or the chain stops taking it;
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
