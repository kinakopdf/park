package jp.kinako.house;

import android.os.Handler;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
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
 * (open, read, click_index, click_selector, click_text, type_index, type_selector,
 * type_text, scroll, back, forward, reload, wait, eval, run_recipe).
 *
 * Designed to work both when the screen is ON and when the screen is OFF inside
 * BaseKeepAliveService. Includes a built-in safety guard for destructive/purchase actions.
 *
 * v2.5.0 additions:
 * - read supports mode="tree": a compact grouped outline (headings / forms /
 *   interactive elements with context), and elements gain ctx/label/state fields.
 * - read supports mode="data" (v2.7.3): card-style data extraction for pages
 *   whose content lives in image tiles and embedded data rather than text —
 *   product cards from img alt + nearby price text, plus JSON-LD products.
 *   v2.7.4 adds link anchors: links whose own text carries a price
 *   (e.g. Amazon mobile deal grid, where cards are big links, not imgs).
 *   v2.7.5: link anchors fall back to textContent, length cap relaxed to
 *   1600, data results carry a diag object (why cards were/weren't found),
 *   and every read result reports appVersion so the running build is
 *   verifiable from the bridge side.
 *   Fixed recipe only (no script execution): alt/labels/hrefs/JSON-LD, never
 *   script contents or hidden field values. Every read also reports
 *   dataHint=true when the page looks like such a tile page.
 * - click_text / type_text: find elements by visible label at action time
 *   (robust against DOM drift that breaks index-based access).
 * - click_index / type_index accept an "expect" label: if the indexed element
 *   no longer matches, the engine re-searches by label before acting (self-healing).
 */
public final class BrowserAutomationEngine {

    private static final long JS_TIMEOUT_MS = 12_000L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** Shared JS helpers: visibility, label resolution, context, state, text matching. */
    private static final String JS_HELPERS =
            "function __vis(el){var s=window.getComputedStyle(el);return !!(s&&s.display!=='none'&&s.visibility!=='hidden');}"
            + "function __norm(s){return (s||'').trim().replace(/\\s+/g,' ');}"
            + "function __lbl(el){"
            + "  var t='';"
            + "  if(el.tagName==='INPUT'&&(el.type==='submit'||el.type==='button'||el.type==='reset')) t=el.value||'';"
            + "  if(el.tagName==='SELECT'&&!t){ var lb2=(el.labels&&el.labels.length)?(el.labels[0].innerText||''):''; var so3=(el.options&&el.selectedIndex>=0)?el.options[el.selectedIndex]:null; t=lb2||el.getAttribute('aria-label')||(so3?so3.text:'')||''; }"
            + "  if(!t&&el.tagName!=='SELECT') t=el.innerText||'';"
            + "  if(!t&&(el.tagName==='INPUT'||el.tagName==='TEXTAREA'||el.tagName==='SELECT')) t=(el.labels&&el.labels.length)?(el.labels[0].innerText||''):'';"
            + "  if(!t) t=el.getAttribute('aria-label')||'';"
            + "  if(!t) t=el.getAttribute('placeholder')||'';"
            + "  if(!t&&(el.tagName==='INPUT'||el.tagName==='TEXTAREA')) t=el.value||'';"
            + "  if(!t) t=el.title||'';"
            + "  t=__norm(t); if(t.length>80) t=t.slice(0,80); return t;"
            + "}"
            + "function __formCtx(el){"
            + "  var f=el.form||(el.closest?el.closest('form'):null);"
            + "  if(!f) return '';"
            + "  var nm=f.getAttribute('name')||f.id||'';"
            + "  if(nm) return 'form:'+nm;"
            + "  var lg=f.querySelector('legend'); if(lg&&__norm(lg.innerText)) return 'form:'+__norm(lg.innerText).slice(0,40);"
            + "  var sb=f.querySelector('input[type=submit],button'); if(sb){var st=__lbl(sb); if(st) return 'form:'+st;}"
            + "  return 'form';"
            + "}"
            + "function __headCtx(el){"
            + "  var hs=document.querySelectorAll('h1,h2,h3'); var best='';"
            + "  for(var i=0;i<hs.length;i++){ if(hs[i].compareDocumentPosition(el)&4){ var ht=__norm(hs[i].innerText); if(ht) best=ht; } }"
            + "  if(best.length>60) best=best.slice(0,60); return best;"
            + "}"
            + "function __ctx(el){ var fc=__formCtx(el); if(fc) return fc; return __headCtx(el); }"
            + "function __kindOk(el,kind){"
            + "  if(!kind||kind==='any') return true;"
            + "  var tg=el.tagName;"
            + "  if(kind==='button') return tg==='BUTTON'||el.getAttribute('role')==='button'||(tg==='INPUT'&&/^(submit|button|reset|image)$/.test(el.type));"
            + "  if(kind==='link') return tg==='A'||el.getAttribute('role')==='link';"
            + "  if(kind==='input'){ if(tg==='TEXTAREA'||tg==='SELECT') return true; if(tg!=='INPUT') return false; return !/^(submit|button|reset|image|checkbox|radio|file|hidden)$/.test(el.type); }"
            + "  return true;"
            + "}"
            + "function __match(text,kind){"
            + "  var nodes=document.querySelectorAll('a,button,input,textarea,select,[role=button],[role=link],label');"
            + "  var seen=[]; var strong=[]; var weak=[];"
            + "  for(var i=0;i<nodes.length;i++){"
            + "    var n=nodes[i]; var el=n;"
            + "    if(n.tagName==='LABEL'){ el=n.control||(n.htmlFor?document.getElementById(n.htmlFor):null); if(!el) continue; }"
            + "    if(!__vis(el)) continue;"
            + "    if(!__kindOk(el,kind)) continue;"
            + "    if(seen.indexOf(el)>=0) continue; seen.push(el);"
            + "    var lbl=__lbl(el); if(!lbl) continue;"
            + "    if(lbl===text) strong.push(el); else if(lbl.indexOf(text)>=0) weak.push(el);"
            + "  }"
            + "  return {strong:strong, weak:weak};"
            + "}";

    /**
     * Click pre-checks shared by the instant and human-like paths: refuse
     * disabled elements and danger-labelled ones (without confirm).
     * Expects `el`, `confirm`, `healed` vars; defines `lbl`.
     */
    private static final String JS_CLICK_CHECKS =
            "var lbl=__lbl(el);"
            + "if(el.disabled===true || el.getAttribute('aria-disabled')==='true'"
            + "    || (el.closest && el.closest('fieldset[disabled]'))){"
            + "  return JSON.stringify({ok:false, disabled:true, elementText:lbl,"
            + "    error:'要素が無効化（disabled）されているためクリックできません'});"
            + "}"
            + "var danger=/(購入|注文を確定|注文確定|今すぐ買う|決済|支払|送信|削除|退会|解約|申し込|確定する|purchase|checkout|place your order|place order|buy now|pay now|delete account)/i;"
            + "if(!confirm && danger.test(lbl)){"
            + "  return JSON.stringify({ok:false, needsConfirmation:true, elementText:lbl, "
            + "    error:'危険操作ガードにより停止しました。実行するには --confirm (confirm=true) を指定してください'});"
            + "}";

    /**
     * Occlusion check: refuse when another element covers the target's
     * center (cookie banners, popups, ...), so a covered target never
     * reports a misleading ok:true. Expects `el` and `lbl`.
     */
    private static final String JS_CLICK_OCCLUSION =
            "try{"
            + "  var r=el.getBoundingClientRect();"
            + "  var cx=r.left+r.width/2, cy=r.top+r.height/2;"
            + "  if(r.width>0 && r.height>0 && cx>=0 && cy>=0"
            + "      && cx<window.innerWidth && cy<window.innerHeight){"
            + "    var hit=document.elementFromPoint(cx,cy);"
            + "    if(hit && hit!==el && !el.contains(hit) && !hit.contains(el)){"
            + "      var cover=hit.tagName.toLowerCase()"
            + "        +(hit.id?'#'+hit.id:'')"
            + "        +': '+String(hit.innerText||hit.textContent||'')"
            + "            .replace(/\\s+/g,' ').trim().substring(0,40);"
            + "      return JSON.stringify({ok:false, occluded:true, coveredBy:cover,"
            + "        elementText:lbl,"
            + "        error:'要素が別の要素に覆われているためクリックできません（覆っている要素: '+cover+'）'});"
            + "    }"
            + "  }"
            + "}catch(e){}";

    /** Instant click body (humanMode OFF). Expects `el`, `confirm`, `healed`. */
    private static final String JS_CLICK_BODY =
            JS_CLICK_CHECKS
            + "if(el.scrollIntoView) el.scrollIntoView({block:'center', inline:'center'});"
            + JS_CLICK_OCCLUSION
            + "el.click();"
            + "return JSON.stringify({ok:true, clickedText:lbl, healed:!!healed, url:location.href});";

    /**
     * Human-like click, phase 1: checks, remember the element, smooth-scroll
     * it into view when off-screen. Java then waits and asks for the tap
     * point (phase 2) before dispatching a real touch / event sequence.
     */
    private static final String JS_HUMAN_CLICK_PREPARE =
            JS_CLICK_CHECKS
            + "window.__parkEl=el;"
            + "var r0=el.getBoundingClientRect();"
            + "var inView=r0.width>0 && r0.height>0 && r0.bottom>0 && r0.right>0"
            + "  && r0.top<window.innerHeight && r0.left<window.innerWidth;"
            + "if(!inView && el.scrollIntoView)"
            + "  el.scrollIntoView({behavior:'smooth', block:'center', inline:'center'});"
            + "return JSON.stringify({ok:true, humanPrepare:true, scrolled:!inView,"
            + "  clickedText:lbl, healed:!!healed});";

    /** Human-like click, phase 2: occlusion check + jittered tap point. */
    private static final String JS_HUMAN_CLICK_POINT =
            "var el=window.__parkEl;"
            + "if(!el) return JSON.stringify({ok:false, error:'要素が見つかりません'});"
            + "var lbl=__lbl(el);"
            + JS_CLICK_OCCLUSION
            + "var r=el.getBoundingClientRect();"
            + "var x=r.left+r.width*(0.5+(Math.random()-0.5)*0.4);"
            + "var y=r.top+r.height*(0.5+(Math.random()-0.5)*0.4);"
            + "return JSON.stringify({ok:true, x:x, y:y, clickedText:lbl});";

    private static long randMs(long min, long max) {
        return min + (long) (Math.random() * (max - min + 1));
    }

    /** JS body that types into the element in variable `el`. Expects `val`, `doSubmit`, `confirm` vars. */
    private static final String JS_TYPE_BODY =
            "if(el.scrollIntoView) el.scrollIntoView({block:'center'});"
            + "el.focus();"
            + "var proto=el.tagName==='TEXTAREA'?window.HTMLTextAreaElement.prototype:window.HTMLInputElement.prototype;"
            + "var desc=Object.getOwnPropertyDescriptor(proto,'value');"
            + "if(desc && desc.set){ desc.set.call(el, val); } else { el.value=val; }"
            + "el.dispatchEvent(new Event('input',{bubbles:true}));"
            + "el.dispatchEvent(new Event('change',{bubbles:true}));"
            + "if(doSubmit){"
            + "  if(!confirm){ return JSON.stringify({ok:false, needsConfirmation:true, error:'フォーム送信には confirm=true が必要です'}); }"
            + "  if(el.form){ (el.form.requestSubmit?el.form.requestSubmit():el.form.submit()); } else { el.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',keyCode:13,bubbles:true})); }"
            + "}"
            + "return JSON.stringify({ok:true, url:location.href});";

    /**
     * Human-like type, phase 1: submit-confirm precheck, remember the
     * element, smooth-scroll + focus. Java then feeds the text in chunks.
     * Expects `el`, `doSubmit`, `confirm` vars.
     */
    private static final String JS_HUMAN_TYPE_PREPARE =
            "if(doSubmit && !confirm){ return JSON.stringify({ok:false, needsConfirmation:true, error:'フォーム送信には confirm=true が必要です'}); }"
            + "window.__parkEl=el;"
            + "if(el.scrollIntoView) el.scrollIntoView({behavior:'smooth', block:'center', inline:'center'});"
            + "el.focus();"
            + "return JSON.stringify({ok:true, humanPrepare:true});";

    private BrowserAutomationEngine() {}

    /**
     * Human-like click, phases 2-3: wait for the smooth scroll, get the
     * jittered tap point (occlusion-checked), then dispatch a real touch
     * when the WebView is on screen, or a pointer/mouse event sequence
     * when it is not (screen off / background).
     */
    private static JSONObject finishHumanClick(final WebView wv, JSONObject prep)
            throws Exception {
        Thread.sleep(prep.optBoolean("scrolled", false)
                ? randMs(300, 650) : randMs(80, 200));
        JSONObject point = evalJsonObject(wv,
                "(function(){" + JS_HELPERS + JS_HUMAN_CLICK_POINT + "})()");
        if (!point.optBoolean("ok", false)) {
            return point;
        }
        final double cssX = point.optDouble("x", 0);
        final double cssY = point.optDouble("y", 0);
        final AtomicReference<Boolean> visible = new AtomicReference<>(false);
        final AtomicReference<Float> scale = new AtomicReference<>(1f);
        final AtomicReference<Integer> wvW = new AtomicReference<>(0);
        final AtomicReference<Integer> wvH = new AtomicReference<>(0);
        runOnMainSync(new Runnable() {
            @Override
            public void run() {
                wvW.set(wv.getWidth());
                wvH.set(wv.getHeight());
                visible.set(wv.getWidth() > 0 && wv.getHeight() > 0
                        && wv.isShown()
                        && wv.getWindowVisibility() == View.VISIBLE);
                float s = wv.getScale();
                scale.set(s > 0 ? s : wv.getResources().getDisplayMetrics().density);
            }
        });
        final float x = (float) (cssX * scale.get());
        final float y = (float) (cssY * scale.get());
        boolean inBounds = x >= 0 && x < wvW.get() && y >= 0 && y < wvH.get();
        String method;
        if (visible.get() && inBounds) {
            final long downTime = SystemClock.uptimeMillis();
            runOnMainSync(new Runnable() {
                @Override
                public void run() {
                    MotionEvent down = MotionEvent.obtain(downTime,
                            SystemClock.uptimeMillis(), MotionEvent.ACTION_DOWN, x, y, 0);
                    wv.dispatchTouchEvent(down);
                    down.recycle();
                }
            });
            Thread.sleep(randMs(60, 130));
            runOnMainSync(new Runnable() {
                @Override
                public void run() {
                    MotionEvent up = MotionEvent.obtain(downTime,
                            SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0);
                    wv.dispatchTouchEvent(up);
                    up.recycle();
                }
            });
            method = "touch";
        } else {
            String coords = "clientX:" + cssX + ",clientY:" + cssY
                    + ",bubbles:true,cancelable:true,view:window";
            evalJsonObject(wv, "(function(){var el=window.__parkEl;"
                    + "if(!el) return JSON.stringify({ok:false,error:'要素が見つかりません'});"
                    + "try{el.dispatchEvent(new PointerEvent('pointerdown',{" + coords
                    + ",pointerId:1,pointerType:'touch',isPrimary:true}));}catch(e){}"
                    + "el.dispatchEvent(new MouseEvent('mousedown',{" + coords + "}));"
                    + "return JSON.stringify({ok:true});})()");
            Thread.sleep(randMs(60, 120));
            evalJsonObject(wv, "(function(){var el=window.__parkEl;"
                    + "if(!el) return JSON.stringify({ok:false,error:'要素が見つかりません'});"
                    + "try{el.dispatchEvent(new PointerEvent('pointerup',{" + coords
                    + ",pointerId:1,pointerType:'touch',isPrimary:true}));}catch(e){}"
                    + "el.dispatchEvent(new MouseEvent('mouseup',{" + coords + "}));"
                    + "el.dispatchEvent(new MouseEvent('click',{" + coords + "}));"
                    + "return JSON.stringify({ok:true});})()");
            method = "events";
        }
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("clickedText", point.optString("clickedText",
                prep.optString("clickedText", "")));
        res.put("healed", prep.optBoolean("healed", false));
        res.put("human", true);
        res.put("method", method);
        return res;
    }

    /**
     * Human-like type, phase 2: feed the text in small chunks with natural
     * pauses (total pause budget ~2.5s), then change/blur and optional
     * submit. The element was stored by JS_HUMAN_TYPE_PREPARE.
     */
    private static JSONObject finishHumanType(WebView wv, String text, boolean submit)
            throws Exception {
        Thread.sleep(randMs(150, 300));
        int len = text.length();
        int chunks = len == 0 ? 1 : Math.max(1, Math.min(24, (len + 2) / 3));
        long budgetMs = 2500L;
        int pos = 0;
        for (int i = 0; i < chunks && pos < len; i++) {
            int remaining = len - pos;
            int chunksLeft = chunks - i;
            int take = chunksLeft == 1 ? remaining
                    : Math.max(1, Math.min(remaining - (chunksLeft - 1),
                            (int) randMs(1, 3) + remaining / chunksLeft - 1));
            pos += take;
            String cumulative = text.substring(0, pos);
            JSONObject r = evalJsonObject(wv,
                    "(function(){var el=window.__parkEl;"
                    + "if(!el) return JSON.stringify({ok:false,error:'入力要素が見つかりません'});"
                    + "var val=" + JSONObject.quote(cumulative) + ";"
                    + "var proto=el.tagName==='TEXTAREA'?window.HTMLTextAreaElement.prototype:window.HTMLInputElement.prototype;"
                    + "var desc=Object.getOwnPropertyDescriptor(proto,'value');"
                    + "if(desc && desc.set){ desc.set.call(el, val); } else { el.value=val; }"
                    + "el.dispatchEvent(new Event('input',{bubbles:true}));"
                    + "return JSON.stringify({ok:true});})()");
            if (!r.optBoolean("ok", false)) {
                return r;
            }
            if (pos < len) {
                long cap = budgetMs / Math.max(1, chunksLeft - 1);
                long delay = cap >= 120 ? randMs(40, 120)
                        : cap >= 40 ? randMs(40, cap) : Math.max(0, cap);
                budgetMs -= delay;
                if (delay > 0) Thread.sleep(delay);
            }
        }
        if (len == 0) {
            evalJsonObject(wv, "(function(){var el=window.__parkEl;"
                    + "if(!el) return JSON.stringify({ok:false,error:'入力要素が見つかりません'});"
                    + "var proto=el.tagName==='TEXTAREA'?window.HTMLTextAreaElement.prototype:window.HTMLInputElement.prototype;"
                    + "var desc=Object.getOwnPropertyDescriptor(proto,'value');"
                    + "if(desc && desc.set){ desc.set.call(el, ''); } else { el.value=''; }"
                    + "el.dispatchEvent(new Event('input',{bubbles:true}));"
                    + "return JSON.stringify({ok:true});})()");
        }
        Thread.sleep(randMs(150, 300));
        return evalJsonObject(wv,
                "(function(){var el=window.__parkEl;"
                + "if(!el) return JSON.stringify({ok:false,error:'入力要素が見つかりません'});"
                + "el.dispatchEvent(new Event('change',{bubbles:true}));"
                + "el.blur();"
                + (submit
                        ? "if(el.form){ (el.form.requestSubmit?el.form.requestSubmit():el.form.submit()); }"
                          + "else { el.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',keyCode:13,bubbles:true})); }"
                        : "")
                + "return JSON.stringify({ok:true, human:true, url:location.href});})()");
    }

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
            return dispatch(holder, wv, cfg, cmd);
        } catch (Exception e) {
            return err("実行例外: " + e.getMessage());
        }
    }

    private static JSONObject dispatch(TabWebViewHolder holder, WebView wv, BridgeConfig cfg, JSONObject cmd)
            throws Exception {
        String action = cmd.optString("action", "").trim();
        String violation = domainViolation(cfg, wv, cmd, action);
        if (violation != null) {
            return err(violation);
        }
        switch (action) {
            case "open":
                return handleOpen(holder, wv, cmd);
            case "read":
                return handleRead(wv, cmd);
            case "click_index":
                return handleClick(wv, cfg, cmd, true);
            case "click_selector":
                return handleClick(wv, cfg, cmd, false);
            case "click_text":
                return handleClickText(wv, cfg, cmd);
            case "type_index":
                return handleType(wv, cfg, cmd, true);
            case "type_selector":
                return handleType(wv, cfg, cmd, false);
            case "type_text":
                return handleTypeText(wv, cfg, cmd);
            case "scroll":
                return handleScroll(wv, cfg, cmd);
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
            case "screenshot":
                return handleScreenshot(holder, wv, cmd);
            case "run_recipe":
                return handleRecipe(holder, wv, cfg, cmd);
            default:
                return err("未対応の action です: " + action);
        }
    }

    /**
     * Optional domain allowlist (BridgeConfig.allowedDomains). When set,
     * bridge operations may only open / act on those domains (subdomains
     * included); anything else is refused before execution. Recipe steps
     * pass through dispatch too, so they are covered. ping never reaches
     * here. Returns an error message, or null when allowed.
     */
    private static String domainViolation(BridgeConfig cfg, WebView wv,
                                          JSONObject cmd, String action) throws Exception {
        String allowed = cfg.allowedDomains;
        if (allowed == null || allowed.trim().isEmpty()) {
            return null;
        }
        if ("screenshot".equals(action) && "muse".equals(cmd.optString("target", ""))) {
            return null; // the Muse view is the operator's own screen
        }
        boolean isOpen = "open".equals(action);
        String targetUrl = isOpen
                ? cmd.optString("url", "")
                : getUrlAndTitle(wv).optString("url", "");
        String host = hostOf(targetUrl);
        if (host.isEmpty()) {
            // No recognizable host: an open to such a URL is refused; other
            // actions on a blank page have nothing to operate on anyway.
            return isOpen
                    ? "許可ドメイン外のため実行できません: " + targetUrl
                    : null;
        }
        for (String entry : allowed.split("[,、\\s]+")) {
            String d = entry.trim().toLowerCase(java.util.Locale.ROOT);
            if (d.startsWith("https://")) d = d.substring("https://".length());
            else if (d.startsWith("http://")) d = d.substring("http://".length());
            int slash = d.indexOf('/');
            if (slash >= 0) d = d.substring(0, slash);
            if (d.startsWith("*.")) d = d.substring(2);
            if (!d.isEmpty() && (host.equals(d) || host.endsWith("." + d))) {
                return null;
            }
        }
        return "許可ドメイン外のため実行できません: " + host
                + "（許可: " + allowed.trim() + "）";
    }

    private static String hostOf(String url) {
        if (url == null || url.isEmpty()) return "";
        try {
            String host = android.net.Uri.parse(url).getHost();
            return host != null ? host.toLowerCase(java.util.Locale.ROOT) : "";
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * Runs a batch of steps inside the phone in one bridge round trip.
     * Each step is a normal command object; a step may carry "expectText",
     * which must appear in the page text before that step runs.
     * eval / ping / screenshot / nested run_recipe are not allowed inside recipes.
     * Total recipe time is capped at 150 seconds.
     */
    private static JSONObject handleRecipe(TabWebViewHolder holder, WebView wv, BridgeConfig cfg, JSONObject cmd)
            throws Exception {
        JSONArray steps = cmd.optJSONArray("steps");
        if (steps == null || steps.length() == 0) {
            return err("steps が空です");
        }
        if (steps.length() > 20) {
            return err("steps は最大20件です");
        }
        boolean stopOnError = cmd.optBoolean("stopOnError", true);
        long started = System.currentTimeMillis();
        JSONArray summaries = new JSONArray();
        JSONObject lastRead = null;
        int failedAt = -1;
        for (int i = 0; i < steps.length(); i++) {
            JSONObject step = steps.optJSONObject(i);
            String act = step != null ? step.optString("action", "") : "";
            JSONObject s = new JSONObject();
            s.put("step", i);
            s.put("action", act);
            if (System.currentTimeMillis() - started > 150_000L) {
                s.put("ok", false);
                s.put("error", "レシピ全体の時間上限（150秒）に達したため中止しました");
                summaries.put(s);
                failedAt = i;
                break;
            }
            if (step == null || act.isEmpty() || "run_recipe".equals(act) || "eval".equals(act) || "ping".equals(act) || "screenshot".equals(act)) {
                s.put("ok", false);
                s.put("error", "レシピ内で使えない action です: " + act);
                summaries.put(s);
                failedAt = i;
                if (stopOnError) break;
                continue;
            }
            String expectText = step.optString("expectText", "");
            if (!expectText.isEmpty() && !pageTextContains(wv, expectText)) {
                s.put("ok", false);
                s.put("error", "expectText がページ内に見つかりません: " + expectText);
                summaries.put(s);
                failedAt = i;
                if (stopOnError) break;
                continue;
            }
            JSONObject r = dispatch(holder, wv, cfg, step);
            boolean ok = r.optBoolean("ok", false);
            s.put("ok", ok);
            if (r.has("url")) s.put("url", r.optString("url", ""));
            if (r.has("clickedText")) s.put("clickedText", r.optString("clickedText", ""));
            if (r.has("error")) s.put("error", r.optString("error", ""));
            if (r.has("needsConfirmation")) s.put("needsConfirmation", true);
            if (r.has("ambiguous")) {
                s.put("ambiguous", true);
                if (r.has("candidates")) s.put("candidates", r.getJSONArray("candidates"));
            }
            summaries.put(s);
            if ("read".equals(act) && ok) {
                lastRead = r;
            }
            if (!ok) {
                failedAt = i;
                if (stopOnError) break;
            }
            if (cfg.humanMode && i < steps.length() - 1
                    && (act.startsWith("click") || act.startsWith("type")
                        || "scroll".equals(act) || "open".equals(act))) {
                Thread.sleep(randMs(350, 800));
            }
        }
        JSONObject out = new JSONObject();
        out.put("ok", failedAt < 0);
        out.put("steps", summaries);
        if (failedAt >= 0) {
            out.put("failedAt", failedAt);
        }
        JSONObject latest = getUrlAndTitle(wv);
        out.put("url", latest.optString("url", ""));
        out.put("title", latest.optString("title", ""));
        if (lastRead != null) {
            out.put("text", lastRead.optString("text", ""));
            if (lastRead.has("elements")) out.put("elements", lastRead.getJSONArray("elements"));
            if (lastRead.has("outline")) out.put("outline", lastRead.optString("outline", ""));
        }
        return out;
    }

    private static boolean pageTextContains(WebView wv, String needle) throws Exception {
        String js = "(function(){"
                + "var t=(document.body&&document.body.innerText)?document.body.innerText:'';"
                + "return JSON.stringify({ok:true, found:t.indexOf(" + JSONObject.quote(needle) + ")>=0});"
                + "})()";
        JSONObject r = evalJsonObject(wv, js);
        return r.optBoolean("found", false);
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
        String mode = cmd.optString("mode", "flat").trim();
        String js = "(function(){"
                + JS_HELPERS
                + "var maxChars=" + maxChars + ";"
                + "var mode=" + JSONObject.quote(mode) + ";"
                + "var text=(document.body && document.body.innerText) ? document.body.innerText.trim() : '';"
                + "if(text.length>maxChars) text=text.slice(0,maxChars)+'\\n...(truncated)';"
                + "if(mode==='data' && text.length>2000) text=text.slice(0,2000)+'\\n...(truncated)';"
                + "var nodes=document.querySelectorAll('a,button,input,textarea,select,[role=button],[role=link]');"
                + "var els=[];"
                + "var idx=0;"
                + "for(var i=0;mode!=='data' && i<nodes.length && idx<80;i++){"
                + "  var el=nodes[i];"
                + "  if(!__vis(el)) continue;"
                + "  el.setAttribute('data-house-idx', String(idx));"
                + "  var o={index:idx, tag:el.tagName.toLowerCase(), type:el.type||'', text:__lbl(el), href:el.href||''};"
                + "  var cx=__ctx(el); if(cx) o.ctx=cx;"
                + "  if(el.disabled) o.disabled=true;"
                + "  if(el.tagName==='INPUT'&&(el.type==='checkbox'||el.type==='radio')&&el.checked) o.checked=true;"
                + "  if(el.tagName==='SELECT'){ var so=(el.options&&el.selectedIndex>=0)?el.options[el.selectedIndex]:null; if(so) o.selected=__norm(so.text).slice(0,40); }"
                + "  if((el.tagName==='INPUT'&&el.type!=='password'&&el.type!=='hidden')||el.tagName==='TEXTAREA'){ var v=__norm(el.value||''); if(v && v!==o.text) o.value=v.slice(0,40); }"
                + "  els.push(o);"
                + "  idx++;"
                + "}"
                + "var outline='';"
                + "if(mode==='tree'){"
                + "  var all=document.querySelectorAll('h1,h2,h3,a,button,input,textarea,select,[role=button],[role=link]');"
                + "  var lines=[]; var curGroup='\\u0001';"
                + "  for(var j=0;j<all.length;j++){"
                + "    var n=all[j];"
                + "    if(/^H[123]$/.test(n.tagName)){"
                + "      if(!__vis(n)) continue;"
                + "      var ht=__norm(n.innerText); if(!ht) continue;"
                + "      var lv=parseInt(n.tagName.charAt(1),10);"
                + "      var ind=''; for(var k=1;k<lv;k++) ind+='  ';"
                + "      lines.push(ind+'- heading \"'+ht.slice(0,60)+'\" [h'+lv+']');"
                + "      continue;"
                + "    }"
                + "    if(!__vis(n)) continue;"
                + "    var ix=n.getAttribute('data-house-idx'); if(ix===null) continue;"
                + "    var g=__ctx(n);"
                + "    if(g!==curGroup){ if(g.indexOf('form:')===0) lines.push('- form \"'+g.slice(5)+'\"'); curGroup=g; }"
                + "    var role=n.tagName==='A'?'link':(n.tagName==='BUTTON'?'button':(n.tagName==='SELECT'?'select':((n.tagName==='TEXTAREA'||n.tagName==='INPUT')?'input':(n.getAttribute('role')||'element'))));"
                + "    var line='  - '+role+' \"'+__lbl(n)+'\" [ref='+ix+']';"
                + "    if(n.disabled) line+=' (disabled)';"
                + "    if(n.tagName==='INPUT'&&(n.type==='checkbox'||n.type==='radio')&&n.checked) line+=' (checked)';"
                + "    if(n.tagName==='SELECT'){ var so2=(n.options&&n.selectedIndex>=0)?n.options[n.selectedIndex]:null; if(so2) line+=' = \"'+__norm(so2.text).slice(0,40)+'\"'; }"
                + "    else if((n.tagName==='INPUT'&&n.type!=='password'&&n.type!=='hidden')||n.tagName==='TEXTAREA'){ var v2=__norm(n.value||''); if(v2 && v2!==__lbl(n)) line+=' = \"'+v2.slice(0,40)+'\"'; }"
                + "    lines.push(line);"
                + "  }"
                + "  outline=lines.join('\\n');"
                + "  if(outline.length>12000) outline=outline.slice(0,12000)+'\\n...(outline truncated)';"
                + "}"
                + "var allImgs=document.querySelectorAll('img[alt]');"
                + "var imgAltCount=0;"
                + "for(var ii=0;ii<allImgs.length;ii++){ if((allImgs[ii].getAttribute('alt')||'').length>=10) imgAltCount++; }"
                + "var dataHint=(imgAltCount>=15 && text.length<3000);"
                + "var cards=[]; var jsonld=[];"
                + "if(mode==='data'){"
                + "  var seenC={};"
                + "  for(var ci=0;ci<allImgs.length && cards.length<40;ci++){"
                + "    var im=allImgs[ci]; var alt=__norm(im.getAttribute('alt')||'');"
                + "    if(alt.length<10) continue;"
                + "    var cel=im, card=null;"
                + "    for(var d=0;d<6 && cel;d++){ cel=cel.parentElement; if(!cel) break; var tt=cel.innerText||''; if(tt.length>=1500) break; if(/[¥￥$%]/.test(tt)){ card=cel; break; } }"
                + "    if(!card) continue;"
                + "    var ca=card.querySelector('a[href]'); var chref=ca?ca.href:'';"
                + "    var ckey=(chref||alt).split('?')[0];"
                + "    if(seenC[ckey]) continue; seenC[ckey]=1;"
                + "    cards.push({name:alt.slice(0,140), href:chref.slice(0,300), text:__norm(card.innerText||'').slice(0,220)});"
                + "  }"
                + "  var allLinks=document.querySelectorAll('a[href]');"
                + "  var dg={links:allLinks.length, imgs:imgAltCount, price:0, tooLong:0, tooShort:0, imgCards:cards.length, linkCards:0};"
                + "  for(var lj=0;lj<allLinks.length && cards.length<40;lj++){"
                + "    var la=allLinks[lj]; var lt=__norm(la.innerText||la.textContent||'');"
                + "    if(!/[¥￥]\\s?[\\d,]{3,}/.test(lt)) continue;"
                + "    dg.price++;"
                + "    if(lt.length<20){ dg.tooShort++; continue; }"
                + "    if(lt.length>1600){ dg.tooLong++; continue; }"
                + "    var lkey=(la.href||lt).split('?')[0];"
                + "    if(seenC[lkey]) continue; seenC[lkey]=1;"
                + "    cards.push({name:lt.slice(0,140), href:(la.href||'').slice(0,300), text:lt.slice(0,220)}); dg.linkCards++;"
                + "  }"
                + "  var lds=document.querySelectorAll('script[type=\"application/ld+json\"]');"
                + "  for(var li=0;li<lds.length && jsonld.length<20;li++){"
                + "    try{"
                + "      var stack=[JSON.parse(lds[li].textContent||'null')];"
                + "      while(stack.length && jsonld.length<20){"
                + "        var cur=stack.pop(); if(!cur) continue;"
                + "        if(Array.isArray(cur)){ for(var ai=0;ai<cur.length;ai++) stack.push(cur[ai]); continue; }"
                + "        if(typeof cur==='object'){"
                + "          if(cur.name && (cur.offers || (cur['@type'] && String(cur['@type']).indexOf('Product')>=0))){"
                + "            var pr=''; if(cur.offers){ var of=Array.isArray(cur.offers)?cur.offers[0]:cur.offers; if(of && of.price) pr=String(of.price); }"
                + "            jsonld.push({name:__norm(String(cur.name)).slice(0,140), price:pr, url:String(cur.url||'').slice(0,300)});"
                + "          }"
                + "          for(var kk in cur){ if(cur[kk] && typeof cur[kk]==='object') stack.push(cur[kk]); }"
                + "        }"
                + "      }"
                + "    }catch(e){}"
                + "  }"
                + "}"
                + "var res={ok:true, url:location.href, title:document.title||'', text:text, elements:els};"
                + "if(mode==='tree') res.outline=outline;"
                + "if(mode==='data'){ res.cards=cards; if(jsonld.length) res.jsonld=jsonld; if(typeof dg!=='undefined') res.diag=dg; }"
                + "if(dataHint) res.dataHint=true;"
                + "return JSON.stringify(res);"
                + "})()";
        JSONObject out = evalJsonObject(wv, js);
        try {
            String vn = wv.getContext().getPackageManager()
                    .getPackageInfo(wv.getContext().getPackageName(), 0).versionName;
            out.put("appVersion", vn);
        } catch (Exception ignored) {}
        return out;
    }

    private static JSONObject handleClick(WebView wv, BridgeConfig cfg, JSONObject cmd, boolean byIndex) throws Exception {
        boolean confirm = cmd.optBoolean("confirm", false);
        String expect = byIndex ? cmd.optString("expect", "").trim() : "";
        String selector = byIndex
                ? "[data-house-idx=\"" + cmd.optInt("index", -1) + "\"]"
                : cmd.optString("selector", "");
        if (selector.isEmpty()) {
            return err("index または selector が必要です");
        }
        String js = "(function(){"
                + JS_HELPERS
                + "var sel=" + JSONObject.quote(selector) + ";"
                + "var confirm=" + (confirm ? "true" : "false") + ";"
                + "var expect=" + JSONObject.quote(expect) + ";"
                + "var el=document.querySelector(sel);"
                + "var healed=false;"
                + "if(expect){"
                + "  var okLbl=!!el && __lbl(el).indexOf(expect)>=0;"
                + "  if(!okLbl){"
                + "    var m=__match(expect,'any');"
                + "    var pool=m.strong.length?m.strong:m.weak;"
                + "    if(pool.length===1){ el=pool[0]; healed=true; }"
                + "    else if(!el){ return JSON.stringify({ok:false, error:'要素が見つかりません（番号・期待ラベルとも）: '+sel+' / '+expect}); }"
                + "    else { return JSON.stringify({ok:false, error:'番号の要素が想定と違います', actualText:__lbl(el), expected:expect}); }"
                + "  }"
                + "}"
                + "if(!el) return JSON.stringify({ok:false, error:'要素が見つかりません: '+sel});"
                + (cfg.humanMode ? JS_HUMAN_CLICK_PREPARE : JS_CLICK_BODY)
                + "})()";
        JSONObject res = evalJsonObject(wv, js);
        if (cfg.humanMode && res.optBoolean("humanPrepare", false)) {
            res = finishHumanClick(wv, res);
        }
        return afterClick(wv, cmd, res);
    }

    private static JSONObject handleClickText(WebView wv, BridgeConfig cfg, JSONObject cmd) throws Exception {
        String text = cmd.optString("text", "").trim();
        if (text.isEmpty()) {
            return err("text が必要です");
        }
        String match = cmd.optString("match", "exact").trim();
        String kind = cmd.optString("kind", "any").trim();
        boolean confirm = cmd.optBoolean("confirm", false);
        String js = "(function(){"
                + JS_HELPERS
                + "var text=" + JSONObject.quote(text) + ";"
                + "var matchMode=" + JSONObject.quote(match) + ";"
                + "var kind=" + JSONObject.quote(kind) + ";"
                + "var confirm=" + (confirm ? "true" : "false") + ";"
                + "var healed=false;"
                + "var m=__match(text,kind);"
                + "var pool=m.strong.length?m.strong:(matchMode==='contains'?m.weak:[]);"
                + "if(pool.length===0){"
                + "  var hints=[]; for(var i=0;i<m.weak.length&&hints.length<5;i++) hints.push(__lbl(m.weak[i]));"
                + "  return JSON.stringify({ok:false, error:'「'+text+'」が見つかりません', hints:hints});"
                + "}"
                + "if(pool.length>1){"
                + "  var cands=[];"
                + "  for(var j=0;j<pool.length;j++){ pool[j].setAttribute('data-house-idx', String(j));"
                + "    var c={index:j, tag:pool[j].tagName.toLowerCase(), text:__lbl(pool[j])}; var cx=__ctx(pool[j]); if(cx) c.ctx=cx; cands.push(c); }"
                + "  return JSON.stringify({ok:false, ambiguous:true, candidates:cands, error:'「'+text+'」の候補が'+pool.length+'件あります。ctx を見て click の番号で選び直してください'});"
                + "}"
                + "var el=pool[0];"
                + (cfg.humanMode ? JS_HUMAN_CLICK_PREPARE : JS_CLICK_BODY)
                + "})()";
        JSONObject res = evalJsonObject(wv, js);
        if (cfg.humanMode && res.optBoolean("humanPrepare", false)) {
            res = finishHumanClick(wv, res);
        }
        return afterClick(wv, cmd, res);
    }

    private static JSONObject afterClick(WebView wv, JSONObject cmd, JSONObject res) throws Exception {
        if (res.optBoolean("ok", false)) {
            long waitMs = Math.max(0L, Math.min(8_000L, cmd.optLong("waitMs", 1000L)));
            if (waitMs > 0) Thread.sleep(waitMs);
            JSONObject latest = getUrlAndTitle(wv);
            res.put("url", latest.optString("url", res.optString("url", "")));
            res.put("title", latest.optString("title", ""));
        }
        return res;
    }

    private static JSONObject handleType(WebView wv, BridgeConfig cfg, JSONObject cmd, boolean byIndex) throws Exception {
        String selector = byIndex
                ? "[data-house-idx=\"" + cmd.optInt("index", -1) + "\"]"
                : cmd.optString("selector", "");
        String text = cmd.optString("text", "");
        String expect = byIndex ? cmd.optString("expect", "").trim() : "";
        boolean submit = cmd.optBoolean("submit", false);
        boolean confirm = cmd.optBoolean("confirm", false);
        if (selector.isEmpty()) {
            return err("index または selector が必要です");
        }
        String js = "(function(){"
                + JS_HELPERS
                + "var sel=" + JSONObject.quote(selector) + ";"
                + "var val=" + JSONObject.quote(text) + ";"
                + "var doSubmit=" + (submit ? "true" : "false") + ";"
                + "var confirm=" + (confirm ? "true" : "false") + ";"
                + "var expect=" + JSONObject.quote(expect) + ";"
                + "var el=document.querySelector(sel);"
                + "if(expect && el){"
                + "  var ph=el.getAttribute('placeholder')||'';"
                + "  var lb=(el.labels&&el.labels.length)?__norm(el.labels[0].innerText):'';"
                + "  if(ph.indexOf(expect)<0 && lb.indexOf(expect)<0 && __lbl(el).indexOf(expect)<0){"
                + "    var m=__match(expect,'input');"
                + "    var pool=m.strong.length?m.strong:m.weak;"
                + "    if(pool.length===1){ el=pool[0]; }"
                + "    else { return JSON.stringify({ok:false, error:'番号の入力欄が想定と違います', expected:expect}); }"
                + "  }"
                + "}"
                + "if(!el) return JSON.stringify({ok:false, error:'入力要素が見つかりません: '+sel});"
                + (cfg.humanMode ? JS_HUMAN_TYPE_PREPARE : JS_TYPE_BODY)
                + "})()";
        JSONObject res = evalJsonObject(wv, js);
        if (cfg.humanMode && res.optBoolean("humanPrepare", false)) {
            res = finishHumanType(wv, text, submit);
        }
        return res;
    }

    private static JSONObject handleTypeText(WebView wv, BridgeConfig cfg, JSONObject cmd) throws Exception {
        String find = cmd.optString("text", "").trim();
        if (find.isEmpty()) {
            return err("text（探すラベル）が必要です");
        }
        String value = cmd.optString("value", "");
        String match = cmd.optString("match", "exact").trim();
        boolean submit = cmd.optBoolean("submit", false);
        boolean confirm = cmd.optBoolean("confirm", false);
        String js = "(function(){"
                + JS_HELPERS
                + "var text=" + JSONObject.quote(find) + ";"
                + "var val=" + JSONObject.quote(value) + ";"
                + "var matchMode=" + JSONObject.quote(match) + ";"
                + "var doSubmit=" + (submit ? "true" : "false") + ";"
                + "var confirm=" + (confirm ? "true" : "false") + ";"
                + "var m=__match(text,'input');"
                + "var pool=m.strong.length?m.strong:(matchMode==='contains'?m.weak:[]);"
                + "if(pool.length===0){"
                + "  var hints=[]; for(var i=0;i<m.weak.length&&hints.length<5;i++) hints.push(__lbl(m.weak[i]));"
                + "  return JSON.stringify({ok:false, error:'入力欄「'+text+'」が見つかりません', hints:hints});"
                + "}"
                + "if(pool.length>1){"
                + "  var cands=[];"
                + "  for(var j=0;j<pool.length;j++){ pool[j].setAttribute('data-house-idx', String(j));"
                + "    var c={index:j, tag:pool[j].tagName.toLowerCase(), text:__lbl(pool[j])}; var cx=__ctx(pool[j]); if(cx) c.ctx=cx; cands.push(c); }"
                + "  return JSON.stringify({ok:false, ambiguous:true, candidates:cands, error:'入力欄「'+text+'」の候補が'+pool.length+'件あります'});"
                + "}"
                + "var el=pool[0];"
                + (cfg.humanMode ? JS_HUMAN_TYPE_PREPARE : JS_TYPE_BODY)
                + "})()";
        JSONObject res = evalJsonObject(wv, js);
        if (cfg.humanMode && res.optBoolean("humanPrepare", false)) {
            res = finishHumanType(wv, value, submit);
        }
        return res;
    }

    private static JSONObject handleScroll(WebView wv, BridgeConfig cfg, JSONObject cmd) throws Exception {
        int dy = cmd.optInt("dy", 600);
        if (!cfg.humanMode) {
            String js = "(function(){ window.scrollBy(0," + dy + "); "
                    + "return JSON.stringify({ok:true, scrollY:window.scrollY, url:location.href}); })()";
            return evalJsonObject(wv, js);
        }
        int parts = (int) randMs(3, 5);
        JSONObject res = null;
        int done = 0;
        for (int i = 0; i < parts; i++) {
            int step = (i == parts - 1) ? dy - done : dy / parts;
            done += step;
            String js = "(function(){ window.scrollBy(0," + step + "); "
                    + "return JSON.stringify({ok:true, scrollY:window.scrollY, url:location.href}); })()";
            res = evalJsonObject(wv, js);
            if (i < parts - 1) Thread.sleep(randMs(40, 80));
        }
        Thread.sleep(randMs(250, 450));
        if (res != null) res.put("human", true);
        return res;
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
            return err("eval は安全のため無効です（パーク側のブリッジ設定で許可できます）");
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

    /**
     * Lightweight diagnostic screenshot: the WebView's currently rendered
     * content, downscaled and JPEG-compressed to fit the relay result cap
     * (encrypted envelope must stay under ~95k chars, so the JPEG binary is
     * capped at 42KB). Captures only what has actually been drawn; a page
     * that was never brought to the foreground may come out blank or stale.
     * target: "browser" (default) or "muse".
     */
    private static final int SCREENSHOT_MAX_JPEG_BYTES = 42 * 1024;

    private static JSONObject handleScreenshot(TabWebViewHolder holder, WebView browserWv,
                                               JSONObject cmd) throws Exception {
        final boolean museTarget = "muse".equals(cmd.optString("target", ""));
        final WebView wv = museTarget ? holder.getMuseWebView() : browserWv;
        if (wv == null) {
            return err("対象の画面が初期化されていません");
        }
        final AtomicReference<android.graphics.Bitmap> shotRef = new AtomicReference<>();
        final AtomicReference<String> urlRef = new AtomicReference<>("");
        final AtomicReference<String> titleRef = new AtomicReference<>("");
        runOnMainSync(new Runnable() {
            @Override
            public void run() {
                try {
                    int w = wv.getWidth();
                    int h = wv.getHeight();
                    if (w <= 0 || h <= 0) return;
                    android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                            w, h, android.graphics.Bitmap.Config.ARGB_8888);
                    android.graphics.Canvas canvas = new android.graphics.Canvas(bmp);
                    wv.draw(canvas);
                    shotRef.set(bmp);
                    urlRef.set(wv.getUrl() != null ? wv.getUrl() : "");
                    titleRef.set(wv.getTitle() != null ? wv.getTitle() : "");
                } catch (Exception ignored) {
                }
            }
        });
        android.graphics.Bitmap shot = shotRef.get();
        if (shot == null) {
            return err("画面を撮影できませんでした（まだ描画されていない可能性があります）");
        }
        try {
            int[] widths = new int[]{720, 600, 480, 400, 320};
            int[] qualities = new int[]{70, 55, 40};
            byte[] best = null;
            int bestW = 0;
            int bestH = 0;
            outer:
            for (int targetW : widths) {
                if (targetW >= shot.getWidth() && targetW != widths[0]) continue;
                int targetH = Math.max(1,
                        (int) Math.round((double) shot.getHeight() * targetW / shot.getWidth()));
                android.graphics.Bitmap scaled = targetW >= shot.getWidth()
                        ? shot
                        : android.graphics.Bitmap.createScaledBitmap(shot, targetW, targetH, true);
                try {
                    for (int q : qualities) {
                        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                        scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, q, baos);
                        byte[] bytes = baos.toByteArray();
                        if (best == null || bytes.length < best.length) {
                            best = bytes;
                            bestW = scaled.getWidth();
                            bestH = scaled.getHeight();
                        }
                        if (bytes.length <= SCREENSHOT_MAX_JPEG_BYTES) {
                            best = bytes;
                            bestW = scaled.getWidth();
                            bestH = scaled.getHeight();
                            break outer;
                        }
                    }
                } finally {
                    if (scaled != shot) scaled.recycle();
                }
            }
            if (best == null || best.length > SCREENSHOT_MAX_JPEG_BYTES) {
                return err("画像を上限サイズ（42KB）に収められませんでした");
            }
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("target", museTarget ? "muse" : "browser");
            res.put("url", urlRef.get());
            res.put("title", titleRef.get());
            res.put("width", bestW);
            res.put("height", bestH);
            res.put("bytes", best.length);
            res.put("image", android.util.Base64.encodeToString(
                    best, android.util.Base64.NO_WRAP));
            return res;
        } finally {
            shot.recycle();
        }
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
