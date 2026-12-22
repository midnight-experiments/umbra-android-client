#!/usr/bin/env node
// A stand-in Midnight node for the tests of the node's client (`wallet/src/main/kotlin/umbra/wallet/send/Node.kt`, the iOS
// wallet's `Send/Node.swift` and the web wallet's `src/send/node.ts`) and of the app's Send screen: JSON-RPC over a WebSocket, on 127.0.0.1 only. It answers what
// a transfer asks of a node from recorded and made-up values, records every request, and takes nothing anywhere: no
// transaction it is sent goes further than its log (and, with `--keep`, a folder of its own), and it reaches no other
// server. Node 18 or later, no dependency.
//
//   node scripts/stand-in-node.mjs --port P --metadata <state_getMetadata's bytes> --log <requests.jsonl>
//        [--genesis HEX] [--best H] [--root H:HEX] [--keep DIR]
//
// The node's chain: the genesis given (the Preprod genesis by default), blocks 1 to H + 5 (H = 1,000 by default) whose
// hashes are SHA-256("stand-in block <n>"), H the best; each block's Zswap root is SHA-256("stand-in root <n>") read as
// a little-endian integer, its top four bits cleared, or, for a height named by `--root`, the 32 bytes given (hex,
// little-endian, as a wallet's manifest writes `paths.root`): so a made-up chain's root can be the node's. With
// `--keep`, the transaction each validation and submission carries is written there, out of its extrinsic
// (`validated-<n>.bin`, `submitted-<n>.bin`), for a verifier. `state_getMetadata` answers the metadata given (recorded
// from a real node). The path of the socket's address chooses how a validation (`state_call` of
// `TaggedTransactionQueue_validate_transaction`) and a submission (`author_submitAndWatchExtrinsic`) are answered:
//
//   /accept     valid;                         submission: ready, in block H + 1, finalized H + 1
//   /refuse     invalid, Payment;              submission: refused at once (error 1010, "Invalid Transaction")
//   /custom     invalid, Custom 42;            submission: ready, then "invalid"
//   /unknown    unknown, NoUnsignedValidator;  submission: ready, then "dropped"
//   /usurped    valid;                         submission: ready, then usurped
//   /retracted  valid;                         submission: in block H + 1, retracted, in block H + 2, finalized H + 2
//   /no-final   valid;                         submission: in block H + 1, and nothing more
//   /early      valid;                         submission: its first notifications sent before the subscription's answer
//   /close      the socket is closed when its first request arrives
//   /taken-then-invalid   valid;                submission: ready, then "invalid"
//   /refused-at-submit    valid;                submission: refused at once (error 1010, "Invalid Transaction")
//   /expired-root  the first validation on this path invalid, Custom 241 (an unknown Merkle root, ledger 9's code),
//                  the next ones valid;         submission: ready, in block H + 1, finalized H + 1
//   /silent     the socket opens and no request is answered
//   /silent-submit  every read and validation answered (valid); a submission never answered
//   /header-error   valid;                     submission: ready, in block H + 1, finalized H + 1; the header of block
//                  H + 1 answered with an error whose words read like a refusal (error -32000, "the node reports the
//                  transaction as invalid")
//
// Each request is a line of `--log`: the path, the method, its parameters (a long text replaced by its length and
// SHA-256), and for a validation or a submission the SHA-256 of the extrinsic it carries. A plain GET of
// `/__stand-in/log` on the same port answers the log's lines, for a test on an emulator, which cannot read this Mac's
// files (the app's dApp tests, spec 00104, Part 4); any other plain request is answered 426.
// Copied from the iOS wallet's scripts/ (umbra-ios-client 70365fb with the route names of UmbraDB 07fe26334).

