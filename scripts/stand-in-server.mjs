#!/usr/bin/env node
// A stand-in UmbraDB server for the wallet's tests: it listens on 127.0.0.1 only, forwards every request to a real
// server (`--upstream`), records each request it received, and can change what the wallet sees in one way at a time.
// It only reads from the upstream server. Node 18 or later, no dependency.
//
// The routes are UmbraDB's by area: `/shielded/…` for `mod-shielded`, `/dust/…` for `mod-dust`, `/chain/parameters`,
// and the topics `shielded.generations` and `dust.generations`. A path under a module's name is forwarded like any
// other path, and the real server answers it 404. The unshielded outputs' routes, `/unshielded/outputs` and
// `/unshielded/changes` (`mod-unshielded`), are forwarded as they are (they name no height of their own; with --pin, the
// first answer to each request is given again to the same request), and recorded with their query, the wallet's
// unshielded address in it (public on chain; no secret). The topic
// `unshielded.changes` is relayed with the others: the wallet's subscription up, the server's frames down.
//
//   node scripts/stand-in-server.mjs --upstream http://127.0.0.1:10540 --port 10901 --log requests.jsonl
//        [--pin [--hold-back-nullifiers K]] [--manifest-genesis HEX] [--fail-file NAME --fail-times K] [--gone-after N]
//        [--topics [--made-up-frames [--made-up-every K]]] [--control]
//
// --topics              the topics' WebSocket too: an upgrade at any path opens a socket to the upstream server's, and
//                       every frame is relayed both ways (the wallet's subscription up, the server's frames down). Each
//                       frame sent down is a line of the log (`method` `WS`). Without it an upgrade is refused.
// --made-up-frames      with --topics: after every K-th frame of type `height` relayed (K is --made-up-every, 1 by
//                       default), one made-up frame is sent down, in turn: the same frame again (its heights are held
//                       already), text that is not JSON (unreadable), a frame of a topic of no wallet's module at the
//                       same height, a frame of a type the wallet does not know, and a frame of both topics 1,000
//                       heights ahead with no entries (a gap). None appends a byte to the files a wallet holds.
// --pin                 the latest manifest of each module stays the one read when the stand-in started (height H), so
//                       two wallets run one after the other read the same height: the latest file route answers with
//                       `X-Umbra-Height: H` (what a wallet asks the server's height from), and the routes as of H,
//                       `GET /<area>/H/manifest` and `GET /<area>/H/file/<name>`, are answered as at the pin (the
//                       routes as of another height are forwarded). Every file is answered as it was at
//                       H, as the real server answers a range (`206` with `Content-Range` of H's length, `416` with
//                       `bytes */<H's length>` past its end, `200` whole without a range), with H's `ETag`: a closed
//                       range (`bytes=N-M`) and an open one (`bytes=N-`, a wallet's tail read) alike. A read with
//                       `If-Match` another etag is answered `412`. The append-only files are read from the real server,
//                       cut at H's length; the files whose bytes change in place, Dust's `spends` (a block rewrites its
//                       last chunk) and `generation-paths` (a Night spent rewrites its group's root) and each module's
//                       `date-map`, are read whole when the stand-in starts, under H's etag (each checked against it:
//                       the file etag of UmbraDB's `files/etag.ts`, over the genesis, the era, the module, the name and
//                       the bytes' SHA-256), and answered from memory; so is `spends-chunks`, which no manifest names,
//                       cut to the chunks of H's `spends` and given the etag of those bytes. The masks and the query
//                       routes name their height themselves and are forwarded as they are: once H leaves the real
//                       server's window (20 heights), they are refused `410 height-gone` by the real server. The ledger
//                       parameters route (`/chain/parameters`) is answered with what it answered when the stand-in
//                       started. The unshielded routes are forwarded, and the first `200` answer to each path and query
//                       is kept and given to every later request of the same path and query, so two wallets that read
//                       one after the other read their unshielded rows at one height.
// --save-pinned DIR     with --pin: writes each pinned manifest's text to DIR/<module>-manifest.json.
// --second-pin S        with --pin: S seconds after the first pin, the latest manifests (height H2) and their files that
//                       change in place are pinned too ("pinned again" in the output); then the latest file route
//                       names H at its 1st, 3rd, 5th… request and H2 at its 2nd, 4th… (a wallet asks the server's height
//                       once a sync), and the latest manifest route the same by its own count: two wallets that each
//                       sync twice, one after the other, both sync at H and then at H2. The routes as of H and of H2 are
//                       answered as at each pin; a read of the latest file route with If-Match is answered as at the
//                       height whose etag it names. With --save-pinned, H2's manifests go to
//                       DIR/<module>-manifest-2.json.
// --hold-back-nullifiers K
//                       with --pin: the pinned `mod-shielded` manifest says `file/nullifiers` holds K entries fewer, with
//                       the etag of that shorter file, and the file is served to that length. Nothing else depends on
//                       the nullifier file's length at a sync, so the manifest is a coherent one of a height where the
//                       last K nullifiers were not spent yet: a wallet synced through it, then through a stand-in
//                       without it, reads those K entries as new.
// --alternate           with --hold-back-nullifiers: the `mod-shielded` manifest is the one held back after the 1st, 3rd,
//                       5th… request for the server's height (the latest file route) and the whole one after the 2nd,
//                       4th…, and the nullifier file is served at that one's length (on the latest route, at the length
//                       of the etag a read names): two wallets that each sync twice, one after the other, both see the
//                       K entries arrive at their second sync.
// --manifest-genesis    every manifest is answered with this genesis instead of the real one.
// --fail-file NAME      the first K reads of `file/NAME` (any module) are answered `412`, as when the file moves on.
// --gone-after N        after N requests, every connection is closed without an answer, as when the server is gone.
// --gone-path PREFIX    every request whose path starts with PREFIX (`/dust/`, say) is closed without an answer:
//                       one module's routes gone while the other's answer.
// --control             routes under `/__stand-in/` that a running test calls to change what the wallet sees from then
//                       on; they are answered by the stand-in and never forwarded:
//                         POST /__stand-in/mark     the body (text) becomes a line of the log (`method` `MARK`)
//                         POST /__stand-in/hold     {"prefix" or "match", "ms", "times"}: the next `times` requests whose
//                                                   path starts with `prefix` (or matches the regular expression
//                                                   `match`) wait `ms` milliseconds before they are forwarded
//                         GET  /__stand-in/held     {"waiting", "held"}: requests waiting now, and held so far
//                         POST /__stand-in/fail     {"prefix" or "match"}: every request whose path starts with `prefix`
//                                                   (or matches `match`) is closed without an answer, until `clear`
//                         POST /__stand-in/malform  {"prefix" or "match", "how", "times"}: the next `times` answers to a
//                                                   request whose path starts with `prefix` (or matches `match`) are
//                                                   sent malformed, as the wallet's tests on Android ask: `not-json`,
//                                                   the body replaced by text that is not JSON; `cut`, the headers
//                                                   say the whole length and half the body is sent before the
//                                                   connection closes; `flip`, the middle byte of the body changed
//                         POST /__stand-in/absent   {"prefix" or "match"}: every request whose path starts with `prefix`
//                                                   (or matches `match`) is answered `404 not-found` in the core's
//                                                   envelope, as a server answers for a module it does not serve,
//                                                   until `clear`; with "topic", a subscription that names that
//                                                   topic is refused with the server's error frame for a topic it
//                                                   does not have, and is not sent up
//                         POST /__stand-in/frame    the body (text) is sent down every topics socket open, as a frame
//                                                   of the server's (a made-up `unshielded.changes` message, say)
//                         POST /__stand-in/clear    ends the holds, failures, malformed answers and absences set
//                         GET  /__stand-in/count?prefix=P   or   ?match=R   or   ?frame=T
//                                                   {"count"}: the requests received so far whose path starts with P,
//                                                   or matches the regular expression R; or the text frames received
//                                                   on the topics' sockets so far whose text is exactly T
//                         POST /__stand-in/socket   {"open"}: false closes every topics socket opened and refuses new
//                                                   upgrades (the wallet's WebSocket cut), true accepts them again
//                         POST /__stand-in/made-up  {"on"}: whether --made-up-frames sends its made-up frames from then
//                                                   on (the server's own frames are relayed either way)
//
// Each line of the log: { seq, method, path, status, bytesUp, bytesDown, range, ifMatch, note }.
// Copied from the iOS wallet's scripts/ (umbra-ios-client 70365fb with the route names of UmbraDB 07fe26334, and its
// unshielded part: the routes and topic relayed, the `absent` and `frame` control routes); the `malform` control route
// is Android's own.

