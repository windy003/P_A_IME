/**
 * PyIME 同步后端(Cloudflare Worker + D1),带账号体系、按账号隔离数据。
 *
 * 账号:
 *   - 注册仅限管理员:请求头 X-Admin-Key 必须等于机密 ADMIN_KEY(wrangler secret put ADMIN_KEY)。
 *   - 普通用户只能登录;登录返回 token,后续同步请求带 X-Auth-Token。
 *   - 密码以 SHA-256(salt + 密码) 存储,不存明文。
 *   - 一个账号可同时持有多条 token(每台设备一条):在手机 B 上登录不会顶掉手机 A。
 *
 * 端点(全部 POST,JSON):
 *   /register  头 X-Admin-Key   body {username,password}          -> {ok:true}        仅管理员
 *   /login                      body {username,password}          -> {token,username}
 *   /logout    头 X-Auth-Token                                    -> {ok:true} 只注销本设备的 token
 *   /pull      头 X-Auth-Token                                    -> {folders,phrases}  仅本账号
 *   /push      头 X-Auth-Token  body {folders,phrases}  按名字写入/更新;
 *              另可带 body {del:{folders:[name],phrases:[{folder_name,description,content}]}} 按名字硬删除
 *              -> {ok:true,applied} 写入本账号
 *
 * 同步完全按「名字」,不使用 uuid:
 *   - 文件夹表主键 (owner, name)
 *   - 常用语表主键 (owner, folder_name, description, content)
 * 数据表均含 owner 列,不同账号互不可见。旧版按 uuid 建的表会在首次请求时自动迁移成新结构。
 */

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    try {
      await ensureTables(env.DB);
      if (request.method !== "POST") return json({ error: "method" }, 405);

      switch (url.pathname) {
        case "/register": return await handleRegister(env, request);
        case "/login":    return await handleLogin(env, request);
        case "/logout":   return await handleLogout(env, request);
        case "/pull":     return await withAuth(env, request, handlePull);
        case "/push":     return await withAuth(env, request, handlePush);
        default:          return json({ error: "not found" }, 404);
      }
    } catch (e) {
      return json({ error: String(e && e.message ? e.message : e) }, 500);
    }
  },
};

// ---------------------------------------------------------------- 表
async function ensureTables(db) {
  await migrateToNameKeys(db);
  await db.batch([
    db.prepare(
      "CREATE TABLE IF NOT EXISTS users (" +
        "username TEXT PRIMARY KEY, salt TEXT NOT NULL, pass_hash TEXT NOT NULL, " +
        "token TEXT, created_at INTEGER NOT NULL)"
    ),
    // 每台设备一条 token,互不顶替;users.token 只作旧版兼容(见 withAuth)
    db.prepare(
      "CREATE TABLE IF NOT EXISTS sessions (" +
        "token TEXT PRIMARY KEY, username TEXT NOT NULL, created_at INTEGER NOT NULL)"
    ),
    db.prepare(
      "CREATE TABLE IF NOT EXISTS phrase_folder (" +
        "owner TEXT NOT NULL, name TEXT NOT NULL, " +
        "sort_order INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, " +
        "PRIMARY KEY(owner, name))"
    ),
    db.prepare(
      "CREATE TABLE IF NOT EXISTS phrase (" +
        "owner TEXT NOT NULL, folder_name TEXT NOT NULL DEFAULT '', " +
        "description TEXT NOT NULL DEFAULT '', content TEXT NOT NULL, " +
        "last_used_at INTEGER NOT NULL DEFAULT 0, sort_order INTEGER NOT NULL DEFAULT 0, " +
        "updated_at INTEGER NOT NULL, " +
        "PRIMARY KEY(owner, folder_name, description, content))"
    ),
  ]);
}

/**
 * 旧版按 uuid 建表(phrase_folder 主键含 uuid,phrase 含 folder_uuid)。
 * 首次请求时自动迁移为按名字的结构:
 *   - phrase.folder_uuid 翻译成对应文件夹名(folder_name),找不到的归为空字符串(未分类);
 *   - 同名文件夹、同身份常用语用 INSERT OR IGNORE 去重。
 */
