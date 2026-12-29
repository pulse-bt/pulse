const http = require("http");
const crypto = require("crypto");
const http2 = require("http2");
const path = require("path");
const fs = require("fs");
const nodemailer = require("nodemailer");
const { WebSocketServer } = require("ws");
const { Pool } = require("pg");

const PORT = process.env.PORT || 8080;
const JWT_SECRET = process.env.JWT_SECRET || crypto.randomBytes(32).toString("hex");
const pool = new Pool({ connectionString: process.env.DATABASE_URL });
const clients = new Map(); // username -> Set<WebSocket>
const emailCodes = new Map(); // email -> { code, expiresAt }
const codeRateLimit = new Map(); // email -> lastSentMs
const failures = new Map(); // key -> { count, resetAt }
const MAX_BODY = 15 * 1024 * 1024;
// Nobody can register these: they look like the messenger itself
const RESERVED = new Set(["pulse_creator", "pulse", "creator", "admin", "support", "official", "dev", "owner", "root", "node", "flux", "dark", "core", "code"]);
const { setBadge, setAlias, roleOf } = require("./grant"); // the owner of Pulse is not among them: only a command on the server names one
const NAME_REST_DAYS = 30; // a freed username waits this long before someone else may take it
const DEVICE_DAYS = 30; // a device silent for longer no longer holds messages back
const BANNED = "Аккаунт заблокирован";
const CALL_SIZE = 64 * 1024;
const SMALL_BODY = 16 * 1024; // sign in, codes
const PROFILE_BODY = 2 * 1024 * 1024; // with a photo
const MAX_PHOTO = 1024 * 1024;
const SENDS_PER_MINUTE = Number(process.env.SENDS_PER_MINUTE || 600);
const isEmail = (v) => v.length <= 254 && /^[^\s@,;:<>()"\\]+@[^\s@,;:<>()"\\]+\.[^\s@,;:<>()"\\]+$/.test(v);
const isPublicKey = (v) => typeof v === "string" && /^B[A-Za-z0-9+/]{86}=$/.test(v);
const short = (v, max) => [...String(v || "").replace(/\0/g, "")].slice(0, max).join("");

// Counts failed attempts. TRUST_PROXY is the address of our own reverse proxy: only it may name the real client
function clientIp(req) {
  const peer = String(req.socket.remoteAddress || "unknown").replace(/^::ffff:/, "");
  const viaProxy = !!process.env.TRUST_PROXY && peer === process.env.TRUST_PROXY;
  return (viaProxy && String(req.headers["x-forwarded-for"] || "").split(",").pop().trim()) || peer;
}
function isBlocked(key, max) {
  const f = failures.get(key);
  return !!f && f.resetAt > Date.now() && f.count >= max;
}
function addFailure(key, windowMs = 5 * 60_000) {
  const f = failures.get(key);
  if (f && f.resetAt > Date.now()) f.count += 1;
  else failures.set(key, { count: 1, resetAt: Date.now() + windowMs });
}
setInterval(() => {
  const now = Date.now();
  for (const [k, f] of failures) if (f.resetAt < now) failures.delete(k);
  for (const [k, c] of emailCodes) if (c.expiresAt < now) emailCodes.delete(k);
  for (const [k, t] of codeRateLimit) if (now - t > 60_000) codeRateLimit.delete(k);
}, 60_000).unref();

const mailer = process.env.SMTP_USER && process.env.SMTP_PASS
  ? nodemailer.createTransport({
      host: process.env.SMTP_HOST || "smtp.yandex.ru",
      port: Number(process.env.SMTP_PORT || 465),
      secure: true,
      auth: { user: process.env.SMTP_USER, pass: process.env.SMTP_PASS }
    })
  : null;

// --- Crypto Helpers (scrypt password hashing + HMAC-SHA256 JWT) ---
function hashPassword(password) {
  const salt = crypto.randomBytes(16).toString("hex");
  const derived = crypto.scryptSync(password, salt, 64).toString("hex");
  return `${salt}:${derived}`;
}

function verifyPassword(password, stored) {
  const [salt, key] = (stored || "").split(":");
  if (!salt || !key) return false;
  const derived = crypto.scryptSync(password, salt, 64);
  const expected = Buffer.from(key, "hex");
  return expected.length === derived.length && crypto.timingSafeEqual(expected, derived);
}

function signToken(payload) {
  const header = Buffer.from(JSON.stringify({ alg: "HS256", typ: "JWT" })).toString("base64url");
  const body = Buffer.from(JSON.stringify({ ...payload, iat: Date.now() })).toString("base64url");
  const sig = crypto.createHmac("sha256", JWT_SECRET).update(`${header}.${body}`).digest("base64url");
  return `${header}.${body}.${sig}`;
}

function verifyToken(token) {
  try {
    const [header, body, sig] = (token || "").split(".");
    if (!header || !body || !sig) return null;
    const expected = crypto.createHmac("sha256", JWT_SECRET).update(`${header}.${body}`).digest("base64url");
    const a = Buffer.from(sig), b = Buffer.from(expected);
    if (a.length !== b.length || !crypto.timingSafeEqual(a, b)) return null;
    return JSON.parse(Buffer.from(body, "base64url").toString("utf8"));
  } catch {
    return null;
  }
}

const codeKey = (reset, email) => (reset ? `reset:${email}` : email);
function codeMatches(key, code) {
  const saved = emailCodes.get(key);
  if (!saved || saved.expiresAt < Date.now()) return false;
  if (saved.code === code) return true;
  if (++saved.attempts >= 5) emailCodes.delete(key);
  return false;
}

class HttpError extends Error {
  constructor(status, message) { super(message); this.status = status; }
}

function readJsonBody(req, max = MAX_BODY) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on("data", (chunk) => {
      size += chunk.length;
      if (size > max) {
        req.pause();
        return reject(new HttpError(413, "Слишком большой запрос"));
      }
      chunks.push(chunk);
    });
    req.on("error", reject);
    req.on("end", () => {
      try {
        const body = size ? JSON.parse(Buffer.concat(chunks).toString("utf8")) : {};
        if (!body || typeof body !== "object" || Array.isArray(body)) throw new Error();
        resolve(body);
      } catch {
        reject(new HttpError(400, "Некорректный запрос"));
      }
    });
  });
}

// --- Message queue: stored first, removed only when the recipient confirms ---
const cleanName = (v) => String(v || "").trim().replace(/^@/, "").toLowerCase();
const userHash = (u) => crypto.createHmac("sha256", JWT_SECRET).update(u).digest("hex").slice(0, 24);
const queueKey = crypto.createHash("sha256").update(JWT_SECRET).digest();

function sealSender(name) {
  const iv = crypto.randomBytes(12);
  const cipher = crypto.createCipheriv("aes-256-gcm", queueKey, iv);
  const enc = Buffer.concat([cipher.update(name, "utf8"), cipher.final()]);
  return `ENC:${iv.toString("base64")}.${enc.toString("base64")}.${cipher.getAuthTag().toString("base64")}`;
}

function openSender(value) {
  if (!value.startsWith("ENC:")) return value;
  try {
    const [iv, enc, tag] = value.slice(4).split(".").map((p) => Buffer.from(p, "base64"));
    const decipher = crypto.createDecipheriv("aes-256-gcm", queueKey, iv);
    decipher.setAuthTag(tag);
    return Buffer.concat([decipher.update(enc), decipher.final()]).toString("utf8");
  } catch {
    return "";
  }
}

// The token proves the account id; the username always comes from the database,
// so a token issued before a rename can never act as the old username.
// Tokens from Pulse 7 also name a session, which can be ended from another device.
async function loadSession(token) {
  const t = verifyToken(token);
  if (!t || !t.id) return null;
  const q = await pool.query("SELECT id, username, email, (SELECT w.role || ':' || w.seal FROM admins w WHERE w.user_id = users.id) AS access, tokens_after FROM users WHERE id = $1", [String(t.id)]);
  const user = q.rows[0];
  if (!user) return null;
  const base = { id: user.id, username: user.username, email: user.email, role: roleOf(JWT_SECRET, user.id, user.access) };
  if (!t.sid) return Number(t.iat || 0) >= Number(user.tokens_after || 0) ? { ...base, sid: "", linked: true } : null;
  const own = await pool.query("SELECT linked FROM sessions WHERE id = $1 AND user_id = $2", [String(t.sid), user.id]);
  return own.rows.length > 0 ? { ...base, sid: String(t.sid), linked: own.rows[0].linked } : null;
}

const newToken = (user, sid) => signToken({ id: user.id, username: user.username, email: user.email, ...(sid ? { sid } : {}) });

async function openSession(userId, device, linked, linkKey) {
  const sid = crypto.randomUUID();
  await pool.query(
    "INSERT INTO sessions (id, user_id, name, platform, linked, link_key, seen_at) VALUES ($1, $2, $3, $4, $5, $6, $7)",
    [sid, userId, short(device && device.name, 60) || "Устройство", short(device && device.platform, 20), linked, linkKey || "", Date.now()]
  );
  return sid;
}

// Devices that hold the account key and therefore get their own copy of every message
// Messages that came while nobody was signed in, or for an app before 7.0, go to the device that took over
async function claimWaiting(user, sid) {
  await pool.query("UPDATE messages SET device = $1 WHERE to_user = ANY($2) AND device = ''", [sid, [userHash(user.username), user.username]]);
  await pool.query("UPDATE push_tokens SET session = $1 WHERE user_id = $2 AND session = ''", [sid, user.id]);
  await pool.query("UPDATE users SET legacy_seen = 0, tokens_after = $1 WHERE id = $2", [Date.now(), user.id]);
}

async function linkedDevices(userId, except = "") {
  const q = await pool.query(
    "SELECT id FROM sessions WHERE user_id = $1 AND linked AND id <> $2 AND seen_at > $3",
    [userId, except, Date.now() - DEVICE_DAYS * 86400_000]
  );
  return q.rows.map((row) => row.id);
}

function closeSockets(username, which, reason) {
  for (const ws of [...(clients.get(username) || [])]) {
    if (!which(ws)) continue;
    if (ws.readyState === 1) ws.send(JSON.stringify({ type: "auth_error", error: reason, banned: reason === BANNED }));
    ws.close(4002, "ended");
    dropSocket(ws);
  }
}