import { createHash } from "node:crypto";
import { appendFileSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { createServer } from "node:http";
import { parseArgs } from "node:util";

const { values } = parseArgs({
  options: {
    port: { type: "string" },
    metadata: { type: "string" },
    log: { type: "string" },
    genesis: { type: "string", default: "df831b09a8baa92badf47762ce5ac439b7e47e3ed3d39600cfdd44fad552361b" },
    best: { type: "string", default: "1000" },
    root: { type: "string", multiple: true, default: [] },
    keep: { type: "string" },
  },
});
if (values.port === undefined || values.metadata === undefined || values.log === undefined) {
  process.stderr.write("usage: stand-in-node.mjs --port P --metadata FILE --log FILE [--genesis HEX] [--best H]\n");
  process.exit(2);
}
const metadataHex = `0x${readFileSync(values.metadata).toString("hex")}`;
const BEST = Number(values.best);
/** Roots given by height (`--root H:HEX`), little-endian bytes. */
const ROOTS = new Map(values.root.map((r) => { const [h, hex] = r.split(":"); return [Number(h), Buffer.from(hex.replace(/^0x/, ""), "hex")]; }));
if (values.keep !== undefined) mkdirSync(values.keep, { recursive: true });
let kept = 0;
/** Validations answered, by the path of the socket they came on. */
const validations = new Map();
const GENESIS = `0x${values.genesis.replace(/^0x/, "")}`;
writeFileSync(values.log, "");

const sha256 = (text) => createHash("sha256").update(text).digest();
const blockHash = (n) => (n === 0 ? GENESIS : `0x${sha256(`stand-in block ${n}`).toString("hex")}`);
const heights = new Map(Array.from({ length: BEST + 6 }, (_, n) => [blockHash(n), n]));
/** A block's Zswap root in SCALE compact form, as the node's `midnight_zswapStateRoot` gives it: a list of numbers. */
function rootOf(n) {
  const le = ROOTS.has(n) ? Buffer.from(ROOTS.get(n)) : Buffer.from(sha256(`stand-in root ${n}`));
  if (!ROOTS.has(n)) le[31] &= 0x0f;
  let length = 32;
  while (length > 4 && le[length - 1] === 0) length--;
  return [((length - 4) << 2) | 3, ...le.subarray(0, length)];
}
const short = (v) => (typeof v === "string" && v.length > 120 ? { characters: v.length, sha256: sha256(v).toString("hex") } : v);

/** A SCALE compact integer at `at` of `bytes`: its value and the bytes it takes. */
function compactAt(bytes, at) {
  const mode = bytes[at] & 3;
  if (mode === 0) return [bytes[at] >> 2, 1];
  if (mode === 1) return [bytes.readUInt16LE(at) >> 2, 2];
  if (mode === 2) return [bytes.readUInt32LE(at) >>> 2, 4];
  const n = (bytes[at] >> 2) + 4;
  let v = 0;
  for (let i = n - 1; i >= 0; i--) v = v * 256 + bytes[at + 1 + i];
  return [v, 1 + n];
}

/** The transaction an unsigned `send_mn_transaction` extrinsic carries: compact(length) ‖ 4 ‖ pallet ‖ call ‖ compact(n) ‖ bytes. */
function transactionOf(extrinsic) {
  const [, a] = compactAt(extrinsic, 0);
  const [n, b] = compactAt(extrinsic, a + 3);
  return extrinsic.subarray(a + 3 + b, a + 3 + b + n);
}

/** Keeps the transaction an extrinsic carries in `--keep`, when it is given. */
function keep(kind, extrinsic) {
  if (values.keep === undefined) return undefined;
  const name = `${kind}-${++kept}.bin`;
  writeFileSync(join(values.keep, name), transactionOf(extrinsic));
  return name;
}
const record = (line) => appendFileSync(values.log, `${JSON.stringify(line)}\n`);

// The WebSocket (RFC 6455, text frames, server side), as `scripts/stand-in-server.mjs` writes and reads its frames.
const WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
function wsFrame(opcode, payload) {
  const n = payload.length;
  const head = n < 126 ? Buffer.from([0x80 | opcode, n]) : n < 65536 ? Buffer.from([0x80 | opcode, 126, n >> 8, n & 0xff]) : Buffer.concat([Buffer.from([0x80 | opcode, 127]), (() => { const b = Buffer.alloc(8); b.writeBigUInt64BE(BigInt(n)); return b; })()]);
  return Buffer.concat([head, payload]);
}

const server = createServer((req, res) => {
  if (req.method === "GET" && (req.url ?? "").split("?")[0] === "/__stand-in/log") {
    let text = "";
    try {
      text = readFileSync(values.log, "utf8");
    } catch {
      // No request logged yet.
    }
    res.writeHead(200, { "content-type": "application/x-ndjson", "cache-control": "no-store" });
    res.end(text);
    return;
  }
  res.writeHead(426, { "content-type": "text/plain" });
  res.end("a WebSocket only\n");
});
const sockets = new Set();
let subscriptions = 0;
server.on("upgrade", (req, socket, head) => {
  sockets.add(socket);
  socket.on("close", () => sockets.delete(socket));
  const path = (req.url ?? "/").split("?")[0];
  if (req.headers["sec-websocket-key"] === undefined) {
    socket.destroy();
    return;
  }
  const accept = createHash("sha1").update(`${req.headers["sec-websocket-key"]}${WS_GUID}`).digest("base64");
  socket.write(`HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${accept}\r\n\r\n`);
  let open = true;
  const send = (value) => {
    if (open) socket.write(wsFrame(1, Buffer.from(JSON.stringify(value), "utf8")));
  };
  const end = () => {
    if (!open) return;
    open = false;
    try { socket.end(wsFrame(8, Buffer.alloc(0))); } catch {}
  };
  const later = (ms, f) => setTimeout(() => { if (open) f(); }, ms);
  const notify = (subscription, result) => send({ jsonrpc: "2.0", method: "author_extrinsicUpdate", params: { subscription, result } });

  function answer(m) {
    const reply = (result) => send({ jsonrpc: "2.0", id: m.id, result });
    const refuse = (code, message, data) => send({ jsonrpc: "2.0", id: m.id, error: { code, message, ...(data === undefined ? {} : { data }) } });
    const params = Array.isArray(m.params) ? m.params : [];
    const line = { path, method: m.method, params: params.map(short) };
    if (path === "/close") {
      record({ ...line, note: "closed without an answer" });
      end();
      socket.destroy();
      return;
    }
    if (path === "/silent") {
      record({ ...line, note: "not answered" });
      return;
    }
    switch (m.method) {
      case "system_chain":
        record(line);
        return reply("Stand-in node");
      case "chain_getBlockHash": {
        record(line);
        if (params.length === 0 || params[0] === null) return reply(blockHash(BEST));
        const n = Number(params[0]);
        return reply(n <= BEST + 5 ? blockHash(n) : null);
      }
      case "chain_getHeader": {
        record(line);
        const n = heights.get(params[0] ?? blockHash(BEST));
        if (n === undefined) return reply(null);
        if (path === "/header-error" && n === BEST + 1) return refuse(-32000, "the node reports the transaction as invalid");
        return reply({ number: `0x${n.toString(16)}`, parentHash: blockHash(Math.max(0, n - 1)), stateRoot: `0x${"00".repeat(32)}`, extrinsicsRoot: `0x${"00".repeat(32)}`, digest: { logs: [] } });
      }
      case "midnight_zswapStateRoot": {
        record(line);
        const n = heights.get(params[0]);
        if (n === undefined) return refuse(-32000, "unknown block");
        return reply(rootOf(n));
      }
      case "state_getMetadata":
        record(line);
        return reply(metadataHex);
      case "state_call": {
        const input = Buffer.from(String(params[1] ?? "").replace(/^0x/, ""), "hex");
        const extrinsic = input.subarray(1, input.length - 32);
        const file = params[0] === "TaggedTransactionQueue_validate_transaction" ? keep("validated", extrinsic) : undefined;
        record({ ...line, extrinsicSha256: sha256(extrinsic).toString("hex"), extrinsicBytes: extrinsic.length, at: params[2], ...(file ? { kept: file } : {}) });
        if (params[0] !== "TaggedTransactionQueue_validate_transaction") return refuse(-32000, `the stand-in does not answer ${params[0]}`);
        validations.set(path, (validations.get(path) ?? 0) + 1);
        if (path === "/expired-root" && validations.get(path) === 1) return reply("0x010007f1");
        const verdicts = { "/refuse": "0x010001", "/custom": "0x0100072a", "/unknown": "0x010101" };
        // Valid: priority, requires (none), provides (one tag), longevity, propagate.
        return reply(verdicts[path] ?? `0x00${"0000000000000000"}00${"04"}${"10"}${"01020304"}${"4000000000000000"}01`);
      }
      case "author_submitAndWatchExtrinsic": {
        const extrinsic = Buffer.from(String(params[0] ?? "").replace(/^0x/, ""), "hex");
        const file = keep("submitted", extrinsic);
        record({ ...line, extrinsicSha256: sha256(extrinsic).toString("hex"), extrinsicBytes: extrinsic.length, note: "kept in this log only; sent nowhere", ...(file ? { kept: file } : {}) });
        if (path === "/refuse" || path === "/refused-at-submit") return refuse(1010, "Invalid Transaction", "Transaction has a bad signature");
        if (path === "/silent-submit") return;
        const id = `stand-in-${++subscriptions}`;
        const steps = {
          "/accept": ["ready", { inBlock: blockHash(BEST + 1) }, { finalized: blockHash(BEST + 1) }],
          "/custom": ["ready", "invalid"],
          "/taken-then-invalid": ["ready", "invalid"],
          "/unknown": ["ready", "dropped"],
          "/usurped": ["ready", { usurped: blockHash(BEST + 1) }],
          "/retracted": [{ inBlock: blockHash(BEST + 1) }, { retracted: blockHash(BEST + 1) }, { inBlock: blockHash(BEST + 2) }, { finalized: blockHash(BEST + 2) }],
          "/no-final": ["ready", { inBlock: blockHash(BEST + 1) }],
          "/early": ["ready", { inBlock: blockHash(BEST + 1) }, { finalized: blockHash(BEST + 1) }],
        }[path] ?? ["ready", { inBlock: blockHash(BEST + 1) }, { finalized: blockHash(BEST + 1) }];
        if (path === "/early") {
          notify(id, steps[0]);
          notify(id, steps[1]);
          later(30, () => reply(id));
          later(80, () => notify(id, steps[2]));
          return;
        }
        reply(id);
        steps.forEach((s, i) => later(40 * (i + 1), () => notify(id, s)));
        return;
      }
      default:
        record({ ...line, note: "not answered" });
        return refuse(-32601, "Method not found");
    }
  }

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
        let m;
        try { m = JSON.parse(payload.toString("utf8")); } catch { continue; }
        answer(m);
      } else if (opcode === 8) {
        end();
      } else if (opcode === 9) {
        socket.write(wsFrame(10, payload));
      }
    }
  });
  socket.on("close", () => { open = false; });
  socket.on("error", () => { open = false; });
});

server.listen(Number(values.port), "127.0.0.1", () => process.stdout.write(`stand-in node on 127.0.0.1:${values.port}, best block ${BEST}\n`));
const stop = () => {
  for (const socket of sockets) socket.destroy();
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(0), 2000).unref();
};
process.on("SIGTERM", stop);
process.on("SIGINT", stop);