import { createHash } from "node:crypto";
import { appendFileSync, mkdirSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { parseArgs } from "node:util";

const { values } = parseArgs({
  options: {
    upstream: { type: "string", default: "http://127.0.0.1:10540" },
    port: { type: "string" },
    log: { type: "string" },
    pin: { type: "boolean", default: false },
    "manifest-genesis": { type: "string" },
    "fail-file": { type: "string" },
    "fail-times": { type: "string", default: "1" },
    "gone-after": { type: "string" },
    "hold-back-nullifiers": { type: "string" },
    alternate: { type: "boolean", default: false },
    "save-pinned": { type: "string" },
    "gone-path": { type: "string" },
    "second-pin": { type: "string" },
    topics: { type: "boolean", default: false },
    "made-up-frames": { type: "boolean", default: false },
    "made-up-every": { type: "string", default: "1" },
    control: { type: "boolean", default: false },
  },
});
if (values.port === undefined || values.log === undefined) {
  process.stderr.write("--port and --log are required\n");
  process.exit(2);
}
const upstream = values.upstream.replace(/\/+$/, "");
const port = Number(values.port);
if (!Number.isInteger(port) || port <= 10000 || port > 65535) {
  process.stderr.write("--port is a port above 10000\n");
  process.exit(2);
}
writeFileSync(values.log, "");

const MODULES = ["mod-shielded", "mod-dust"];
/**
 * The area each module's routes and topic are served under: `/<area>/…` and `<area>.generations`. The module's name
 * stays what a file's etag hashes, what the output and `--save-pinned` name, and the key of the pinned state.
 */
const AREA = { "mod-shielded": "shielded", "mod-dust": "dust", "mod-unshielded": "unshielded" };

/**
 * A public file's etag (UmbraDB `src/private-sync/tables/files/etag.ts`): SHA-256 of "umbradb-file-etag-1", a zero byte,
 * the genesis (32 bytes), the era (8 bytes, little-endian), the module and the name (each a length byte, then ASCII),
 * and the SHA-256 of the file's bytes; lower-case hex.
 */
function fileEtag(manifest, module, name, bytes) {
  const era = Buffer.alloc(8);
  era.writeBigUInt64LE(BigInt(manifest.eraFirstHeight ?? 0));
  const text = (t) => Buffer.concat([Buffer.from([t.length]), Buffer.from(t, "ascii")]);
  const input = Buffer.concat([Buffer.from("umbradb-file-etag-1", "ascii"), Buffer.from([0]), Buffer.from(manifest.genesis, "hex"), era, text(module), text(name),
    createHash("sha256").update(bytes).digest()]);
  return createHash("sha256").update(input).digest("hex");
}
/** The pinned manifests: their text, and per name its etag and its length in bytes at that height. */
const pinned = new Map();
/** The ledger parameters route's answer when the stand-in started, with --pin. */
let pinnedParameters;
/** With --pin: the Dust files whose bytes change in place, as they were at the pinned height, by `<module>/<name>`. */
const pinnedFiles = new Map();
/** With --pin: the first `200` answer to each unshielded request, by path and query. */
const unshieldedAnswers = new Map();
/** The files of each module read whole at the pin. */
const IN_PLACE = { "mod-shielded": ["date-map"], "mod-dust": ["spends", "generation-paths", "date-map"] };
/** `spends-chunks`: an entry of 8 bytes a chunk of `spends`, of 4,096 entries. */
const SPEND_INDEX_ENTRY_BYTES = 8;
const SPEND_CHUNK_ENTRIES = 4096;
/** The file route's limit: at most 8 MiB an answer. */
const FILE_READ_BYTES = 8 * 1024 * 1024;
/** With --hold-back-nullifiers: the whole `mod-shielded` manifest, which --alternate serves every second time. */
let wholeShielded;
let shieldedManifests = 0;

function fileLength(module, manifest, name) {
  const entry = manifest[name];
  if (entry === undefined) return undefined;
  if (name === "paths" && module === "mod-shielded") return Math.floor(manifest.commitments.entries / 256) * 32;
  if (name === "paths" && module === "mod-dust") return Math.floor(entry.leaves / 256) * 32;
  if (name === "generation-paths") return undefined;
  if (typeof entry.fileBytes === "number" && typeof entry.entries === "number") return entry.fileBytes * entry.entries;
  return undefined;
}

/** `file/<name>` of `module` whole, under the manifest's etag, in ranges of the route's limit; null when the file moved on (412). */
async function wholeFile(module, manifest, name) {
  const etag = manifest[name].etag;
  const parts = [];
  for (let at = 0; ; at += FILE_READ_BYTES) {
    const r = await fetch(`${upstream}/${AREA[module]}/file/${name}`, { headers: { range: `bytes=${at}-${at + FILE_READ_BYTES - 1}`, "if-match": `"${etag}"` } });
    const bytes = Buffer.from(await r.arrayBuffer());
    if (r.status === 412) return null;
    if (r.status === 416) break;
    if (r.status !== 206 && r.status !== 200) throw new Error(`file/${name} answered ${r.status}`);
    parts.push(bytes);
    if (bytes.length < FILE_READ_BYTES) break;
  }
  const whole = Buffer.concat(parts);
  const computed = fileEtag(manifest, module, name, whole);
  if (computed !== etag) throw new Error(`file/${name} read whole has the etag ${computed}, not the manifest's ${etag}`);
  return whole;
}

/** `file/spends-chunks` as at a pinned `mod-dust` manifest: read whole, cut to the chunks its `spends` holds. */
async function pinnedSpendIndex(manifest) {
  const r = await fetch(`${upstream}/${AREA["mod-dust"]}/file/spends-chunks`, { headers: { range: "bytes=0-" } });
  if (r.status === 416) return Buffer.alloc(0);
  if (r.status !== 206 && r.status !== 200) throw new Error(`file/spends-chunks answered ${r.status}`);
  const bytes = Buffer.from(await r.arrayBuffer());
  const chunks = Math.ceil(manifest.spends.entries / SPEND_CHUNK_ENTRIES);
  if (bytes.length < chunks * SPEND_INDEX_ENTRY_BYTES) throw new Error(`file/spends-chunks is ${bytes.length} bytes, fewer than the ${chunks} chunks pinned`);
  return bytes.subarray(0, chunks * SPEND_INDEX_ENTRY_BYTES);
}

/**
 * Reads the latest manifest of each module, and its files that change in place under the manifest's etag (again until
 * none moved on while it was read): one pinned state, `{ manifests, files }`. With `holdBack`, the shielded manifest
 * names that many nullifier entries fewer.
 */
async function pinState(holdBack, suffix) {
  const manifests = new Map();
  const files = new Map();
  for (const module of MODULES) {
    let response;
    let text;
    let manifest;
    for (let attempt = 0; ; attempt++) {
      response = await fetch(`${upstream}/${AREA[module]}/manifest`);
      if (response.status !== 200) break;
      text = await response.text();
      manifest = JSON.parse(text);
      let moved = false;
      for (const name of IN_PLACE[module] ?? []) {
        if (manifest[name] === undefined) continue;
        const bytes = await wholeFile(module, manifest, name);
        if (bytes === null) {
          moved = true;
          break;
        }
        files.set(`${module}/${name}`, { bytes, etag: manifest[name].etag });
      }
      if (!moved && module === "mod-dust" && manifest.spends !== undefined) {
        const bytes = await pinnedSpendIndex(manifest);
        files.set("mod-dust/spends-chunks", { bytes, etag: fileEtag(manifest, module, "spends-chunks", bytes) });
      }
      if (!moved) break;
      if (attempt >= 10) throw new Error(`${module}'s files kept moving on while they were read`);
    }
    if (response.status !== 200) continue;
    if (module === "mod-shielded" && holdBack > 0) {
      wholeShielded = { text, manifest: JSON.parse(text), height: manifest.height };
      const n = manifest.nullifiers;
      const length = (n.entries - holdBack) * n.fileBytes;
      const file = await fetch(`${upstream}/${AREA[module]}/file/nullifiers`, { headers: { range: `bytes=0-${length - 1}`, "if-match": `"${n.etag}"` } });
      const bytes = Buffer.from(await file.arrayBuffer());
      if (file.status !== 206 || bytes.length !== length) throw new Error(`the nullifier file's first ${length} bytes were answered ${file.status}, ${bytes.length} bytes`);
      n.entries -= holdBack;
      n.etag = fileEtag(manifest, module, "nullifiers", bytes);
      text = JSON.stringify(manifest);
      process.stdout.write(`holding back the last ${holdBack} nullifier entries: ${n.entries} served\n`);
    }
    manifests.set(module, { text, manifest, height: manifest.height });
    if (values["save-pinned"] !== undefined) {
      mkdirSync(values["save-pinned"], { recursive: true });
      writeFileSync(`${values["save-pinned"]}/${module}-manifest${suffix}.json`, text);
    }
  }
  return { manifests, files };
}

/** With --second-pin: the second pinned state, and how many manifests of each module were answered. */
let second;
const manifestsAnswered = new Map();
/** With --pin: the first pinned state, and the requests of `mod-shielded`'s latest file route so far (each sync's first). */
let firstState;
let probes = 0;

if (values.pin) {
  const first = await pinState(Number(values["hold-back-nullifiers"] ?? 0), "");
  for (const [k, v] of first.manifests) pinned.set(k, v);
  for (const [k, v] of first.files) pinnedFiles.set(k, v);
  firstState = { manifests: pinned, files: pinnedFiles };
  const parameters = await fetch(`${upstream}/chain/parameters`);
  if (parameters.status === 200) pinnedParameters = Buffer.from(await parameters.arrayBuffer());
  process.stdout.write(`pinned: ${[...pinned].map(([m, p]) => `${m} at ${p.height}`).join(", ")}\n`);
  for (const [key, held] of pinnedFiles) process.stdout.write(`held as at the pin: ${key}, ${held.bytes.length} bytes\n`);
}

let seq = 0;
let failsLeft = Number(values["fail-times"]);
const goneAfter = values["gone-after"] === undefined ? Infinity : Number(values["gone-after"]);

function record(entry) {
  appendFileSync(values.log, `${JSON.stringify(entry)}\n`);
}

/** With --control: the holds set (`{ prefix, ms, times }`), the prefixes failed, every path received in order, and
 * whether the topics' WebSocket is cut. */
const control = {
  holds: [], failing: [], malformed: [], absent: [], absentTopics: [], waiting: 0, held: 0, paths: [], frames: [], socketCut: false, madeUp: true,
};
/** What sends a text frame down each topics socket open, for `/__stand-in/frame`. */
const downs = new Set();
/** A server's answer for a path no module serves, and its error frame for a topic it does not have. */
const NOT_FOUND = Buffer.from('{"error":{"code":"not-found","message":"no module API route answers this method and path"}}');
const noTopic = (topic) => JSON.stringify({ type: "error", error: { code: "not-found", message: `no topic is named ${topic}` } });
/** A control's path test from its `prefix` or its regular expression `match`; null for neither. */
function matcher(input) {
  if (typeof input.prefix === "string") return { what: input.prefix, test: (path) => path.startsWith(input.prefix) };
  if (typeof input.match === "string") {
    const re = new RegExp(input.match);
    return { what: input.match, test: (path) => re.test(path) };
  }
  return null;
}
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

/** Answers a route under `/__stand-in/`; nothing of it reaches the upstream server. */
function answerControl(req, path, body, log, answer) {
  const json = (object) => answer(200, { "content-type": "application/json" }, Buffer.from(JSON.stringify(object)), `control: ${path}`);
  let input = {};
  if (req.method === "POST" && path !== "/__stand-in/mark" && path !== "/__stand-in/frame" && body.length > 0) {
    try { input = JSON.parse(body.toString("utf8")); } catch { return answer(400, {}, Buffer.from("not JSON"), "control: not JSON"); }
  }
  const url = new URL(path, "http://stand-in");
  switch (`${req.method} ${url.pathname}`) {
    case "POST /__stand-in/mark":
      record({ ...log, method: "MARK", note: body.toString("utf8").slice(0, 200) });
      return answer(200, { "content-type": "text/plain" }, Buffer.from("marked"), "control: mark");
    case "POST /__stand-in/hold": {
      const m = matcher(input);
      if (m === null || !Number.isInteger(input.ms) || !Number.isInteger(input.times)) return answer(400, {}, Buffer.from("prefix or match, ms, times"), "control: bad hold");
      control.holds.push({ ...m, ms: input.ms, times: input.times });
      return json({ holds: control.holds.length });
    }
    case "GET /__stand-in/held":
      return json({ waiting: control.waiting, held: control.held });
    case "POST /__stand-in/fail": {
      const m = matcher(input);
      if (m === null) return answer(400, {}, Buffer.from("prefix or match"), "control: bad fail");
      control.failing.push(m);
      return json({ failing: control.failing.map((f) => f.what) });
    }
    case "POST /__stand-in/malform": {
      const m = matcher(input);
      if (m === null || !["not-json", "cut", "flip"].includes(input.how) || !Number.isInteger(input.times)) {
        return answer(400, {}, Buffer.from("prefix or match, how (not-json, cut or flip), times"), "control: bad malform");
      }
      control.malformed.push({ ...m, how: input.how, times: input.times });
      return json({ malformed: control.malformed.length });
    }
    case "POST /__stand-in/absent": {
      const m = matcher(input);
      if (m === null && typeof input.topic !== "string") return answer(400, {}, Buffer.from("prefix, match or topic"), "control: bad absent");
      if (m !== null) control.absent.push(m);
      if (typeof input.topic === "string") control.absentTopics.push(input.topic);
      return json({ absent: control.absent.map((f) => f.what), topics: control.absentTopics });
    }
    case "POST /__stand-in/frame": {
      const text = body.toString("utf8");
      for (const down of downs) down(text, "made up: sent by the control route");
      return json({ sockets: downs.size });
    }
    case "POST /__stand-in/clear":
      control.holds = [];
      control.failing = [];
      control.malformed = [];
      control.absent = [];
      control.absentTopics = [];
      return json({ cleared: true });
    case "POST /__stand-in/socket":
      if (typeof input.open !== "boolean") return answer(400, {}, Buffer.from("open"), "control: bad socket");
      control.socketCut = !input.open;
      if (control.socketCut) for (const socket of upgraded) socket.destroy();
      record({ ...log, method: "MARK", note: control.socketCut ? "the topics' WebSocket cut" : "the topics' WebSocket open again" });
      return json({ open: input.open });
    case "POST /__stand-in/made-up":
      if (typeof input.on !== "boolean") return answer(400, {}, Buffer.from("on"), "control: bad made-up");
      control.madeUp = input.on;
      return json({ on: input.on });
    case "GET /__stand-in/count": {
      const frame = url.searchParams.get("frame");
      if (frame !== null) return json({ count: control.frames.filter((t) => t === frame).length });
      const m = matcher({ prefix: url.searchParams.get("prefix") ?? undefined, match: url.searchParams.get("match") ?? undefined }) ?? matcher({ prefix: "" });
      return json({ count: control.paths.filter((p) => m.test(p)).length });
    }
    default:
      return answer(404, {}, Buffer.from("no such control route"), "control: unknown");
  }
}

function withGenesis(text) {
  const genesis = values["manifest-genesis"];
  return genesis === undefined ? text : text.replace(/"genesis":"[0-9a-f]{64}"/, `"genesis":"${genesis}"`);
}

const server = createServer(async (req, res) => {
  const n = ++seq;
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = Buffer.concat(chunks);
  const path = req.url ?? "/";
  const range = req.headers.range;
  const ifMatch = req.headers["if-match"];
  const log = { seq: n, method: req.method, path, status: 0, bytesUp: body.length, bytesDown: 0, range: range ?? null, ifMatch: ifMatch ?? null, note: null };
  const answer = (status, headers, bytes, note = null) => {
    const malformed = values.control && !path.startsWith("/__stand-in/") && bytes.length > 0
      ? control.malformed.find((m) => m.times > 0 && m.test(path))
      : undefined;
    if (malformed !== undefined) {
      malformed.times--;
      const why = `malformed by the control route: ${malformed.how}`;
      const plain = Object.fromEntries(Object.entries(headers).filter(([k]) => k.toLowerCase() !== "content-length"));
      if (malformed.how === "cut") {
        res.writeHead(status, { ...plain, "content-length": String(bytes.length) });
        // Closed once the half is flushed: Node corks the socket at a response's first write until the next tick, and a
        // socket destroyed before then sends nothing (a connection closed with no answer, which `fail` gives).
        res.write(bytes.subarray(0, Math.floor(bytes.length / 2)), () => res.socket?.destroy());
        record({ ...log, status, bytesDown: Math.floor(bytes.length / 2), note: why });
        return;
      }
      const sent = malformed.how === "not-json" ? Buffer.from("this answer is not JSON") : Buffer.from(bytes);
      if (malformed.how === "flip") sent[Math.floor(sent.length / 2)] ^= 0xff;
      res.writeHead(status, { ...plain, "content-length": String(sent.length) });
      res.end(sent);
      record({ ...log, status, bytesDown: sent.length, note: why });
      return;
    }
    res.writeHead(status, headers);
    res.end(bytes);
    record({ ...log, status, bytesDown: bytes.length, note });
  };
  if (values.control && path.startsWith("/__stand-in/")) {
    answerControl(req, path, body, log, answer);
    return;
  }
  if (values.control) {
    control.paths.push(path);
    if (control.failing.some((f) => f.test(path))) {
      record({ ...log, note: "connection closed: failed by the control route" });
      req.socket.destroy();
      return;
    }
    if (control.absent.some((f) => f.test(path))) {
      answer(404, { "content-type": "application/json" }, NOT_FOUND, "not found: absent by the control route");
      return;
    }
    const hold = control.holds.find((h) => h.times > 0 && h.test(path));
    if (hold !== undefined) {
      hold.times--;
      control.waiting++;
      record({ ...log, method: "HOLD", note: `${req.method} held ${hold.ms} ms by the control route` });
      await sleep(hold.ms);
      control.waiting--;
      control.held++;
    }
  }
  if (n > goneAfter || (values["gone-path"] !== undefined && path.startsWith(values["gone-path"]))) {
    record({ ...log, note: "connection closed: the server is gone" });
    req.socket.destroy();
    return;
  }
  try {
    const module = MODULES.find((m) => path.startsWith(`/${AREA[m]}/`));
    const manifestRoute = module !== undefined && (path === `/${AREA[module]}/manifest` || /^\/[a-z-]+\/\d+\/manifest(\?|$)/.test(path));
    // A file on the latest route (what a wallet asks the server's height from), or as of a height.
    const latestFile = module === undefined ? null : path.match(/^\/[a-z-]+\/file\/([a-z-]+)$/)?.[1] ?? null;
    const asOf = module === undefined ? null : path.match(/^\/[a-z-]+\/(\d+)\/file\/([a-z-]+)$/);
    const file = latestFile ?? asOf?.[2] ?? null;
    const asOfManifest = module === undefined ? null : path.match(/^\/[a-z-]+\/(\d+)\/manifest(\?.*)?$/);
    // With --pin: the state pinned at a height, and the state of the sync under way (set by its request for the
    // server's height: H, then H2 in turn with --second-pin), and whether its shielded files are the whole ones.
    if (values.pin && latestFile !== null && module === "mod-shielded") probes++;
    const stateAt = (h) => [firstState, second].find((st) => st !== undefined && st.manifests.get(module)?.height === h);
    const byProbe = () => (second !== undefined && probes % 2 === 0 ? second : firstState);
    const whole = () => values.alternate && wholeShielded !== undefined && probes % 2 === 0;
    if (file !== null && values["fail-file"] === file && failsLeft > 0) {
      failsLeft--;
      return answer(412, { "content-type": "application/json" }, Buffer.from('{"error":{"code":"precondition-failed","message":"the file moved on"}}'), "412 by the stand-in");
    }
    if (values.pin && module !== undefined && pinned.has(module) && path === `/${AREA[module]}/manifest`) {
      let p = pinned.get(module);
      let note = `pinned at ${p.height}`;
      if (second !== undefined) {
        const k = (manifestsAnswered.get(module) ?? 0) + 1;
        manifestsAnswered.set(module, k);
        if (k % 2 === 0 && second.manifests.has(module)) {
          p = second.manifests.get(module);
          note = `pinned again at ${p.height}`;
        }
      }
      if (module === "mod-shielded" && values.alternate && wholeShielded !== undefined) {
        shieldedManifests++;
        if (shieldedManifests % 2 === 0) p = wholeShielded;
        note += shieldedManifests % 2 === 0 ? ", whole" : ", nullifiers held back";
      }
      return answer(200, { "content-type": "application/json" }, Buffer.from(withGenesis(p.text)), note);
    }
    if (values.pin && asOfManifest !== null && pinned.has(module)) {
      const st = stateAt(Number(asOfManifest[1]));
      if (st !== undefined) {
        let p = st.manifests.get(module);
        let note = `pinned at ${p.height}`;
        if (module === "mod-shielded" && st === firstState && wholeShielded !== undefined) {
          if (whole()) p = wholeShielded;
          note += whole() ? ", whole" : ", nullifiers held back";
        }
        return answer(200, { "content-type": "application/json", "x-umbra-height": String(p.height) }, Buffer.from(withGenesis(p.text)), note);
      }
    }
    if (values.pin && pinnedParameters !== undefined && path === "/chain/parameters") {
      return answer(200, { "content-type": "application/json" }, pinnedParameters, "pinned");
    }
    const headers = {};
    if (req.headers["content-type"] !== undefined) headers["content-type"] = req.headers["content-type"];
    if (range !== undefined) headers.range = range;
    if (ifMatch !== undefined) headers["if-match"] = ifMatch;
    // The pinned state a file read is answered from: the one of the height it names; on the latest route, the one whose
    // etag its If-Match names, else the sync's under way. None (forwarded): a height not pinned.
    let state = null;
    if (values.pin && file !== null && pinned.has(module)) {
      if (asOf !== null) state = stateAt(Number(asOf[1])) ?? null;
      else {
        state = byProbe();
        if (second !== undefined && ifMatch !== undefined && ifMatch === `"${second.manifests.get(module)?.manifest[file]?.etag}"`) state = second;
        if (ifMatch !== undefined && ifMatch === `"${firstState.manifests.get(module)?.manifest[file]?.etag}"`) state = firstState;
      }
    }
    const pinHeight = String(state?.manifests.get(module)?.height ?? "");
    // A range as the core answers it from a file's `length` bytes: `206` with `Content-Range`, `416` past the end, `200`
    // whole without a range; `bytes` are the bytes of the range answered (or all of them for `200`).
    const ranged = (length, etag, note) => {
      const named = { etag: `"${etag}"`, "x-umbra-height": pinHeight };
      const m = range === undefined ? null : range.match(/^bytes=(\d+)-(\d+)?$/);
      if (m === null) return { status: 200, headers: { "content-type": "application/octet-stream", ...named }, first: 0, last: length - 1, note };
      const first = Number(m[1]);
      if (first >= length) return { status: 416, headers: { "content-type": "application/json", "content-range": `bytes */${length}`, ...named }, note: `416: past the pinned length` };
      const last = Math.min(m[2] === undefined ? length - 1 : Number(m[2]), length - 1, first + FILE_READ_BYTES - 1);
      return { status: 206, headers: { "content-type": "application/octet-stream", "content-range": `bytes ${first}-${last}/${length}`, ...named }, first, last, note };
    };
    const held = state !== null ? state.files.get(`${module}/${file}`) : undefined;
    if (held !== undefined) {
      if (ifMatch !== undefined && ifMatch !== `"${held.etag}"`) {
        return answer(412, { "content-type": "application/json", "x-umbra-height": pinHeight }, Buffer.from('{"error":{"code":"precondition-failed","message":"the file\'s ETag is not one If-Match names"}}'), "412: not the pinned etag");
      }
      const a = ranged(held.bytes.length, held.etag, "as at the pin");
      if (a.status === 416) return answer(416, a.headers, Buffer.from('{"error":{"code":"range-not-satisfiable","message":"no byte of the range is in the file"}}'), a.note);
      return answer(a.status, a.headers, held.bytes.subarray(a.first, a.last + 1), a.note);
    }
    if (state !== null) {
      let p = state.manifests.get(module);
      // The whole shielded manifest's file: named by If-Match, or for the sync under way with --alternate.
      if (module === "mod-shielded" && wholeShielded !== undefined && state === firstState
        && (ifMatch === `"${wholeShielded.manifest[file]?.etag}"` || (ifMatch === undefined && whole()))) p = wholeShielded;
      const etag = p.manifest[file]?.etag;
      const length = fileLength(module, p.manifest, file);
      if (ifMatch !== undefined && ifMatch !== `"${etag}"`) return answer(412, { "x-umbra-height": pinHeight }, Buffer.alloc(0), "412: not the pinned etag");
      if (length !== undefined && etag !== undefined) {
        // The bytes as they were at the pinned height: the same range of the append-only file on the latest route, cut
        // at its pinned length and read without If-Match, answered with the pinned length and etag.
        const a = ranged(length, etag, "as at the pin");
        if (a.status === 416) return answer(416, a.headers, Buffer.from('{"error":{"code":"range-not-satisfiable","message":"no byte of the range is in the file"}}'), a.note);
        const r = await fetch(`${upstream}/${AREA[module]}/file/${file}`, { headers: { range: `bytes=${a.first}-${a.last}` } });
        const bytes = Buffer.from(await r.arrayBuffer());
        if (r.status !== 206 || bytes.length !== a.last - a.first + 1) return answer(502, {}, Buffer.alloc(0), `upstream answered ${r.status}, ${bytes.length} bytes, for bytes ${a.first}-${a.last}`);
        return answer(a.status, a.headers, bytes, a.note);
      }
    }
    const unshieldedPin = values.pin && req.method === "GET" && /^\/unshielded\/(outputs|changes)\?/.test(path);
    const kept = unshieldedPin ? unshieldedAnswers.get(path) : undefined;
    if (kept !== undefined) return answer(200, kept.headers, kept.bytes, "pinned: the first answer to this request");
    const response = await fetch(`${upstream}${path}`, { method: req.method, headers, ...(body.length > 0 ? { body } : {}) });
    let bytes = Buffer.from(await response.arrayBuffer());
    if (manifestRoute && response.status === 200) bytes = Buffer.from(withGenesis(bytes.toString("utf8")));
    const out = {};
    for (const name of ["content-type", "content-range", "retry-after", "etag", "x-umbra-height"]) {
      const value = response.headers.get(name);
      if (value !== null) out[name] = value;
    }
    if (unshieldedPin && response.status === 200) unshieldedAnswers.set(path, { headers: out, bytes });
    answer(response.status, out, bytes);
  } catch (error) {
    answer(502, { "content-type": "application/json" }, Buffer.from(JSON.stringify({ error: { code: "stand-in", message: String(error) } })), "upstream failed");
  }
});

// The topics' WebSocket (RFC 6455, text frames, server side): relayed to the upstream server's, with made-up frames.
const WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
function wsFrame(opcode, payload) {
  const n = payload.length;
  const head = n < 126 ? Buffer.from([0x80 | opcode, n]) : n < 65536 ? Buffer.from([0x80 | opcode, 126, n >> 8, n & 0xff]) : Buffer.concat([Buffer.from([0x80 | opcode, 127]), (() => { const b = Buffer.alloc(8); b.writeBigUInt64BE(BigInt(n)); return b; })()]);
  return Buffer.concat([head, payload]);
}
let madeUpTurn = 0;
function madeUp(raw) {
  const frame = JSON.parse(raw);
  const height = Math.max(...(frame.messages ?? []).map((m) => m.value?.height ?? 0), 0);
  const kinds = [
    ["the same frame again", raw],
    ["not JSON", "not a frame {"],
    ["a topic of no wallet's module", JSON.stringify({ type: "height", height: frame.height, messages: [{ topic: "other.generations", value: { height, entries: { things: "00" } } }] })],
    ["a type the wallet does not know", JSON.stringify({ type: "note", what: "a made-up frame of a type the wallet does not know" })],
    ["1,000 heights ahead", JSON.stringify({ type: "height", height: String(height + 1001), messages: ["shielded.generations", "dust.generations"].map((topic) => ({ topic, value: { height: height + 1000, entries: {} } })) })],
  ];
  const [what, text] = kinds[madeUpTurn % kinds.length];
  madeUpTurn++;
  return { what, text };
}
/** The sockets upgraded, closed at the stop. */
const upgraded = new Set();
server.on("upgrade", (req, socket, head) => {
  const n = ++seq;
  upgraded.add(socket);
  socket.on("close", () => upgraded.delete(socket));
  if (!values.topics || req.headers["sec-websocket-key"] === undefined || control.socketCut) {
    record({ seq: n, method: "WS", path: req.url ?? "/", status: 400, bytesUp: 0, bytesDown: 0, range: null, ifMatch: null, note: control.socketCut ? "upgrade refused: the WebSocket is cut" : "upgrade refused" });
    socket.destroy();
    return;
  }
  const accept = createHash("sha1").update(`${req.headers["sec-websocket-key"]}${WS_GUID}`).digest("base64");
  socket.write(`HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${accept}\r\n\r\n`);
  record({ seq: n, method: "WS", path: req.url ?? "/", status: 101, bytesUp: 0, bytesDown: 0, range: null, ifMatch: null, note: "socket opened" });
  const up = new WebSocket(upstream.replace(/^http/, "ws"));
  const pending = [];
  let heights = 0;
  let open = true;
  const down = (text, note) => {
    if (!open) return;
    const payload = Buffer.from(text, "utf8");
    socket.write(wsFrame(1, payload));
    record({ seq: ++seq, method: "WS", path: "down", status: 0, bytesUp: 0, bytesDown: payload.length, range: null, ifMatch: null, note });
  };
  downs.add(down);
  const end = () => {
    if (!open) return;
    open = false;
    downs.delete(down);
    try { socket.end(wsFrame(8, Buffer.alloc(0))); } catch {}
    try { up.close(); } catch {}
  };
  up.onopen = () => { for (const text of pending.splice(0)) up.send(text); };
  up.onmessage = (event) => {
    const text = String(event.data);
    down(text, "relayed");
    if (!values["made-up-frames"] || !control.madeUp) return;
    let type;
    try { type = JSON.parse(text).type; } catch { return; }
    if (type !== "height") return;
    heights++;
    if (heights % Number(values["made-up-every"]) !== 0) return;
    const m = madeUp(text);
    down(m.text, `made up: ${m.what}`);
  };
  up.onclose = () => end();
  up.onerror = () => end();
  let buffer = Buffer.from(head);
  socket.on("data", (data) => {
    buffer = Buffer.concat([buffer, data]);
    while (buffer.length >= 2) {
      const opcode = buffer[0] & 0x0f;
      let length = buffer[1] & 0x7f;
      const masked = (buffer[1] & 0x80) !== 0;
      let at = 2;
      if (length === 126) { if (buffer.length < 4) return; length = buffer.readUInt16BE(2); at = 4; }
      else if (length === 127) { if (buffer.length < 10) return; length = Number(buffer.readBigUInt64BE(2)); at = 10; }
      const mask = masked ? buffer.subarray(at, at + 4) : null;
      if (masked) at += 4;
      if (buffer.length < at + length) return;
      const payload = Buffer.from(buffer.subarray(at, at + length));
      if (mask !== null) for (let i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
      buffer = buffer.subarray(at + length);
      if (opcode === 1) {
        const text = payload.toString("utf8");
        record({ seq: ++seq, method: "WS", path: "up", status: 0, bytesUp: payload.length, bytesDown: 0, range: null, ifMatch: null, note: text.slice(0, 200) });
        if (values.control) control.frames.push(text);
        // A subscription to a topic made absent is refused here, as a server without the topic refuses it.
        const refused = control.absentTopics.find((topic) => text.includes(`"${topic}"`));
        if (refused !== undefined) {
          down(noTopic(refused), "made up: the topic is absent by the control route");
          continue;
        }
        if (up.readyState === 1) up.send(text); else pending.push(text);
      } else if (opcode === 8) {
        end();
      } else if (opcode === 9) {
        socket.write(wsFrame(10, payload));
      }
    }
  });
  socket.on("close", () => end());
  socket.on("error", () => end());
});

server.listen(port, "127.0.0.1", () => process.stdout.write(`stand-in on 127.0.0.1:${port}, upstream ${upstream}\n`));
if (values.pin && values["second-pin"] !== undefined) {
  setTimeout(async () => {
    second = await pinState(0, "-2");
    process.stdout.write(`pinned again: ${[...second.manifests].map(([m, p]) => `${m} at ${p.height}`).join(", ")}\n`);
    for (const [key, held] of second.files) process.stdout.write(`held as at the second pin: ${key}, ${held.bytes.length} bytes\n`);
  }, Number(values["second-pin"]) * 1000);
}
const stop = () => {
  for (const socket of upgraded) socket.destroy();
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(0), 2000).unref();
};
process.on("SIGTERM", stop);
process.on("SIGINT", stop);