// Ends every sign-in except one. Apps before 7.0 have no session, their tokens die by date
async function endSessions(user, keep = "") {
  const gone = await pool.query("DELETE FROM sessions WHERE user_id = $1 AND id <> $2 RETURNING id", [user.id, keep]);
  await pool.query("UPDATE users SET tokens_after = $1, legacy_seen = 0 WHERE id = $2", [Date.now(), user.id]);
  // What waited for them goes to the device that stays, or waits for the next sign-in
  const to = [userHash(user.username), user.username];
  await pool.query("UPDATE messages m SET device = $1 WHERE to_user = ANY($2) AND device <> $1 AND NOT EXISTS (SELECT 1 FROM messages k WHERE k.id = m.id AND k.to_user = ANY($2) AND k.device = $1) AND device = (SELECT MIN(d.device) FROM messages d WHERE d.id = m.id AND d.to_user = ANY($2))", [keep, to]);
  await pool.query("DELETE FROM messages WHERE to_user = ANY($1) AND device = ANY($2)", [to, gone.rows.map((row) => row.id)]);
  await pool.query("DELETE FROM push_tokens WHERE user_id = $1 AND session <> $2", [user.id, keep]);
  closeSockets(user.username, (ws) => ws.sid !== keep || !keep, "Вход завершён с другого устройства");
}

// One mailbox has many spellings: a+1@x is a@x, and Gmail ignores dots
function mailbox(email) {
  let [name, host] = email.split("@");
  name = name.split("+")[0];
  if (host === "googlemail.com") host = "gmail.com";
  return `${host === "gmail.com" ? name.replace(/\./g, "") : name}@${host}`;
}
const isBanned = async (email) => (await pool.query("SELECT 1 FROM bans WHERE email = $1", [mailbox(email)])).rows.length > 0;

// Signs the person out everywhere and frees every name at once. The account itself stays, so a ban can be lifted
async function ban(user, by) {
  closeSockets(user.username, () => true, BANNED);
  await pool.query("INSERT INTO bans (email, user_id, username, banned_by) VALUES ($1, $2, $3, $4) ON CONFLICT (email) DO UPDATE SET user_id = $2, username = $3, banned_by = $4", [mailbox(user.email), user.id, user.username, by]);
  await endSessions(user);
  await pool.query("DELETE FROM push_tokens WHERE user_id = $1", [user.id]);
  await pool.query("DELETE FROM messages WHERE to_user = ANY($1)", [[userHash(user.username), user.username]]);
  // Otherwise the next owner of the name would look like the author of what still waits
  const waiting = await pool.query("SELECT id, from_user FROM messages", []);
  const own = waiting.rows.filter((row) => openSender(row.from_user) === user.username).map((row) => row.id);
  if (own.length > 0) await pool.query("DELETE FROM messages WHERE id = ANY($1)", [own]);
  await pool.query("DELETE FROM receipts WHERE to_user = $1", [userHash(user.username)]);
  await pool.query("DELETE FROM user_aliases WHERE owner_id = $1", [user.id]);
  await pool.query("DELETE FROM old_names WHERE user_id = $1", [user.id]);
  await pool.query("UPDATE users SET username = $1 WHERE id = $2", [`~${user.id}`, user.id]); // "~" cannot be registered
}

async function resolveUser(name) {
  const q = await pool.query(
    "SELECT username FROM users WHERE username = $1 OR id = (SELECT owner_id FROM user_aliases WHERE alias = $1) ORDER BY username = $1 DESC LIMIT 1", [name]
  );
  if (q.rows.length > 0) return q.rows[0].username;
  // Someone who renamed is still reachable by the old name while it rests
  const old = await pool.query("SELECT u.username FROM old_names o JOIN users u ON u.id = o.user_id WHERE o.name = $1 AND o.until > $2", [name, Date.now()]);
  return old.rows.length > 0 ? old.rows[0].username : null;
}

// The previous owner may take the name back at any time
async function nameTaken(name, userId = "") {
  if ((await pool.query("SELECT 1 FROM users WHERE username = $1 AND id <> $2", [name, userId])).rows.length > 0) return true;
  if ((await pool.query("SELECT 1 FROM old_names WHERE name = $1 AND until > $2 AND user_id <> $3", [name, Date.now(), userId || "-"])).rows.length > 0) return true;
  const alias = await pool.query("SELECT owner_id FROM user_aliases WHERE alias = $1", [name]);
  if (alias.rows.length > 0) return !userId || alias.rows[0].owner_id !== userId;
  return RESERVED.has(name);
}

function liveSockets(username) {
  return [...(clients.get(username) || [])].filter((ws) => ws.readyState === 1);
}

function pushMessages(ws, rows) {
  if (rows.length === 0 || ws.readyState !== 1) return;
  for (const m of rows) ws.send(JSON.stringify({ type: "msg", id: m.id, from: m.from, payload: m.payload }));
  if (!ws.wantsAck) {
    // Old apps cannot confirm. A pong for a ping sent after the messages proves they arrived.
    const tag = crypto.randomBytes(8).toString("hex");
    ws.pendingPongs.set(tag, rows.map((m) => m.id));
    ws.ping(tag);
  }
}

// --- Videos and files: 1 MB pieces, encrypted on the phone with a one-time key the server never sees ---
const FILES_DIR = process.env.FILES_DIR || "/data/files";
const MAX_PIECE = 1024 * 1024 + 28; // plus nonce and tag
const MAX_PIECES = 100;
const USER_QUOTA = Number(process.env.FILES_USER_QUOTA || 1024 ** 3);
const MIN_FREE = Number(process.env.FILES_MIN_FREE || 3 * 1024 ** 3); // the database must never run out of space

function readPiece(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on("data", (c) => {
      size += c.length;
      if (size > MAX_PIECE) {
        req.pause();
        return reject(new HttpError(413, "Слишком большой файл"));
      }
      chunks.push(c);
    });
    req.on("error", reject);
    req.on("aborted", () => reject(new HttpError(400, "Соединение прервано")));
    req.on("end", () => resolve(Buffer.concat(chunks)));
  });
}

async function handleFile(req, res, session, id, index) {
  const dir = path.join(FILES_DIR, id);
  if (req.method === "DELETE" && index === undefined) {
    // The id is random and travels only inside the encrypted message, so whoever knows it took part in the chat.
    // A receiver with several devices leaves it for the others; it goes away by age
    const own = await pool.query("SELECT 1 FROM files WHERE id = $1 AND owner = $2", [id, session.id]);
    if (own.rows.length === 0 && (await linkedDevices(session.id, session.sid)).length > 0) return sendJson(res, 200, { ok: true, kept: true });
    await pool.query("DELETE FROM files WHERE id = $1", [id]);
    await fs.promises.rm(dir, { recursive: true, force: true });
    return sendJson(res, 200, { ok: true });
  }
  if (index === undefined || index >= MAX_PIECES) return sendJson(res, 400, { error: "Bad request" });
  const piece = path.join(dir, String(index));
  if (req.method === "GET") {
    let data;
    try {
      data = await fs.promises.readFile(piece);
    } catch (e) {
      if (e.code === "ENOENT") return sendJson(res, 404, { error: "Файл больше не хранится" });
      throw e;
    }
    res.writeHead(200, { "Content-Type": "application/octet-stream", "Content-Length": data.length, "Cache-Control": "no-store" });
    return res.end(data);
  }
  if (req.method !== "PUT") return sendJson(res, 405, { error: "Bad request" });
  const data = await readPiece(req);
  if (data.length < 28) return sendJson(res, 400, { error: "Bad request" });
  const disk = await fs.promises.statfs(FILES_DIR);
  if (disk.bavail * disk.bsize < MIN_FREE) return sendJson(res, 507, { error: "На сервере закончилось место" });
  const used = await pool.query("SELECT COALESCE(SUM(size), 0)::BIGINT AS n FROM files WHERE owner = $1", [session.id]);
  if (Number(used.rows[0].n) + data.length > USER_QUOTA) return sendJson(res, 413, { error: "Слишком много файлов ждут получателей. Попробуй позже" });
  await pool.query("INSERT INTO files (id, owner) VALUES ($1, $2) ON CONFLICT (id) DO NOTHING", [id, session.id]);
  const mine = await pool.query("SELECT 1 FROM files WHERE id = $1 AND owner = $2", [id, session.id]);
  if (mine.rows.length === 0) return sendJson(res, 403, { error: "Forbidden" });
  await fs.promises.mkdir(dir, { recursive: true });
  const before = await fs.promises.stat(piece).then((f) => f.size, () => 0); // a repeated piece replaces the old one
  const temp = `${piece}.${crypto.randomBytes(4).toString("hex")}`;
  await fs.promises.writeFile(temp, data);
  await fs.promises.rename(temp, piece);
  await pool.query("UPDATE files SET size = size + $2 WHERE id = $1", [id, data.length - before]);
  return sendJson(res, 200, { ok: true });
}

// Kept a day longer than messages, so a file never disappears before the message about it
async function dropOldFiles() {
  const days = Number(process.env.UNDELIVERED_DAYS || 7) + Number(process.env.FILES_EXTRA_DAYS || 1);
  await pool.query("DELETE FROM files WHERE created_at < NOW() - make_interval(secs => $1)", [days * 86400]);
  const known = new Set((await pool.query("SELECT id FROM files")).rows.map((f) => f.id));
  for (const name of await fs.promises.readdir(FILES_DIR)) {
    if (known.has(name) || !/^[0-9a-f-]{36}$/.test(name)) continue;
    await fs.promises.rm(path.join(FILES_DIR, name), { recursive: true, force: true });
  }
}

// --- Push to iPhones through Apple. Apple sees only "Новое сообщение": no text and no sender. ---
// Every signing team needs its own key, stored as <TEAM>_<KEY ID>.p8
const APNS_DIR = process.env.APNS_DIR || "/run/apns";
const apnsKeys = new Map();
try {
  for (const f of fs.readdirSync(APNS_DIR)) {
    const m = f.match(/^([A-Z0-9]{10})_([A-Z0-9]{10})\.p8$/);
    if (m) apnsKeys.set(m[1], { id: m[2], key: crypto.createPrivateKey(fs.readFileSync(path.join(APNS_DIR, f))) });
  }
} catch (e) {
  if (e.code !== "ENOENT") console.error("Push keys:", e.message);
}
const apnsSessions = new Map();

