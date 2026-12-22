// dApp transactions whose Dust registration lets this wallet's NIGHT pay their fee (spec 00105, Decisions 10 and 11),
// written as the fixture `wallet/src/test/resources/fixtures/dapp-allowance.json` that `DappAllowanceTests` and the
// app's `DappAllowanceUITests` read, with the web wallet's own outcome for each.
//
//   cd <web wallet clone> && node --import tsx <this repository>/scripts/dapp-allowance-web-wallet.mts <web wallet clone> \
//     <this repository>/wallet/src/test/resources/fixtures
//
// Made from the web wallet with spec 00105's Decisions 6 and 8 to 11 (its `draftBalance`, `sealBalance`, `checkHandBack`).
//
// The wallet is the transfer fixture's (`transfer-web-wallet.json`: its secret, network, ledger parameters and time),
// so the app's transfer fixture holds the same keys. On a blank ledger state of that network under those parameters,
// its Night key receives 5,000 NIGHT (the test-only reward, claimed) in a block 0.7 s past a second, an hour before the
// fixture's time; another key receives 5,000 NIGHT in the same block. An hour on, each case is the example counter's
// deploy (the web wallet's test verifier key) whose intent moves that NIGHT back to its owner and registers the owner's
// key for this wallet's Dust, with an allowance (`allowFeePayment`), signed by the owner, as a dApp hands it to a
// wallet, its proofs the ledger's mock proofs:
//
// - `covered`: this wallet's NIGHT, the allowance all the Dust it generated in that hour (whole seconds, rounded down),
//   more than the fee: the web wallet drafts it with no chain of its own, and it goes back checked against a state
//   holding that NIGHT at its block time; the check against a blank state refuses it.
// - `above`: the same, the allowance a speck more: refused at the draft, `InvalidRequest`, in the web wallet's words.
// - `foreign`: the other key's NIGHT, an allowance of 1 speck: refused at the draft, `InvalidRequest`.
// - `generating`: `covered`'s transaction with the row marked as generating Dust already: refused at the draft (it
//   generated 0).
//
// The ledger's randomness is a fixed stream, so the bytes are the same at every run. Nothing here is a real wallet's:
// the transfer fixture's phrase is made up and public. The web wallet's clone is only read.

import { createHash } from "node:crypto";
import { readFileSync, writeFileSync } from "node:fs";
import { spawnSync } from "node:child_process";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

const [WEB, OUT] = process.argv.slice(2);
if (WEB === undefined || OUT === undefined) throw new Error("usage: dapp-allowance-web-wallet.mts <web wallet clone> <fixtures folder>");

// ---- The ledger's randomness as a fixed stream (as the transfer fixture's script) ----

const sha256 = (...parts: Uint8Array[]): Uint8Array => {
  const h = createHash("sha256");
  for (const p of parts) h.update(p);
  return new Uint8Array(h.digest());
};
const label = (text: string): Uint8Array => sha256(new TextEncoder().encode(text));
let stream = { seed: new Uint8Array(32), counter: 0n, block: new Uint8Array(0), used: 0 };
const reseed = (seed: Uint8Array): void => {
  stream = { seed, counter: 0n, block: new Uint8Array(0), used: 0 };
};
Object.defineProperty(globalThis.crypto, "getRandomValues", {
  configurable: true,
  writable: true,
  value: <T extends ArrayBufferView | null>(buffer: T): T => {
    const bytes = new Uint8Array(buffer!.buffer, buffer!.byteOffset, buffer!.byteLength);
    for (let i = 0; i < bytes.length; i++) {
      if (stream.used === stream.block.length) {
        const counter = new Uint8Array(8);
        new DataView(counter.buffer).setBigUint64(0, stream.counter++, true);
        stream.block = sha256(stream.seed, counter);
        stream.used = 0;
      }
      bytes[i] = stream.block[stream.used++]!;
    }
    return buffer;
  },
});

// ---- The web wallet's code ----

const web = (path: string) => import(pathToFileURL(join(WEB, path)).href);
const { keysFromSecret } = await web("src/keys.ts");
const { nodePlatform } = await web("src/platform/node.ts");
const { draftBalance, sealBalance, checkHandBack } = await web("src/send/balance.ts");
const { toHex, fromHex } = await web("src/lib/bytes.ts");
const { prove, operation } = await web("test/ledger-world.ts");
const platform = await nodePlatform();
const { ledger: L, kernel } = platform;
// A copy of the clone (no `.git`) names its commit in WEB_COMMIT, and its changes in WEB_CHANGED=1.
const git = spawnSync("git", ["-C", WEB, "rev-parse", "--short", "HEAD"], { encoding: "utf8" });
const webCommit = git.status === 0 ? git.stdout.trim() : (process.env.WEB_COMMIT ?? "unknown");
const webChanged = git.status === 0 ? spawnSync("git", ["-C", WEB, "diff", "--quiet", "HEAD"]).status !== 0 : process.env.WEB_CHANGED === "1";
const webLedger = JSON.parse(readFileSync(join(WEB, "node_modules/@midnightntwrk/ledger-v9/package.json"), "utf8")).version;

