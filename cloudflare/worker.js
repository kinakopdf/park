/**
 * パーク v2.7.0 用 Cloudflare Workers リレー（GAS 版と完全互換 API）
 *
 * セットアップ手順（初回のみ）:
 * 1. https://dash.cloudflare.com/ で無料アカウントを作成
 * 2. 左メニュー「ストレージとデータベース」→「Workers KV」で名前空間を作成（例: park-kv）
 * 3. 「コンピューティング」→「Workers と Pages」で Worker を作成（例: park）
 * 4. Worker の「設定」→「バインディング」で KV 名前空間バインディングを追加
 *    - 変数名: PARK_KV （この名前でないと動きません）
 *    - 名前空間: 手順2で作ったもの
 * 5. 「コードを編集」で、このファイルの内容をすべて貼り付けて「デプロイ」
 * 6. 表示される URL（https://park.<あなたのサブドメイン>.workers.dev）を
 *    スマホの「パーク」の Workers URL 欄と、Muse の CLI 設定に入力すれば完了です
 *
 * ※ 通信の中身はすべて ChaCha20 + HMAC-SHA256 でエンドツーエンド暗号化されるため、
 *    この Worker 側には暗号文しか通りません。
 *
 * 状態は KV の1キー（state:<chan>）にまとめて保持します。
 * Workers KV 無料枠（書込 1,000回/日）を守るため:
 * - 空の poll では書込をしません（在席 seen の書込は約100秒に1回まで間引き）
 * - 結果は取得されたら消し、期限切れ（300秒）も書込のついでに掃除します
 */

const VERSION = "2.7.0";
const RESULT_TTL_MS = 300 * 1000;
const SEEN_WRITE_THROTTLE_MS = 100 * 1000;
const ONLINE_THRESHOLD_SEC = 170;
const QUEUE_CAP = 20;

export default {
  async fetch(request, env) {
    try {
      const url = new URL(request.url);
      if (request.method === "GET") {
        const op = url.searchParams.get("op") || "";
        if (op === "health") {
          return jsonOut({ ok: true, service: "house-gas-relay", version: VERSION });
        }
        const chan = sanitizeKey(url.searchParams.get("chan"));
        if (!chan) return jsonOut({ ok: false, error: "missing chan" });
        if (!env.PARK_KV) return jsonOut({ ok: false, error: "KV binding PARK_KV is not configured" });
        if (op === "poll") return await handlePoll(env, chan, sanitizeTab(url.searchParams.get("tab")));
        if (op === "get_result") return await handleGetResult(env, chan, sanitizeKey(url.searchParams.get("id")));
        if (op === "status") return await handleStatus(env, chan);
        return jsonOut({ ok: false, error: "unknown op: " + op });
      }
      if (request.method === "POST") {
        const data = await request.json().catch(() => ({}));
        const op = String(data.op || "");
        const chan = sanitizeKey(data.chan);
        if (!chan) return jsonOut({ ok: false, error: "missing chan" });
        if (!env.PARK_KV) return jsonOut({ ok: false, error: "KV binding PARK_KV is not configured" });
        if (op === "cmd") return await handleCmd(env, chan, data);
        if (op === "result") return await handleResult(env, chan, data);
        return jsonOut({ ok: false, error: "unknown op: " + op });
      }
      return jsonOut({ ok: false, error: "method not allowed" });
    } catch (err) {
      return jsonOut({ ok: false, error: String(err) });
    }
  },
};

function stateKey(chan) {
  return "state:" + chan;
}

function emptyState() {
  return { q: { "1": [], "2": [], "3": [] }, res: {}, seen: {} };
}

async function loadState(env, chan) {
  const raw = await env.PARK_KV.get(stateKey(chan));
  if (!raw) return emptyState();
  try {
    const st = JSON.parse(raw);
    if (!st.q) st.q = { "1": [], "2": [], "3": [] };
    if (!st.res) st.res = {};
    if (!st.seen) st.seen = {};
    return st;
  } catch (e) {
    return emptyState();
  }
}

