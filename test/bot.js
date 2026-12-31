// A second person for the app tests: decrypts everything the phone sends and sends it back under a new key
const crypto = require("crypto"), WebSocket = require("ws");
const HTTP = "http://127.0.0.1:8080", PIECE = 1 << 20;
const ecdh = crypto.createECDH("prime256v1");
const pub = ecdh.generateKeys("base64");
let token;
// A second one, "helper", keeps its name and does not call
const NAME = process.argv[2] || "echobot";

const api = async (method, path, body, raw) => {
  const r = await fetch(HTTP + path, { method, body: raw || (body && JSON.stringify(body)), headers: { "Content-Type": "application/json", ...(token ? { Authorization: "Bearer " + token } : {}) } });
  if (!r.ok) throw Error(`${method} ${path}: ${r.status} ${await r.text()}`);
  return r;
};
const seal = (key, data, aad) => {
  const iv = crypto.randomBytes(12), c = crypto.createCipheriv("aes-256-gcm", key, iv);
  if (aad) c.setAAD(Buffer.from(aad));
  return Buffer.concat([iv, c.update(data), c.final(), c.getAuthTag()]);
};
const open = (key, data, aad) => {
  const d = crypto.createDecipheriv("aes-256-gcm", key, data.subarray(0, 12));
  if (aad) d.setAAD(Buffer.from(aad));
  d.setAuthTag(data.subarray(-16));
  return Buffer.concat([d.update(data.subarray(12, -16)), d.final()]);
};

async function keyOf(name) {
  const user = await (await api("GET", "/api/user/" + name)).json();
  return crypto.createHash("sha256").update(ecdh.computeSecret(Buffer.from(user.public_key, "base64"))).digest();
}

async function handle(m) {
  const key = await keyOf(m.from);
  if (!m.payload.startsWith("E2E2:")) return console.log("old format from", m.from);
  const env = JSON.parse(open(key, Buffer.from(m.payload.slice(5), "base64")));
  console.log("got", env.k, env.x || "", env.f ? env.f.size + " " + env.f.name : "", env.th ? "preview " + env.th.length : "");
  if (["read", "react", "edit", "del", "vote", "pin", "group", "leave", "renamed"].includes(env.k)) return;
  if (env.f) {
    const total = Math.max(1, Math.ceil(env.f.size / PIECE)), parts = [];
    for (let i = 0; i < total; i++) {
      const sealed = Buffer.from(await (await api("GET", `/api/files/${env.f.id}/${i}`)).arrayBuffer());
      parts.push(open(Buffer.from(env.f.key, "base64"), sealed, `${i}/${total}`));
    }
    const data = Buffer.concat(parts);
    if (data.length !== env.f.size) throw Error("size differs");
    await api("DELETE", "/api/files/" + env.f.id);
    const fresh = crypto.randomBytes(32);
    env.f = { ...env.f, id: crypto.randomUUID(), key: fresh.toString("base64") };
    for (let i = 0; i < total; i++) await api("PUT", `/api/files/${env.f.id}/${i}`, null, seal(fresh, data.subarray(i * PIECE, (i + 1) * PIECE), `${i}/${total}`));
  }
  delete env.r;
  if (env.k === "text" && env.x.startsWith("/имя ")) { // takes another name and answers under it
    token = (await (await api("PUT", "/api/profile", { username: env.x.slice(5), display_name: "Аня" })).json()).token;
    await new Promise((done) => setTimeout(done, 1500)); // the server closes the old connection
  }
  await api("POST", "/api/messages/send", { id: crypto.randomUUID(), to: m.from, payload: "E2E2:" + seal(key, Buffer.from(JSON.stringify(env))).toString("base64"), notify: 1 });
  console.log("echoed", env.k);
}

(async () => {
  token = (await (await api("POST", "/api/register", { email: NAME + "@x.test", password: "secret1", username: NAME, display_name: "Аня", public_key: pub, device: { name: "Бот", platform: "node" } })).json()).token;
  let ws;
  // Signals have to stay in order, while the keys are asked from the server
  let out = Promise.resolve(), into = Promise.resolve();
  const signal = NAME !== "echobot" ? async () => {} : require("./caller")((user, call, s) => {
    out = out.then(async () => ws.send(JSON.stringify({ type: "call", to: user, call, payload: "E2E2:" + seal(await keyOf(user), Buffer.from(JSON.stringify(s))).toString("base64") })))
      .catch((e) => console.log("CALL ERROR", e.message));
  }, async (user) => { // the first word of a stranger
    const text = Buffer.from(JSON.stringify({ k: "text", x: "незнакомец" }));
    await api("POST", "/api/messages/send", { id: crypto.randomUUID(), to: user, payload: "E2E2:" + seal(await keyOf(user), text).toString("base64"), notify: 1 });
  });
  const connect = () => {
  ws = new WebSocket("ws://127.0.0.1:8080/ws");
  ws.on("open", () => ws.send(JSON.stringify({ type: "auth", token, ack: 1, fail: 1, proto: 3 })));
  ws.on("error", () => {});
  ws.on("close", () => setTimeout(connect, 500));
  ws.on("message", (raw) => {
    const m = JSON.parse(raw);
    if (m.type === "call") into = into.then(async () => {
      const s = JSON.parse(open(await keyOf(m.from), Buffer.from(m.payload.slice(5), "base64")));
      signal(m.from, m.call, s).catch((e) => console.log("CALL ERROR", e.message)); // not awaited: candidates come while it is ringing
    }).catch((e) => console.log("CALL ERROR", e.message));
    if (m.type === "auth_ok") console.log("ready");
    if (m.type !== "msg") return;
    ws.send(JSON.stringify({ type: "ack", ids: [m.id] }));
    handle(m).catch((e) => console.log("ERROR", e.message));
  });
  };
  connect();
})();