function apnsToken(team) {
  const k = apnsKeys.get(team);
  const now = Math.floor(Date.now() / 1000);
  if (!k.jwt || now - k.at > 2400) { // Apple wants a token between 20 and 60 minutes old
    const part = (o) => Buffer.from(JSON.stringify(o)).toString("base64url");
    const data = `${part({ alg: "ES256", kid: k.id })}.${part({ iss: team, iat: now })}`;
    k.jwt = `${data}.${crypto.sign("sha256", Buffer.from(data), { key: k.key, dsaEncoding: "ieee-p1363" }).toString("base64url")}`;
    k.at = now;
  }
  return k.jwt;
}

function apnsSession(host) {
  let s = apnsSessions.get(host);
  if (!s || s.closed || s.destroyed) {
    s = http2.connect(host);
    const drop = () => { if (apnsSessions.get(host) === s) apnsSessions.delete(host); };
    s.on("error", (e) => { console.error("Push connection:", e.code || e.message); drop(); });
    s.on("goaway", drop);
    s.on("close", drop);
    s.setTimeout(10 * 60_000, () => s.close());
    s.unref();
    apnsSessions.set(host, s);
  }
  return s;
}

function pushOne(d) {
  return new Promise((resolve) => {
    const host = process.env.APNS_HOST || (d.sandbox ? "https://api.sandbox.push.apple.com" : "https://api.push.apple.com");
    let status = 0, text = "";
    const req = apnsSession(host).request({
      ":method": "POST", ":path": `/3/device/${d.token}`, authorization: `bearer ${apnsToken(d.team)}`,
      "apns-topic": d.topic, "apns-push-type": "alert", "apns-priority": "10", "apns-collapse-id": "message",
      "apns-expiration": String(Math.floor(Date.now() / 1000) + 86400)
    });
    req.setTimeout(10_000, () => req.close());
    req.on("response", (h) => { status = h[":status"]; });
    req.on("data", (c) => { text += c; });
    req.on("error", () => {});
    req.on("close", async () => {
      try {
        if (status === 410 || (status === 400 && text.includes("BadDeviceToken"))) {
          await pool.query("DELETE FROM push_tokens WHERE token = $1", [d.token]);
        } else if (status !== 200) console.error("Push refused:", status, text.slice(0, 100));
      } catch (e) {
        console.error("Push cleanup:", e.message);
      }
      resolve();
    });
    req.end(JSON.stringify({ aps: { alert: { title: "Pulse", body: "Новое сообщение" }, sound: "default", "content-available": 1 } }));
  });
}

// Waits a moment first: if the app is open it confirms the message and no push is needed
function pushLater(id, username) {
  if (apnsKeys.size === 0) return;
  setTimeout(async () => {
    try {
      const waiting = await pool.query("SELECT 1 FROM messages WHERE id = $1", [id]);
      if (waiting.rows.length === 0) return;
      const q = await pool.query(
        "SELECT p.token, p.topic, p.team, p.sandbox FROM push_tokens p JOIN users u ON u.id = p.user_id WHERE u.username = $1", [username]
      );
      await Promise.all(q.rows.filter((d) => apnsKeys.has(d.team)).map(pushOne));
    } catch (e) {
      console.error("Push error:", e.message);
    }
  }, Number(process.env.PUSH_DELAY_MS || 4000)).unref();
}

async function sendMessage(session, body) {
  const fromUser = session.username;
  if (!session.linked) throw new HttpError(403, "Сначала подтверди вход на другом устройстве");
  const rate = `send:${session.id}`;
  if (isBlocked(rate, SENDS_PER_MINUTE)) throw new HttpError(429, "Слишком много сообщений. Подожди минуту");
  addFailure(rate, 60_000);
  const target = cleanName(body.to);
  const payload = typeof body.payload === "string" ? body.payload : "";
  const id = body.id === undefined ? crypto.randomUUID() : body.id;
  if (!target || !payload || payload.includes("\0")) throw new HttpError(400, "Missing to or payload");
  if (typeof id !== "string" || !/^[\w-]{1,80}$/.test(id)) throw new HttpError(400, "Некорректный id");
  const realTarget = await resolveUser(target);
  if (!realTarget) throw new HttpError(404, "Пользователь не найден");
  const to = (await pool.query("SELECT id, legacy_seen FROM users WHERE username = $1", [realTarget])).rows[0];
  if (!to) throw new HttpError(404, "Пользователь не найден");
  // A message to oneself is a copy for one's other devices
  const self = to.id === session.id;
  const devices = await linkedDevices(to.id, self ? session.sid : "");
  const old = Number(to.legacy_seen || 0) > Date.now() - DEVICE_DAYS * 86400_000;
  if (!self && (devices.length === 0 || old)) devices.push(""); // "" is an app before 7.0
  let stored = 0;
  for (const device of devices) {
    const q = await pool.query(
      "INSERT INTO messages (id, from_user, to_user, payload, delivered, device) VALUES ($1, $2, $3, $4, FALSE, $5) ON CONFLICT DO NOTHING",
      [id, sealSender(fromUser), userHash(realTarget), payload, device]
    );
    stored += q.rowCount;
  }
  for (const ws of liveSockets(realTarget)) if (devices.includes(ws.sid)) pushMessages(ws, [{ id, from: fromUser, payload }]);
  // Edits, reactions and "read" marks travel the same way, so new apps say what deserves a push
  if (stored > 0 && !self && (body.notify === 1 || /^E2E(_VOICE|_PHOTO)?:/.test(payload))) pushLater(id, realTarget);
  return id;
}

async function pendingFor(session) {
  if (!session.linked) return [];
  const q = await pool.query(
    "SELECT id, from_user, payload FROM messages WHERE to_user = ANY($1) AND device = $2 ORDER BY created_at ASC",
    [[userHash(session.username), session.username], session.sid]
  );
  const names = new Map(); // the sender may have renamed while the message waited
  const out = [];
  for (const row of q.rows) {
    const from = openSender(row.from_user);
    if (!names.has(from)) names.set(from, (await resolveUser(from)) || from);
    out.push({ id: row.id, from: names.get(from), payload: row.payload });
  }
  return out;
}

async function confirmDelivery(session, ids) {
  const clean = (Array.isArray(ids) ? ids : []).filter((i) => typeof i === "string" && !i.includes("\0")).slice(0, 1000);
  if (clean.length === 0 || !session.linked) return;
  const to = [userHash(session.username), session.username];
  const q = await pool.query(
    "DELETE FROM messages WHERE id = ANY($1) AND to_user = ANY($2) AND device = $3 RETURNING id, from_user",
    [clean, to, session.sid]
  );
  if (q.rows.length === 0) return;
  // Copies for the person's other devices stay, but the sender already has an answer
  await pool.query("UPDATE messages SET delivered = TRUE WHERE id = ANY($1) AND to_user = ANY($2)", [q.rows.map((row) => row.id), to]);
  for (const row of q.rows) {
    const sender = await resolveUser(openSender(row.from_user));
    if (!sender || sender === session.username) continue;
    const sockets = liveSockets(sender);
    if (sockets.length > 0) {
      for (const ws of sockets) ws.send(JSON.stringify({ type: "ack", id: row.id, delivered: true }));
    } else {
      await pool.query("INSERT INTO receipts (id, to_user) VALUES ($1, $2) ON CONFLICT (id) DO UPDATE SET failed = FALSE", [row.id, userHash(sender)]);
    }
  }
}

// --- Messages nobody picked up are removed, and their sender is told ---
const KEEP_DAYS = Number(process.env.UNDELIVERED_DAYS || 7);

async function dropUndelivered() {
  const q = await pool.query(
    "DELETE FROM messages WHERE created_at < NOW() - make_interval(secs => $1) RETURNING id, from_user, delivered",
    [KEEP_DAYS * 86400]
  );
  for (const row of q.rows) {
    if (row.delivered) continue; // another device of the same person has it
    const sender = await resolveUser(openSender(row.from_user));
    if (!sender) continue;
    // Apps before 6.1 ignore this event, so for them the note waits until the sender updates
    const sockets = liveSockets(sender).filter((ws) => ws.wantsFail);
    if (sockets.length > 0) {
      for (const ws of sockets) ws.send(JSON.stringify({ type: "ack", id: row.id, delivered: false, failed: true }));
    } else {
      await pool.query("INSERT INTO receipts (id, to_user, failed) VALUES ($1, $2, TRUE) ON CONFLICT (id) DO UPDATE SET failed = TRUE", [row.id, userHash(sender)]);
    }
  }
  await pool.query("DELETE FROM receipts WHERE created_at < NOW() - INTERVAL '30 days'");
  await pool.query("DELETE FROM old_names WHERE until < $1", [Date.now()]);
  if (q.rows.length > 0) console.log(`Removed ${q.rows.length} undelivered messages`);
}
const sweep = async () => {
  await dropUndelivered().catch((e) => console.error("Cleanup error:", e.message));
  await dropOldFiles().catch((e) => console.error("Files cleanup error:", e.message));
};

function sendJson(res, status, obj) {
  res.writeHead(status, { "Content-Type": "application/json" });
  res.end(JSON.stringify(obj));
}

// Badges come only from here, so an app cannot invent one for itself
// The account id is shown only to the people with admin access
function publicProfile({ id, access, hide_seen, ...u }, viewer) {
  const own = !!viewer && viewer.id === id;
  const hidden = hide_seen && !own;
  const verified = roleOf(JWT_SECRET, id, access) === "owner";
  const badges = [...(verified ? ["owner"] : []), ...u.badges];
  return {
    ...u, ...(viewer && viewer.role && viewer.linked ? { account_id: id } : {}), verified, badges, badge: badges.includes(u.badge) ? u.badge : badges[0] || "",
    // 0 reads as "recently" in every version of the app
    is_online: !hidden && liveSockets(u.username).length > 0,
    last_seen: hidden ? 0 : Number(u.last_seen || 0),
    ...(own ? { hide_seen } : {})
  };
}

