// Server 5: rights, devices, calls, reset, deletion. Starts its own throwaway server on :8099
const crypto = require("crypto"), assert = require("assert"), fs = require("fs"), path = require("path");
const { fork } = require("child_process"), WebSocket = require("ws");
const PORT = 8099, HTTP = `http://127.0.0.1:${PORT}`;
for (const f of ["index.js", "grant.js"]) fs.copyFileSync(path.join(__dirname, "../server", f), path.join(__dirname, f === "index.js" ? "server.js" : f));
const server = fork(path.join(__dirname, "server.js"), {
  execArgv: ["-r", path.join(__dirname, "pgl.js")], silent: true,
  env: { ...process.env, PORT, JWT_SECRET: "test", FILES_DIR: path.join(__dirname, "files5"), FILES_MIN_FREE: "0", TRUST_PROXY: "127.0.0.1", SMTP_USER: "pulse@x.test", SMTP_PASS: "x", TURN_SECRET: "turn", TURN_HOST: "turn.test" }
});
let log = "";
server.stdout.on("data", (d) => { log += d; });
server.stderr.on("data", (d) => { log += d; });
const mails = [], grants = [];
server.on("message", (m) => { if (m.mail) mails.push(m.mail); else grants.shift()(m.done); });
const grant = (...args) => new Promise((done) => { grants.push(done); server.send({ grant: args }); });

const sql = (text, ...values) => new Promise((done) => { grants.push(done); server.send({ sql: text, with: values }); });
let visitor = 0; // every request comes from its own address, the limits have their own test

const wait = (ms) => new Promise((r) => setTimeout(r, ms));
const key = () => crypto.createECDH("prime256v1").generateKeys("base64");
const call = async (method, url, body, token) => {
  const r = await fetch(HTTP + url, { method, body: body && JSON.stringify(body), headers: { "Content-Type": "application/json", "X-Forwarded-For": `10.0.${++visitor >> 8}.${visitor & 255}`, ...(token ? { Authorization: "Bearer " + token } : {}) } });
  return { status: r.status, body: await r.json().catch(() => ({})) };
};
const code = (email) => mails.filter((m) => m.to === email).at(-1).subject.match(/\d{6}/)[0];
const device = (name) => ({ name, platform: "ios" });
async function join(name, extra = { device: device("Телефон") }) {
  const email = `${name}@x.test`;
  assert.equal((await call("POST", "/api/send-code", { email })).status, 200);
  const r = await call("POST", "/api/register", { email, password: "secret1", username: name, display_name: name, public_key: key(), code: code(email), ...extra });
  assert.equal(r.status, 200, JSON.stringify(r.body));
  return r.body.token;
}
const login = (name, extra) => call("POST", "/api/login", { email: `${name}@x.test`, password: "secret1", ...extra });
function live(token, hello = { ack: 1, fail: 1, proto: 3 }) {
  const ws = new WebSocket(`ws://127.0.0.1:${PORT}/ws`), got = [];
  const send = (o) => ws.send(JSON.stringify(o));
  ws.on("open", () => send({ type: "auth", token, ...hello }));
  ws.on("message", (raw) => got.push(JSON.parse(raw)));
  const next = async (type, ms = 3000) => {
    for (const end = Date.now() + ms; Date.now() < end; await wait(10)) {
      const i = got.findIndex((m) => m.type === type);
      if (i >= 0) return got.splice(i, 1)[0];
    }
    return null;
  };
  return { ws, got, send, next, close: () => ws.close() };
}
const say = (token, to, payload, extra) => call("POST", "/api/messages/send", { to, payload, ...extra }, token);
const person = async (name) => (await call("GET", "/api/user/" + name)).body;

