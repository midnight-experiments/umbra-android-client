#!/usr/bin/env node
// Compares two readings of one wallet, `{ view, reports }` as the iOS wallet's `umbra-sync --out` and the Android
// wallet's command-line sync (`scripts/umbra-sync.sh --out`) write them: the two must be at the same height, and then
// every coin (each field of `CoinView`: position, commitment, nullifier, type, nonce, value, spent, where spent, found
// at, path height, …), the balances, the counts, the tables, what is held and the ledger parameters must be equal; the
// Dust part at the same height, every chain (each field of `ChainView`: index, positions, steps, status, Night value
// and spent time, the last coin's fields and commitment, path heights) and the candidates pending, and, when both are
// valued at the same time (`--at`), the balance and each chain's value; and, for each sync, the requests the server
// received, phase by phase: the same phases, in the same order within each half (the shielded and Dust halves run at
// the same time, so the order between them is not compared; a phase that comes twice is paired by its turn), and in
// each the same requests (method, route, status, bytes up, bytes down) in any order, and the two modules' summaries;
// and, when either reading has an unshielded part (`--unshielded`), the same unshielded height, then the same address,
// rows and balances. Times are not compared. Node 18 or later, no dependency.
//
//   node scripts/compare-readings.mjs [--view-only] <ios.json> <android.json> [<server log> <requests of the first>]
//
// --view-only compares the readings alone (a wallet's incremental sync with another's first sync, say).
//
// With the stand-in server's log (scripts/stand-in-server.mjs), whose first lines are the first reading's requests and
// the rest the second's, the requests the server received are compared too: method, route, range, `If-Match`, status
// and bytes, in any order.
//
// Before comparing, each reading is checked alone: a shielded height, every unspent coin's path at that height, and
// every sync passed (no report with an error); a reading short of one is NOT COMPARED, since two readings that both
// lack it would still be equal.
//
// Prints what was compared; exits 1 with every difference listed.
//
// Adapted from the iOS wallet's scripts/compare-web-wallet.mjs (umbra-ios-client 70365fb), which compares the iOS
// reading with the web wallet's; the valuation of one wallet's Dust at the other's time is left out, since both
// readings take the time they are valued at (`--at`).

import { readFileSync } from "node:fs";

const flags = { "--view-only": false };
const positional = [];
for (let i = 2; i < process.argv.length; i++) {
  const a = process.argv[i];
  if (a === "--view-only") flags[a] = true;
  else positional.push(a);
}
const viewOnly = flags["--view-only"];
const [swiftPath, webPath, serverLog, swiftCount] = positional;
if (swiftPath === undefined || webPath === undefined) {
  process.stderr.write("usage: compare-readings.mjs [--view-only] <ios.json> <android.json> [<server log> <requests of the first>]\n");
  process.exit(2);
}
const swift = JSON.parse(readFileSync(swiftPath, "utf8"));
const web = JSON.parse(readFileSync(webPath, "utf8"));
const differences = [];
const same = (a, b) => JSON.stringify(canonical(a)) === JSON.stringify(canonical(b));
function canonical(value) {
  if (Array.isArray(value)) return value.map(canonical);
  if (value !== null && typeof value === "object") return Object.fromEntries(Object.keys(value).sort().map((k) => [k, canonical(value[k])]));
  return value;
}
const check = (what, a, b) => {
  if (!same(a, b)) differences.push(`${what}: iOS ${JSON.stringify(a)}, Android ${JSON.stringify(b)}`);
};

const [sv, wv] = [swift.view, web.view];
const unmet = [];
for (const [side, v, reading] of [["iOS", sv, swift], ["Android", wv, web]]) {
  if (!Number.isInteger(v.shielded?.height)) unmet.push(`${side}: no shielded height`);
  for (const c of v.shielded?.coins ?? []) {
    if (c.spent !== false || c.pathHeight === v.shielded.height) continue;
    unmet.push(`${side}: unspent coin ${c.position} has ${c.pathHeight === undefined ? "no path" : `its path at ${c.pathHeight}`}, not at ${v.shielded.height}`);
  }
  if (!viewOnly) for (const [i, report] of (reading.reports ?? []).entries()) if (report.error != null) unmet.push(`${side}: sync ${i + 1} failed: ${report.error}`);
}
if (unmet.length > 0) {
  process.stdout.write(`NOT COMPARED: ${unmet.join("; ")}\n`);
  process.exit(1);
}
check("shielded height", sv.shielded.height, wv.shielded.height);
if (sv.shielded.height !== wv.shielded.height) {
  process.stdout.write(`NOT COMPARED: the readings are at heights ${sv.shielded.height} and ${wv.shielded.height}\n`);
  process.exit(1);
}
for (const key of ["walletId", "server", "network", "addresses", "genesis", "send", "tables", "held", "padding", "following", "socket", "parameters", "readDelay", "readIn", "served"]) {
  check(key, sv[key], wv[key]);
}