// ---- The transfer fixture's wallet, network, parameters and time ----

const transfer = JSON.parse(readFileSync(join(OUT, "transfer-web-wallet.json"), "utf8"));
const NETWORK: string = transfer.network;
const NOW: number = transfer.now;
const keys = await keysFromSecret(L, kernel, transfer.secret);
const parameters = L.LedgerParameters.deserialize(fromHex(transfer.ledgerParameters));
const own = { tag: "schnorr", value: toHex(keys.unshieldedSigningKey) };
const ownVerifying = L.signatureVerifyingKey(own);
if (ownVerifying.value !== keys.unshieldedVerifyingKey) throw new Error("the Night key's verifying key is not the wallet's");

// ---- A blank ledger state of the network, and the NIGHT the two keys receive ----

reseed(label("umbra-android-client dApp allowance fixture: the world"));
let time = new Date((NOW - 3602) * 1000 + 700);
let state = L.LedgerState.blank(NETWORK);
state.parameters = parameters;
state = state.postBlockUpdate(time);

function apply(tx: any, strict: any): void {
  const seconds = BigInt(Math.floor(time.getTime() / 1000));
  const context = new L.TransactionContext(state, { secondsSinceEpoch: seconds, secondsSinceEpochErr: 0, parentBlockHash: "00".repeat(32), lastBlockTime: seconds - 6n });
  const [next, result] = state.apply(tx.wellFormed(state, strict, time), context);
  if (result.type !== "success") throw new Error(`the ledger did not apply the transaction: ${result.type} ${result.error ?? ""}`);
  state = next;
}

const NIGHT = 5_000_000_000n;

/** NIGHT given to `owner` in a block at `time`: as an input spends it, and the row the wallet's unshielded sync keeps. */
function receiveNight(owner: any, amount: bigint) {
  const address = L.addressFromKey(owner);
  const before = new Set([...state.utxo.filter(address)].map((u: any) => `${u.intentHash}/${u.outputNo}`));
  state = state.testingDistributeNight(address, amount, time);
  apply(L.Transaction.fromRewards(new L.ClaimRewardsTransaction("signature-erased", NETWORK, amount, owner, L.sampleIntentHash(), new L.SignatureErased())), new L.WellFormedStrictness());
  const made: any = [...state.utxo.filter(address)].find((u: any) => !before.has(`${u.intentHash}/${u.outputNo}`));
  return {
    spend: { value: made.value, owner, type: made.type, intentHash: made.intentHash, outputNo: made.outputNo },
    row: { intentHash: made.intentHash, outputNo: made.outputNo, tokenType: made.type, value: made.value, height: 7, txIndex: 0, blockTime: time.toISOString(), spentHeight: null, spentTxIndex: null },
  };
}

const ours = receiveNight(ownVerifying, NIGHT);
const foreignKey = L.sampleSigningKey();
const theirs = receiveNight(L.signatureVerifyingKey(foreignKey), NIGHT);
const received = time;
time = new Date(time.getTime() + 3600 * 1000);
state = state.postBlockUpdate(time);

/** The Dust `value` of NIGHT made at `made` generated by `at`, as the ledger counts it toward an allowance. */
function generated(value: bigint, made: Date, at: Date): bigint {
  const { nightDustRatio, generationDecayRate } = parameters.dust;
  const seconds = (d: Date) => BigInt(Math.floor(d.getTime() / 1000));
  const dt = seconds(at) - seconds(made);
  const dust = (dt < 0n ? 0n : dt) * value * generationDecayRate;
  const cap = value * nightDustRatio;
  return dust < cap ? dust : cap;
}

/**
 * The counter's deploy whose intent also moves `night` back to its owner and registers the owner's key for this
 * wallet's Dust with `allowance`, signed with `key`: proved with mock proofs, unbound, as a dApp hands it over.
 */
async function registeringDeploy(key: any, night: any, allowance: bigint, name: string): Promise<Uint8Array> {
  reseed(label(`umbra-android-client dApp allowance fixture: the deploy ${name}`));
  const contract = new L.ContractState();
  contract.setOperation("increment", operation());
  const deploy = new L.ContractDeploy(contract);
  const intent = L.Intent.new(new Date(time.getTime() + 3600 * 1000)).addDeploy(deploy);
  intent.guaranteedUnshieldedOffer = L.UnshieldedOffer.new([night], [{ value: night.value, owner: L.addressFromKey(night.owner), type: night.type }], []);
  const registration = (signature?: any) => new L.DustRegistration("signature", L.signatureVerifyingKey(key), keys.dustPublicKey, allowance, signature);
  intent.dustActions = new L.DustActions("signature", "pre-proof", time, [], [registration()]);
  const signature = new L.SignatureEnabled(L.signData(key, intent.signatureData(1)));
  intent.guaranteedUnshieldedOffer = intent.guaranteedUnshieldedOffer.addSignatures([signature]);
  intent.dustActions = new L.DustActions("signature", "pre-proof", time, [], [registration(signature)]);
  return (await prove(L.Transaction.fromParts(NETWORK, undefined, undefined, intent))).serialize();
}

