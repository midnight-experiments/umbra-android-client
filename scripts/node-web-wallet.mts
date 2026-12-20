// The web wallet's node client (`src/send/node.ts`) answering what `NodeTests` asks the Kotlin port
// (`wallet/src/test/kotlin/umbra/wallet/NodeTests.kt`), so the two can be compared: run in Node from the web wallet's
// clone, which is only read. Copied from the iOS wallet's scripts/ (umbra-ios-client 70365fb with the route names of
// UmbraDB 07fe26334), where it answers the Swift port the same questions.
//
//   cd <web wallet clone> && node --import tsx <this repository>/scripts/node-web-wallet.mts <web wallet clone> fixture \
//     --metadata <state_getMetadata's bytes> --transaction <a proved transaction> --out <fixture.json>
//   cd <web wallet clone> && node --import tsx <this repository>/scripts/node-web-wallet.mts <web wallet clone> live \
//     --stand-in ws://127.0.0.1:<port> --unreachable ws://127.0.0.1:<port> --transaction <a proved transaction> --out <json> \
//     [--preprod wss://preprod-rpc.zkdojo.com --server http://127.0.0.1:10540]
//
// - `fixture` (no network): the metadata read by `@polkadot-api/substrate-bindings` as `extrinsicFor` reads it (its
//   version, the Midnight pallet's and `send_mn_transaction`'s indexes, the extrinsic versions); the unsigned extrinsic
//   of the transaction (its length, first bytes and SHA-256); `nodeVerdict`'s words for a list of validation answers;
//   SCALE compact integers written by `scaleCompact` and read back by `decodeCompact`; `NodeRefusal`'s words. A node is
//   stood in for by an object whose `call` answers from the given metadata.
// - `live`: against the stand-in node (`scripts/stand-in-node.mjs`), one connection a mode: the genesis, the root at
//   the best height and at a height the node has not reached, the extrinsic, the verdict, the submission followed (to
//   the stand-in only, which takes nothing further); a connection the node closes; an address where nothing listens.
//   With `--preprod`, reads of the public node only: its chain's genesis, its Zswap root at the height of the local
//   server's latest `mod-shielded` manifest (compared with the manifest's root), and the extrinsic from its metadata.
//   Nothing is validated or submitted there.
// The transaction given is a made-up wallet's (public); nothing of a test wallet is used.

