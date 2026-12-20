#!/usr/bin/env node
// A stand-in for the proving material's source (Midnight's data provider, https://srs.midnight.network/) for the app's
// tests: it listens on 127.0.0.1 only and serves the files of a folder holding the material under the data provider's
// names (`zswap/10/spend.prover`, `bls_midnight_2p15`, …), so the tests download the 29.9 MB from this Mac and the data
// provider is not asked. The first part of the path chooses how it answers, one way at a time; the rest is the file's
// name:
//
//   /good/<name>      the file as it is
//   /missing/<name>   404 for dust/10/spend.prover, the others as they are
//   /cut/<name>       for zswap/10/output.prover: the headers give the whole length, half the bytes are sent, then the
//                     connection is closed; the others as they are
//   /short/<name>     for zswap/10/output.prover: its first half, with that length in the headers; the others as they are
//   /other/<name>     for bls_midnight_2p13: one byte changed, the same length; the others as they are
//   /slow/<name>      the file as it is, sent in 64 KiB pieces 20 ms apart (a download that can be watched)
//   GET /__requests   {"files": the number of file requests answered so far, by way}
//
// Each file request is a line of the log (`--log`): the way, the name, the status and the bytes sent. Node 18 or later,
// no dependency.
//
//   node scripts/stand-in-material.mjs --material <folder> --port <free port above 10000> [--log requests.jsonl]
// Copied from the iOS wallet's scripts/ (umbra-ios-client 70365fb with the route names of UmbraDB 07fe26334).

import { createServer } from "node:http";
import { appendFileSync, readFileSync, statSync } from "node:fs";
import { join, normalize, sep } from "node:path";

const args = process.argv.slice(2);
const flag = (name) => {
  const i = args.indexOf(name);
  return i === -1 ? undefined : args[i + 1];
};
const folder = flag("--material");
const port = Number(flag("--port"));
const log = flag("--log");
if (!folder || !(port > 10000)) {
  console.error("usage: node stand-in-material.mjs --material <folder> --port <free port above 10000> [--log <file>]");
  process.exit(2);
}

const ways = new Set(["good", "missing", "cut", "short", "other", "slow"]);
const counts = {};
const record = (entry) => {
  if (log) appendFileSync(log, JSON.stringify({ at: new Date().toISOString(), ...entry }) + "\n");
};

const server = createServer((request, response) => {
  const url = new URL(request.url, "http://127.0.0.1");
  if (url.pathname === "/__requests") {
    response.writeHead(200, { "content-type": "application/json" });
    response.end(JSON.stringify({ files: counts }));
    return;
  }
  const [, way, ...rest] = url.pathname.split("/");
  const name = rest.join("/");
  const file = normalize(join(folder, name));
  if (!ways.has(way) || name === "" || !file.startsWith(normalize(folder) + sep) || request.method !== "GET") {
    response.writeHead(404).end();
    return;
  }
  counts[way] = (counts[way] ?? 0) + 1;
  let bytes;
  try {
    if (!statSync(file).isFile()) throw new Error("not a file");
    bytes = readFileSync(file);
  } catch {
    record({ way, name, status: 404 });
    response.writeHead(404).end();
    return;
  }
  if (way === "missing" && name === "dust/10/spend.prover") {
    record({ way, name, status: 404 });
    response.writeHead(404).end();
    return;
  }
  if (way === "cut" && name === "zswap/10/output.prover") {
    const half = Math.floor(bytes.length / 2);
    record({ way, name, status: 200, sent: half, declared: bytes.length });
    response.writeHead(200, { "content-type": "application/octet-stream", "content-length": bytes.length });
    response.write(bytes.subarray(0, half), () => setTimeout(() => request.socket.destroy(), 50));
    return;
  }
  if (way === "short" && name === "zswap/10/output.prover") bytes = bytes.subarray(0, Math.floor(bytes.length / 2));
  if (way === "other" && name === "bls_midnight_2p13") {
    bytes = Buffer.from(bytes);
    bytes[Math.floor(bytes.length / 2)] ^= 0x01;
  }
  record({ way, name, status: 200, sent: bytes.length });
  response.writeHead(200, { "content-type": "application/octet-stream", "content-length": bytes.length });
  if (way !== "slow") {
    response.end(bytes);
    return;
  }
  let at = 0;
  const next = () => {
    if (at >= bytes.length) return response.end();
    response.write(bytes.subarray(at, at + 65536));
    at += 65536;
    setTimeout(next, 20);
  };
  next();
});
server.listen(port, "127.0.0.1", () => console.log(`stand-in material on http://127.0.0.1:${port}, serving ${folder}`));
for (const signal of ["SIGINT", "SIGTERM"]) process.on(signal, () => server.close(() => process.exit(0)));
