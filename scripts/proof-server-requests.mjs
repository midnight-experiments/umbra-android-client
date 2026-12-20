// The requests the web wallet sends a proof server for each bundled test transaction, made with the ledger package the
// web wallet proves with: the fixture `wallet/src/test/resources/fixtures/proof-server-requests.json`, which
// `ProofServerTests` holds the app's requests to.
//
// The web wallet proves a transfer at a proof server by handing `Transaction.prove` a provider whose `prove` posts
// `createProvingPayload(preimage, overwriteBindingInput, keyMaterial)` to the server's `/prove`, with no key material
// for the ledger's own circuits (`src/send/prove.ts`, `proofServer`; `proveAndBind`). This script runs the same walk
// with a provider that records each payload (its key location, the binding input it was given, its size and its
// SHA-256) and answers with an empty proof, and makes no request. The test transactions are public (made-up keys).
//
//   node scripts/proof-server-requests.mjs <@midnightntwrk/ledger-v9 package folder> [out.json]
//
// Without `out.json` the requests are printed.

import { createHash } from 'node:crypto';
import { readFileSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const [packageFolder, out] = process.argv.slice(2);
if (!packageFolder) {
  console.error('usage: node scripts/proof-server-requests.mjs <@midnightntwrk/ledger-v9 package folder> [out.json]');
  process.exit(2);
}
const version = JSON.parse(readFileSync(join(packageFolder, 'package.json'), 'utf8')).version;
const ledger = await import(pathToFileURL(join(packageFolder, 'midnight_ledger_wasm_v9_fs.js')).href);
const here = join(dirname(fileURLToPath(import.meta.url)), '..');
const sha256 = (bytes) => createHash('sha256').update(bytes).digest('hex');
// `midnight:proof-versioned:`, then version 1 and an empty proof: what the walk is answered with.
const emptyProof = Uint8Array.from(Buffer.from('6d69646e696768743a70726f6f662d76657273696f6e65643a0100', 'hex'));

const transactions = {};
for (const kind of ['zswap-transfer', 'dust-spend']) {
  const file = join(here, 'wallet/src/main/resources/umbra/wallet/TestTransactions', `${kind}.unproven.bin`);
  const bytes = new Uint8Array(readFileSync(file));
  const requests = [];
  const provider = {
    check: async () => {
      throw new Error('a check was asked for');
    },
    prove: async (preimage, keyLocation, overwriteBindingInput) => {
      const payload = ledger.createProvingPayload(preimage, overwriteBindingInput, undefined);
      requests.push({
        keyLocation,
        overwriteBindingInput: overwriteBindingInput === undefined ? null : overwriteBindingInput.toString(),
        bytes: payload.length,
        sha256: sha256(payload),
      });
      return emptyProof;
    },
    lookupKey: async () => undefined,
  };
  const transaction = ledger.Transaction.deserialize('signature', 'pre-proof', 'pre-binding', bytes);
  const proven = await transaction.prove(provider, ledger.CostModel.initialCostModel());
  proven.bind();
  transactions[kind] = { unproven: { bytes: bytes.length, sha256: sha256(bytes) }, requests };
}

const result = {
  madeWith: `@midnightntwrk/ledger-v9 ${version} in Node ${process.version}`,
  what: "the payload of each /prove request the web wallet's proofServer sends for the test transactions, in the order the ledger asks for them",
  transactions,
};
const text = `${JSON.stringify(result, null, 2)}\n`;
if (out) writeFileSync(out, text);
else process.stdout.write(text);
