# Benchmarks

Every figure, with its date and what it ran against.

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