function tellDevices(username, event, except = "") {
  for (const ws of liveSockets(username)) if (ws.linked && ws.sid !== except) ws.send(JSON.stringify(event));
}

async function initDB() {
  await pool.query(`
    CREATE TABLE IF NOT EXISTS users (
      id TEXT PRIMARY KEY,
      email TEXT UNIQUE NOT NULL,
      username TEXT UNIQUE NOT NULL,
      password_hash TEXT NOT NULL,
      public_key TEXT DEFAULT '',
      display_name TEXT DEFAULT '',
      bio TEXT DEFAULT '',
      avatar TEXT DEFAULT '⚡️',
      verified BOOLEAN DEFAULT FALSE,
      last_seen BIGINT DEFAULT 0,
      avatar_photo TEXT DEFAULT '',
      created_at TIMESTAMPTZ DEFAULT NOW()
    );
    ALTER TABLE users ADD COLUMN IF NOT EXISTS last_seen BIGINT DEFAULT 0;
    ALTER TABLE users ADD COLUMN IF NOT EXISTS avatar_photo TEXT DEFAULT '';
    CREATE TABLE IF NOT EXISTS user_aliases (
      alias TEXT PRIMARY KEY,
      owner_username TEXT NOT NULL
    );
    CREATE TABLE IF NOT EXISTS backups (
      user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
      encrypted_blob TEXT NOT NULL,
      updated_at TIMESTAMPTZ DEFAULT NOW()
    );
    ALTER TABLE users ADD COLUMN IF NOT EXISTS color TEXT DEFAULT '';
    ALTER TABLE users ADD COLUMN IF NOT EXISTS proto INT DEFAULT 1;
    CREATE TABLE IF NOT EXISTS receipts (
      id TEXT PRIMARY KEY,
      to_user TEXT NOT NULL,
      created_at TIMESTAMPTZ DEFAULT NOW()
    );
    CREATE TABLE IF NOT EXISTS files (
      id TEXT PRIMARY KEY,
      owner TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
      size BIGINT DEFAULT 0,
      created_at TIMESTAMPTZ DEFAULT NOW()
    );
    CREATE TABLE IF NOT EXISTS push_tokens (
      token TEXT PRIMARY KEY,
      user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
      topic TEXT NOT NULL,
      team TEXT NOT NULL,
      sandbox BOOLEAN DEFAULT FALSE
    );
    ALTER TABLE receipts ADD COLUMN IF NOT EXISTS failed BOOLEAN DEFAULT FALSE;
    CREATE TABLE IF NOT EXISTS messages (
      id TEXT PRIMARY KEY,
      from_user TEXT NOT NULL,
      to_user TEXT NOT NULL,
      payload TEXT NOT NULL,
      created_at TIMESTAMPTZ DEFAULT NOW(),
      delivered BOOLEAN DEFAULT FALSE
    );
    CREATE INDEX IF NOT EXISTS messages_to_user_idx ON messages (to_user, created_at);
    ALTER TABLE messages ADD COLUMN IF NOT EXISTS device TEXT NOT NULL DEFAULT '';
    ALTER TABLE messages DROP CONSTRAINT IF EXISTS messages_pkey;
    CREATE UNIQUE INDEX IF NOT EXISTS messages_copy_idx ON messages (id, to_user, device);
    ALTER TABLE users ADD COLUMN IF NOT EXISTS tokens_after BIGINT DEFAULT 0;
    ALTER TABLE users ADD COLUMN IF NOT EXISTS legacy_seen BIGINT DEFAULT 0;
    ALTER TABLE users ADD COLUMN IF NOT EXISTS badge TEXT DEFAULT '';
    ALTER TABLE users ADD COLUMN IF NOT EXISTS hide_seen BOOLEAN NOT NULL DEFAULT FALSE;
    ALTER TABLE push_tokens ADD COLUMN IF NOT EXISTS session TEXT NOT NULL DEFAULT '';
    ALTER TABLE push_tokens DROP CONSTRAINT IF EXISTS push_tokens_pkey;
    CREATE UNIQUE INDEX IF NOT EXISTS push_tokens_owner ON push_tokens (token, user_id);
    CREATE TABLE IF NOT EXISTS sessions (
      id TEXT PRIMARY KEY,
      user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
      name TEXT NOT NULL,
      platform TEXT DEFAULT '',
      linked BOOLEAN DEFAULT FALSE,
      link_key TEXT DEFAULT '',
      link_box TEXT DEFAULT '',
      seen_at BIGINT DEFAULT 0,
      created_at TIMESTAMPTZ DEFAULT NOW()
    );
    CREATE INDEX IF NOT EXISTS sessions_user_idx ON sessions (user_id);
    CREATE TABLE IF NOT EXISTS user_badges (
      user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
      badge TEXT NOT NULL,
      created_at TIMESTAMPTZ DEFAULT NOW(),
      PRIMARY KEY (user_id, badge)
    );
    CREATE TABLE IF NOT EXISTS admins (
      user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
      role TEXT NOT NULL,
      seal TEXT NOT NULL,
      created_at TIMESTAMPTZ DEFAULT NOW()
    );
    CREATE TABLE IF NOT EXISTS bans (
      email TEXT PRIMARY KEY,
      user_id TEXT NOT NULL,
      username TEXT NOT NULL,
      banned_by TEXT NOT NULL,
      created_at TIMESTAMPTZ DEFAULT NOW()
    );
    CREATE TABLE IF NOT EXISTS old_names (
      name TEXT PRIMARY KEY,
      user_id TEXT NOT NULL,
      until BIGINT NOT NULL
    );
  `);
  // Extra names belong to the account id. Bound once: a later owner of the same username gets nothing
  const bound = await pool.query("SELECT 1 FROM information_schema.columns WHERE table_name = 'user_aliases' AND column_name = $1", ["owner_id"]);
  if (bound.rows.length === 0) {
    await pool.query("ALTER TABLE user_aliases ADD COLUMN owner_id TEXT");
    await pool.query("UPDATE user_aliases a SET owner_id = u.id FROM users u WHERE u.username = a.owner_username");
  }
  console.log("PostgreSQL ready");
}

