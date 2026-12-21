#!/usr/bin/env node
// A stand-in dApp for the app's dApp tests (spec 00104, Part 4; app/src/androidTest/kotlin/umbra/app/DappUITests.kt): a
// page on 127.0.0.1 that calls the wallet the app injects (`window.midnight`, the entry whose rdns is the app's) one
// button at a time and writes each answer on a line of its own ("connect: connected", "balance: InsufficientFunds: …"),
// so a test reads it. It holds the example dApp's counter on the transfer fixture's chain
// (wallet/src/test/resources/fixtures/dapp-counter.json): the deploy midnight-js hands a wallet, and one check and one
// proof of `increment` with its key material, which the page gives the wallet's proving provider, and a verifier key over
// the wallet's limit. Nothing here reaches another server.
//
//   GET /go           302 to /page.html (a dApp reached through a redirect)
//   GET /page.html    the page; ?network=<id> sets the network it connects to (default the fixture's, local-test)
//   GET /frame.html   a frame the page shows from another origin (localhost instead of 127.0.0.1): it posts to the app's
//                     bridge object itself, with a made-up token, and tells the page what it was answered
//   GET /other.html   another page of the same origin, for a navigation
//
// It listens on 127.0.0.1, and on ::1 for the frame's origin when the Mac has it; the emulator reaches it at the same
// address through `adb reverse`. Each request is a line of the log. Node 18 or later, no dependency.
//
//   node scripts/stand-in-dapp.mjs --port <free port above 10000> --fixture <dapp-counter.json> [--log requests.jsonl]
//
// Copied from the iOS wallet's scripts/stand-in-dapp.mjs, with the Android app's rdns and a frame that posts through
// Android's bridge object (`umbraConnector`, a message with an id, answered with that id) where the iOS one calls
// WebKit's message handler.

import { appendFileSync, readFileSync } from "node:fs";
import { createServer } from "node:http";
import { parseArgs } from "node:util";

const { values } = parseArgs({ options: { port: { type: "string" }, fixture: { type: "string" }, log: { type: "string" } } });
const port = Number(values.port);
if (!(port > 10000) || !values.fixture) {
  console.error("usage: node stand-in-dapp.mjs --port <free port above 10000> --fixture <dapp-counter.json> [--log <file>]");
  process.exit(2);
}
const fixture = JSON.parse(readFileSync(values.fixture, "utf8"));

const RDNS = "io.github.midnight-experiments.umbra-android-client";