async function saveState(env, chan, st) {
  await env.PARK_KV.put(stateKey(chan), JSON.stringify(st));
}

/** Removes expired results. Returns true if anything changed. */
function pruneResults(st, now) {
  let changed = false;
  for (const id of Object.keys(st.res)) {
    if (!st.res[id] || st.res[id].exp <= now) {
      delete st.res[id];
      changed = true;
    }
  }
  return changed;
}

async function handlePoll(env, chan, tab) {
  const st = await loadState(env, chan);
  const now = Date.now();
  let dirty = pruneResults(st, now);
  const lastSeen = st.seen[String(tab)] || 0;
  if (now - lastSeen >= SEEN_WRITE_THROTTLE_MS) {
    st.seen[String(tab)] = now;
    dirty = true;
  }
  const queue = st.q[String(tab)] || [];
  let item = null;
  if (queue.length > 0) {
    item = queue.shift();
    st.q[String(tab)] = queue;
    dirty = true;
  }
  if (dirty) await saveState(env, chan, st);
  if (!item) return jsonOut({ ok: true, hasCommand: false });
  return jsonOut({ ok: true, hasCommand: true, id: item.id, enc: item.enc });
}

async function handleGetResult(env, chan, id) {
  if (!id) return jsonOut({ ok: false, error: "missing id" });
  const st = await loadState(env, chan);
  const now = Date.now();
  const entry = st.res[id];
  if (!entry) return jsonOut({ ok: true, ready: false });
  delete st.res[id];
  pruneResults(st, now);
  await saveState(env, chan, st);
  if (entry.exp <= now) return jsonOut({ ok: true, ready: false });
  return jsonOut({ ok: true, ready: true, enc: entry.enc });
}

async function handleStatus(env, chan) {
  const st = await loadState(env, chan);
  const now = Date.now();
  const tabs = {};
  for (let t = 1; t <= 3; t++) {
    const raw = st.seen[String(t)];
    if (raw) {
      const ago = Math.round(((now - Number(raw)) / 1000) * 10) / 10;
      tabs[String(t)] = { online: ago < ONLINE_THRESHOLD_SEC, lastSeenSecAgo: ago };
    } else {
      tabs[String(t)] = { online: false, lastSeenSecAgo: null };
    }
  }
  return jsonOut({ ok: true, tabs: tabs });
}

async function handleCmd(env, chan, data) {
  const tab = sanitizeTab(data.tab);
  const id = sanitizeKey(data.id);
  const enc = String(data.enc || "");
  if (!id || !enc) return jsonOut({ ok: false, error: "missing id or enc" });
  const st = await loadState(env, chan);
  const now = Date.now();
  pruneResults(st, now);
  const queue = st.q[String(tab)] || [];
  if (queue.length > QUEUE_CAP) queue.splice(0, queue.length - QUEUE_CAP);
  queue.push({ id: id, enc: enc });
  st.q[String(tab)] = queue;
  await saveState(env, chan, st);
  return jsonOut({ ok: true, id: id });
}

async function handleResult(env, chan, data) {
  const rTab = sanitizeTab(data.tab);
  const rId = sanitizeKey(data.id);
  const rEnc = String(data.enc || "");
  if (!rId || !rEnc) return jsonOut({ ok: false, error: "missing id or enc" });
  const st = await loadState(env, chan);
  const now = Date.now();
  st.seen[String(rTab)] = now;
  st.res[rId] = { enc: rEnc, exp: now + RESULT_TTL_MS };
  pruneResults(st, now);
  await saveState(env, chan, st);
  return jsonOut({ ok: true });
}

function sanitizeKey(s) {
  if (!s) return "";
  return String(s).replace(/[^A-Za-z0-9_-]/g, "").slice(0, 64);
}

function sanitizeTab(t) {
  const n = Number(t);
  return n === 2 || n === 3 ? n : 1;
}

function jsonOut(obj) {
  return new Response(JSON.stringify(obj), {
    headers: { "Content-Type": "application/json" },
  });
}