const server = http.createServer(async (req, res) => {
  try {
    let url;
    try {
      url = new URL(req.url, "http://localhost");
      decodeURIComponent(url.pathname);
    } catch {
      return sendJson(res, 400, { error: "Bad request" });
    }

    if (req.method === "GET" && url.pathname === "/health") {
      return sendJson(res, 200, { status: "ok", version: "5.0.0", smtp: !!mailer, online: clients.size, calls: !!process.env.TURN_SECRET });
    }

    // Pulse Store: iOS installs only through a manifest fetched over HTTPS. The app itself is
    // served by the iPhone to itself, so the address inside is always 127.0.0.1.
    if (req.method === "GET" && url.pathname === "/store/install.plist") {
      const q = (name) => url.searchParams.get(name) || "";
      const port = Number(q("port"));
      const title = q("title").replace(/[\u0000-\u001f\ufffe\uffff]/g, "").slice(0, 60) || "App";
      if (!/^\d{4,5}$/.test(q("port")) || port < 1024 || port > 65535 || !/^[0-9a-f-]{36}$/.test(q("token")) ||
          !/^[A-Za-z0-9.-]{3,155}$/.test(q("id")) || !/^[A-Za-z0-9.-]{1,30}$/.test(q("version"))) {
        return sendJson(res, 400, { error: "Bad request" });
      }
      const xml = title.replace(/[&<>]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;" })[c]);
      res.writeHead(200, { "Content-Type": "text/xml; charset=utf-8", "Cache-Control": "no-store" });
      return res.end(`<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict><key>items</key><array><dict>
<key>assets</key><array><dict><key>kind</key><string>software-package</string>
<key>url</key><string>http://127.0.0.1:${port}/${q("token")}/app.ipa</string></dict></array>
<key>metadata</key><dict><key>bundle-identifier</key><string>${q("id")}</string>
<key>bundle-version</key><string>${q("version")}</string><key>kind</key><string>software</string>
<key>title</key><string>${xml}</string></dict></dict></array></dict></plist>`);
    }

    // POST /api/send-code (new account) and /api/reset-code (forgotten password): a 6-digit code by email
    if (req.method === "POST" && (url.pathname === "/api/send-code" || url.pathname === "/api/reset-code")) {
      if (!mailer) return sendJson(res, 503, { error: "SMTP не настроен на сервере" });
      const reset = url.pathname === "/api/reset-code";
      const body = await readJsonBody(req, SMALL_BODY);
      const email = String(body.email || "").trim().toLowerCase();
      if (!isEmail(email)) return sendJson(res, 400, { error: "Некорректный email" });
      const known = (await pool.query("SELECT id FROM users WHERE email = $1", [email])).rows.length > 0;
      if (!reset && (await isBanned(email))) return sendJson(res, 403, { error: BANNED, banned: true });
      if (known && !reset) return sendJson(res, 409, { error: "Этот email уже зарегистрирован. Войдите в аккаунт." });
      const ipKey = `mail:${clientIp(req)}`;
      if (isBlocked(ipKey, 10)) return sendJson(res, 429, { error: "Слишком много запросов. Попробуйте позже." });
      const key = codeKey(reset, email);
      if (Date.now() - (codeRateLimit.get(key) || 0) < 60_000) {
        return sendJson(res, 429, { error: "Подождите 60 секунд перед повторной отправкой кода" });
      }
      codeRateLimit.set(key, Date.now());
      addFailure(ipKey, 60 * 60_000);
      if (reset && !known) return sendJson(res, 200, { ok: true }); // does not tell strangers who has an account
      const code = String(crypto.randomInt(100000, 1000000));
      emailCodes.set(key, { code, attempts: 0, expiresAt: Date.now() + 10 * 60 * 1000 });
      const mail = mailer.sendMail({
        from: `"Pulse Messenger" <${process.env.SMTP_USER}>`,
        to: email,
        subject: reset ? `Новый пароль Pulse: ${code}` : `Код подтверждения Pulse: ${code}`,
        text: reset
          ? `Код для нового пароля Pulse: ${code}\nКод действителен 10 минут. Если это не ты, ничего не делай: пароль останется прежним.`
          : `Ваш код подтверждения для Pulse Messenger: ${code}\nКод действителен 10 минут.`
      }).catch((err) => {
        console.error("SMTP error:", err.code || "unknown");
        codeRateLimit.delete(key);
        emailCodes.delete(key);
        return false;
      });
      if (reset) return sendJson(res, 200, { ok: true }); // the same speed for known and unknown addresses
      if ((await mail) === false) return sendJson(res, 502, { error: "Не удалось отправить письмо. Попробуйте ещё раз." });
      return sendJson(res, 200, { ok: true });
    }

    // POST /api/reset: a new password. Every device has to sign in again
    if (req.method === "POST" && url.pathname === "/api/reset") {
      const body = await readJsonBody(req, SMALL_BODY);
      const email = String(body.email || "").trim().toLowerCase();
      const password = String(body.password || "");
      if (password.length < 6) return sendJson(res, 400, { error: "Пароль: минимум 6 символов" });
      const key = codeKey(true, email);
      if (!codeMatches(key, String(body.code || "").trim())) return sendJson(res, 400, { error: "Неверный или просроченный 6-значный код с почты" });
      emailCodes.delete(key);
      const q = await pool.query("UPDATE users SET password_hash = $1 WHERE email = $2 RETURNING id, username", [hashPassword(password), email]);
      if (q.rows.length === 0) return sendJson(res, 400, { error: "Неверный или просроченный 6-значный код с почты" });
      await endSessions(q.rows[0]);
      return sendJson(res, 200, { ok: true });
    }

    // POST /api/register
    if (req.method === "POST" && url.pathname === "/api/register") {
      const body = await readJsonBody(req, SMALL_BODY);
      const email = String(body.email || "").trim().toLowerCase();
      const password = String(body.password || "");
      const code = String(body.code || "").trim();
      const username = String(body.username || "").trim().replace(/^@/, "").toLowerCase();
      const displayName = short(body.display_name || username, 64).trim();
      const publicKey = isPublicKey(body.public_key) ? body.public_key : "";

      if (!isEmail(email) || password.length < 6) {
        return sendJson(res, 400, { error: "Введите корректный email и пароль (минимум 6 символов)" });
      }
      if (mailer) {
        if (!codeMatches(email, code)) return sendJson(res, 400, { error: "Неверный или просроченный 6-значный код с почты" });
      }
      if (!/^[a-z0-9_]{4,24}$/.test(username)) {
        return sendJson(res, 400, { error: "Недопустимый @юзернейм (4–24 символа: a-z, 0-9, _)" });
      }
      if (await isBanned(email)) return sendJson(res, 403, { error: BANNED, banned: true });
      if (await nameTaken(username)) return sendJson(res, 409, { error: "Этот @юзернейм уже занят" });

      const id = crypto.randomUUID();
      const hash = hashPassword(password);
      const verified = false; // no name gives any rights

      try {
        await pool.query(
          "INSERT INTO users (id, email, username, password_hash, public_key, display_name, verified) VALUES ($1,$2,$3,$4,$5,$6,$7)",
          [id, email, username, hash, publicKey, displayName, verified]
        );
      } catch {
        return sendJson(res, 409, { error: "Email или @юзернейм уже занят" });
      }

      emailCodes.delete(email); // the code is spent only once the account exists
      const sid = body.device ? await openSession(id, body.device, true, "") : "";
      const token = newToken({ id, username, email }, sid);
      return sendJson(res, 200, {
        token,
        user: { id, email, username, display_name: displayName, bio: "", avatar: "⚡️", verified }
      });
    }

    // POST /api/login (only failed attempts count: 5 per 5 minutes)
    if (req.method === "POST" && url.pathname === "/api/login") {
      const body = await readJsonBody(req, SMALL_BODY);
      const email = String(body.email || "").trim().toLowerCase();
      const password = String(body.password || "");
      const ip = clientIp(req);
      const keys = [`login:${ip}:${email}`, `login:${ip}`];
      if (isBlocked(keys[0], 5) || isBlocked(keys[1], 30)) {
        return sendJson(res, 429, { error: "Слишком много попыток входа. Подождите 5 минут." });
      }
      const q = await pool.query("SELECT * FROM users WHERE email = $1", [email]);
      if (q.rows.length === 0 || !verifyPassword(password, q.rows[0].password_hash)) {
        keys.forEach((k) => addFailure(k));
        return sendJson(res, 401, { error: "Неверный email или пароль" });
      }
      const u = q.rows[0];
      if (await isBanned(u.email)) return sendJson(res, 403, { error: BANNED, banned: true });
      const access = (await pool.query("SELECT role || ':' || seal AS access FROM admins WHERE user_id = $1", [u.id])).rows[0];
      u.verified = roleOf(JWT_SECRET, u.id, access && access.access) === "owner";
      const key = isPublicKey(body.public_key) ? body.public_key : "";
      let sid = "", linked = true;
      if (body.device) {
        // The first device brings its key. The next ones wait until a device with the account key lets them in
        linked = !u.public_key || u.public_key === key || ((await linkedDevices(u.id)).length === 0 && !Number(u.legacy_seen || 0));
        sid = await openSession(u.id, body.device, linked, key);
        if (linked) await claimWaiting(u, sid);
        else tellDevices(u.username, { type: "link", id: sid, name: short(body.device.name, 60), key });
      }
      if (key && linked) await pool.query("UPDATE users SET public_key = $1 WHERE id = $2", [key, u.id]);
      // An app before 7.0 replaces the key, so devices with the old one can no longer read anything
      if (!body.device && key && key !== u.public_key) await endSessions(u);
      const token = newToken(u, sid);
      return sendJson(res, 200, {
        token, linked,
        user: { id: u.id, email: u.email, username: u.username, display_name: u.display_name, bio: u.bio, avatar: u.avatar, verified: u.verified }
      });
    }

    // GET /api/users/search?q=... (global search across registered VPS users)
    if (req.method === "GET" && url.pathname === "/api/users/search") {
      const viewer = await loadSession((req.headers.authorization || "").replace(/^Bearer\s+/i, ""));
      const qStr = (url.searchParams.get("q") || "").trim().replace(/^@/, "").toLowerCase();
      if (!qStr) return sendJson(res, 200, []);
      const q = await pool.query(
        `SELECT DISTINCT u.id, u.username, u.display_name, u.bio, u.avatar, u.avatar_photo, (SELECT w.role || ':' || w.seal FROM admins w WHERE w.user_id = u.id) AS access, u.last_seen, u.hide_seen, u.public_key, u.color, u.proto, u.badge,
          COALESCE((SELECT array_agg(b.badge ORDER BY b.created_at) FROM user_badges b WHERE b.user_id = u.id), ARRAY[]::TEXT[]) AS badges,
          COALESCE((SELECT array_agg(a.alias ORDER BY a.alias) FROM user_aliases a WHERE a.owner_id = u.id), ARRAY[]::TEXT[]) AS extra_usernames
         FROM users u
         LEFT JOIN user_aliases a ON a.owner_id = u.id
         WHERE u.username NOT LIKE '~%' AND (u.username LIKE $1 OR lower(u.display_name) LIKE $1 OR a.alias LIKE $1)
         ORDER BY u.username ASC LIMIT 20`,
        [`%${qStr.replace(/[\\%_]/g, "\\$&")}%`]
      );
      const rows = q.rows.map((u) => ({
        ...publicProfile(u, viewer)
      }));
      return sendJson(res, 200, rows);
    }

    // GET /api/user/:username (supports main username OR any alias in user_aliases + returns extra_usernames & avatar_photo)
    if (req.method === "GET" && url.pathname.startsWith("/api/user/")) {
      const viewer = await loadSession((req.headers.authorization || "").replace(/^Bearer\s+/i, ""));
      const uname = cleanName(decodeURIComponent(url.pathname.slice("/api/user/".length)));
      const targetUser = (await resolveUser(uname)) || uname;
      const q = await pool.query(
        `SELECT u.id, u.username, u.display_name, u.bio, u.avatar, u.avatar_photo, (SELECT w.role || ':' || w.seal FROM admins w WHERE w.user_id = u.id) AS access, u.public_key, u.last_seen, u.hide_seen, u.color, u.proto, u.badge,
          COALESCE((SELECT array_agg(b.badge ORDER BY b.created_at) FROM user_badges b WHERE b.user_id = u.id), ARRAY[]::TEXT[]) AS badges,
          COALESCE((SELECT array_agg(a.alias ORDER BY a.alias) FROM user_aliases a WHERE a.owner_id = u.id), ARRAY[]::TEXT[]) AS extra_usernames
         FROM users u WHERE u.username = $1`,
        [targetUser]
      );
      if (q.rows.length === 0) return sendJson(res, 404, { error: "Not found" });
      const u = q.rows[0];
      return sendJson(res, 200, {
        ...publicProfile(u, viewer)
      });
    }

    // Authenticated endpoints
    const authHeader = req.headers.authorization || "";
    const session = await loadSession(authHeader.replace(/^Bearer\s+/i, ""));

    if (req.method === "PUT" && url.pathname === "/api/profile") {
      if (!session) return sendJson(res, 401, { error: "Unauthorized" });
      const body = await readJsonBody(req, PROFILE_BODY);
      if (typeof body.color === "string" && /^(#[0-9a-f]{6})?$/i.test(body.color)) {
        await pool.query("UPDATE users SET color = $1 WHERE id = $2", [body.color.toLowerCase(), session.id]);
      }
      // A phone whose encryption key changed publishes the new one without signing in again
      if (isPublicKey(body.public_key) && session.linked && (await linkedDevices(session.id, session.sid)).length === 0) {
        await pool.query("UPDATE users SET public_key = $1 WHERE id = $2", [body.public_key, session.id]);
      }
      if (typeof body.badge === "string") await pool.query("UPDATE users SET badge = $1 WHERE id = $2", [short(body.badge, 16), session.id]);
      if (typeof body.hide_seen === "boolean") await pool.query("UPDATE users SET hide_seen = $1 WHERE id = $2", [body.hide_seen, session.id]);
      if (body.display_name === undefined && !body.username) return sendJson(res, 200, { ok: true });
      const newUsername = body.username ? String(body.username).trim().replace(/^@/, "").toLowerCase() : null;
      const avatarPhoto = typeof body.avatar_photo === "string" ? body.avatar_photo : null;
      if (avatarPhoto && avatarPhoto.length > MAX_PHOTO) return sendJson(res, 413, { error: "Слишком большое фото" });
      const about = [short(body.display_name, 64), short(body.bio, 500), short(body.avatar, 16) || "⚡️"];
      try {
        if (newUsername && /^[a-z0-9_]{4,24}$/.test(newUsername)) {
          const renamed = newUsername !== session.username;
          if (renamed && (await nameTaken(newUsername, session.id))) return sendJson(res, 409, { error: "Этот @юзернейм уже занят" });
          await pool.query(
            "UPDATE users SET username = $1, display_name = $2, bio = $3, avatar = $4, avatar_photo = COALESCE($5, avatar_photo) WHERE id = $6",
            [newUsername, ...about, avatarPhoto, session.id]
          );
          if (renamed) {
            await pool.query("DELETE FROM old_names WHERE name = $1", [newUsername]);
            await pool.query(
              "INSERT INTO old_names (name, user_id, until) VALUES ($1, $2, $3) ON CONFLICT (name) DO UPDATE SET user_id = $2, until = $3",
              [session.username, session.id, Date.now() + NAME_REST_DAYS * 86400_000]
            );
            // Aliases, waiting messages and open connections follow the account, not the old name
            await pool.query("UPDATE user_aliases SET owner_username = $1 WHERE owner_id = $2", [newUsername, session.id]);
            await pool.query("UPDATE messages SET to_user = $1 WHERE to_user = ANY($2)", [userHash(newUsername), [userHash(session.username), session.username]]);
            await pool.query("UPDATE receipts SET to_user = $1 WHERE to_user = $2", [userHash(newUsername), userHash(session.username)]);
            for (const ws of clients.get(session.username) || []) ws.close(4001, "renamed");
          }
          return sendJson(res, 200, { ok: true, token: newToken({ ...session, username: newUsername }, session.sid), username: newUsername });
        } else {
          await pool.query(
            "UPDATE users SET display_name = $1, bio = $2, avatar = $3, avatar_photo = COALESCE($4, avatar_photo) WHERE id = $5",
            [...about, avatarPhoto, session.id]
          );
          return sendJson(res, 200, { ok: true });
        }
      } catch {
        return sendJson(res, 409, { error: "Этот @юзернейм уже занят" });
      }
    }

    if (req.method === "PUT" && url.pathname === "/api/backup") {
      if (!session) return sendJson(res, 401, { error: "Unauthorized" });
      const body = await readJsonBody(req);
      if (typeof body.encrypted_blob !== "string") return sendJson(res, 400, { error: "Missing blob" });
      await pool.query(
        "INSERT INTO backups (user_id, encrypted_blob, updated_at) VALUES ($1, $2, NOW()) ON CONFLICT (user_id) DO UPDATE SET encrypted_blob = $2, updated_at = NOW()",
        [session.id, body.encrypted_blob]
      );
      return sendJson(res, 200, { ok: true });
    }

    if (req.method === "GET" && url.pathname === "/api/backup") {
      if (!session) return sendJson(res, 401, { error: "Unauthorized" });
      const q = await pool.query("SELECT encrypted_blob, updated_at FROM backups WHERE user_id = $1", [session.id]);
      if (q.rows.length === 0) return sendJson(res, 404, { error: "No backup found" });
      return sendJson(res, 200, q.rows[0]);
    }

    // PUT /api/push registers this iPhone, DELETE forgets it. "supported" = there is a key for the app's team
    if ((req.method === "PUT" || req.method === "DELETE") && url.pathname === "/api/push") {
      if (!session) return sendJson(res, 401, { error: "Unauthorized" });
      const { token, topic, team, sandbox, several } = await readJsonBody(req);
      if (typeof token !== "string" || !/^[0-9a-f]{64,200}$/.test(token)) return sendJson(res, 400, { error: "Bad token" });
      if (req.method === "DELETE") {
        await pool.query("DELETE FROM push_tokens WHERE token = $1 AND user_id = $2", [token, session.id]);
        return sendJson(res, 200, { ok: true });
      }
      if (!/^[A-Za-z0-9.-]{3,155}$/.test(String(topic)) || !/^[A-Z0-9]{10}$/.test(String(team))) return sendJson(res, 400, { error: "Bad app" });
      // A phone with several accounts gets the pushes of each, otherwise only of the last one
      if (several !== true) await pool.query("DELETE FROM push_tokens WHERE token = $1 AND user_id <> $2", [token, session.id]);
      await pool.query(
        "INSERT INTO push_tokens (token, user_id, topic, team, sandbox, session) VALUES ($1, $2, $3, $4, $5, $6) ON CONFLICT (token, user_id) DO UPDATE SET topic = $3, team = $4, sandbox = $5, session = $6",
        [token, session.id, topic, team, sandbox === true, session.sid]
      );
      return sendJson(res, 200, { ok: true, supported: apnsKeys.has(team) });
    }

    // --- Devices ---
    if (url.pathname === "/api/session" || url.pathname.startsWith("/api/sessions")) {
      if (!session) return sendJson(res, 401, { error: "Unauthorized" });
      const id = url.pathname.split("/")[3] || "", action = url.pathname.split("/")[4] || "";
      if (url.pathname === "/api/session" && req.method === "GET") {
        const q = await pool.query("SELECT s.id, s.linked, s.link_box AS box, u.public_key AS key FROM sessions s JOIN users u ON u.id = s.user_id WHERE s.id = $1", [session.sid]);
        return sendJson(res, 200, { ...(q.rows[0] || { id: "", linked: true, box: "", key: "" }), role: session.linked ? session.role : "" });
      }
      // An app updated from 6.x turns its old token into a session and keeps its messages
      if (url.pathname === "/api/session" && req.method === "POST") {
        if (session.sid) return sendJson(res, 400, { error: "Bad request" });
        const { device } = await readJsonBody(req, SMALL_BODY);
        const sid = await openSession(session.id, device, true, "");
        await claimWaiting(session, sid);
        return sendJson(res, 200, { token: newToken(session, sid) });
      }
      // No other device at hand: this one starts with its own key and the others are signed out
      if (url.pathname === "/api/session" && req.method === "PUT") {
        const body = await readJsonBody(req, SMALL_BODY);
        const limit = `replace:${session.id}`;
        if (isBlocked(limit, 5)) return sendJson(res, 429, { error: "Слишком много попыток. Подожди 5 минут" });
        const u = (await pool.query("SELECT password_hash FROM users WHERE id = $1", [session.id])).rows[0];
        if (!verifyPassword(String(body.password || ""), u.password_hash)) { addFailure(limit); return sendJson(res, 403, { error: "Неверный пароль" }); }
        if (!session.sid || !isPublicKey(body.public_key)) return sendJson(res, 400, { error: "Bad request" });
        await pool.query("UPDATE users SET public_key = $1 WHERE id = $2", [body.public_key, session.id]);
        await pool.query("UPDATE sessions SET linked = TRUE, link_box = '' WHERE id = $1", [session.sid]);
        await endSessions(session, session.sid);
        return sendJson(res, 200, { ok: true });
      }
      if (!session.linked && !(req.method === "DELETE" && id === session.sid)) return sendJson(res, 403, { error: "Сначала подтверди вход на другом устройстве" });
      if (req.method === "GET" && !id) {
        const q = await pool.query("SELECT id, name, platform, linked, link_key, seen_at FROM sessions WHERE user_id = $1 ORDER BY seen_at DESC", [session.id]);
        const u = (await pool.query("SELECT legacy_seen FROM users WHERE id = $1", [session.id])).rows[0];
        const live = new Set(liveSockets(session.username).map((ws) => ws.sid));
        const list = q.rows.map((row) => ({ id: row.id, name: row.name, platform: row.platform, linked: row.linked, key: row.linked ? "" : row.link_key, seen: Number(row.seen_at), online: live.has(row.id), current: row.id === session.sid }));
        if (Number(u.legacy_seen || 0) > 0) list.push({ id: "old", name: "Старая версия Pulse", platform: "", linked: true, key: "", seen: Number(u.legacy_seen), online: live.has(""), current: !session.sid });
        return sendJson(res, 200, list);
      }
      if (req.method === "POST" && action === "approve") {
        const { box } = await readJsonBody(req, SMALL_BODY);
        if (typeof box !== "string" || !/^[A-Za-z0-9+/=]{40,4000}$/.test(box)) return sendJson(res, 400, { error: "Bad request" });
        const q = await pool.query("UPDATE sessions SET linked = TRUE, link_box = $1, seen_at = $2 WHERE id = $3 AND user_id = $4 AND NOT linked RETURNING id", [box, Date.now(), id, session.id]);
        if (q.rows.length === 0) return sendJson(res, 404, { error: "Этот вход уже закрыт" });
        for (const ws of liveSockets(session.username)) if (ws.sid === id) { ws.linked = true; ws.send(JSON.stringify({ type: "linked" })); }
        return sendJson(res, 200, { ok: true });
      }
      if (req.method === "DELETE" && !id) {
        if (session.sid) { await endSessions(session, session.sid); return sendJson(res, 200, { ok: true }); }
        return sendJson(res, 400, { error: "Обнови Pulse" });
      }
      if (req.method === "DELETE" && id === "old") {
        await pool.query("UPDATE users SET tokens_after = $1, legacy_seen = 0 WHERE id = $2", [Date.now(), session.id]);
        await pool.query("DELETE FROM messages WHERE to_user = ANY($1) AND device = ''", [[userHash(session.username), session.username]]);
        closeSockets(session.username, (ws) => !ws.sid, "Вход завершён с другого устройства");
        return sendJson(res, 200, { ok: true });
      }
      if (req.method === "DELETE") {
        await pool.query("DELETE FROM sessions WHERE id = $1 AND user_id = $2", [id, session.id]);
        const mine = [userHash(session.username), session.username];
        if ((await linkedDevices(session.id)).length === 0) await pool.query("UPDATE messages SET device = '' WHERE to_user = ANY($1) AND device = $2", [mine, id]);
        else await pool.query("DELETE FROM messages WHERE to_user = ANY($1) AND device = $2", [mine, id]);
        await pool.query("DELETE FROM push_tokens WHERE user_id = $1 AND session = $2", [session.id, id]);
        closeSockets(session.username, (ws) => ws.sid === id, "Вход завершён с другого устройства");
        return sendJson(res, 200, { ok: true });
      }
      return sendJson(res, 404, { error: "Not found" });
    }

    // POST /api/account/code: a code for a new password goes to the address of the account.
    // With {email}, a new address: one code to the old mailbox and one to the new, so neither is enough alone
    if (req.method === "POST" && url.pathname === "/api/account/code") {
      if (!session || !session.linked || !session.sid) return sendJson(res, 401, { error: "Unauthorized" });
      if (!mailer) return sendJson(res, 503, { error: "SMTP не настроен на сервере" });
      const body = await readJsonBody(req, SMALL_BODY);
      const fresh = String(body.email || "").trim().toLowerCase();
      const own = (await pool.query("SELECT email FROM users WHERE id = $1", [session.id])).rows[0].email;
      if (body.email !== undefined) {
        if (!isEmail(fresh)) return sendJson(res, 400, { error: "Некорректный email" });
        if (fresh === own) return sendJson(res, 400, { error: "Это и есть твоя почта" });
        if (await isBanned(fresh)) return sendJson(res, 403, { error: "Эту почту использовать нельзя" });
        if ((await pool.query("SELECT 1 FROM users WHERE email = $1", [fresh])).rows.length > 0) return sendJson(res, 409, { error: "Эта почта уже занята" });
      }
      const wait = `account:${session.id}`, limit = `mail:${session.id}`;
      if (Date.now() - (codeRateLimit.get(wait) || 0) < 60_000) return sendJson(res, 429, { error: "Новый код можно запросить через минуту" });
      if (isBlocked(limit, 10)) return sendJson(res, 429, { error: "Слишком много запросов. Попробуй позже" });
      codeRateLimit.set(wait, Date.now());
      addFailure(limit, 60 * 60_000);
      const letters = fresh
        ? [[`old:${session.id}`, own, "Смена почты Pulse", `Кто-то меняет почту твоего аккаунта Pulse на другую. Если это не ты, никому не говори код и смени пароль.`],
           [`new:${session.id}:${fresh}`, fresh, "Новая почта Pulse", `Этим кодом ты подтверждаешь новую почту для Pulse. Если это не ты, ничего не делай.`]]
        : [[`pass:${session.id}`, own, "Смена пароля Pulse", `Если это не ты, никому не говори код и проверь список устройств в настройках Pulse.`]];
      const sent = await Promise.all(letters.map(async ([key, to, title, text]) => {
        const code = String(crypto.randomInt(100000, 1000000));
        emailCodes.set(key, { code, attempts: 0, expiresAt: Date.now() + 10 * 60 * 1000 });
        try {
          await mailer.sendMail({ from: `"Pulse Messenger" <${process.env.SMTP_USER}>`, to, subject: `${title}: ${code}`, text: `${title}: ${code}\nКод действует 10 минут. ${text}` });
          return true;
        } catch (err) {
          console.error("SMTP error:", err.code || "unknown");
          return false;
        }
      }));
      if (sent.includes(false)) {
        letters.forEach(([key]) => emailCodes.delete(key));
        codeRateLimit.delete(wait);
        return sendJson(res, 502, { error: "Не удалось отправить письмо. Попробуй ещё раз" });
      }
      const [name, host] = own.split("@");
      return sendJson(res, 200, { ok: true, to: `${name[0]}•••${name.length > 2 ? name.at(-1) : ""}@${host}` });
    }

    // PUT /api/account/password {code, password} and /api/account/email {code, fresh, email}: this device stays, the others are signed out
    if (req.method === "PUT" && (url.pathname === "/api/account/password" || url.pathname === "/api/account/email")) {
      if (!session || !session.linked || !session.sid) return sendJson(res, 401, { error: "Unauthorized" });
      const body = await readJsonBody(req, SMALL_BODY);
      const code = String(body.code || "").trim();
      if (url.pathname === "/api/account/password") {
        const password = String(body.password || "");
        if (password.length < 6) return sendJson(res, 400, { error: "Пароль: минимум 6 символов" });
        if (!codeMatches(`pass:${session.id}`, code)) return sendJson(res, 400, { error: "Код неверный или устарел" });
        emailCodes.delete(`pass:${session.id}`);
        await pool.query("UPDATE users SET password_hash = $1 WHERE id = $2", [hashPassword(password), session.id]);
        await endSessions(session, session.sid);
        return sendJson(res, 200, { ok: true });
      }
      const email = String(body.email || "").trim().toLowerCase(), keys = [`old:${session.id}`, `new:${session.id}:${email}`];
      if (!codeMatches(keys[0], code)) return sendJson(res, 400, { error: "Код со старой почты неверный или устарел" });
      if (!codeMatches(keys[1], String(body.fresh || "").trim())) return sendJson(res, 400, { error: "Код с новой почты неверный или устарел" });
      if (await isBanned(email)) return sendJson(res, 403, { error: "Эту почту использовать нельзя" });
      try {
        await pool.query("UPDATE users SET email = $1 WHERE id = $2", [email, session.id]);
      } catch {
        return sendJson(res, 409, { error: "Эта почта уже занята" });
      }
      keys.forEach((key) => emailCodes.delete(key));
      await endSessions(session, session.sid);
      return sendJson(res, 200, { ok: true, email });
    }

    // DELETE /api/account: everything about the person, at once. The name rests like after a rename
    if (req.method === "DELETE" && url.pathname === "/api/account") {
      if (!session) return sendJson(res, 401, { error: "Unauthorized" });
      const limit = `delete:${session.id}`;
      if (isBlocked(limit, 5)) return sendJson(res, 429, { error: "Слишком много попыток. Подожди 5 минут" });
      const { password } = await readJsonBody(req, SMALL_BODY);
      const u = (await pool.query("SELECT password_hash FROM users WHERE id = $1", [session.id])).rows[0];
      if (!verifyPassword(String(password || ""), u.password_hash)) { addFailure(limit); return sendJson(res, 403, { error: "Неверный пароль" }); }
      const files = await pool.query("SELECT id FROM files WHERE owner = $1", [session.id]);
      const to = [userHash(session.username), session.username];
      await pool.query("DELETE FROM messages WHERE to_user = ANY($1)", [to]);
      await pool.query("DELETE FROM receipts WHERE to_user = $1", [to[0]]);
      await pool.query("DELETE FROM user_aliases WHERE owner_id = $1", [session.id]);
      await pool.query("DELETE FROM old_names WHERE user_id = $1", [session.id]);
      await pool.query("DELETE FROM users WHERE id = $1", [session.id]);
      await pool.query("INSERT INTO old_names (name, user_id, until) VALUES ($1, '', $2) ON CONFLICT (name) DO UPDATE SET user_id = '', until = $2", [session.username, Date.now() + NAME_REST_DAYS * 86400_000]);
      for (const f of files.rows) await fs.promises.rm(path.join(FILES_DIR, f.id), { recursive: true, force: true });
      closeSockets(session.username, () => true, "Аккаунт удалён");
      return sendJson(res, 200, { ok: true });
    }

    // PUT /api/badges and /api/aliases {username, badge | alias, on}: only admins of Pulse
    if (req.method === "PUT" && (url.pathname === "/api/badges" || url.pathname === "/api/aliases")) {
      if (!session) return sendJson(res, 401, { error: "Unauthorized" });
      if (!session.role || !session.sid || !session.linked) return sendJson(res, 403, { error: "Нет доступа" });
      const body = await readJsonBody(req, SMALL_BODY);
      const name = await resolveUser(cleanName(body.username));
      if (!name) return sendJson(res, 404, { error: "Пользователь не найден" });
      const user = (await pool.query("SELECT id FROM users WHERE username = $1", [name])).rows[0];
      try {
        if (url.pathname === "/api/badges") await setBadge(pool, user.id, body.badge, body.on === true);
        else await setAlias(pool, { id: user.id, username: name }, cleanName(body.alias), body.on === true, (alias) => !RESERVED.has(alias) && nameTaken(alias));
      } catch (e) {
        if (e.code) throw e; // the database, not the request
        return sendJson(res, 409, { error: e.message });
      }
      return sendJson(res, 200, { ok: true });
    }

    // /api/bans, only for admins. PUT {username, id} bans, GET lists, DELETE {id} lifts
    if (url.pathname === "/api/bans") {
      if (!session) return sendJson(res, 401, { error: "Unauthorized" });
      if (!session.role || !session.sid || !session.linked) return sendJson(res, 403, { error: "Нет доступа" });
      if (req.method === "GET") {
        const q = await pool.query("SELECT user_id AS id, username, created_at AS at FROM bans ORDER BY created_at DESC", []);
        return sendJson(res, 200, q.rows);
      }
      const body = await readJsonBody(req, SMALL_BODY);
      if (req.method === "PUT") {
        // Both, so that a profile opened before a rename cannot hit somebody else
        const q = await pool.query("SELECT id, username, email, EXISTS (SELECT 1 FROM admins w WHERE w.user_id = users.id) AS admin FROM users WHERE id = $1 AND username = $2", [String(body.id || ""), cleanName(body.username)]);
        if (q.rows.length === 0) return sendJson(res, 404, { error: "Пользователь не найден. Открой профиль заново" });
        if (q.rows[0].admin) return sendJson(res, 403, { error: "Админа заблокировать нельзя" });
        await ban(q.rows[0], session.id);
        return sendJson(res, 200, { ok: true });
      }
      if (req.method === "DELETE") {
        const q = await pool.query("DELETE FROM bans WHERE user_id = $1 RETURNING username", [String(body.id || "")]);
        if (q.rows.length === 0) return sendJson(res, 404, { error: "Не найдено" });
        const old = q.rows[0].username; // comes back if nobody took it
        const username = (await nameTaken(old)) ? `user_${crypto.randomBytes(5).toString("hex")}` : old;
        await pool.query("UPDATE users SET username = $1 WHERE id = $2", [username, String(body.id)]);
        return sendJson(res, 200, { ok: true, username });
      }
      return sendJson(res, 404, { error: "Not found" });
    }

    // GET /api/turn: one-day access to our relay for calls. The relay sees only encrypted sound
    if (req.method === "GET" && url.pathname === "/api/turn") {
      if (!session) return sendJson(res, 401, { error: "Unauthorized" });
      const host = process.env.TURN_HOST;
      if (!process.env.TURN_SECRET || !host) return sendJson(res, 200, { servers: [] });
      const user = `${Math.floor(Date.now() / 1000) + 86400}:${userHash(session.id)}`;
      const credential = crypto.createHmac("sha1", process.env.TURN_SECRET).update(user).digest("base64");
      return sendJson(res, 200, { servers: [
        { urls: [`stun:${host}:3478`] },
        { urls: [`turn:${host}:3478?transport=udp`, `turn:${host}:3478?transport=tcp`], username: user, credential }
      ] });
    }

    // PUT and GET /api/files/:id/:piece, DELETE /api/files/:id
    const file = url.pathname.match(/^\/api\/files\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})(?:\/(\d{1,3}))?$/);
    if (file) {
      if (!session) return sendJson(res, 401, { error: "Unauthorized" });
      return await handleFile(req, res, session, file[1], file[2] === undefined ? undefined : Number(file[2]));
    }

    // POST /api/messages/send — stored before the reply; "delivered" arrives later as an ack event
    if (req.method === "POST" && url.pathname === "/api/messages/send") {
      if (!session) return sendJson(res, 401, { error: "Unauthorized" });
      const id = await sendMessage(session, await readJsonBody(req));
      return sendJson(res, 200, { ok: true, id, delivered: false });
    }

    // GET /api/messages/pending?ack=1 — new apps confirm with POST /api/messages/ack
    if (req.method === "GET" && url.pathname === "/api/messages/pending") {
      if (!session) return sendJson(res, 401, { error: "Unauthorized" });
      const out = await pendingFor(session);
      if (url.searchParams.get("ack") !== "1") {
        const ids = out.map((m) => m.id);
        res.on("finish", () => confirmDelivery(session, ids).catch((e) => console.error("Ack error:", e.message)));
      }
      return sendJson(res, 200, out);
    }

    if (req.method === "POST" && url.pathname === "/api/messages/ack") {
      if (!session) return sendJson(res, 401, { error: "Unauthorized" });
      await confirmDelivery(session, (await readJsonBody(req)).ids);
      return sendJson(res, 200, { ok: true });
    }

    // DELETE /api/messages/:peer — removes everything still queued between the two users
    if (req.method === "DELETE" && url.pathname.startsWith("/api/messages/")) {
      if (!session) return sendJson(res, 401, { error: "Unauthorized" });
      const me = session.username;
      const peer = cleanName(decodeURIComponent(url.pathname.slice("/api/messages/".length)));
      const mine = [userHash(me), me], theirs = [userHash(peer), peer];
      const q = await pool.query("SELECT id, from_user, to_user FROM messages WHERE to_user = ANY($1)", [[...mine, ...theirs]]);
      const ids = q.rows
        .filter((m) => openSender(m.from_user) === (mine.includes(m.to_user) ? peer : me))
        .map((m) => m.id);
      await pool.query("DELETE FROM messages WHERE id = ANY($1)", [ids]);
      return sendJson(res, 200, { ok: true, deleted: ids.length });
    }

    sendJson(res, 404, { error: "Not found" });
  } catch (err) {
    if (res.headersSent) return res.destroy();
    if (err instanceof HttpError) return sendJson(res, err.status, { error: err.message });
    console.error("API Error:", err.code || "", err.message);
    sendJson(res, 500, { error: "Ошибка сервера" });
  }
});