// The unshielded part, when either reading has one: its height, then its address, rows and balances.
const [su, wu] = [sv.unshielded ?? null, wv.unshielded ?? null];
let unshieldedLine = "no unshielded part";
if (su !== null || wu !== null) {
  if (su === null || wu === null) differences.push(`unshielded part: iOS ${su === null ? "none" : "read"}, Android ${wu === null ? "none" : "read"}`);
  else if (su.height !== wu.height) {
    process.stdout.write(`NOT COMPARED: the unshielded parts are at heights ${su.height} and ${wu.height}\n`);
    process.exit(1);
  } else {
    for (const key of ["address", "served", "problem", "height", "outputs", "balances"]) check(`unshielded ${key}`, su[key], wu[key]);
    const outputs = su.outputs ?? [];
    unshieldedLine = `unshielded at ${su.height}: ${outputs.length} rows (${outputs.filter((o) => o.spent).length} spent), ${(su.balances ?? []).length} balances`;
  }
}

// The Dust part: its height, then every chain's fields that do not depend on the time, then what the chains are worth.
const [sd, wd] = [sv.dust, wv.dust];
const valued = [];
if (sd === null || wd === null || sd === undefined || wd === undefined) {
  check("dust", sd ?? null, wd ?? null);
} else if (sd.height !== wd.height) {
  check("dust height", sd.height, wd.height);
} else {
  for (const key of ["blockTime", "eraFirstHeight", "pending"]) check(`dust.${key}`, sd[key], wd[key]);
  check("dust chains in order", sd.chains.map((c) => c.index), wd.chains.map((c) => c.index));
  const timed = new Set(["value", "perSecond"]);
  const byIndex = new Map(wd.chains.map((c) => [c.index, c]));
  for (const a of sd.chains) {
    const b = byIndex.get(a.index);
    if (b === undefined) continue;
    for (const key of new Set([...Object.keys(a), ...Object.keys(b)])) if (!timed.has(key)) check(`dust chain ${a.index} ${key}`, a[key], b[key]);
  }
  if (sd.at === wd.at) {
    check("dust balance", sd.balance, wd.balance);
    const values = new Map(wd.chains.map((c) => [c.index, c]));
    for (const c of sd.chains) {
      check(`dust chain ${c.index} value`, c.value, values.get(c.index)?.value);
      check(`dust chain ${c.index} perSecond`, c.perSecond, values.get(c.index)?.perSecond);
    }
    valued.push(`${sd.balance} at ${sd.at}`);
  } else {
    differences.push(`dust valued at ${sd.at} and at ${wd.at}: give both the same --at`);
  }
}
for (const key of ["height", "blockTime", "entries", "pending", "balances"]) check(`shielded.${key}`, sv.shielded[key], wv.shielded[key]);

const fields = new Set();
const byPosition = (coins) => new Map(coins.map((c) => [c.position, c]));
const [sc, wc] = [byPosition(sv.shielded.coins), byPosition(wv.shielded.coins)];
check("coin positions", [...sc.keys()], [...wc.keys()]);
for (const [position, a] of sc) {
  const b = wc.get(position);
  if (b === undefined) continue;
  for (const key of new Set([...Object.keys(a), ...Object.keys(b)])) {
    fields.add(key);
    check(`coin ${position} ${key}`, a[key], b[key]);
  }
}
check("coins in order", sv.shielded.coins.map((c) => c.position), wv.shielded.coins.map((c) => c.position));

