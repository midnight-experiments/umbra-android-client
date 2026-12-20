// A verifier that is not the prover, for the bundled test transactions proved elsewhere (`ProofServerLiveTests` writes
// them at a proof server): the ledger package @midnightntwrk/ledger-v9 in this Node process deserializes each proved
// transaction, checks it is well formed against the test transaction's own synthetic ledger state (balancing enforced
// for the Dust spend only) at the time the state was made for, and applies it. The package's WebAssembly verifies Zswap
// proofs, not a Dust spend's proof: a Dust spend passes on its form, its binding and its balance alone.
//
// Each transaction is checked again with one byte changed at up to 16 places spread over it, the middle one included
// (inside a proof for the Zswap transfer, whose proofs are most of its bytes): for the Zswap transfer every changed copy
// must be refused; for the Dust spend, whose proof this package does not verify, the refusals are only counted (the
// Rust library's `tests/prove_server.rs` verifies it natively).
//
//   node scripts/verify-proved.mjs <@midnightntwrk/ledger-v9 package folder> <folder of the test transactions' states
//     and transactions.json> <kind>.proved.bin [...]
//
// The test transactions and their states are public (made-up keys).

import { readFileSync } from 'node:fs';
import { basename, join } from 'node:path';
import { pathToFileURL } from 'node:url';

const [packageFolder, transactions, ...files] = process.argv.slice(2);
if (!packageFolder || !transactions || files.length === 0) {
  console.error('usage: node scripts/verify-proved.mjs <ledger-v9 package folder> <transactions folder> <kind>.proved.bin [...]');
  process.exit(2);
}
const version = JSON.parse(readFileSync(join(packageFolder, 'package.json'), 'utf8')).version;
const ledger = await import(pathToFileURL(join(packageFolder, 'midnight_ledger_wasm_v9_fs.js')).href);
const meta = JSON.parse(readFileSync(join(transactions, 'transactions.json'), 'utf8')).transactions;

/** The package's verdict: accepted (well formed and applied), or where it refused. */
function verdict(kind, bytes) {
  const m = meta[kind];
  let tx;
  try {
    tx = ledger.Transaction.deserialize('signature', 'proof', 'binding', bytes);
  } catch (e) {
    return { accepted: false, at: 'deserialize' };
  }
  const state = ledger.LedgerState.deserialize(new Uint8Array(readFileSync(join(transactions, m.files.state.file))));
  const tblock = new Date(m.verifyAt);
  const strictness = new ledger.WellFormedStrictness();
  strictness.enforceBalancing = kind === 'dust-spend';
  let verified;
  try {
    verified = tx.wellFormed(state, strictness, tblock);
  } catch (e) {
    return { accepted: false, at: 'wellFormed', error: String(e).slice(0, 160) };
  }
  const s = BigInt(Math.floor(tblock.getTime() / 1000));
  const [, result] = state.apply(
    verified,
    new ledger.TransactionContext(state, { secondsSinceEpoch: s, secondsSinceEpochErr: 0, parentBlockHash: '00'.repeat(32), lastBlockTime: s - 6n }),
  );
  return result.type === 'success' ? { accepted: true } : { accepted: false, at: 'apply', error: `${result.type}` };
}

let failed = false;
for (const file of files) {
  const name = basename(file);
  const kind = name.includes('zswap-transfer') ? 'zswap-transfer' : name.includes('dust-spend') ? 'dust-spend' : null;
  if (!kind) throw new Error(`${name}: not a test transaction's name`);
  const bytes = new Uint8Array(readFileSync(file));
  const v = verdict(kind, bytes);
  // One byte changed at 16 places, the middle among them.
  const places = [...new Set([Math.floor(bytes.length / 2), ...Array.from({ length: 15 }, (_, i) => Math.floor(((i + 0.5) * bytes.length) / 15))])];
  let refused = 0;
  let middleRefused = false;
  for (const at of places) {
    const copy = bytes.slice();
    copy[at] ^= 0x01;
    const c = verdict(kind, copy);
    if (!c.accepted) refused += 1;
    if (at === Math.floor(bytes.length / 2)) middleRefused = !c.accepted;
  }
  const ok = v.accepted && (kind === 'dust-spend' || (middleRefused && refused === places.length));
  if (!ok) failed = true;
  console.log(
    `VERIFY ${name} (${bytes.length} bytes) with @midnightntwrk/ledger-v9 ${version}: ${v.accepted ? 'well formed and applied' : `refused at ${v.at}${v.error ? `: ${v.error}` : ''}`}` +
      `${kind === 'dust-spend' ? ' (its Dust proof not verified by this package)' : ' (its Zswap proofs verified)'}; ` +
      `changed copies refused: ${refused} of ${places.length}, the middle one ${middleRefused ? 'refused' : 'ACCEPTED'}`,
  );
}
process.exit(failed ? 1 : 0);