(async () => {
  for (let i = 0; i < 100 && !log.includes("listening"); i++) await wait(100);
  assert.equal((await call("GET", "/health")).body.version, "5.0.0");

  // --- No name gives rights
  for (const name of ["pulse_creator", "admin", "support", "owner"]) {
    await call("POST", "/api/send-code", { email: `x${name}@x.test` });
    const r = await call("POST", "/api/register", { email: `x${name}@x.test`, password: "secret1", username: name, code: code(`x${name}@x.test`), public_key: key() });
    assert.equal(r.status, 409, name);
  }
  const anna = await join("anna"), boris = await join("boris");
  assert.equal((await call("PUT", "/api/profile", { username: "pulse_creator", display_name: "x" }, boris)).status, 409);
  assert.equal((await call("PUT", "/api/badges", { username: "boris", badge: "real", on: true }, boris)).status, 403);
  assert.equal((await call("PUT", "/api/aliases", { username: "boris", alias: "admin", on: true }, boris)).status, 403);
  await call("PUT", "/api/profile", { badge: "owner", verified: true, badges: ["owner"] }, boris);
  assert.deepEqual([(await person("boris")).badges, (await person("boris")).badge, (await person("boris")).verified], [[], "", false]);

  // --- The command on the server names the owner; rights follow the id, not the name
  const idOf = async (name) => (await grant("id", name)).split("айди ")[1];
  const annaId = await idOf("anna"), borisId = await idOf("boris");
  assert.match(await grant("owner", "anna"), /ERROR/);
  assert.match(await grant("owner", "anna", borisId), /ERROR/);
  assert.match(await grant("admin", "boris", borisId, "of"), /ERROR/);
  assert.equal(await grant("list"), "Доступ никому не выдан");
  assert.match(await grant("owner", "anna", annaId), /@anna, айди/);
  // A row put into the database by hand, or copied from the owner, gives nothing
  await sql("INSERT INTO admins (user_id, role, seal) SELECT $1, role, seal FROM admins", borisId);
  assert.equal((await person("boris")).badge, "");
  assert.equal((await call("PUT", "/api/badges", { username: "boris", badge: "real", on: true }, boris)).status, 403);
  assert.match(await grant("list"), /ПОДДЕЛКА: @boris/);
  await sql("DELETE FROM admins WHERE user_id = $1", borisId);
  // Only admins see account ids
  const seen = async (token) => [(await call("GET", "/api/user/boris", null, token)).body.account_id, (await call("GET", "/api/users/search?q=boris", null, token)).body[0].account_id];
  assert.deepEqual(await seen(anna), [borisId, borisId]);
  assert.deepEqual(await seen(boris), [undefined, undefined]);
  assert.deepEqual(await seen(), [undefined, undefined]);
  await grant("admin", "boris", borisId);
  assert.deepEqual(await seen(boris), [borisId, borisId]);
  assert.equal((await person("boris")).verified, false);
  await grant("admin", "boris", borisId, "off");
  assert.deepEqual(await seen(boris), [undefined, undefined]);
  assert.equal((await person("boris")).access, undefined);
  assert.equal((await person("anna")).badge, "owner");
  assert.equal((await call("PUT", "/api/badges", { username: "boris", badge: "beta", on: true }, anna)).status, 200);
  assert.equal((await call("PUT", "/api/badges", { username: "boris", badge: "owner", on: true }, anna)).status, 409);
  assert.equal((await call("PUT", "/api/aliases", { username: "anna", alias: "admin", on: true }, anna)).status, 200);
  assert.equal((await call("PUT", "/api/aliases", { username: "boris", alias: "admin", on: true }, anna)).status, 409);
  const renamed = await call("PUT", "/api/profile", { username: "anna_new", display_name: "Аня" }, anna);
  assert.equal(renamed.status, 200);
  const owner = renamed.body.token;
  assert.equal((await person("anna_new")).badge, "owner");
  assert.equal((await person("admin")).username, "anna_new");
  assert.equal((await person("anna")).username, "anna_new"); // the old name still leads to her
  await call("POST", "/api/send-code", { email: "thief@x.test" });
  assert.equal((await call("POST", "/api/register", { email: "thief@x.test", password: "secret1", username: "anna", code: code("thief@x.test"), public_key: key() })).status, 409);
  assert.equal((await call("PUT", "/api/badges", { username: "boris", badge: "help", on: true }, owner)).status, 200);
  assert.deepEqual((await person("boris")).badges.sort(), ["beta", "help"]);
  await call("PUT", "/api/profile", { badge: "help" }, boris);
  assert.equal((await person("boris")).badge, "help");

  assert.equal((await call("GET", "/api/session", null, owner)).body.role, "owner");
  assert.equal((await call("GET", "/api/session", null, boris)).body.role, "");

  // --- A message waiting through a rename comes from the new name
  const clara = await join("clara");
  await say(boris, "clara", "E2E2:AAAA", { id: "before-rename" });
  const boris2 = (await call("PUT", "/api/profile", { username: "boris_new", display_name: "Б" }, boris)).body.token;
  const c = live(clara);
  assert.ok(await c.next("auth_ok"));
  assert.equal((await c.next("msg")).from, "boris_new");

  // --- Second device: waits, gets nothing, is let in, then both get every message
  const mainKey = (await person("clara")).public_key, linkKey = key();
  const second = (await login("clara", { device: device("Планшет"), public_key: linkKey })).body;
  assert.equal(second.linked, false);
  assert.equal((await person("clara")).public_key, mainKey);
  const ask = await c.next("link");
  assert.equal(ask.key, linkKey);
  assert.equal((await say(second.token, "boris_new", "E2E2:AAAA")).status, 403);
  assert.equal((await call("GET", "/api/sessions", null, second.token)).status, 403);
  assert.equal((await call("POST", `/api/sessions/${ask.id}/approve`, { box: "A".repeat(80) }, second.token)).status, 403);
  assert.equal((await call("POST", `/api/sessions/${ask.id}/approve`, { box: "A".repeat(80) }, boris2)).status, 404);
  const c2 = live(second.token);
  assert.equal((await c2.next("auth_ok")).linked, false);
  assert.equal((await call("POST", `/api/sessions/${ask.id}/approve`, { box: "A".repeat(80) }, clara)).status, 200);
  assert.ok(await c2.next("linked"));
  assert.equal((await call("GET", "/api/session", null, second.token)).body.box, "A".repeat(80));
  const b = live(boris2);
  await b.next("auth_ok");
  await say(boris2, "clara", "E2E2:BBBB", { id: "to-both" });
  assert.equal((await c.next("msg")).id, "to-both");
  assert.equal((await c2.next("msg")).id, "to-both");
  c.send({ type: "ack", ids: ["to-both"] });
  assert.equal((await b.next("ack")).delivered, true);
  assert.equal((await call("GET", "/api/messages/pending?ack=1", null, clara)).body.filter((m) => m.id === "to-both").length, 0);
  assert.equal((await call("GET", "/api/messages/pending?ack=1", null, second.token)).body.filter((m) => m.id === "to-both").length, 1);
  // A copy to oneself reaches only the other device
  await say(clara, "clara", "E2E2:SELF", { id: "mine" });
  assert.equal((await c2.next("msg")).id, "mine");
  assert.equal(await c.next("msg", 300), null);

  // --- Calls: relayed, never stored, only between linked devices
  b.send({ type: "call", to: "clara", call: "call-0001", payload: "E2E2:OFFER" });
  assert.equal((await c.next("call")).from, "boris_new");
  assert.equal((await c2.next("call")).payload, "E2E2:OFFER");
  assert.equal((await b.next("call_state")).reached, true);
  b.send({ type: "call", to: "anna_new", call: "call-0002", payload: "E2E2:OFFER" });
  assert.equal((await b.next("call_state")).reached, false);
  const turn = (await call("GET", "/api/turn", null, clara)).body.servers;
  assert.equal(turn[1].credential, crypto.createHmac("sha1", "turn").update(turn[1].username).digest("base64"));
  assert.equal((await call("GET", "/api/turn")).status, 401);

  // --- Ending one device, then all others
  const list = (await call("GET", "/api/sessions", null, clara)).body;
  assert.equal(list.length, 2);
  assert.equal((await call("DELETE", `/api/sessions/${ask.id}`, null, boris2)).status, 200); // someone else's id does nothing
  assert.equal((await call("GET", "/api/sessions", null, clara)).body.length, 2);
  await call("DELETE", `/api/sessions/${ask.id}`, null, clara);
  assert.ok(await c2.next("auth_error"));
  assert.equal((await call("GET", "/api/session", null, second.token)).status, 401);

  // --- An app before 7.0 keeps working, then turns into a session without losing messages
  const old = await join("oldie", {});
  const o = live(old, { ack: 1, fail: 1 });
  assert.ok(await o.next("auth_ok"));
  o.close(); await wait(50);
  await say(boris2, "oldie", "E2E2:OLD", { id: "for-old" });
  const up = (await call("POST", "/api/session", { device: device("Обновлённый") }, old)).body.token;
  assert.equal((await call("GET", "/api/messages/pending?ack=1", null, up)).body[0].id, "for-old");
  assert.equal((await call("GET", "/api/messages/pending?ack=1", null, old)).status, 401);

  // --- Replacing the key without the old phone needs the password and ends other devices
  const lost = (await login("oldie", { device: device("Новый"), public_key: key() })).body, fresh = key();
  assert.equal(lost.linked, false);
  assert.equal((await call("PUT", "/api/session", { password: "wrong", public_key: fresh }, lost.token)).status, 403);
  assert.equal((await call("PUT", "/api/session", { password: "secret1", public_key: fresh }, lost.token)).status, 200);
  assert.equal((await person("oldie")).public_key, fresh);
  assert.equal((await call("GET", "/api/session", null, up)).status, 401);
  assert.equal((await call("GET", "/api/messages/pending?ack=1", null, lost.token)).body.length, 1);

  // --- Forgotten password
  assert.equal((await call("POST", "/api/reset-code", { email: "nobody@x.test" })).status, 200);
  assert.equal(mails.some((m) => m.to === "nobody@x.test"), false);
  assert.equal((await call("POST", "/api/reset-code", { email: "oldie@x.test" })).status, 200);
  const right = code("oldie@x.test"), wrong = right === "111111" ? "222222" : "111111";
  assert.equal((await call("POST", "/api/reset", { email: "oldie@x.test", code: wrong, password: "secret2" })).status, 400);
  assert.equal((await call("POST", "/api/reset", { email: "oldie@x.test", code: right, password: "secret2" })).status, 200);
  assert.equal((await call("POST", "/api/reset", { email: "oldie@x.test", code: right, password: "secret3" })).status, 400);
  assert.equal((await call("GET", "/api/session", null, lost.token)).status, 401);
  assert.equal((await login("oldie", { device: device("x") })).status, 401);
  assert.equal((await login("oldie", { device: device("x"), password: "secret2", public_key: key() })).body.linked, true);

  // --- Deleting an account: needs the password, removes everything, the name rests
  assert.equal((await call("DELETE", "/api/account", { password: "no" }, clara)).status, 403);
  assert.equal((await call("DELETE", "/api/account", { password: "secret1" }, clara)).status, 200);
  assert.equal((await call("GET", "/api/user/clara")).status, 404);
  assert.equal((await say(boris2, "clara", "E2E2:AAAA")).status, 404);
  await call("POST", "/api/send-code", { email: "next@x.test" });
  assert.equal((await call("POST", "/api/register", { email: "next@x.test", password: "secret1", username: "clara", code: code("next@x.test"), public_key: key() })).status, 409);

  // --- Signing out of the only phone keeps what waits, and what comes meanwhile
  const eva = await join("evaa"), evaKey = (await person("evaa")).public_key;
  await say(boris2, "evaa", "E2E2:ONE", { id: "eva-1" });
  const own = (await call("GET", "/api/sessions", null, eva)).body[0].id;
  assert.equal((await call("DELETE", `/api/sessions/${own}`, null, eva)).status, 200);
  await say(boris2, "evaa", "E2E2:TWO", { id: "eva-2" });
  const again = (await login("evaa", { device: device("x"), public_key: evaKey })).body;
  assert.equal(again.linked, true);
  assert.deepEqual((await call("GET", "/api/messages/pending?ack=1", null, again.token)).body.map((m) => m.id), ["eva-1", "eva-2"]);

  // --- Hidden presence: others see neither the time nor "online", the person sees the switch
  const g = live(again.token);
  await g.next("auth_ok");
  assert.equal((await person("evaa")).is_online, true);
  assert.equal((await call("PUT", "/api/profile", { hide_seen: true }, again.token)).status, 200);
  const presence = async (token) => (await call("GET", "/api/user/evaa", null, token)).body;
  for (const token of [undefined, boris2]) {
    const him = await presence(token);
    assert.deepEqual([him.is_online, him.last_seen, him.hide_seen], [false, 0, undefined]);
  }
  assert.deepEqual([(await call("GET", "/api/users/search?q=evaa")).body[0].is_online, (await presence(again.token)).hide_seen], [false, true]);
  assert.equal((await call("PUT", "/api/profile", { hide_seen: false }, again.token)).status, 200);
  assert.equal((await person("evaa")).is_online, true);

  // --- Bans: admins only, by mailbox; every name is free at once
  const evil = await join("evil"), evilId = await idOf("evil");
  await call("PUT", "/api/aliases", { username: "evil", alias: "evil_two", on: true }, owner);
  const banish = (body, token) => call("PUT", "/api/bans", body, token);
  assert.equal((await banish({ username: "evil", id: evilId }, boris2)).status, 403);
  assert.equal((await banish({ username: "evil", id: evilId })).status, 401);
  assert.equal((await call("GET", "/api/bans", null, boris2)).status, 403);
  assert.equal((await banish({ username: "evil", id: borisId }, owner)).status, 404);
  assert.equal((await banish({ username: "anna_new", id: annaId }, owner)).status, 403);
  const dana = await join("dana");
  await say(evil, "dana", "E2E2:EVIL", { id: "from-evil" });
  const e = live(evil);
  await e.next("auth_ok");
  assert.equal((await banish({ username: "evil", id: evilId }, owner)).status, 200);
  assert.equal((await e.next("auth_error")).banned, true);
  assert.equal((await live(evil).next("auth_error")).banned, true); // was offline during the ban
  assert.equal((await live("junk").next("auth_error")).banned, false);
  assert.equal((await say(evil, "dana", "E2E2:AAAA")).status, 401);
  assert.equal((await login("evil", { device: device("x") })).body.banned, true);
  assert.equal((await login("evil", { device: device("x"), password: "wrong11" })).body.banned, undefined); // strangers learn nothing
  for (const email of ["evil@x.test", "evil+2@x.test"]) assert.equal((await call("POST", "/api/send-code", { email })).status, 403);
  assert.equal((await call("GET", "/api/users/search?q=evil")).body.length, 0);
  assert.equal((await call("GET", "/api/messages/pending?ack=1", null, dana)).body.length, 0);
  await join("evil_two"); // the extra name is free
  assert.equal((await call("GET", "/api/bans", null, owner)).body[0].username, "evil");
  assert.equal((await call("DELETE", "/api/bans", { id: evilId }, owner)).body.username, "evil");
  assert.equal((await login("evil", { device: device("x") })).status, 200);

  // A new password and a new address, both by codes. This device stays, the others go
  const mova = await join("mova"), other = (await login("mova", { device: device("Второй"), public_key: undefined })).body.token;
  const w = live(mova);
  await w.next("auth_ok");
  assert.equal((await call("POST", "/api/account/code", {})).status, 401);
  assert.equal((await call("POST", "/api/account/code", {}, other)).status, 401); // not let in yet
  const before = mails.length, first = await call("POST", "/api/account/code", {}, mova);
  assert.deepEqual([first.status, first.body.to, mails.length, mails.at(-1).to], [200, "m•••a@x.test", before + 1, "mova@x.test"]);
  assert.equal((await call("POST", "/api/account/code", {}, mova)).status, 429);
  const good = code("mova@x.test"), bad = good === "123456" ? "654321" : "123456";
  const setPass = (body, token = mova) => call("PUT", "/api/account/password", body, token);
  assert.equal((await setPass({ code: good, password: "123" })).status, 400);
  assert.equal((await setPass({ code: bad, password: "secret9" })).status, 400);
  assert.equal((await setPass({ code: good, password: "secret9" }, dana)).status, 400); // the code belongs to one account
  assert.equal((await setPass({ code: good, password: "secret9" }, "")).status, 401);
  assert.equal((await setPass({ code: good, password: "secret9" })).status, 200);
  assert.equal((await setPass({ code: good, password: "secret8" })).status, 400); // once
  assert.equal((await call("GET", "/api/sessions", null, mova)).body.length, 1);
  assert.equal((await call("GET", "/api/session", null, other)).status, 401);
  assert.equal((await login("mova")).status, 401);
  assert.equal((await login("mova", { password: "secret9" })).status, 200);
  // One phone with two accounts gets the pushes of both, a phone that changed hands only of the last
  const apple = "ab".repeat(32), push = (body, token) => call("PUT", "/api/push", { token: apple, topic: "com.x.y", team: "ABCDE12345", ...body }, token);
  const owners = async () => (await sql("SELECT u.username FROM push_tokens p JOIN users u ON u.id = p.user_id WHERE p.token = $1 ORDER BY 1", apple)).map((r) => r.username);
  await push({ several: true }, mova); await push({ several: true }, dana); await push({ several: true }, dana);
  assert.deepEqual(await owners(), ["dana", "mova"]);
  await call("DELETE", "/api/push", { token: apple }, dana);
  assert.deepEqual(await owners(), ["mova"]);
  await push({}, dana);
  assert.deepEqual(await owners(), ["dana"]);
  await call("DELETE", "/api/push", { token: apple }, dana);
  // Five wrong tries end a code
  const paul = await join("paul");
  await call("POST", "/api/account/code", {}, paul);
  const right5 = code("paul@x.test"), wrong5 = right5 === "123456" ? "654321" : "123456";
  for (let i = 0; i < 5; i++) assert.equal((await setPass({ code: wrong5, password: "secret9" }, paul)).status, 400);
  assert.equal((await setPass({ code: right5, password: "secret9" }, paul)).status, 400);
  // The address
  const rita = await join("rita"), want = (email) => call("POST", "/api/account/code", { email }, rita);
  assert.deepEqual([(await want("junk")).status, (await want("")).status, (await want("rita@x.test")).status, (await want("PAUL@x.test")).status], [400, 400, 400, 409]);
  assert.equal((await want("Rita.New@x.test")).status, 200);
  const old1 = code("rita@x.test"), new1 = code("rita.new@x.test");
  const move = (body) => call("PUT", "/api/account/email", { email: "rita.new@x.test", ...body }, rita);
  assert.equal((await move({ code: old1 })).status, 400);
  assert.equal((await move({ fresh: new1 })).status, 400);
  assert.equal((await move({ code: old1, fresh: new1, email: "thief@x.test" })).status, 400);
  assert.equal((await setPass({ code: old1, password: "secret9" }, rita)).status, 400); // a code is good for one purpose
  assert.deepEqual((await move({ code: old1, fresh: new1 })).body, { ok: true, email: "rita.new@x.test" });
  assert.equal((await call("GET", "/api/session", null, rita)).status, 200);
  assert.equal((await login("rita")).status, 401);
  assert.equal((await call("POST", "/api/login", { email: "rita.new@x.test", password: "secret1" })).status, 200);

  assert.equal(/error/i.test(log), false, log);
  console.log("server ok");
})().then(() => 0, (e) => { console.error(e, log); return 1; }).then((n) => { server.kill(); process.exit(n); });
