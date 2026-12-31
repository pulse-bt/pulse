// Limits of the server: ordinary use passes, oversized input does not. Run after run.sh
const crypto = require("crypto"), assert = require("assert");
const HTTP = "http://127.0.0.1:8080";
const key = () => { const e = crypto.createECDH("prime256v1"); return e.generateKeys("base64"); };
const call = async (method, path, body, token) => {
  const r = await fetch(HTTP + path, { method, body: body && JSON.stringify(body), headers: { "Content-Type": "application/json", ...(token ? { Authorization: "Bearer " + token } : {}) } });
  return { status: r.status, body: await r.json().catch(() => ({})) };
};
const person = (name, extra) => ({ email: `${name}@x.test`, password: "secret1", username: name, display_name: "Имя", public_key: key(), ...extra });
(async () => {
  const a = await call("POST", "/api/register", person("limit_a"));
  assert.equal(a.status, 200);
  let token = a.body.token;
  const me = async () => (await call("GET", "/api/user/limit_a")).body;
  assert.equal((await me()).public_key.length, 88);
  assert.equal((await call("POST", "/api/register", person("limit_b", { email: "nope" }))).status, 400);
  assert.equal((await call("POST", "/api/login", { email: "limit_a@x.test", password: "x".repeat(20000) })).status, 413);

  const photo = "A".repeat(400_000);
  assert.equal((await call("PUT", "/api/profile", { display_name: "Я".repeat(500), bio: "б".repeat(5000), avatar: "👩‍🚀", avatar_photo: photo }, token)).status, 200);
  const u = await me();
  assert.deepEqual([u.display_name.length, u.bio.length, u.avatar, u.avatar_photo.length], [64, 500, "👩‍🚀", 400_000]);
  assert.equal((await call("PUT", "/api/profile", { display_name: "Имя", avatar_photo: "A".repeat(1_100_000) }, token)).status, 413);
  assert.equal((await me()).display_name.length, 64);

  // A wrong key at sign-in does not replace the good one, a new good one does
  await call("POST", "/api/login", { email: "limit_a@x.test", password: "secret1", public_key: "x" });
  assert.equal((await me()).public_key, u.public_key);
  const next = key();
  const again = await call("POST", "/api/login", { email: "limit_a@x.test", password: "secret1", public_key: next });
  assert.equal((await me()).public_key, next);
  // The old sign-in cannot read anything sealed for the new key, so it ends
  assert.equal((await call("PUT", "/api/profile", { display_name: "Имя" }, token)).status, 401);
  token = again.body.token;

  // A photo-sized message passes; only a flood is stopped
  const send = (payload) => call("POST", "/api/messages/send", { to: "limit_a", payload }, token);
  assert.equal((await send("E2E2:" + "A".repeat(3_000_000))).status, 200);
  const seen = [];
  for (let i = 0; i < 605; i++) seen.push((await send("E2E2:AAAA")).status);
  assert.equal(seen.slice(0, 598).every((s) => s === 200), true);
  assert.equal(seen.at(-1), 429);
  console.log("limits ok");
})().catch((e) => { console.error(e); process.exit(1); });