async function migrateToNameKeys(db) {
  const info = async (table) =>
    ((await db.prepare(`PRAGMA table_info(${table})`).all()).results) || [];
  const pfCols = await info("phrase_folder");
  const pCols = await info("phrase");
  if (!pfCols.length && !pCols.length) return; // 全新库,后面直接建新表
  const oldFolder = pfCols.some((c) => c.name === "uuid");
  const oldPhrase = pCols.some((c) => c.name === "folder_uuid");
  if (!oldFolder && !oldPhrase) return;        // 已是新结构

  const stmts = [];
  if (oldPhrase) {
    const hasDesc = pCols.some((c) => c.name === "description");
    const descExpr = hasDesc ? "COALESCE(p.description, '')" : "''";
    const join = oldFolder
      ? "FROM phrase p LEFT JOIN phrase_folder f ON p.folder_uuid = f.uuid"
      : "FROM phrase p";
    const folderExpr = oldFolder ? "COALESCE(f.name, '')" : "''";
    stmts.push(db.prepare(
      "CREATE TABLE phrase_new (" +
        "owner TEXT NOT NULL, folder_name TEXT NOT NULL DEFAULT '', " +
        "description TEXT NOT NULL DEFAULT '', content TEXT NOT NULL, " +
        "last_used_at INTEGER NOT NULL DEFAULT 0, sort_order INTEGER NOT NULL DEFAULT 0, " +
        "updated_at INTEGER NOT NULL, " +
        "PRIMARY KEY(owner, folder_name, description, content))"
    ));
    stmts.push(db.prepare(
      "INSERT OR IGNORE INTO phrase_new " +
        "(owner, folder_name, description, content, last_used_at, sort_order, updated_at) " +
        `SELECT p.owner, ${folderExpr}, ${descExpr}, p.content, ` +
        "p.last_used_at, p.sort_order, p.updated_at " + join
    ));
    stmts.push(db.prepare("DROP TABLE phrase"));
    stmts.push(db.prepare("ALTER TABLE phrase_new RENAME TO phrase"));
  }
  if (oldFolder) {
    stmts.push(db.prepare(
      "CREATE TABLE phrase_folder_new (" +
        "owner TEXT NOT NULL, name TEXT NOT NULL, " +
        "sort_order INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, " +
        "PRIMARY KEY(owner, name))"
    ));
    stmts.push(db.prepare(
      "INSERT OR IGNORE INTO phrase_folder_new (owner, name, sort_order, updated_at) " +
        "SELECT owner, name, sort_order, updated_at FROM phrase_folder ORDER BY updated_at"
    ));
    stmts.push(db.prepare("DROP TABLE phrase_folder"));
    stmts.push(db.prepare("ALTER TABLE phrase_folder_new RENAME TO phrase_folder"));
  }
  if (stmts.length) await db.batch(stmts);
}

// ---------------------------------------------------------------- 账号
async function handleRegister(env, request) {
  if (!env.ADMIN_KEY || request.headers.get("X-Admin-Key") !== env.ADMIN_KEY) {
    return json({ error: "仅管理员可注册" }, 403);
  }
  const { username, password } = await request.json();
  if (!username || !password) return json({ error: "用户名/密码不能为空" }, 400);

  const exists = await env.DB.prepare("SELECT username FROM users WHERE username = ?1")
    .bind(username).first();
  if (exists) return json({ error: "用户名已存在" }, 409);

  const salt = crypto.randomUUID();
  const hash = await sha256(salt + password);
  await env.DB.prepare(
    "INSERT INTO users (username, salt, pass_hash, token, created_at) VALUES (?1,?2,?3,NULL,?4)"
  ).bind(username, salt, hash, Date.now()).run();
  return json({ ok: true });
}

async function handleLogin(env, request) {
  const { username, password } = await request.json();
  if (!username || !password) return json({ error: "用户名/密码不能为空" }, 400);

  const u = await env.DB.prepare("SELECT salt, pass_hash FROM users WHERE username = ?1")
    .bind(username).first();
  if (!u) return json({ error: "用户名或密码错误" }, 401);
  const hash = await sha256(u.salt + password);
  if (hash !== u.pass_hash) return json({ error: "用户名或密码错误" }, 401);

  // 新发一条设备专用 token;不再覆盖 users.token,所以其他设备已持有的 token 继续有效。
  const token = crypto.randomUUID() + crypto.randomUUID();
  await env.DB.batch([
    env.DB.prepare(
      "INSERT INTO sessions (token, username, created_at) VALUES (?1,?2,?3)"
    ).bind(token, username, Date.now()),
    // 顺手清掉该账号长期不用的旧 token(正常用不到,防止表无限增长)
    env.DB.prepare("DELETE FROM sessions WHERE username = ?1 AND created_at < ?2")
      .bind(username, Date.now() - SESSION_TTL_MS),
  ]);
  return json({ token, username });
}