const wss = new WebSocketServer({ server, path: "/ws", maxPayload: MAX_BODY });
wss.on("error", (e) => console.error("WS server error:", e.message));

function dropSocket(ws) {
  const set = ws.user && clients.get(ws.user);
  if (!set || !set.delete(ws)) return;
  if (set.size === 0) {
    clients.delete(ws.user);
    pool.query("UPDATE users SET last_seen = $1 WHERE username = $2", [Date.now(), ws.user]).catch(() => {});
  }
}

// A call is agreed inside encrypted envelopes that are never stored. "reached" tells the caller whether a phone got it
async function relayCall(ws, me, msg) {
  const call = typeof msg.call === "string" && /^[\w-]{8,64}$/.test(msg.call) ? msg.call : "";
  if (!call || !me.linked || typeof msg.payload !== "string" || msg.payload.length > CALL_SIZE) return;
  const rate = `call:${me.id}`;
  if (isBlocked(rate, 600)) return;
  addFailure(rate, 60_000);
  const target = await resolveUser(cleanName(msg.to));
  const sockets = (target ? liveSockets(target) : []).filter((peer) => peer !== ws && peer.linked && peer.calls);
  for (const peer of sockets) peer.send(JSON.stringify({ type: "call", from: me.username, call, payload: msg.payload }));
  if (ws.readyState === 1) ws.send(JSON.stringify({ type: "call_state", call, reached: sockets.length > 0 }));
}

