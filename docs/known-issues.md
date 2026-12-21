# Known issues

What is missing, untested, or tested in one place only.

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