/** 注销当前设备这一条 token(其他设备不受影响)。 */
async function handleLogout(env, request) {
  const token = request.headers.get("X-Auth-Token");
  if (token) {
    await env.DB.batch([
      env.DB.prepare("DELETE FROM sessions WHERE token = ?1").bind(token),
      // 旧版把 token 存在 users 表里,一并清掉
      env.DB.prepare("UPDATE users SET token = NULL WHERE token = ?1").bind(token),
    ]);
  }
  return json({ ok: true });
}

/** 校验 X-Auth-Token,解析出 owner 后调用 handler(env, request, owner)。 */
async function withAuth(env, request, handler) {
  const token = request.headers.get("X-Auth-Token");
  if (!token) return json({ error: "未登录" }, 401);
  // 先查多设备的 sessions;查不到再回退到旧版的 users.token(老客户端还没重新登录时仍能用)
  let u = await env.DB.prepare("SELECT username FROM sessions WHERE token = ?1")
    .bind(token).first();
  if (!u) {
    u = await env.DB.prepare("SELECT username FROM users WHERE token = ?1")
      .bind(token).first();
  }
  if (!u) return json({ error: "登录已失效,请重新登录" }, 401);
  return await handler(env, request, u.username);
}

// ---------------------------------------------------------------- 同步
async function handlePull(env, _request, owner) {
  const folders = (await env.DB.prepare(
    "SELECT name, sort_order, updated_at FROM phrase_folder WHERE owner = ?1"
  ).bind(owner).all()).results || [];
  const phrases = (await env.DB.prepare(
    "SELECT folder_name, description, content, last_used_at, sort_order, updated_at " +
      "FROM phrase WHERE owner = ?1"
  ).bind(owner).all()).results || [];
  return json({ folders, phrases });
}

async function handlePush(env, request, owner) {
  const body = await request.json();
  const stmts = [];
  for (const r of body.folders || []) {
    if (!r || !r.name) continue;
    stmts.push(env.DB.prepare(
      "INSERT OR REPLACE INTO phrase_folder (owner, name, sort_order, updated_at) VALUES (?1,?2,?3,?4)"
    ).bind(owner, r.name, num(r.sort_order), num(r.updated_at)));
  }
  for (const r of body.phrases || []) {
    if (!r || typeof r.content !== "string") continue;
    stmts.push(env.DB.prepare(
      "INSERT OR REPLACE INTO phrase (owner, folder_name, description, content, last_used_at, sort_order, updated_at) VALUES (?1,?2,?3,?4,?5,?6,?7)"
    ).bind(owner, r.folder_name || "", r.description ?? "", r.content, num(r.last_used_at), num(r.sort_order), num(r.updated_at)));
  }
  // 删除:body.del.folders 为文件夹名数组;body.del.phrases 为 {folder_name,description,content} 数组
  const del = body.del || {};
  for (const name of del.folders || []) {
    stmts.push(env.DB.prepare(
      "DELETE FROM phrase_folder WHERE owner = ?1 AND name = ?2"
    ).bind(owner, name));
    // 删除文件夹时连带删掉其下常用语(与本地 deleteFolder 一致)
    stmts.push(env.DB.prepare(
      "DELETE FROM phrase WHERE owner = ?1 AND folder_name = ?2"
    ).bind(owner, name));
  }
  for (const p of del.phrases || []) {
    if (!p || typeof p.content !== "string") continue;
    stmts.push(env.DB.prepare(
      "DELETE FROM phrase WHERE owner = ?1 AND folder_name = ?2 AND description = ?3 AND content = ?4"
    ).bind(owner, p.folder_name || "", p.description ?? "", p.content));
  }
  if (stmts.length) await env.DB.batch(stmts);
  return json({ ok: true, applied: stmts.length });
}

// ---------------------------------------------------------------- 工具
/** 一条设备 token 的闲置保留时长:超过它在同一账号下次登录时被回收。 */
const SESSION_TTL_MS = 180 * 24 * 60 * 60 * 1000;

async function sha256(text) {
  const buf = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return [...new Uint8Array(buf)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

function num(v) { return v == null ? 0 : Number(v); }

function json(obj, status = 200) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: { "content-type": "application/json; charset=utf-8" },
  });
}
