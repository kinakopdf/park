package jp.kinako.house;

import android.os.Handler;
import android.os.Looper;
import android.webkit.ValueCallback;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Executes structured browser automation commands on a tab's In-App Browser WebView
 * (open, read, click_index, click_selector, type_index, scroll, back, forward, reload, wait, eval).
 *
 * Designed to work both when the screen is ON and when the screen is OFF inside
 * BaseKeepAliveService. Includes a built-in safety guard for destructive/purchase actions.
 */
public final class BrowserAutomationEngine {

    private static final long JS_TIMEOUT_MS = 12_000L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private BrowserAutomationEngine() {}

    public static JSONObject execute(TabWebViewHolder holder, BridgeConfig cfg, JSONObject cmd) {
        String action = cmd.optString("action", "").trim();
        try {
            if ("ping".equals(action)) {
                return handlePing(holder);
            }
            WebView wv = holder.getBrowserWebView();
            if (wv == null) {
                return err("browserWebView が初期化されていません");
            }
            switch (action) {
                case "open":
                    return handleOpen(holder, wv, cmd);
                case "read":
                    return handleRead(wv, cmd);
                case "click_index":
                    return handleClick(wv, cmd, true);
                case "click_selector":
                    return handleClick(wv, cmd, false);
                case "type_index":
                    return handleType(wv, cmd, true);
                case "type_selector":
                    return handleType(wv, cmd, false);
                case "scroll":
                    return handleScroll(wv, cmd);
                case "back":
                    return handleNav(wv, "back");
                case "forward":
                    return handleNav(wv, "forward");
                case "reload":
                    return handleNav(wv, "reload");
                case "wait":
                    return handleWait(wv, cmd);
                case "eval":
                    return handleEval(wv, cfg, cmd);
                default:
                    return err("未対応の action です: " + action);
            }
        } catch (Exception e) {
            return err("実行例外: " + e.getMessage());
        }
    }

    private static JSONObject handlePing(final TabWebViewHolder holder) throws Exception {
        final AtomicReference<JSONObject> out = new AtomicReference<>();
        runOnMainSync(new Runnable() {
            @Override
            public void run() {
                try {
                    WebView wv = holder.getBrowserWebView();
                    JSONObject o = new JSONObject();
                    o.put("ok", true);
                    o.put("tab", holder.getTabIndex());
                    o.put("keepAlive", holder.isKeepAliveEnabled());
                    o.put("url", wv != null && wv.getUrl() != null ? wv.getUrl() : "");
                    o.put("title", wv != null && wv.getTitle() != null ? wv.getTitle() : "");
                    out.set(o);
                } catch (Exception ignored) {
                }
            }
        });
        return out.get() != null ? out.get() : err("ping failed");
    }

