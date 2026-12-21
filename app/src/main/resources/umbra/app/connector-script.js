// The script the dApp modal injects at every document's start (`ConnectorScript.kt` fills in the %…% names). In the top
// frame only, it puts the wallet under its own key of `window.midnight`, with the DApp Connector API 4.1.0's objects as
// the web wallet's shim gives them: a connected API whose methods are calls to the app, proving providers whose `check`
// and `prove` are calls too, and errors of the API's type (`{type, code, reason, message}`).
//
// Calls reach the app through the bridge object `%HANDLER%` (`addWebMessageListener`'s), captured here before the
// page's own scripts run. Each message is JSON text and carries an id; the app's reply comes back through the same
// object with that id. Each call carries the document's token, received from the app at the hello. Byte arrays cross
// as `{"$bytes": base64}`, big integers as `{"$bigint": decimal}`, `undefined` as `{"$undefined": true}`.
//
// The app asks the page's key material provider for a circuit's pieces with a message of its own (`ask`), answered only
// with this document's token, through the bridge with the ask's id. A page restored from the back-forward cache says
// hello again: the connections made before fail `Disconnected`.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Connector/ConnectorScript.swift (its script).
(() => {
  "use strict";
  const bridge = window["%HANDLER%"];
  if (!bridge || typeof bridge.postMessage !== "function" || window.top !== window) return;
  const send = bridge.postMessage.bind(bridge);
  const listen = bridge.addEventListener.bind(bridge);
  const CODES = ["InternalError", "Rejected", "InvalidRequest", "PermissionRejected", "Disconnected", "InsufficientFunds"];
  const MATERIAL_CALLS = ["getZKIR", "getProverKey", "getVerifierKey"];
  const METHODS = [%METHODS%];
  const apiError = (code, reason) => {
    const why = typeof reason === "string" ? reason : String(reason);
    return Object.assign(new Error(why), { type: "DAppConnectorAPIError", code: CODES.includes(code) ? code : "InternalError", reason: why });
  };
  const toBase64 = (bytes) => {
    let text = "";
    for (let i = 0; i < bytes.length; i += 0x8000) text += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
    return btoa(text);
  };
  const fromBase64 = (text) => {
    const s = atob(text);
    const out = new Uint8Array(s.length);
    for (let i = 0; i < s.length; i++) out[i] = s.charCodeAt(i);
    return out;
  };
  const encode = (value) => {
    if (value === undefined || typeof value === "function") return { $undefined: true };
    if (typeof value === "bigint") return { $bigint: value.toString() };
    if (value instanceof Uint8Array) return { $bytes: toBase64(value) };
    if (Array.isArray(value)) return value.map(encode);
    if (typeof value === "object" && value !== null && Object.getPrototypeOf(value) === Object.prototype) {
      const out = {};
      for (const [key, item] of Object.entries(value)) out[key] = encode(item);
      return out;
    }
    return value;
  };
  const decode = (value) => {
    if (Array.isArray(value)) return value.map(decode);
    if (typeof value === "object" && value !== null) {
      const keys = Object.keys(value);
      if (keys.length === 1 && typeof value.$bytes === "string") return fromBase64(value.$bytes);
      if (keys.length === 1 && typeof value.$bigint === "string") return BigInt(value.$bigint);
      if (keys.length === 1 && "$undefined" in value) return undefined;
      const out = {};
      for (const [key, item] of Object.entries(value)) out[key] = decode(item);
      return out;
    }
    return value;
  };
  const answered = (reply) => {
    if (typeof reply !== "object" || reply === null) throw apiError("InternalError", "the wallet gave no answer");
    if (reply.ok === true) return decode(reply.value);
    const error = reply.error || {};
    throw apiError(error.code, error.reason === undefined ? "the wallet gave no reason" : error.reason);
  };
  const gone = () => apiError("Disconnected", "the wallet's page closed or moved while the call waited: connect again");

  // The messages that wait for the app's reply, by id; each reply settles its message once.
  const waiting = new Map();
  let nextId = 1;
  const post = (message) =>
    new Promise((resolve, reject) => {
      const id = nextId++;
      waiting.set(id, resolve);
      try {
        send(JSON.stringify(Object.assign({ id }, message)));
      } catch (error) {
        waiting.delete(id);
        reject(error);
      }
    });

  // Each hello starts a generation; a connection belongs to the one it was made in.
  let token;
  let hello;
  let generation = 0;
  const keyMaterials = new Map();
  let nextHandle = 1;
  const sayHello = () => {
    token = undefined;
    hello = post({ hello: true }).then(
      (reply) => { token = answered(reply); },
      () => { throw gone(); },
    );
    hello.catch(() => undefined);
  };

  const call = async (method, args, owner) => {
    await hello;
    if (owner !== undefined && owner !== generation) throw apiError("Disconnected", "the page was shown again since this connection was made: connect again");
    let reply;
    try {
      reply = await post({ token, method, args: encode(args) });
    } catch (error) {
      throw gone();
    }
    return answered(reply);
  };

  // A piece of the key material the app asks for, as the answer to its ask.
  const piece = async (asked, handle, name, location, max) => {
    if (asked !== token) return { ok: false, reason: "the page that asked is gone" };
    const provider = keyMaterials.get(handle);
    if (provider === undefined || !MATERIAL_CALLS.includes(name) || typeof location !== "string") {
      return { ok: false, reason: `no key material provider ${String(handle)} for ${String(name)}(${String(location)})` };
    }
    try {
      const bytes = await provider[name](location);
      if (!(bytes instanceof Uint8Array)) return { ok: false, reason: `the key material provider's ${name}(${location}) gave no bytes` };
      // Over the room the wallet has for it: its size alone crosses.
      if (typeof max !== "number" || bytes.byteLength > max) return { ok: false, size: bytes.byteLength };
      return { ok: true, bytes: toBase64(bytes) };
    } catch (error) {
      const reason = error && typeof error.reason === "string" ? error.reason : error && typeof error.message === "string" ? error.message : String(error);
      return { ok: false, reason };
    }
  };

  const ask = async (message) => {
    const reply = await piece(message.token, message.handle, message.piece, message.location, message.max);
    try {
      send(JSON.stringify({ answer: message.ask, reply }));
    } catch (error) {
      // The bridge went with the page: no one waits for the answer.
    }
  };

  listen("message", (event) => {
    let message;
    try {
      message = JSON.parse(event.data);
    } catch (error) {
      return;
    }
    if (typeof message !== "object" || message === null) return;
    if (typeof message.ask === "number") {
      ask(message);
      return;
    }
    const settle = waiting.get(message.id);
    if (settle === undefined) return;
    waiting.delete(message.id);
    settle(message.reply);
  });

  sayHello();
  window.addEventListener("pageshow", (event) => {
    if (!event.persisted) return;
    generation += 1;
    keyMaterials.clear();
    sayHello();
  });

  const provingProvider = (handle, owner) =>
    Object.freeze({
      check: async (preimage, location) => call("check", [handle, preimage, location], owner),
      prove: async (preimage, location, overwriteBindingInput) => call("prove", [handle, preimage, location, overwriteBindingInput], owner),
    });

  const connection = (owner) => {
    const api = {};
    for (const method of METHODS) api[method] = (...args) => call(method, args, owner);
    api.getConnectionStatus = async () => (owner === generation ? call("getConnectionStatus", [], owner) : { status: "disconnected" });
    api.getProvingProvider = async (provider) => {
      if (MATERIAL_CALLS.some((name) => typeof (provider && provider[name]) !== "function")) {
        throw apiError("InvalidRequest", `a key material provider needs the functions ${MATERIAL_CALLS.join(", ")}`);
      }
      const keyMaterial = `kmp-${nextHandle++}`;
      keyMaterials.set(keyMaterial, provider);
      try {
        const answer = await call("getProvingProvider", [{ keyMaterial }], owner);
        if (typeof (answer && answer.provingProvider) !== "string") throw apiError("InternalError", "the wallet answered getProvingProvider without a handle");
        return provingProvider(answer.provingProvider, owner);
      } catch (error) {
        keyMaterials.delete(keyMaterial);
        throw error;
      }
    };
    return Object.freeze(api);
  };

  const wallet = Object.freeze({
    rdns: "%RDNS%",
    name: "%NAME%",
    icon: "%ICON%",
    apiVersion: "%VERSION%",
    connect: async (networkId) => {
      await hello;
      const owner = generation;
      await call("connect", [networkId], owner);
      return connection(owner);
    },
  });
  if (typeof window.midnight !== "object" || window.midnight === null) window.midnight = {};
  Object.defineProperty(window.midnight, "%KEY%", { value: wallet, enumerable: true, configurable: false, writable: false });
})();
