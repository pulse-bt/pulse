// A real Postgres engine (PGlite) behind the pg Pool interface. Mail goes to the parent test, never out
const M = require("module"), load = M._load;
const { PGlite } = require("@electric-sql/pglite");
const db = new PGlite(process.env.PGDIR);
// The test people own extra names, to see that block in the profile
const names = `CREATE OR REPLACE FUNCTION test_names() RETURNS trigger AS $$ BEGIN
  IF NEW.username IN ('iosuser', 'androiduser') THEN
    INSERT INTO user_aliases (alias, owner_username, owner_id) SELECT n || '_' || NEW.username, NEW.username, NEW.id FROM unnest(ARRAY['one','two','three','four','five','six','seven']) n;
  END IF; RETURN NEW; END $$ LANGUAGE plpgsql;
  CREATE OR REPLACE TRIGGER test_names AFTER INSERT ON users FOR EACH ROW EXECUTE FUNCTION test_names();`;
class Pool {
  on() {}
  async query(q, p) {
    if (p) { const r = await db.query(q, p); return { rows: r.rows, rowCount: r.affectedRows ?? r.rows.length }; }
    const r = await db.exec(q);
    if (!process.env.PGDIR && q.includes("CREATE TABLE IF NOT EXISTS user_aliases")) await db.exec(names);
    return { rows: r.at(-1)?.rows || [] };
  }
}
const mail = { createTransport: () => ({ sendMail: async (m) => process.send && process.send({ mail: m }) }) };
M._load = function (r, ...a) { return r === "pg" ? { Pool } : r === "nodemailer" ? mail : load.call(this, r, ...a); };
process.on("message", async (m) => {
  if (m.sql) return process.send({ done: (await db.query(m.sql, m.with)).rows });
  if (!m.grant) return;
  const { run } = require("./grant.js");
  process.send({ done: await run(new Pool(), m.grant).catch((e) => "ERROR " + e.message) });
});