    private static JSONObject handleOpen(final TabWebViewHolder holder, final WebView wv, JSONObject cmd)
            throws Exception {
        final String url = cmd.optString("url", "").trim();
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return err("http:// または https:// の URL のみ開けます");
        }
        long waitMs = Math.max(500L, Math.min(10_000L, cmd.optLong("waitMs", 2500L)));
        runOnMainSync(new Runnable() {
            @Override
            public void run() {
                holder.keepWebViewsRunning();
                wv.loadUrl(url);
            }
        });
        Thread.sleep(waitMs);
        return getUrlAndTitle(wv);
    }

    private static JSONObject handleRead(WebView wv, JSONObject cmd) throws Exception {
        int maxChars = Math.max(500, Math.min(30_000, cmd.optInt("maxChars", 8000)));
        String js = "(function(){"
                + "var maxChars=" + maxChars + ";"
                + "var text=(document.body && document.body.innerText) ? document.body.innerText.trim() : '';"
                + "if(text.length>maxChars) text=text.slice(0,maxChars)+'\\n...(truncated)';"
                + "var nodes=document.querySelectorAll('a,button,input,textarea,select,[role=button],[role=link]');"
                + "var els=[];"
                + "var idx=0;"
                + "for(var i=0;i<nodes.length && idx<80;i++){"
                + "  var el=nodes[i];"
                + "  var style=window.getComputedStyle(el);"
                + "  if(style && (style.display==='none'||style.visibility==='hidden')) continue;"
                + "  el.setAttribute('data-house-idx', String(idx));"
                + "  var lbl=(el.innerText||el.value||el.getAttribute('aria-label')||el.getAttribute('placeholder')||'').trim().replace(/\\s+/g,' ');"
                + "  if(lbl.length>80) lbl=lbl.slice(0,80);"
                + "  els.push({index:idx, tag:el.tagName.toLowerCase(), type:el.type||'', text:lbl, href:el.href||''});"
                + "  idx++;"
                + "}"
                + "return JSON.stringify({ok:true, url:location.href, title:document.title||'', text:text, elements:els});"
                + "})()";
        return evalJsonObject(wv, js);
    }

    private static JSONObject handleClick(WebView wv, JSONObject cmd, boolean byIndex) throws Exception {
        boolean confirm = cmd.optBoolean("confirm", false);
        String selector = byIndex
                ? "[data-house-idx=\"" + cmd.optInt("index", -1) + "\"]"
                : cmd.optString("selector", "");
        if (selector.isEmpty()) {
            return err("index または selector が必要です");
        }
        String js = "(function(){"
                + "var sel=" + JSONObject.quote(selector) + ";"
                + "var confirm=" + (confirm ? "true" : "false") + ";"
                + "var el=document.querySelector(sel);"
                + "if(!el) return JSON.stringify({ok:false, error:'要素が見つかりません: '+sel});"
                + "var lbl=(el.innerText||el.value||el.getAttribute('aria-label')||'').trim();"
                + "var danger=/(購入|注文確定|決済|支払|送信|削除|退会|解約|purchase|checkout|place order|buy now|delete account)/i;"
                + "if(!confirm && danger.test(lbl)){"
                + "  return JSON.stringify({ok:false, needsConfirmation:true, elementText:lbl, "
                + "    error:'危険操作ガードにより停止しました。実行するには --confirm (confirm=true) を指定してください'});"
                + "}"
                + "if(el.scrollIntoView) el.scrollIntoView({block:'center'});"
                + "el.click();"
                + "return JSON.stringify({ok:true, clickedText:lbl, url:location.href});"
                + "})()";
        JSONObject res = evalJsonObject(wv, js);
        if (res.optBoolean("ok", false)) {
            long waitMs = Math.max(0L, Math.min(8_000L, cmd.optLong("waitMs", 1000L)));
            if (waitMs > 0) Thread.sleep(waitMs);
            JSONObject latest = getUrlAndTitle(wv);
            res.put("url", latest.optString("url", res.optString("url", "")));
            res.put("title", latest.optString("title", ""));
        }
        return res;
    }

    private static JSONObject handleType(WebView wv, JSONObject cmd, boolean byIndex) throws Exception {
        String selector = byIndex
                ? "[data-house-idx=\"" + cmd.optInt("index", -1) + "\"]"
                : cmd.optString("selector", "");
        String text = cmd.optString("text", "");
        boolean submit = cmd.optBoolean("submit", false);
        boolean confirm = cmd.optBoolean("confirm", false);
        if (selector.isEmpty()) {
            return err("index または selector が必要です");
        }
        String js = "(function(){"
                + "var sel=" + JSONObject.quote(selector) + ";"
                + "var val=" + JSONObject.quote(text) + ";"
                + "var doSubmit=" + (submit ? "true" : "false") + ";"
                + "var confirm=" + (confirm ? "true" : "false") + ";"
                + "var el=document.querySelector(sel);"
                + "if(!el) return JSON.stringify({ok:false, error:'入力要素が見つかりません: '+sel});"
                + "if(el.scrollIntoView) el.scrollIntoView({block:'center'});"
                + "el.focus();"
                + "var proto=el.tagName==='TEXTAREA'?window.HTMLTextAreaElement.prototype:window.HTMLInputElement.prototype;"
                + "var desc=Object.getOwnPropertyDescriptor(proto,'value');"
                + "if(desc && desc.set){ desc.set.call(el, val); } else { el.value=val; }"
                + "el.dispatchEvent(new Event('input',{bubbles:true}));"
                + "el.dispatchEvent(new Event('change',{bubbles:true}));"
                + "if(doSubmit){"
                + "  if(!confirm){ return JSON.stringify({ok:false, needsConfirmation:true, error:'フォーム送信には confirm=true が必要です'}); }"
                + "  if(el.form){ el.form.submit(); } else { el.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',keyCode:13,bubbles:true})); }"
                + "}"
                + "return JSON.stringify({ok:true, url:location.href});"
                + "})()";
        return evalJsonObject(wv, js);
    }

    private static JSONObject handleScroll(WebView wv, JSONObject cmd) throws Exception {
        int dy = cmd.optInt("dy", 600);
        String js = "(function(){ window.scrollBy(0," + dy + "); "
                + "return JSON.stringify({ok:true, scrollY:window.scrollY, url:location.href}); })()";
        return evalJsonObject(wv, js);
    }

    private static JSONObject handleNav(final WebView wv, final String dir) throws Exception {
        final AtomicReference<Boolean> acted = new AtomicReference<>(false);
        runOnMainSync(new Runnable() {
            @Override
            public void run() {
                if ("back".equals(dir) && wv.canGoBack()) {
                    wv.goBack();
                    acted.set(true);
                } else if ("forward".equals(dir) && wv.canGoForward()) {
                    wv.goForward();
                    acted.set(true);
                } else if ("reload".equals(dir)) {
                    wv.reload();
                    acted.set(true);
                }
            }
        });
        Thread.sleep(1000L);
        JSONObject res = getUrlAndTitle(wv);
        res.put("acted", acted.get());
        return res;
    }

    private static JSONObject handleWait(WebView wv, JSONObject cmd) throws Exception {
        long ms = Math.max(100L, Math.min(10_000L, cmd.optLong("ms", 2000L)));
        Thread.sleep(ms);
        return getUrlAndTitle(wv);
    }

    private static JSONObject handleEval(WebView wv, BridgeConfig cfg, JSONObject cmd) throws Exception {
        if (!cfg.allowEval) {
            return err("eval は安全のため無効です（ハウス側のブリッジ設定で許可できます）");
        }
        String script = cmd.optString("js", "");
        if (script.trim().isEmpty()) {
            return err("js パラメータが空です");
        }
        String raw = evalRawJs(wv, script);
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("rawResult", raw != null ? raw : "null");
        return res;
    }

    private static JSONObject getUrlAndTitle(final WebView wv) throws Exception {
        final AtomicReference<JSONObject> out = new AtomicReference<>();
        runOnMainSync(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject o = new JSONObject();
                    o.put("ok", true);
                    o.put("url", wv.getUrl() != null ? wv.getUrl() : "");
                    o.put("title", wv.getTitle() != null ? wv.getTitle() : "");
                    out.set(o);
                } catch (Exception ignored) {
                }
            }
        });
        return out.get() != null ? out.get() : err("状態取得に失敗しました");
    }

    private static JSONObject evalJsonObject(WebView wv, String js) throws Exception {
        String raw = evalRawJs(wv, js);
        if (raw == null || "null".equals(raw)) {
            return err("JS 評価結果が null でした");
        }
        // WebView.evaluateJavascript returns a JSON-encoded string (e.g. "\"{\\\"ok\\\":true}\"")
        Object parsed = new JSONTokener(raw).nextValue();
        if (parsed instanceof String) {
            Object inner = new JSONTokener((String) parsed).nextValue();
            if (inner instanceof JSONObject) {
                return (JSONObject) inner;
            }
            if (inner instanceof JSONArray) {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("items", inner);
                return o;
            }
        } else if (parsed instanceof JSONObject) {
            return (JSONObject) parsed;
        }
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("rawResult", raw);
        return o;
    }

    private static String evalRawJs(final WebView wv, final String js) throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> ref = new AtomicReference<>(null);
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    wv.evaluateJavascript(js, new ValueCallback<String>() {
                        @Override
                        public void onReceiveValue(String value) {
                            ref.set(value);
                            latch.countDown();
                        }
                    });
                } catch (Exception e) {
                    latch.countDown();
                }
            }
        });
        if (!latch.await(JS_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw new Exception("WebView JS 実行がタイムアウトしました");
        }
        return ref.get();
    }

    private static void runOnMainSync(final Runnable r) throws InterruptedException {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
            return;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    r.run();
                } finally {
                    latch.countDown();
                }
            }
        });
        latch.await(JS_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    private static JSONObject err(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg);
        } catch (Exception ignored) {
        }
        return o;
    }
}
