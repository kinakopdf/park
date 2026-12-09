/**
 * パーク用 Cloudflare Workers リレー（KV 版・旧版、Worker 2.7.1）
 *
 * 現在の標準は Durable Objects 版（worker.js）です。こちらは KV で
 * 運用したい場合の予備として同梱しています。API は完全に同じです。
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
 * 状態は役割ごとに KV の別キーへ分けて保持します（Worker 2.7.1〜）:
 * - q:<chan>:<tab>    命令の行列（書く人: CLI の送信とスマホの取り出し）
 * - res:<chan>:<id>   結果（書く人: スマホだけ。CLI が取得して消す）
 * - seen:<chan>:<tab> 在席の最終確認（書く人: スマホだけ）
 * 1キーに全部をまとめると、読み直して丸ごと書き戻す際に別の書込を
 * 上書きして消してしまう事故が起きるため、この形にしています。
 * Workers KV 無料枠（書込 1,000回/日）を守るため:
 * - 空の poll では書込をしません（在席 seen の書込は約300秒に1回まで間引き）
 * - 結果は KV の有効期限（300秒）で自動的に消えます
 */

const VERSION = "2.7.1";
const RESULT_TTL_MS = 300 * 1000;
const RESULT_TTL_SEC = 300;
const SEEN_WRITE_THROTTLE_MS = 300 * 1000;
const ONLINE_THRESHOLD_SEC = 360;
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

function queueKey(chan, tab) {
  return "q:" + chan + ":" + tab;
}

function resultKey(chan, id) {
  return "res:" + chan + ":" + id;
}

function seenKey(chan, tab) {
  return "seen:" + chan + ":" + tab;
}

async function loadQueue(env, chan, tab) {
  const raw = await env.PARK_KV.get(queueKey(chan, tab));
  if (!raw) return [];
  try {
    const q = JSON.parse(raw);
    return Array.isArray(q) ? q : [];
  } catch (e) {
    return [];
  }
}

/** Drops expired queue items in place. Returns true if anything changed. */
function pruneQueue(queue, now) {
  let changed = false;
  for (let i = queue.length - 1; i >= 0; i--) {
    if (!queue[i] || !queue[i].ts || now - queue[i].ts > RESULT_TTL_MS) {
      queue.splice(i, 1);
      changed = true;
    }
  }
  return changed;
}

async function touchSeen(env, chan, tab, now, force) {
  const key = seenKey(chan, tab);
  if (!force) {
    const last = Number((await env.PARK_KV.get(key)) || 0);
    if (now - last < SEEN_WRITE_THROTTLE_MS) return;
  }
  await env.PARK_KV.put(key, String(now));
}

async function handlePoll(env, chan, tab) {
  const now = Date.now();
  await touchSeen(env, chan, tab, now, false);
  const queue = await loadQueue(env, chan, tab);
  const pruned = pruneQueue(queue, now);
  let item = null;
  if (queue.length > 0) {
    item = queue.shift();
  }
  if (item || pruned) {
    await env.PARK_KV.put(queueKey(chan, tab), JSON.stringify(queue));
  }
  if (!item) return jsonOut({ ok: true, hasCommand: false });
  return jsonOut({ ok: true, hasCommand: true, id: item.id, enc: item.enc });
}

async function handleGetResult(env, chan, id) {
  if (!id) return jsonOut({ ok: false, error: "missing id" });
  const key = resultKey(chan, id);
  const raw = await env.PARK_KV.get(key);
  if (!raw) return jsonOut({ ok: true, ready: false });
  // No delete on read: the key expires on its own (expirationTtl 300s) and
  // command ids are single-use. Keeping it also lets a retried fetch pick
  // up a result whose first delivery was cut off mid-response.
  try {
    const entry = JSON.parse(raw);
    if (!entry || entry.exp <= Date.now()) return jsonOut({ ok: true, ready: false });
    return jsonOut({ ok: true, ready: true, enc: entry.enc });
  } catch (e) {
    return jsonOut({ ok: true, ready: false });
  }
}

async function handleStatus(env, chan) {
  const now = Date.now();
  const tabs = {};
  for (let t = 1; t <= 3; t++) {
    const raw = await env.PARK_KV.get(seenKey(chan, t));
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
  const now = Date.now();
  const queue = await loadQueue(env, chan, tab);
  pruneQueue(queue, now);
  if (queue.length >= QUEUE_CAP) queue.splice(0, queue.length - QUEUE_CAP + 1);
  queue.push({ id: id, enc: enc, ts: now });
  await env.PARK_KV.put(queueKey(chan, tab), JSON.stringify(queue));
  return jsonOut({ ok: true, id: id });
}

async function handleResult(env, chan, data) {
  const rTab = sanitizeTab(data.tab);
  const rId = sanitizeKey(data.id);
  const rEnc = String(data.enc || "");
  if (!rId || !rEnc) return jsonOut({ ok: false, error: "missing id or enc" });
  const now = Date.now();
  const entry = { enc: rEnc, exp: now + RESULT_TTL_MS };
  await env.PARK_KV.put(resultKey(chan, rId), JSON.stringify(entry), {
    expirationTtl: RESULT_TTL_SEC,
  });
  await touchSeen(env, chan, rTab, now, false);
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