async function handleSocketMessage(ws, msg) {
  if (msg.type === "auth") {
    const session = await loadSession(String(msg.token || ""));
    if (!session) {
      // A phone that was offline during a ban learns the reason now
      const t = verifyToken(String(msg.token || ""));
      const banned = !!t && (await pool.query("SELECT 1 FROM bans WHERE user_id = $1", [String(t.id)])).rows.length > 0;
      ws.send(JSON.stringify({ type: "auth_error", error: banned ? BANNED : "Invalid or missing JWT token", banned }));
      return ws.close();
    }
    if (ws.readyState !== 1) return;
    dropSocket(ws);
    ws.user = session.username;
    ws.userId = session.id;
    ws.sid = session.sid;
    ws.linked = session.linked;
    ws.wantsAck = msg.ack === 1;
    ws.wantsFail = msg.fail === 1;
    ws.calls = msg.proto === 3;
    // Tells peers which message formats the most recently used app understands
    const proto = session.sid && msg.proto === 3 ? 3 : ws.wantsAck ? 2 : 1;
    if (session.linked) await pool.query("UPDATE users SET proto = $1 WHERE id = $2", [proto, session.id]);
    if (session.sid) await pool.query("UPDATE sessions SET seen_at = $1 WHERE id = $2", [Date.now(), session.sid]);
    else await pool.query("UPDATE users SET legacy_seen = $1 WHERE id = $2", [Date.now(), session.id]);
    if (ws.readyState !== 1) return;
    if (!clients.has(ws.user)) clients.set(ws.user, new Set());
    clients.get(ws.user).add(ws);
    ws.send(JSON.stringify({ type: "auth_ok", username: ws.user, linked: ws.linked }));
    if (!ws.linked) return;
    pushMessages(ws, await pendingFor(session));
    const done = await pool.query("DELETE FROM receipts WHERE to_user = $1 AND (NOT failed OR $2) RETURNING id, failed", [userHash(ws.user), ws.wantsFail]);
    for (const row of done.rows) ws.send(JSON.stringify({ type: "ack", id: row.id, delivered: !row.failed, failed: row.failed }));
    return;
  }
  if (!ws.user) return;
  const me = { id: ws.userId, username: ws.user, sid: ws.sid, linked: ws.linked };
  if (msg.type === "ack") return confirmDelivery(me, msg.ids);
  if (msg.type === "call") return relayCall(ws, me, msg);
  if (msg.type === "msg") {
    const id = await sendMessage(me, msg);
    return ws.send(JSON.stringify({ type: "ack", id, delivered: false }));
  }
  if (msg.type === "typing") {
    const target = await resolveUser(cleanName(msg.to));
    for (const peer of target ? liveSockets(target) : []) peer.send(JSON.stringify({ type: "typing", from: ws.user }));
  }
}

