// Admin access in Pulse. It is given only by this command on the server itself, there is no request for it.
// It is fixed to an account id: both the username and the id have to match, and each record is sealed with the
// server's secret, so a row slipped into the database, or copied to another account, gives nothing.
//   docker compose exec pulse-server node grant.js id <username>
//   docker compose exec pulse-server node grant.js owner <username> <id>        the creator, always one
//   docker compose exec pulse-server node grant.js admin <username> <id> [off]
//   docker compose exec pulse-server node grant.js badge <username> beta [off]
//   docker compose exec pulse-server node grant.js alias <username> <name> [off]
//   docker compose exec pulse-server node grant.js list
const crypto = require("crypto");
const BADGES = new Set(["real", "beta", "first", "help"]);

const sealOf = (secret, id, role) => crypto.createHmac("sha256", secret).update(`pulse-access:${role}:${id}`).digest("hex");

// "owner", "admin" or "" for the value stored with an account
function roleOf(secret, id, access) {
  const [role, seal] = String(access || "").split(":");
  if (!["owner", "admin"].includes(role) || !/^[0-9a-f]{64}$/.test(seal || "")) return "";
  return crypto.timingSafeEqual(Buffer.from(seal), Buffer.from(sealOf(secret, id, role))) ? role : "";
}

async function setBadge(pool, userId, badge, on) {
  if (!BADGES.has(badge)) throw new Error("Такого бейджика нет");
  await pool.query(
    on ? "INSERT INTO user_badges (user_id, badge) VALUES ($1, $2) ON CONFLICT DO NOTHING" : "DELETE FROM user_badges WHERE user_id = $1 AND badge = $2",
    [userId, badge]
  );
}

async function setAlias(pool, user, alias, on, taken = async () => false) {
  if (!/^[a-z0-9_]{3,24}$/.test(alias)) throw new Error("Юз: 3–24 символа, a-z, 0-9 и _");
  if (!on) return pool.query("DELETE FROM user_aliases WHERE alias = $1 AND owner_id = $2", [alias, user.id]);
  const has = await pool.query("SELECT owner_id FROM user_aliases WHERE alias = $1", [alias]);
  if (has.rows.length > 0 && has.rows[0].owner_id === user.id) return;
  const used = await pool.query("SELECT 1 FROM users WHERE username = $1", [alias]);
  if (has.rows.length > 0 || used.rows.length > 0 || (await taken(alias))) throw new Error("Этот юз уже занят");
  await pool.query("INSERT INTO user_aliases (alias, owner_username, owner_id) VALUES ($1, $2, $3)", [alias, user.username, user.id]);
}

async function run(pool, [what, name, value, off], secret = process.env.JWT_SECRET) {
  if (!secret) throw new Error("Нет JWT_SECRET: запускай внутри контейнера сервера");
  if (what === "list") {
    const q = await pool.query("SELECT u.id, u.username, w.role || ':' || w.seal AS access FROM admins w JOIN users u ON u.id = w.user_id ORDER BY w.created_at", []);
    return q.rows.map((o) => `${roleOf(secret, o.id, o.access) || "ПОДДЕЛКА"}: @${o.username}, айди ${o.id}`).join("\n") || "Доступ никому не выдан";
  }
  const q = await pool.query("SELECT id, username FROM users WHERE username = $1", [String(name || "").replace(/^@/, "").toLowerCase()]);
  const user = q.rows[0];
  if (!user) throw new Error("Аккаунт не найден");
  if (what === "id") return `@${user.username}, айди ${user.id}`;
  if (what === "owner" || what === "admin") {
    if (value !== user.id) throw new Error("Айди не совпадает с аккаунтом, доступ не выдан");
    const has = await pool.query("SELECT role FROM admins WHERE user_id = $1", [user.id]);
    if (what === "admin" && has.rows[0]?.role === "owner") throw new Error("Это создатель, у него уже полный доступ");
    if (off !== undefined && (off !== "off" || what === "owner")) throw new Error("Лишнее слово в команде, ничего не изменено");
    if (what === "owner") await pool.query("DELETE FROM admins WHERE role = 'owner' AND user_id <> $1", [user.id]);
    if (off === "off") await pool.query("DELETE FROM admins WHERE user_id = $1", [user.id]);
    else await pool.query("INSERT INTO admins (user_id, role, seal) VALUES ($1, $2, $3) ON CONFLICT (user_id) DO UPDATE SET role = $2, seal = $3", [user.id, what, sealOf(secret, user.id, what)]);
    return `${off === "off" ? "Доступ снят" : what}: @${user.username}, айди ${user.id}`;
  }
  if (what === "badge") await setBadge(pool, user.id, value, off !== "off");
  else if (what === "alias") await setAlias(pool, user, String(value || "").toLowerCase(), off !== "off");
  else throw new Error("id, owner, admin, badge, alias или list");
  return `Готово: @${user.username}, айди ${user.id}`;
}

module.exports = { setBadge, setAlias, roleOf, run };

if (require.main === module) {
  const { Pool } = require("pg");
  const pool = new Pool({ connectionString: process.env.DATABASE_URL });
  run(pool, process.argv.slice(2)).then(console.log, (e) => { console.error(e.message); process.exitCode = 1; }).finally(() => pool.end());
}
