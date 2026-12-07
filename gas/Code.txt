/**
 * ハウス (House) v2.4.1 専用 Google Apps Script リレー（サーバー契約不要・無料）
 *
 * セットアップ手順（初回のみ・約2分）:
 * 1. https://script.google.com/ を開き「新しいプロジェクト」を作成
 * 2. デフォルトのコードを消して、このファイルの内容をすべて貼り付けて保存
 * 3. 右上の「デプロイ」→「新しいデプロイ」→ 種類の選択で「ウェブアプリ」を選択
 *    - 次のユーザーとして実行: 自分
 *    - アクセスできるユーザー: 全員
 * 4.「デプロイ」を押し、表示されたウェブアプリ URL (https://script.google.com/macros/s/.../exec) をコピー
 * 5. その URL と「合言葉」をスマホの「ハウス」と Muse に設定すれば完了です
 *
 * ※ 通信の中身はすべて ChaCha20 + HMAC-SHA256 でエンドツーエンド暗号化されるため、
 *    このスクリプト側には暗号文しか通りません。
 */

var CACHE_TTL_SEC = 300; // 5分で自動消滅

function doGet(e) {
  try {
    var p = (e && e.parameter) ? e.parameter : {};
    var op = String(p.op || "");
    var chan = sanitizeKey(p.chan);

    if (op === "health") {
      return jsonOut({ ok: true, service: "house-gas-relay", version: "2.4.1" });
    }
    if (!chan) {
      return jsonOut({ ok: false, error: "missing chan" });
    }

    var cache = CacheService.getScriptCache();

    if (op === "poll") {
      var tab = sanitizeTab(p.tab);
      cache.put("seen:" + chan + ":t" + tab, String(Date.now()), CACHE_TTL_SEC);
      var item = popCommand(cache, chan, tab);
      if (!item) {
        return jsonOut({ ok: true, hasCommand: false });
      }
      return jsonOut({ ok: true, hasCommand: true, id: item.id, enc: item.enc });
    }

    if (op === "get_result") {
      var id = sanitizeKey(p.id);
      if (!id) return jsonOut({ ok: false, error: "missing id" });
      var key = "res:" + chan + ":" + id;
      var enc = cache.get(key);
      if (!enc) {
        return jsonOut({ ok: true, ready: false });
      }
      cache.remove(key);
      return jsonOut({ ok: true, ready: true, enc: enc });
    }

    if (op === "status") {
      var now = Date.now();
      var tabs = {};
      for (var t = 1; t <= 3; t++) {
        var raw = cache.get("seen:" + chan + ":t" + t);
        if (raw) {
          var ago = Math.round(((now - Number(raw)) / 1000) * 10) / 10;
          tabs[String(t)] = { online: ago < 30, lastSeenSecAgo: ago };
        } else {
          tabs[String(t)] = { online: false, lastSeenSecAgo: null };
        }
      }
      return jsonOut({ ok: true, tabs: tabs });
    }

    return jsonOut({ ok: false, error: "unknown op: " + op });
  } catch (err) {
    return jsonOut({ ok: false, error: String(err) });
  }
}

function doPost(e) {
  try {
    var bodyText = (e && e.postData && e.postData.contents) ? e.postData.contents : "{}";
    var data = JSON.parse(bodyText);
    var op = String(data.op || "");
    var chan = sanitizeKey(data.chan);
    if (!chan) {
      return jsonOut({ ok: false, error: "missing chan" });
    }

    var cache = CacheService.getScriptCache();

    if (op === "cmd") {
      var tab = sanitizeTab(data.tab);
      var id = sanitizeKey(data.id);
      var enc = String(data.enc || "");
      if (!id || !enc) return jsonOut({ ok: false, error: "missing id or enc" });
      pushCommand(cache, chan, tab, { id: id, enc: enc });
      return jsonOut({ ok: true, id: id });
    }

    if (op === "result") {
      var rTab = sanitizeTab(data.tab);
      var rId = sanitizeKey(data.id);
      var rEnc = String(data.enc || "");
      if (!rId || !rEnc) return jsonOut({ ok: false, error: "missing id or enc" });
      cache.put("seen:" + chan + ":t" + rTab, String(Date.now()), CACHE_TTL_SEC);
      cache.put("res:" + chan + ":" + rId, rEnc, CACHE_TTL_SEC);
      return jsonOut({ ok: true });
    }

    return jsonOut({ ok: false, error: "unknown op: " + op });
  } catch (err) {
    return jsonOut({ ok: false, error: String(err) });
  }
}

function pushCommand(cache, chan, tab, item) {
  var lock = LockService.getScriptLock();
  lock.waitLock(5000);
  try {
    var qKey = "cmd:" + chan + ":t" + tab;
    var raw = cache.get(qKey);
    var list = raw ? JSON.parse(raw) : [];
    if (list.length > 20) list = list.slice(list.length - 20);
    list.push(item);
    cache.put(qKey, JSON.stringify(list), CACHE_TTL_SEC);
  } finally {
    lock.releaseLock();
  }
}

function popCommand(cache, chan, tab) {
  var lock = LockService.getScriptLock();
  lock.waitLock(5000);
  try {
    var qKey = "cmd:" + chan + ":t" + tab;
    var raw = cache.get(qKey);
    if (!raw) return null;
    var list = JSON.parse(raw);
    if (!list || list.length === 0) return null;
    var first = list.shift();
    if (list.length === 0) {
      cache.remove(qKey);
    } else {
      cache.put(qKey, JSON.stringify(list), CACHE_TTL_SEC);
    }
    return first;
  } finally {
    lock.releaseLock();
  }
}

function sanitizeKey(s) {
  if (!s) return "";
  return String(s).replace(/[^A-Za-z0-9_-]/g, "").slice(0, 64);
}

function sanitizeTab(t) {
  var n = Number(t);
  return (n === 2 || n === 3) ? n : 1;
}

function jsonOut(obj) {
  return ContentService
    .createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}