const requestKey = (r) => `${r.method} ${r.path} ${r.status} up ${r.bytesUp} down ${r.bytesDown}`;
let requests = 0;
if (!viewOnly) check("number of syncs", swift.reports.length, web.reports.length);
for (let i = 0; i < (viewOnly ? 0 : Math.min(swift.reports.length, web.reports.length)); i++) {
  const [a, b] = [swift.reports[i], web.reports[i]];
  check(`sync ${i + 1} kind`, a.kind, b.kind);
  check(`sync ${i + 1} error`, a.error ?? null, b.error ?? null);
  check(`sync ${i + 1} phases`, a.phases.map((p) => p.phase).sort(), b.phases.map((p) => p.phase).sort());
  for (const key of ["requests", "calls", "bytesUp", "bytesDown"]) check(`sync ${i + 1} total ${key}`, a.totals[key], b.totals[key]);
  // Each half's phases in their order, paired by their place within the half: a phase can come twice (a pass that
  // reads its files again), and each time is compared with the same time in the other reading.
  for (const half of new Set([...a.phases, ...b.phases].map((p) => halfOf(p.phase)))) {
    const [pa, pb] = [a.phases, b.phases].map((list) => list.filter((p) => halfOf(p.phase) === half));
    check(`sync ${i + 1} order of the ${half || "other"} phases`, pa.map((p) => p.phase), pb.map((p) => p.phase));
    for (const [k, p] of pa.entries()) {
      const q = pb[k];
      if (q === undefined || q.phase !== p.phase) continue;
      const which = pa.filter((x) => x.phase === p.phase).length > 1 ? ` (time ${pa.slice(0, k + 1).filter((x) => x.phase === p.phase).length})` : "";
      for (const key of ["requests", "calls", "bytesUp", "bytesDown"]) check(`sync ${i + 1} ${p.phase}${which} ${key}`, p[key], q[key]);
    }
  }
  // The requests, by phase: a request names its phase, not which time of it.
  for (const name of new Set(a.phases.map((p) => p.phase))) {
    const mine = a.requests.filter((r) => r.phase === name).map(requestKey).sort();
    const theirs = b.requests.filter((r) => r.phase === name).map(requestKey).sort();
    check(`sync ${i + 1} ${name} requests`, mine, theirs);
    requests += mine.length;
  }
  check(`sync ${i + 1} shielded summary`, withoutTime(a.shielded), withoutTime(b.shielded));
  check(`sync ${i + 1} dust summary`, withoutTime(a.dust), withoutTime(b.dust));
}
// "shielded · files" is in the shielded half, "dust · scan" in the Dust half; "height" and "parameters" in neither.
function halfOf(phase) {
  return phase.includes(" · ") ? phase.split(" · ")[0] : "";
}
function withoutTime(summary) {
  return summary === undefined ? null : summary;
}

let received = 0;
if (serverLog !== undefined) {
  const lines = readFileSync(serverLog, "utf8").split("\n").filter((l) => l !== "").map((l) => JSON.parse(l));
  const split = Number(swiftCount);
  const key = (r) => `${r.method} ${r.path} range ${r.range} if-match ${r.ifMatch} ${r.status} up ${r.bytesUp} down ${r.bytesDown}`;
  const [mine, theirs] = [lines.slice(0, split).map(key).sort(), lines.slice(split).map(key).sort()];
  check("requests the server received", mine, theirs);
  received = mine.length;
}

const coins = sv.shielded.coins;
const dustLine =
  sd === null || sd === undefined
    ? "no Dust part"
    : `dust at ${sd.height}: ${sd.chains.length} chains (steps ${sd.chains.map((c) => c.steps).join(", ") || "none"}; statuses ${[...new Set(sd.chains.map((c) => c.status))].join(", ") || "none"}), ` +
      `${sd.pending} pending, balance ${valued.join(" and ") || "not compared"}`;
process.stdout.write(
  `height ${sv.shielded.height}: ${coins.length} coins (${coins.filter((c) => c.spent).length} spent, ${coins.filter((c) => c.pathHeight !== undefined).length} with a path), ` +
    `fields compared ${[...fields].sort().join(", ")}; ${sv.shielded.balances.length} balances; ${dustLine}; ${unshieldedLine}; ${swift.reports.length} sync(s), ${requests} requests compared phase by phase` +
    (serverLog === undefined ? "\n" : `; ${received} requests the server received compared\n`),
);
if (differences.length > 0) {
  process.stdout.write(`DIFFERENT (${differences.length}):\n${differences.map((d) => `  ${d}`).join("\n")}\n`);
  process.exit(1);
}
process.stdout.write("EQUAL\n");