const page = `<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Stand-in dApp</title>
<style>
body { font: 13px -apple-system, sans-serif; margin: 6px 8px; }
button { font: 13px -apple-system, sans-serif; padding: 3px 7px; margin: 1px 0; }
p { margin: 0 0 4px; overflow-wrap: anywhere; }
</style></head>
<body>
<p id="entry">entry: none yet</p>
<div><button id="connect">Connect</button> <button id="connect-leave">Connect then leave</button> <button id="status">Status</button></div>
<p id="r-connect">connect: -</p><p id="r-connect-leave">connect-leave: -</p><p id="r-status">status: -</p>
<div><button id="read">Read</button> <button id="signdata">Sign data</button> <button id="frame">Frame</button></div>
<p id="r-read">read: -</p><p id="r-signdata">signdata: -</p><p id="r-frame">frame: -</p>
<div><button id="balance">Balance deploy</button> <button id="transfer">Transfer</button></div>
<p id="r-balance">balance: -</p><p id="r-transfer">transfer: -</p>
<div><button id="submit-returned">Submit returned</button> <button id="submit-other">Submit other</button></div>
<p id="r-submit-returned">submit-returned: -</p><p id="r-submit-other">submit-other: -</p>
<div><button id="provider">Provider</button> <button id="check">Check</button> <button id="prove">Prove</button> <button id="wallet-check">Wallet check</button> <button id="prove-big">Prove big</button></div>
<p id="r-provider">provider: -</p><p id="r-check">check: -</p><p id="r-prove">prove: -</p><p id="r-wallet-check">wallet-check: -</p><p id="r-prove-big">prove-big: -</p>
<script type="module">
const fixture = ${JSON.stringify({ network: fixture.network, recipient: fixture.recipient, deploy: fixture.deploy, circuit: fixture.circuit })};
const network = new URLSearchParams(location.search).get("network") ?? fixture.network;
const $ = (id) => document.getElementById(id);
const show = (id, text) => { $("r-" + id).textContent = id + ": " + text; };
const why = (e) => (e && typeof e === "object" && "code" in e ? e.code + ": " + e.reason : "threw " + String(e && e.message ? e.message : e));
const bytes64 = (s) => Uint8Array.from(atob(s), (c) => c.charCodeAt(0));
const bytesHex = (h) => Uint8Array.from(h.match(/../g), (x) => parseInt(x, 16));
const entries = Object.values(window.midnight ?? {});
const entry = entries.find((w) => w && w.rdns === "${RDNS}");
$("entry").textContent = "entry: " + (entry ? entry.name + " " + entry.apiVersion + "; " + entries.length + " in window.midnight" : "none");
let api, balanced, provider, asks = 0;
const keyMaterial = {
  getZKIR: async (location) => { asks += 1; return location === fixture.circuit.keyLocation ? bytes64(fixture.circuit.ir) : undefined; },
  getProverKey: async (location) => { asks += 1; return location === fixture.circuit.keyLocation ? bytes64(fixture.circuit.proverKey) : undefined; },
  getVerifierKey: async (location) => { asks += 1; return location === fixture.circuit.keyLocation ? bytes64(fixture.circuit.verifierKey) : undefined; },
};
const act = (id, work) => $(id).addEventListener("click", async () => {
  show(id, "waiting");
  try { show(id, await work()); } catch (e) { show(id, why(e)); }
});
act("connect", async () => { api = await entry.connect(network); return "connected"; });
act("connect-leave", async () => { setTimeout(() => location.assign("/other.html"), 4000); api = await entry.connect(network); return "connected"; });
act("status", async () => JSON.stringify(await api.getConnectionStatus()));
act("read", async () => {
  const c = await api.getConfiguration();
  const s = await api.getShieldedAddresses();
  const u = await api.getUnshieldedAddress();
  const d = await api.getDustAddress();
  const b = await api.getShieldedBalances();
  const dust = await api.getDustBalance();
  return [c.networkId, s.shieldedAddress.split("1")[0], s.shieldedCoinPublicKey.split("1")[0],
    s.shieldedEncryptionPublicKey.split("1")[0], u.unshieldedAddress.split("1")[0], d.dustAddress.split("1")[0],
    Object.keys(b).length + " token types", "dust cap " + (dust.cap > 0n ? "above 0" : "0") + " balance " + (dust.balance > 0n ? "above 0" : "0")].join("; ");
});
act("signdata", async () => { await api.signData("00", { encoding: "hex", keyType: "unshielded" }); return "signed"; });
act("frame", () => new Promise((resolve) => {
  addEventListener("message", (event) => { if (event.data && event.data.frame) resolve(event.data.frame); }, { once: true });
  const frame = document.createElement("iframe");
  frame.src = "http://localhost:" + location.port + "/frame.html";
  frame.width = "1"; frame.height = "1";
  document.body.append(frame);
}));
act("balance", async () => { const r = await api.balanceUnsealedTransaction(fixture.deploy); balanced = r.tx; return "balanced " + r.tx.length + " hex digits"; });
act("transfer", async () => {
  const r = await api.makeTransfer([{ kind: "shielded", type: "00".repeat(32), value: 1n, recipient: fixture.recipient }]);
  return "transfer " + r.tx.length + " hex digits";
});
act("submit-returned", async () => { await api.submitTransaction(balanced); return "submitted"; });
act("submit-other", async () => { await api.submitTransaction("00ff"); return "submitted"; });
act("provider", async () => { provider = await api.getProvingProvider(keyMaterial); return typeof provider.check + " " + typeof provider.prove; });
act("check", async () => {
  const r = await provider.check(bytesHex(fixture.circuit.checkPreimage), fixture.circuit.keyLocation);
  return r.length + " values, " + r.filter((v) => v === undefined).length + " undefined; asks " + asks;
});
act("prove", async () => {
  const proof = await provider.prove(bytesHex(fixture.circuit.provePreimage), fixture.circuit.keyLocation, BigInt(fixture.circuit.overwriteBindingInput));
  return "proof " + proof.length + " bytes; asks " + asks;
});
// A provider whose verifier key (2 MiB) is over the wallet's limit (1 MiB): refused with its size before it crosses.
act("prove-big", async () => {
  const big = await api.getProvingProvider({ ...keyMaterial, getVerifierKey: async () => new Uint8Array(2 << 20) });
  await big.prove(bytesHex(fixture.circuit.provePreimage), fixture.circuit.keyLocation, BigInt(fixture.circuit.overwriteBindingInput));
  return "proved";
});
act("wallet-check", async () => {
  const before = asks;
  try { await provider.check(new Uint8Array([1, 2, 3]), "midnight/dust/spend"); return "checked; asks " + (asks - before); }
  catch (e) { return why(e) + "; asks " + (asks - before); }
});
</script>
</body></html>
`;

const frame = `<!doctype html><html><head><meta charset="utf-8"></head><body><script>
(async () => {
  const bridge = window.umbraConnector;
  const entries = window.midnight ? Object.keys(window.midnight).length : 0;
  let answer;
  if (!bridge) answer = "no bridge";
  else {
    try {
      const reply = await new Promise((resolve) => {
        bridge.addEventListener("message", (event) => {
          const message = JSON.parse(event.data);
          if (message.id === 1) resolve(message.reply);
        });
        bridge.postMessage(JSON.stringify({ id: 1, token: "made-up", method: "connect", args: ["${fixture.network}"] }));
      });
      answer = JSON.stringify(reply);
    } catch (e) { answer = "threw " + e; }
  }
  parent.postMessage({ frame: "entries " + entries + "; " + answer }, "*");
})();
</script></body></html>
`;

const other = `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Another page</title></head><body><p id="other">other: another page of the stand-in dApp</p></body></html>
`;

const handle = (request, response) => {
  const url = new URL(request.url, `http://127.0.0.1:${port}`);
  const answer = (status, headers, body) => {
    response.writeHead(status, { "cache-control": "no-store", ...headers });
    response.end(body);
    if (values.log) {
      appendFileSync(values.log, JSON.stringify({ at: new Date().toISOString(), method: request.method, host: request.headers.host, path: url.pathname, status }) + "\n");
    }
  };
  const html = { "content-type": "text/html; charset=utf-8" };
  if (request.method !== "GET") return answer(405, {}, "");
  switch (url.pathname) {
    case "/go": return answer(302, { location: "/page.html" }, "");
    case "/page.html": return answer(200, html, page);
    case "/frame.html": return answer(200, html, frame);
    case "/other.html": return answer(200, html, other);
    default: return answer(404, {}, "");
  }
};
createServer(handle).listen(port, "127.0.0.1", () => console.log(`stand-in dApp on http://127.0.0.1:${port}/go`));
// The frame's origin is localhost, which can resolve to ::1: the same pages there, when this Mac has ::1.
createServer(handle).on("error", () => {}).listen(port, "::1");