const now = new Date(NOW * 1000);
const rowOf = (r: typeof ours.row, generating: boolean) => ({ ...r, registeredForDustGeneration: generating });

/** The web wallet's draft of `bytes`'s fee, with no chain of its own, counting `rows`; its refusal when it refuses. */
function webDraft(bytes: Uint8Array, rows: readonly unknown[], name: string) {
  reseed(label(`umbra-android-client dApp allowance fixture: the web wallet's draft ${name}`));
  try {
    const draft = draftBalance(L, keys, {
      network: NETWORK,
      bytes,
      chains: [],
      localFor: () => {
        throw new Error("no chain is offered");
      },
      parameters,
      graceSeconds: parameters.dust.dustGracePeriodSeconds,
      ttl: new Date(now.getTime() + 30 * 60 * 1000),
      now,
      outputs: rows,
    });
    return { draft };
  } catch (e: any) {
    if (e?.code === undefined) throw e;
    return { refused: { code: e.code as string, message: e.message as string } };
  }
}

const allowance = generated(NIGHT, received, time);
const coveredBytes = await registeringDeploy(own, ours.spend, allowance, "covered");
const covered = webDraft(coveredBytes, [rowOf(ours.row, false)], "covered");
if (covered.draft === undefined) throw new Error(`the web wallet refused the covered deploy: ${JSON.stringify(covered.refused)}`);
if (covered.draft.balancing !== undefined || covered.draft.carried !== covered.draft.fee) throw new Error("the covered deploy's fee is not carried whole");
reseed(label("umbra-android-client dApp allowance fixture: the web wallet's seal"));
const sealed = await sealBalance(L, covered.draft, undefined);
const check = (rows: readonly unknown[]) =>
  checkHandBack(L, sealed, { network: NETWORK, parameters, now, nightKey: keys.unshieldedVerifyingKey, outputs: rows }).then(
    () => undefined,
    (e: any) => String(e?.message ?? e),
  );
const checkedWithRow = await check([rowOf(ours.row, false)]);
if (checkedWithRow !== undefined) throw new Error(`the web wallet's check refused the covered deploy: ${checkedWithRow}`);
const checkedBlank = await check([]);
if (checkedBlank === undefined) throw new Error("the web wallet's check against a blank state took the covered deploy");

const aboveBytes = await registeringDeploy(own, ours.spend, allowance + 1n, "above");
const above = webDraft(aboveBytes, [rowOf(ours.row, false)], "above");
const foreignBytes = await registeringDeploy(foreignKey, theirs.spend, 1n, "foreign");
const foreign = webDraft(foreignBytes, [rowOf(ours.row, false)], "foreign");
const generating = webDraft(coveredBytes, [rowOf(ours.row, true)], "generating");
for (const [name, outcome] of [["above", above], ["foreign", foreign], ["generating", generating]] as const) {
  if (outcome.refused?.code !== "InvalidRequest") throw new Error(`the web wallet did not refuse ${name} InvalidRequest: ${JSON.stringify(outcome)}`);
}

const fixture = {
  about:
    "The example counter's deploy registering NIGHT for this wallet's Dust with a fee allowance (spec 00105, Decisions 10 and 11), " +
    "on a blank ledger state of the transfer fixture's network, parameters and time; the transfer fixture's wallet. " +
    "Written by scripts/dapp-allowance-web-wallet.mts; made-up keys, nothing secret.",
  madeWith: `the web wallet (umbra-web-client ${webCommit}${webChanged ? " with changes not committed" : ""}) with @midnightntwrk/ledger-v9 ${webLedger}`,
  network: NETWORK,
  now: NOW,
  nightKey: keys.unshieldedVerifyingKey,
  // The row of this wallet's NIGHT as the routes give it (`0x` hex), with no `registeredForDustGeneration`: each case says it.
  row: { ...ours.row, intentHash: `0x${ours.row.intentHash}`, tokenType: `0x${ours.row.tokenType}`, value: ours.row.value.toString() },
  generated: allowance.toString(),
  covered: {
    transaction: toHex(coveredBytes),
    allowance: allowance.toString(),
    web: { fee: covered.draft.fee.toString(), carried: covered.draft.carried.toString(), passes: covered.draft.passes, feeChains: [] },
    blankCheck: checkedBlank,
  },
  above: { transaction: toHex(aboveBytes), allowance: (allowance + 1n).toString(), web: above.refused },
  foreign: { transaction: toHex(foreignBytes), allowance: "1", web: foreign.refused },
  generating: { transaction: "covered", web: generating.refused },
};
writeFileSync(join(OUT, "dapp-allowance.json"), JSON.stringify(fixture, null, 2) + "\n");
console.log(
  `dapp-allowance.json: allowance ${allowance} specks (${NIGHT} STAR for ${Math.floor(time.getTime() / 1000) - Math.floor(received.getTime() / 1000)} s), ` +
    `fee ${covered.draft.fee} carried whole; above: ${above.refused?.message}; foreign: ${foreign.refused?.message}; generating: ${generating.refused?.message}`,
);
