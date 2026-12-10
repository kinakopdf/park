/**
 * パーク用 Cloudflare Workers リレー（Durable Objects 版、Worker 2.8.0）
 *
 * GAS 版・KV 版（Worker 2.7.1）と完全互換の API を保ちながら、状態の置き場を
 * Workers KV から Durable Objects に移したもの。
 *
 * 移した理由: Workers KV は結果整合性で、書いた結果が別の地点から見えるまで
 * 最大60秒ほどかかることがある（公式仕様）。Durable Objects は部屋
 * （合言葉から決まる chan）ごとに1つの担当オブジェクトが全リクエストを
 * 順番に処理するため、自分の書いたものを即座に読み直せる（強整合）。
 * 実測でも命令の往復が数十秒→数秒に縮んだ。
 *
 * セットアップ手順（初回のみ）:
 * 1. https://dash.cloudflare.com/ で無料アカウントを作成
 * 2. 「コンピューティング」→「Workers と Pages」で Worker を作成
 * 3. 「コードを編集」で、このファイルの内容をすべて貼り付けて「デプロイ」
 * 4. Worker の「設定」→「バインディング」→「追加」→「Durable Objects」で:
 *    - 変数名: PARK_ROOM （この名前でないと動きません）
 *    - クラス: この Worker 自身が公開する ParkRoom
 *    を選んで保存（KV 版と違い、名前空間の事前作成は要りません）
 *    ※ うまくいかない場合は、Muse に頼んで cf コマンドでデプロイする
 *      方法もあります（BUILD_WITH_MUSE.md 参照。作者環境ではこちらで検証済み）
 * 5. 表示される URL（https://<名前>.<あなたのサブドメイン>.workers.dev）を
 *    スマホの「パーク」の Workers URL 欄と、Muse の CLI 設定に入力すれば完了です
 *
 * ※ 通信の中身はすべて ChaCha20 + HMAC-SHA256 でエンドツーエンド暗号化されるため、
 *    この Worker 側には暗号文しか通りません。
 * ※ KV で運用したい場合は worker-kv.js（旧版）も同梱しています。
 *
 * 状態は部屋オブジェクトの中に保持する:
 * - queues: タブごとの命令の行列（メモリ＋ストレージへ保存）
 * - res:<id>: 結果（ストレージ。300秒で期限切れ、読むときに掃除）
 * - seen: タブごとの最終確認（メモリが正。ストレージへは約300秒に1回保存）
 *
 * 無料枠メモ（Durable Objects、SQLite バックエンド）:
 * - リクエスト 100,000回/日、実行時間 13,000 GB-秒/日、書込 100,000行/日
 * - 空の poll ではストレージへ書かない（節約方針は KV 版と同じ）
 */

const VERSION = "2.8.0-do";
const RESULT_TTL_MS = 300 * 1000;
const SEEN_WRITE_THROTTLE_MS = 300 * 1000;
const ONLINE_THRESHOLD_SEC = 360;
const QUEUE_CAP = 20;

export default {
  async fetch(request, env) {
    try {
      const url = new URL(request.url);
      if (request.method === "GET" && url.searchParams.get("op") === "health") {
        return jsonOut({ ok: true, service: "house-gas-relay", version: VERSION });
      }
      if (!env.PARK_ROOM) {
        return jsonOut({ ok: false, error: "DO binding PARK_ROOM is not configured" });
      }
      let chan = "";
      if (request.method === "GET") {
        chan = sanitizeKey(url.searchParams.get("chan"));
      } else if (request.method === "POST") {
        // chan is needed to pick the room; peek at the body without consuming
        // the original request (clone so the DO still receives the body).
        const peek = await request.clone().json().catch(() => ({}));
        chan = sanitizeKey(peek.chan);
      } else {
        return jsonOut({ ok: false, error: "method not allowed" });
      }
      if (!chan) return jsonOut({ ok: false, error: "missing chan" });
      const stub = env.PARK_ROOM.get(env.PARK_ROOM.idFromName(chan));
      return await stub.fetch(request);
    } catch (err) {
      return jsonOut({ ok: false, error: String(err) });
    }
  },
};