wss.on("connection", (ws) => {
  ws.user = null;
  ws.sid = "";
  ws.linked = false;
  ws.wantsAck = false;
  ws.wantsFail = false;
  ws.isAlive = true;
  ws.pendingPongs = new Map();
  ws.on("error", () => ws.terminate());
  ws.on("close", () => dropSocket(ws));
  ws.on("pong", (data) => {
    ws.isAlive = true;
    const tag = data.toString();
    const ids = ws.pendingPongs.get(tag);
    if (!ids || !ws.user) return;
    ws.pendingPongs.delete(tag);
    confirmDelivery({ id: ws.userId, username: ws.user, sid: ws.sid, linked: ws.linked }, ids).catch((e) => console.error("Ack error:", e.message));
  });
  ws.on("message", async (raw) => {
    try {
      const msg = JSON.parse(raw.toString());
      if (msg && typeof msg === "object") await handleSocketMessage(ws, msg);
    } catch (err) {
      if (err instanceof HttpError) {
        if (ws.readyState === 1) ws.send(JSON.stringify({ type: "error", error: err.message }));
      } else if (!(err instanceof SyntaxError)) {
        console.error("WS error:", err.code || "", err.message);
      }
    }
  });
});

// Drop connections that stopped answering
setInterval(() => {
  for (const ws of wss.clients) {
    if (!ws.isAlive) { ws.terminate(); continue; }
    ws.isAlive = false;
    ws.ping();
  }
}, Number(process.env.HEARTBEAT_MS || 25_000)).unref();

process.on("unhandledRejection", (e) => console.error("Unhandled rejection:", e && e.message));
pool.on("error", (e) => console.error("DB pool error:", e.message));

initDB().then(() => {
  fs.mkdirSync(FILES_DIR, { recursive: true });
  sweep();
  setInterval(sweep, Number(process.env.SWEEP_MS || 3600_000)).unref();
  server.listen(PORT, () => console.log(`Pulse server listening on :${PORT}`));
}).catch((e) => {
  console.error("DB init failed:", e.message);
  process.exit(1);
});