import { createHash } from "node:crypto";
import { readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { parseArgs } from "node:util";
import { pathToFileURL } from "node:url";

const [web, mode] = process.argv.slice(2);
if (web === undefined || (mode !== "fixture" && mode !== "live")) {
  process.stderr.write("usage: node-web-wallet.mts <web wallet clone> fixture|live …\n");
  process.exit(2);
}
const { values } = parseArgs({
  args: process.argv.slice(4),
  options: {
    metadata: { type: "string" },
    transaction: { type: "string" },
    out: { type: "string" },
    "stand-in": { type: "string" },
    unreachable: { type: "string" },
    preprod: { type: "string" },
    server: { type: "string" },
  },
});
const load = (path: string) => import(pathToFileURL(join(web, path)).href);
const node = await load("src/send/node.ts");
const { decAnyMetadata, unifyMetadata } = await load("node_modules/@polkadot-api/substrate-bindings/dist/index.js");
const { scaleCompact } = await load("src/keys.ts");
const { toHex, fromHex } = await load("src/lib/bytes.ts");
const { nodePlatform } = await load("src/platform/node.ts");
const sha256 = (bytes: Uint8Array): string => createHash("sha256").update(bytes).digest("hex");
const transaction = new Uint8Array(readFileSync(values.transaction!));
const describe = (e: unknown): string => (e instanceof Error ? e.message : String(e));
const extrinsicOf = (bytes: Uint8Array) => ({ bytes: bytes.length, head: toHex(bytes.subarray(0, 8)), sha256: sha256(bytes) });

if (mode === "fixture") {
  const metadataBytes = new Uint8Array(readFileSync(values.metadata!));
  const metadataHex = `0x${toHex(metadataBytes)}`;
  const decoded = decAnyMetadata(metadataBytes);
  const unified = unifyMetadata(decoded);
  const midnight = unified.pallets.find((p: any) => p.name === "Midnight");
  const calls = unified.lookup[midnight.calls.type].def;
  const call = calls.value.find((v: any) => v.name === "send_mn_transaction");
  /** A node stood in for: the metadata, a best block, and `answer` for a validation. */
  const standIn = (answer = "0x00") => ({
    call: async (method: string) => {
      if (method === "state_getMetadata") return metadataHex;
      if (method === "chain_getBlockHash") return `0x${"11".repeat(32)}`;
      if (method === "state_call") return answer;
      throw new Error(`not stood in for: ${method}`);
    },
  });
  const extrinsic: Uint8Array = await node.extrinsicFor(standIn(), transaction);
  const answers = ["0x00", "0x0000", "0x010000", "0x010001", "0x010004", "0x0100072a", "0x01000a", "0x010014", "0x010100", "0x010101", "0x010102ff", "0x010103", "0x01", "0x"];
  const verdicts = [];
  for (const answer of answers) verdicts.push({ answer, verdict: (await node.nodeVerdict(standIn(answer), transaction)) ?? null });
  const compacts = [0n, 1n, 63n, 64n, 16_383n, 16_384n, (1n << 30n) - 1n, 1n << 30n, (1n << 32n) - 1n, (1n << 64n) - 1n, (1n << 254n) + 12_345n].map((v) => {
    const bytes: Uint8Array = scaleCompact(v);
    return { value: v.toString(), compact: toHex(bytes), decoded: node.decodeCompact(bytes).toString() };
  });
  const refusals = [
    { method: "author_submitAndWatchExtrinsic", error: { code: 1010, message: "Invalid Transaction", data: "Transaction has a bad signature" } },
    { method: "state_call", error: { code: -32000, message: "Client error", data: { nested: [1, "two"] } } },
    { method: "chain_getHeader", error: { code: -32601 } },
  ].map((r) => ({ ...r, text: new node.NodeRefusal(r.method, r.error).message }));
  const fixture = {
    about: "The web wallet's node client (src/send/node.ts) on a recorded metadata and a made-up wallet's proved transaction, for NodeTests. Written by scripts/node-web-wallet.mts fixture.",
    metadata: { file: values.metadata!.split("/").pop(), bytes: metadataBytes.length, sha256: sha256(metadataBytes), version: unified.version, lookup: unified.lookup.length, pallets: unified.pallets.length, extrinsicVersions: unified.extrinsic.version },
    midnight: { pallet: midnight.index, call: call.index, fields: call.fields.length },
    transaction: { file: values.transaction!.split("/").pop(), bytes: transaction.length, sha256: sha256(transaction) },
    extrinsic: extrinsicOf(extrinsic),
    verdicts,
    compacts,
    refusals,
  };
  writeFileSync(values.out!, `${JSON.stringify(fixture, null, 1)}\n`);
  console.log(`wrote ${values.out}: metadata version ${unified.version}, Midnight pallet ${midnight.index}, send_mn_transaction ${call.index}, extrinsic ${extrinsic.length} bytes, ${verdicts.length} verdicts`);
  process.exit(0);
}

// ---- live ----

const platform = await nodePlatform();
const open = (url: string) => node.NodeConnection.open(platform.openSocket, url, 5_000);
const BEST = 1000;
const results: Record<string, unknown> = {};
for (const path of ["accept", "refuse", "custom", "unknown", "usurped", "retracted", "no-final", "early"]) {
  const url = `${values["stand-in"]}/${path}`;
  const r: Record<string, unknown> = {};
  const connection = await open(url);
  try {
    r.genesis = await node.genesisHash(connection);
    const root = await node.zswapRootAt(connection, BEST);
    r.root = root === null ? null : toHex(root);
    r.rootPastTheBest = await node.zswapRootAt(connection, BEST + 1000);
    r.extrinsic = extrinsicOf(await node.extrinsicFor(connection, transaction));
    r.verdict = (await node.nodeVerdict(connection, transaction)) ?? null;
    const statuses: string[] = [];
    try {
      const sent = await node.submitTransaction(connection, transaction, { now: () => performance.now(), onStatus: (s: string) => statuses.push(s), finalityMs: 1_500 });
      r.submission = { inBlock: sent.inBlock, finalized: sent.finalized, error: null };
    } catch (error) {
      r.submission = { inBlock: null, finalized: null, error: describe(error) };
    }
    r.statuses = statuses;
  } finally {
    connection.close();
  }
  results[path] = r;
}
// A connection the node closes when its first request arrives.
{
  const connection = await open(`${values["stand-in"]}/close`);
  try {
    await node.genesisHash(connection);
    results.close = { error: null };
  } catch (error) {
    results.close = { error: describe(error) };
  } finally {
    connection.close();
  }
}
// An address where nothing listens.
try {
  (await open(values.unreachable!)).close();
  results.unreachable = { error: null };
} catch (error) {
  results.unreachable = { error: describe(error) };
}
// The public node: reads only.
if (values.preprod !== undefined) {
  const manifest = await (await fetch(`${values.server}/shielded/manifest`)).json();
  const connection = await open(values.preprod);
  try {
    const root = await node.zswapRootAt(connection, manifest.height);
    results.preprod = {
      genesis: await node.genesisHash(connection),
      height: manifest.height,
      manifestGenesis: manifest.genesis,
      manifestRoot: manifest.paths.root,
      root: root === null ? null : toHex(root),
      extrinsic: extrinsicOf(await node.extrinsicFor(connection, transaction)),
    };
  } finally {
    connection.close();
  }
}
writeFileSync(values.out!, `${JSON.stringify({ about: "The web wallet's node client against the stand-in node (and the public node's reads)", transaction: { bytes: transaction.length, sha256: sha256(transaction) }, results }, null, 1)}\n`);
console.log(`wrote ${values.out}`);
for (const [k, v] of Object.entries(results)) console.log(`  ${k}: ${JSON.stringify(v).slice(0, 300)}`);
process.exit(0);
void fromHex;