export class ParkRoom {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.queues = null; // { "1": [...], "2": [...], "3": [...] }
    this.seen = null; // { "1": ms, ... }
    this.seenPersisted = {}; // tab -> ms last written to storage
    this.initPromise = null;
  }

  async ensureInit() {
    if (this.queues !== null) return;
    if (!this.initPromise) {
      this.initPromise = (async () => {
        const q = await this.ctx.storage.get("queues");
        const s = await this.ctx.storage.get("seen");
        this.queues = q && typeof q === "object" ? q : {};
        this.seen = s && typeof s === "object" ? s : {};
        this.seenPersisted = { ...this.seen };
      })().catch((e) => {
        // A failed first load must not poison every later request:
        // forget the failed promise so the next request retries.
        this.initPromise = null;
        throw e;
      });
    }
    await this.initPromise;
  }

  async fetch(request) {
    try {
      await this.ensureInit();
      const url = new URL(request.url);
      if (request.method === "GET") {
        const op = url.searchParams.get("op") || "";
        if (op === "poll") return await this.handlePoll(sanitizeTab(url.searchParams.get("tab")));
        if (op === "get_result") return await this.handleGetResult(sanitizeKey(url.searchParams.get("id")));
        if (op === "status") return this.handleStatus();
        return jsonOut({ ok: false, error: "unknown op: " + op });
      }
      if (request.method === "POST") {
        const data = await request.json().catch(() => ({}));
        const op = String(data.op || "");
        if (op === "cmd") return await this.handleCmd(data);
        if (op === "result") return await this.handleResult(data);
        return jsonOut({ ok: false, error: "unknown op: " + op });
      }
      return jsonOut({ ok: false, error: "method not allowed" });
    } catch (err) {
      return jsonOut({ ok: false, error: String(err) });
    }
  }

  queueFor(tab) {
    const k = String(tab);
    if (!Array.isArray(this.queues[k])) this.queues[k] = [];
    return this.queues[k];
  }

  pruneQueue(queue, now) {
    let changed = false;
    for (let i = queue.length - 1; i >= 0; i--) {
      if (!queue[i] || !queue[i].ts || now - queue[i].ts > RESULT_TTL_MS) {
        queue.splice(i, 1);
        changed = true;
      }
    }
    return changed;
  }

  async persistQueues() {
    await this.ctx.storage.put("queues", this.queues);
  }

  async touchSeen(tab, now, force) {
    this.seen[String(tab)] = now;
    const last = this.seenPersisted[String(tab)] || 0;
    if (force || now - last >= SEEN_WRITE_THROTTLE_MS) {
      this.seenPersisted[String(tab)] = now;
      await this.ctx.storage.put("seen", this.seen);
    }
  }

  async handlePoll(tab) {
    const now = Date.now();
    await this.touchSeen(tab, now, false);
    const queue = this.queueFor(tab);
    const pruned = this.pruneQueue(queue, now);
    let item = null;
    if (queue.length > 0) item = queue.shift();
    if (item || pruned) await this.persistQueues();
    if (!item) return jsonOut({ ok: true, hasCommand: false });
    return jsonOut({ ok: true, hasCommand: true, id: item.id, enc: item.enc });
  }

  async handleGetResult(id) {
    if (!id) return jsonOut({ ok: false, error: "missing id" });
    const key = "res:" + id;
    const entry = await this.ctx.storage.get(key);
    if (!entry) return jsonOut({ ok: true, ready: false });
    if (!entry.exp || entry.exp <= Date.now()) {
      await this.ctx.storage.delete(key);
      return jsonOut({ ok: true, ready: false });
    }
    return jsonOut({ ok: true, ready: true, enc: entry.enc });
  }

  handleStatus() {
    const now = Date.now();
    const tabs = {};
    for (let t = 1; t <= 3; t++) {
      const raw = this.seen[String(t)];
      if (raw) {
        const ago = Math.round(((now - Number(raw)) / 1000) * 10) / 10;
        tabs[String(t)] = { online: ago < ONLINE_THRESHOLD_SEC, lastSeenSecAgo: ago };
      } else {
        tabs[String(t)] = { online: false, lastSeenSecAgo: null };
      }
    }
    return jsonOut({ ok: true, tabs: tabs });
  }

  async handleCmd(data) {
    const tab = sanitizeTab(data.tab);
    const id = sanitizeKey(data.id);
    const enc = String(data.enc || "");
    if (!id || !enc) return jsonOut({ ok: false, error: "missing id or enc" });
    const now = Date.now();
    const queue = this.queueFor(tab);
    this.pruneQueue(queue, now);
    if (queue.length >= QUEUE_CAP) queue.splice(0, queue.length - QUEUE_CAP + 1);
    queue.push({ id: id, enc: enc, ts: now });
    await this.persistQueues();
    return jsonOut({ ok: true, id: id });
  }

  async handleResult(data) {
    const rTab = sanitizeTab(data.tab);
    const rId = sanitizeKey(data.id);
    const rEnc = String(data.enc || "");
    if (!rId || !rEnc) return jsonOut({ ok: false, error: "missing id or enc" });
    const now = Date.now();
    await this.ctx.storage.put("res:" + rId, { enc: rEnc, exp: now + RESULT_TTL_MS });
    // Opportunistic sweep of expired results (few keys at this scale).
    const all = await this.ctx.storage.list({ prefix: "res:" });
    for (const [k, v] of all) {
      if (v && v.exp && v.exp <= now) await this.ctx.storage.delete(k);
    }
    await this.touchSeen(rTab, now, false);
    return jsonOut({ ok: true });
  }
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
