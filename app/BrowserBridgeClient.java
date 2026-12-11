package jp.kinako.house;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Outbound HTTPS automation bridge client running inside BaseKeepAliveService.
 *
 * Automatically chooses transport based on BridgeConfig:
 *  1) Google Apps Script E2EE mode (relayUrl = https://script.google.com/...):
 *     Adaptive polling (1.5s active / 5s idle), explicit 302 redirect handling,
 *     ChaCha20+HMAC-SHA256+GZIP E2EE, works through Muse VM's egress proxy!
 *  2) Serverless ntfy.sh E2EE mode (relayUrl empty)
 *  3) Custom HTTPS relay mode (relay_server.py)
 */
public final class BrowserBridgeClient {

    private static final int NTFY_MAX_BODY_BYTES = 3900;
    private static final int GAS_MAX_RESULT_CHARS = 95_000;
    private static final int MAX_PROCESSED_CMD_IDS = 100;
    private static final long GAS_ACTIVE_INTERVAL_MS = 1500L;
    private static final long GAS_IDLE_INTERVAL_MS = 5000L;
    // v2.7.2: one shared activity window for both channels. After any command
    // arrives (on either channel), both channels poll at the active interval
    // for 5 minutes, so a burst of follow-up commands is picked up fast; the
    // window is hard-capped from the last activity so it always decays back
    // to the idle cadence on its own.
    private static final long GAS_ACTIVE_WINDOW_MS = 300_000L;
    private static final long SUB_IDLE_INTERVAL_MS = 60_000L;
    private static final long SUB_BOOST_WINDOW_MS = 300_000L;
    private static final int MAX_CACHED_RESULTS = 20;

    private final Context appContext;
    private final int tabIndex;
    /** Tab whose BridgeConfig (passphrase/URLs) this client uses. */
    private final int configTabIndex;
    /** Stealth browser: separate relay room derived from the same passphrase. */
    private final boolean stealth;

    /** Recently processed GAS command IDs (insertion-ordered) for replay/dup protection. */
    private final java.util.LinkedHashSet<String> processedGasCmdIds =
            new java.util.LinkedHashSet<>();

    /** Encrypted results of recent commands, kept so a duplicate delivery on the
     *  other channel (CLI failover resend) can be answered without re-executing. */
    private final java.util.LinkedHashMap<String, String> recentResults =
            new java.util.LinkedHashMap<>();

    /** Until this time (ms), the sub channel polls at the active interval too. */
    private volatile long subBoostUntilMs = 0L;

    /** Last time (ms) any channel received a command. Drives the shared
     *  activity window and the activeUntil hint sent back in each result. */
    private volatile long lastActivityAnyMs = 0L;

    private volatile boolean running;
    private final java.util.concurrent.atomic.AtomicLong generation =
            new java.util.concurrent.atomic.AtomicLong(0);
    /** Wall-clock time of the most recent poll-loop iteration (watchdog evidence). */
    private volatile long lastPollAtMs = 0L;
    private volatile String statusMessage = "停止中";
    /** e.g. "22:41 read ✓" — last completed command, for banner/notification. */
    private volatile String lastOperationSummary;
    private volatile Runnable operationListener;
    private Thread workerThread;
    private final java.util.concurrent.atomic.AtomicReference<HttpURLConnection>
            activeConn = new java.util.concurrent.atomic.AtomicReference<>();
    /** Serializes command execution across generations/channels. */
    private final java.util.concurrent.Semaphore execLock =
            new java.util.concurrent.Semaphore(1);

    public BrowserBridgeClient(Context context, int tabIndex) {
        this(context, tabIndex, tabIndex, false);
    }

    public BrowserBridgeClient(Context context, int tabIndex,
                               int configTabIndex, boolean stealth) {
        this.appContext = context.getApplicationContext();
        this.tabIndex = tabIndex;
        this.configTabIndex = configTabIndex;
        this.stealth = stealth;
    }

    public String getStatusMessage() {
        return statusMessage;
    }

    /** Most recent poll-loop iteration time (ms since epoch), 0 if never. */
    public long getLastPollAtMs() {
        return lastPollAtMs;
    }

    /** True while a bridge loop is supposed to be running (config was ready). */
    public boolean isRunning() {
        return running;
    }

    public String getLastOperationSummary() {
        return lastOperationSummary;
    }

    /** Called (on a bridge thread) after each completed command. */
    public void setOperationListener(Runnable listener) {
        this.operationListener = listener;
    }

    private void recordOperation(String action, boolean ok, String detail) {
        java.text.SimpleDateFormat fmt =
                new java.text.SimpleDateFormat("HH:mm", java.util.Locale.JAPAN);
        lastOperationSummary = fmt.format(new java.util.Date())
                + " " + action + (ok ? " ✓" : " ✗");
        AuditLog.append(appContext, tabIndex, action, ok, detail);
        Runnable r = operationListener;
        if (r != null) {
            try {
                r.run();
            } catch (Exception ignored) {
            }
        }
    }

    /** Audit detail: the target/page URL when known, else the error text. */
    private static String operationDetail(JSONObject cmd, JSONObject result) {
        String url = cmd.optString("url", "");
        if (url.isEmpty()) url = result.optString("url", "");
        if (!url.isEmpty()) return url;
        return result.optString("error", "");
    }

    /**
     * Reloads settings from disk for each command so menu toggles
     * (humanMode, allowedDomains, allowEval, ...) take effect without
     * restarting the bridge loop. Relay channels/token still come from
     * the loop config; changing those restarts the loop via settings save.
     */
    private BridgeConfig freshConfig(BridgeConfig loopCfg) {
        try {
            BridgeConfig fresh = BridgeConfig.load(appContext, configTabIndex);
            return new BridgeConfig(loopCfg.enabled, loopCfg.relayUrl, loopCfg.token,
                    fresh.allowEval, loopCfg.gasUrl, loopCfg.workersUrl,
                    fresh.uaCompat, fresh.allowedDomains, fresh.adBlock,
                    fresh.humanMode);
        } catch (Exception e) {
            return loopCfg;
        }
    }

    public synchronized void startOrReload() {
        stopThreads();
        BridgeConfig loaded = BridgeConfig.load(appContext, configTabIndex);
        // Stealth runs only while the user has it open, so the tab's
        // bridge on/off switch does not gate it.
        final BridgeConfig cfg = stealth && !loaded.enabled
                ? new BridgeConfig(true, loaded.relayUrl, loaded.token,
                        loaded.allowEval, loaded.gasUrl, loaded.workersUrl,
                        loaded.uaCompat, loaded.allowedDomains, loaded.adBlock,
                        loaded.humanMode)
                : loaded;
        if (!cfg.isReady()) {
            statusMessage = cfg.enabled ? "設定不足（合言葉と中継 URL を確認してください）" : "OFF";
            return;
        }
        running = true;
        final long gen = generation.incrementAndGet();
        // Stamp now so the keep-alive watchdog does not immediately treat a
        // fresh (re)start as stalled.
        lastPollAtMs = System.currentTimeMillis();
        if (cfg.hasRelayChannels()) {
            statusMessage = cfg.channelLabel(cfg.mainChannelUrl()) + " へ接続中...";
        } else if (cfg.isNtfyMode()) {
            statusMessage = "ntfy.sh へ接続中...";
        } else {
            statusMessage = "中継サーバーへ接続中...";
        }
        workerThread = new Thread(new Runnable() {
            @Override
            public void run() {
                if (cfg.hasRelayChannels()) {
                    relayPollLoop(cfg, gen);
                } else if (cfg.isNtfyMode()) {
                    ntfyStreamLoop(cfg, gen);
                } else {
                    customRelayPollLoop(cfg, gen);
                }
            }
        }, "house-bridge-tab" + tabIndex);
        workerThread.setDaemon(true);
        workerThread.start();
    }

    public synchronized void stop() {
        stopThreads();
        statusMessage = "停止中";
    }

    private synchronized void stopThreads() {
        running = false;
        generation.incrementAndGet();
        HttpURLConnection c = activeConn.getAndSet(null);
        if (c != null) {
            try {
                c.disconnect();
            } catch (Exception ignored) {
            }
        }
        if (workerThread != null) {
            workerThread.interrupt();
            workerThread = null;
        }
    }

    // ------------------------------------------------------------------
    // Mode 1: GAS-protocol relays (Apps Script / Cloudflare Workers) E2EE polling.
    // v2.7.0: up to two channels. Main polls adaptively (1.5s active / 5s idle);
    // the sub channel (registered only when both URLs are set) watches every
    // 60s and boosts to 1.5s for 150s after it delivers a command, so a
    // one-way outage on the main channel heals without draining the battery.
    // v2.7.2: the boost is now one shared 5-minute activity window — activity
    // on either channel accelerates both, and each result envelope carries an
    // activeUntil hint so the CLI can shorten its failover waits while the
    // phone is known to be polling fast.
    // ------------------------------------------------------------------
    private static final class RelayChannel {
        final String url;
        final String label;
        final boolean gasHostRestricted;
        final boolean main;
        long nextPollAtMs = 0L;
        long lastActivityAtMs = 0L;
        long backoffMs = 2000L;

        RelayChannel(String url, String label, boolean main) {
            this.url = url;
            this.label = label;
            this.main = main;
            this.gasHostRestricted = BridgeConfig.isGasUrl(url);
        }
    }

    /** Long commands (recipes up to 150s) must not look stalled to the
     *  keep-alive watchdog: refresh the poll heartbeat while executing. */
    private JSONObject executeWithHeartbeat(TabWebViewHolder holder,
                                            final BridgeConfig cfg,
                                            final JSONObject cmd) {
        final java.util.concurrent.atomic.AtomicBoolean done =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final long execGen = generation.get();
        Thread beat = new Thread(new Runnable() {
            @Override
            public void run() {
                long beatStart = System.currentTimeMillis();
                while (!done.get() && generation.get() == execGen
                        && System.currentTimeMillis() - beatStart < 180_000L) {
                    lastPollAtMs = System.currentTimeMillis();
                    try {
                        Thread.sleep(10_000L);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        });
        beat.setDaemon(true);
        beat.start();
        boolean acquired = false;
        try {
            execLock.acquire();
            acquired = true;
            return BrowserAutomationEngine.execute(holder, freshConfig(cfg), cmd);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            JSONObject err = new JSONObject();
            try {
                err.put("ok", false);
                err.put("error", "interrupted while waiting to execute");
            } catch (Exception ignored) {
            }
            return err;
        } finally {
            if (acquired) execLock.release();
            done.set(true);
            beat.interrupt();
            if (generation.get() == execGen) {
                lastPollAtMs = System.currentTimeMillis();
            }
        }
    }

    private void relayPollLoop(BridgeConfig cfg, long gen) {
        String chan;
        try {
            chan = BridgeCrypto.deriveTopic(cfg.token,
                    stealth ? "gas-stealth" : "gas", 0);
        } catch (Exception e) {
            statusMessage = "暗号初期化エラー: " + e.getMessage();
            return;
        }

        java.util.ArrayList<RelayChannel> channels = new java.util.ArrayList<>();
        String mainUrl = cfg.mainChannelUrl();
        channels.add(new RelayChannel(mainUrl, cfg.channelLabel(mainUrl), true));
        String subUrl = cfg.subChannelUrl();
        if (!subUrl.isEmpty()) {
            channels.add(new RelayChannel(subUrl, cfg.channelLabel(subUrl), false));
        }

        while (running && generation.get() == gen && !Thread.currentThread().isInterrupted()) {
            lastPollAtMs = System.currentTimeMillis();
            long now = System.currentTimeMillis();
            long sleepMs = Long.MAX_VALUE;
            for (RelayChannel ch : channels) {
                if (ch.nextPollAtMs <= now) {
                    pollRelayChannelOnce(cfg, chan, ch);
                }
                long wait = ch.nextPollAtMs - System.currentTimeMillis();
                if (wait < sleepMs) sleepMs = wait;
            }
            if (sleepMs == Long.MAX_VALUE) sleepMs = 500L;
            if (sleepMs > 0L) {
                sleepInterruptible(Math.min(sleepMs, 1000L));
            }
        }
    }

    private void pollRelayChannelOnce(BridgeConfig cfg, String chan, RelayChannel ch) {
        long now = System.currentTimeMillis();
        try {
            String pollUrl = ch.url + "?op=poll&chan=" + chan + "&tab=" + tabIndex;
            String respText = httpGetFollowingRedirects(pollUrl, 15_000, 20_000, ch.gasHostRestricted);
            JSONObject resp = new JSONObject(respText);
            if (!resp.optBoolean("ok", false)) {
                if (ch.main) {
                    statusMessage = ch.label + " エラー: " + resp.optString("error", "unknown");
                }
                ch.nextPollAtMs = now + ch.backoffMs;
                ch.backoffMs = Math.min(15_000L, ch.backoffMs * 2L);
                return;
            }
            ch.backoffMs = 2000L;
            if (resp.optBoolean("hasCommand", false)) {
                ch.lastActivityAtMs = now;
                // Activity on either channel accelerates both: the next
                // command may arrive on the other one.
                lastActivityAnyMs = now;
                subBoostUntilMs = now + SUB_BOOST_WINDOW_MS;
                String enc = resp.optString("enc", "");
                String cmdId = resp.optString("id", "");
                handleRelayCommand(cfg, ch, chan, cmdId, enc);
                // Immediately check if another command is queued on this channel
                ch.nextPollAtMs = System.currentTimeMillis();
                return;
            }
            if (ch.main && !statusMessage.startsWith("待機中（最終実行:")) {
                statusMessage = "待機中（" + ch.label + " 接続OK）";
            }
            long interval;
            if (ch.main) {
                interval = (now - lastActivityAnyMs) < GAS_ACTIVE_WINDOW_MS
                        ? GAS_ACTIVE_INTERVAL_MS
                        : GAS_IDLE_INTERVAL_MS;
            } else {
                interval = now < subBoostUntilMs ? GAS_ACTIVE_INTERVAL_MS : SUB_IDLE_INTERVAL_MS;
            }
            ch.nextPollAtMs = now + interval;
        } catch (Exception e) {
            if (!running) return;
            if (ch.main) {
                statusMessage = ch.label + " 再接続待機中 (" + e.getClass().getSimpleName() + ")";
            }
            ch.nextPollAtMs = System.currentTimeMillis() + ch.backoffMs;
            ch.backoffMs = Math.min(15_000L, ch.backoffMs * 2L);
        }
    }

    private void handleRelayCommand(BridgeConfig cfg, RelayChannel ch, String chan,
                                    String fallbackId, String encPayload) {
        try {
            String jsonStr = BridgeCrypto.decryptJson(cfg.token, encPayload);
            JSONObject cmd = new JSONObject(jsonStr);
            long ts = cmd.optLong("ts", 0L);
            long now = System.currentTimeMillis() / 1000L;
            if (ts <= 0 || Math.abs(now - ts) > 300L) {
                return;
            }
            if (cmd.has("tab") && cmd.optInt("tab", -1) != tabIndex) return;
            if (cmd.has("dir") && !"cmd".equals(cmd.optString("dir", ""))) return;
            String cmdId = cmd.optString("id", "");
            if (cmdId.isEmpty()) return;
            if (!cmdId.isEmpty()) {
                boolean duplicate;
                synchronized (processedGasCmdIds) {
                    duplicate = processedGasCmdIds.contains(cmdId);
                    if (!duplicate) {
                        processedGasCmdIds.add(cmdId);
                        while (processedGasCmdIds.size() > MAX_PROCESSED_CMD_IDS) {
                            java.util.Iterator<String> it = processedGasCmdIds.iterator();
                            it.next();
                            it.remove();
                        }
                    }
                }
                if (duplicate) {
                    // Same command delivered again (e.g. CLI failover resend on the
                    // other channel): re-post the cached result here, never re-execute.
                    String cached;
                    synchronized (recentResults) {
                        cached = recentResults.get(cmdId);
                    }
                    if (cached != null) {
                        postResultToChannel(cfg, ch, chan, cmdId, cached);
                        statusMessage = "待機中（重複コマンドへ結果を再送）";
                    }
                    return;
                }
            }
            String action = cmd.optString("action", "");
            statusMessage = "実行中: " + action;

            TabWebViewHolder holder = TabWebViewHolder.getOrCreate(appContext, tabIndex);
            JSONObject result = executeWithHeartbeat(holder, cfg, cmd);

            // Finishing a command is activity too: the fast window runs from
            // here, and the CLI is told how long it lasts (epoch seconds).
            lastActivityAnyMs = System.currentTimeMillis();
            subBoostUntilMs = lastActivityAnyMs + SUB_BOOST_WINDOW_MS;

            JSONObject envelope = new JSONObject();
            envelope.put("id", cmdId);
            envelope.put("tab", tabIndex);
            envelope.put("ts", System.currentTimeMillis() / 1000L);
            envelope.put("activeUntil", (lastActivityAnyMs + GAS_ACTIVE_WINDOW_MS) / 1000L);
            envelope.put("result", result);
            String encResult = encryptResultFittingGas(cfg.token, envelope, result);
            if (!cmdId.isEmpty()) {
                synchronized (recentResults) {
                    recentResults.put(cmdId, encResult);
                    while (recentResults.size() > MAX_CACHED_RESULTS) {
                        java.util.Iterator<String> it = recentResults.keySet().iterator();
                        it.next();
                        it.remove();
                    }
                }
            }

            String postErr = postResultToChannel(cfg, ch, chan, cmdId, encResult);
            if (postErr == null) {
                statusMessage = "待機中（最終実行: " + action + "）";
            } else {
                statusMessage = ch.label + " 結果送信失敗: " + postErr;
            }
            recordOperation(action, postErr == null && result.optBoolean("ok", false),
                    operationDetail(cmd, result));
        } catch (Exception e) {
            statusMessage = "コマンド処理エラー: " + e.getClass().getSimpleName();
        }
    }

    /** Posts an encrypted result envelope to the channel the command arrived on. */
    private String postResultToChannel(BridgeConfig cfg, RelayChannel ch, String chan,
                                       String cmdId, String encResult) throws Exception {
        JSONObject postBody = new JSONObject();
        postBody.put("op", "result");
        postBody.put("chan", chan);
        postBody.put("tab", tabIndex);
        postBody.put("id", cmdId);
        postBody.put("enc", encResult);
        return postGasJsonWithRetry(ch.url, postBody.toString(), ch.gasHostRestricted);
    }

    /**
     * GAS CacheService values are limited to ~100KB, so trim the result's
     * text/elements step by step until the encrypted payload fits ~95KB
     * (same strategy as encryptResultFittingNtfy, with a GAS-sized budget).
     */
    private String encryptResultFittingGas(String secret, JSONObject envelope, JSONObject result)
            throws Exception {
        String enc = BridgeCrypto.encryptJson(secret, envelope.toString());
        if (enc.length() <= GAS_MAX_RESULT_CHARS) return enc;
        int[] charLimits = new int[]{60000, 30000, 12000, 4000, 1000, 300};
        for (int limit : charLimits) {
            if (result.has("text")) {
                String t = result.optString("text", "");
                if (t.length() > limit) {
                    result.put("text", t.substring(0, limit) + "\n...(省略)");
                }
            }
            if (result.has("outline")) {
                String ol = result.optString("outline", "");
                int olimit = Math.min(limit, 12000);
                if (ol.length() > olimit) {
                    result.put("outline", ol.substring(0, olimit) + "\n...(省略)");
                }
            }
            if (result.has("cards")) {
                JSONArray cds = result.optJSONArray("cards");
                int keepC = limit <= 4000 ? 10 : (limit <= 12000 ? 20 : 40);
                if (cds != null && cds.length() > keepC) {
                    JSONArray keptC = new JSONArray();
                    for (int i = 0; i < keepC; i++) keptC.put(cds.get(i));
                    result.put("cards", keptC);
                }
            }
            if (limit <= 12000 && result.has("elements")) {
                JSONArray els = result.optJSONArray("elements");
                int keep = limit <= 4000 ? 25 : 50;
                if (els != null && els.length() > keep) {
                    JSONArray trimmed = new JSONArray();
                    for (int i = 0; i < keep; i++) trimmed.put(els.get(i));
                    result.put("elements", trimmed);
                }
            }
            enc = BridgeCrypto.encryptJson(secret, envelope.toString());
            if (enc.length() <= GAS_MAX_RESULT_CHARS) return enc;
        }
        return enc;
    }

    private String postGasJsonWithRetry(String urlStr, String jsonBody, boolean restrictToGasHosts) {
        byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
        String lastErr = "unknown";
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                String respText = httpPostGasFollowingRedirects(urlStr, bytes, restrictToGasHosts);
                JSONObject resp = new JSONObject(respText);
                if (resp.optBoolean("ok", false)) {
                    return null;
                }
                lastErr = resp.optString("error", "GAS ok=false");
            } catch (Exception e) {
                lastErr = e.getClass().getSimpleName();
            }
            sleepInterruptible(1000L * attempt);
        }
        return lastErr;
    }

    /**
     * Explicit redirect follower for GET (handles Google Apps Script's 302 -> script.googleusercontent.com).
     * When restrictToGasHosts is true (GAS mode only), every URL in the chain must
     * be https and hosted on script.google.com / script.googleusercontent.com.
     */
    private String httpGetFollowingRedirects(String urlStr, int connectMs, int readMs) throws Exception {
        return httpGetFollowingRedirects(urlStr, connectMs, readMs, false);
    }

    private String httpGetFollowingRedirects(String urlStr, int connectMs, int readMs,
                                             boolean restrictToGasHosts) throws Exception {
        String current = urlStr;
        for (int hops = 0; hops < 5; hops++) {
            if (restrictToGasHosts) {
                validateGasHost(current);
            }
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(current).openConnection();
                activeConn.set(conn);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(connectMs);
                conn.setReadTimeout(readMs);
                conn.setRequestProperty("Accept", "application/json");
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.isEmpty()) {
                        throw new Exception("Redirect without Location");
                    }
                    URL next = new URL(new URL(current), loc);
                    if (restrictToGasHosts) {
                        validateGasHost(next.toString());
                    }
                    current = next.toString();
                    continue;
                }
                if (code < 200 || code >= 300) {
                    throw new Exception("HTTP " + code);
                }
                return readAll(conn.getInputStream());
            } finally {
                if (conn != null) conn.disconnect();
                activeConn.compareAndSet(conn, null);
            }
        }
        throw new Exception("Too many redirects");
    }

    /**
     * GAS executes doPost() and responds with 302 -> script.googleusercontent.com (which expects GET).
     */
    private String httpPostGasFollowingRedirects(String urlStr, byte[] bodyBytes,
                                                 boolean restrictToGasHosts) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            activeConn.set(conn);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(20_000);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setFixedLengthStreamingMode(bodyBytes.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bodyBytes);
            }
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                activeConn.compareAndSet(conn, null);
                if (loc == null || loc.isEmpty()) {
                    return "{\"ok\":true}";
                }
                return httpGetFollowingRedirects(loc, 15_000, 20_000, restrictToGasHosts);
            }
            if (code < 200 || code >= 300) {
                throw new Exception("HTTP " + code);
            }
            return readAll(conn.getInputStream());
        } finally {
            if (conn != null) conn.disconnect();
            activeConn.compareAndSet(conn, null);
        }
    }

    /** GAS mode may only ever talk to Google Apps Script hosts over https. */
    private static void validateGasHost(String urlStr) throws Exception {
        URL u = new URL(urlStr);
        if (!"https".equals(u.getProtocol())) {
            throw new Exception("Blocked non-https URL in GAS mode");
        }
        String host = u.getHost();
        if (!"script.google.com".equals(host)
                && !"script.googleusercontent.com".equals(host)) {
            throw new Exception("Blocked unexpected host in GAS mode: " + host);
        }
    }

    // ------------------------------------------------------------------
    // Mode 2: Serverless ntfy.sh E2EE NDJSON streaming
    // ------------------------------------------------------------------
    private void ntfyStreamLoop(BridgeConfig cfg, long gen) {
        long backoffMs = 2000L;
        String lastMsgId = null;
        String cmdTopic;
        String resTopic;
        try {
            cmdTopic = BridgeCrypto.deriveTopic(cfg.token, "cmd", tabIndex);
            resTopic = BridgeCrypto.deriveTopic(cfg.token, "res", tabIndex);
        } catch (Exception e) {
            statusMessage = "暗号初期化エラー: " + e.getMessage();
            return;
        }

        while (running && generation.get() == gen && !Thread.currentThread().isInterrupted()) {
            lastPollAtMs = System.currentTimeMillis();
            HttpURLConnection conn = null;
            try {
                String streamUrl = BridgeConfig.DEFAULT_NTFY_BASE + "/" + cmdTopic + "/json"
                        + (lastMsgId != null ? ("?since=" + lastMsgId) : "");
                conn = (HttpURLConnection) new URL(streamUrl).openConnection();
                activeConn.set(conn);
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(15_000);
                conn.setReadTimeout(75_000);
                conn.setRequestProperty("Accept", "application/x-ndjson");

                int code = conn.getResponseCode();
                if (code != 200) {
                    statusMessage = "ntfy 接続エラー (" + code + ")";
                } else {
                    backoffMs = 2000L;
                    try (BufferedReader br = new BufferedReader(
                            new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while (running && generation.get() == gen && (line = br.readLine()) != null) {
                            // Any received line (incl. keepalive) proves the stream lives.
                            lastPollAtMs = System.currentTimeMillis();
                            if (line.trim().isEmpty()) continue;
                            JSONObject ev = new JSONObject(line);
                            String type = ev.optString("event", "");
                            if ("open".equals(type) || "keepalive".equals(type)) {
                                if (!statusMessage.startsWith("実行中")) {
                                    statusMessage = "待機中（ntfy 接続OK）";
                                }
                                continue;
                            }
                            if (!"message".equals(type)) continue;
                            String msgId = ev.optString("id", "");
                            if (!msgId.isEmpty()) lastMsgId = msgId;
                            handleNtfyCommand(cfg, resTopic, ev.optString("message", ""));
                        }
                    }
                }
            } catch (Exception e) {
                if (!running) break;
                statusMessage = "ntfy 再接続待機中 (" + e.getClass().getSimpleName() + ")";
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Exception ignored) {}
                }
                activeConn.compareAndSet(conn, null);
            }
            if (!running) break;
            sleepInterruptible(backoffMs);
            backoffMs = Math.min(15_000L, backoffMs * 2L);
        }
    }

    private void handleNtfyCommand(BridgeConfig cfg, String resTopic, String encPayload) {
        try {
            String jsonStr = BridgeCrypto.decryptJson(cfg.token, encPayload);
            JSONObject cmd = new JSONObject(jsonStr);
            long ts = cmd.optLong("ts", 0L);
            long now = System.currentTimeMillis() / 1000L;
            if (ts <= 0 || Math.abs(now - ts) > 180L) return;
            if (cmd.has("tab") && cmd.optInt("tab", -1) != tabIndex) return;
            if (cmd.has("dir") && !"cmd".equals(cmd.optString("dir", ""))) return;

            String cmdId = cmd.optString("id", "");
            if (cmdId.isEmpty()) return;
            if (!cmdId.isEmpty()) {
                boolean duplicate;
                synchronized (processedGasCmdIds) {
                    duplicate = processedGasCmdIds.contains(cmdId);
                    if (!duplicate) {
                        processedGasCmdIds.add(cmdId);
                        while (processedGasCmdIds.size() > MAX_PROCESSED_CMD_IDS) {
                            java.util.Iterator<String> it = processedGasCmdIds.iterator();
                            it.next();
                            it.remove();
                        }
                    }
                }
                if (duplicate) return; // replay: never re-execute
            }
            String action = cmd.optString("action", "");
            statusMessage = "実行中: " + action;

            TabWebViewHolder holder = TabWebViewHolder.getOrCreate(appContext, tabIndex);
            JSONObject result = executeWithHeartbeat(holder, cfg, cmd);

            String encryptedResult = encryptResultFittingNtfy(cfg.token, cmdId, result);
            boolean sent = publishNtfyWithRetry(resTopic, encryptedResult);
            statusMessage = sent
                    ? ("待機中（最終実行: " + action + "）")
                    : ("結果送信失敗（ntfy）: " + action);
            recordOperation(action, sent && result.optBoolean("ok", false),
                    operationDetail(cmd, result));
        } catch (Exception e) {
            statusMessage = "コマンド処理エラー: " + e.getClass().getSimpleName();
        }
    }

    private String encryptResultFittingNtfy(String secret, String cmdId, JSONObject result)
            throws Exception {
        JSONObject envelope = new JSONObject();
        envelope.put("id", cmdId);
        envelope.put("tab", tabIndex);
        envelope.put("ts", System.currentTimeMillis() / 1000L);
        envelope.put("result", result);

        String enc = BridgeCrypto.encryptJson(secret, envelope.toString());
        if (enc.length() <= NTFY_MAX_BODY_BYTES) return enc;
        int[] charLimits = new int[]{3500, 1800, 800, 300};
        for (int limit : charLimits) {
            if (result.has("text")) {
                String t = result.optString("text", "");
                if (t.length() > limit) {
                    result.put("text", t.substring(0, limit) + "\n...(省略)");
                }
            }
            if (limit <= 800 && result.has("elements")) {
                JSONArray els = result.optJSONArray("elements");
                if (els != null && els.length() > 25) {
                    JSONArray trimmed = new JSONArray();
                    for (int i = 0; i < 25; i++) trimmed.put(els.get(i));
                    result.put("elements", trimmed);
                }
            }
            enc = BridgeCrypto.encryptJson(secret, envelope.toString());
            if (enc.length() <= NTFY_MAX_BODY_BYTES) return enc;
        }
        return enc;
    }

    private boolean publishNtfyWithRetry(String resTopic, String bodyText) {
        byte[] bytes = bodyText.getBytes(StandardCharsets.UTF_8);
        String url = BridgeConfig.DEFAULT_NTFY_BASE + "/" + resTopic;
        for (int attempt = 1; attempt <= 3; attempt++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(10_000);
                conn.setReadTimeout(15_000);
                conn.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
                conn.setRequestProperty("X-Cache", "yes");
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
                int code = conn.getResponseCode();
                if (code >= 200 && code < 300) return true;
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
            sleepInterruptible(1000L * attempt);
        }
        return false;
    }

    // ------------------------------------------------------------------
    // Mode 3: Custom HTTPS Relay (relay_server.py)
    // ------------------------------------------------------------------
    private void customRelayPollLoop(BridgeConfig cfg, long gen) {
        long backoffMs = 2000L;
        while (running && generation.get() == gen && !Thread.currentThread().isInterrupted()) {
            lastPollAtMs = System.currentTimeMillis();
            HttpURLConnection conn = null;
            try {
                String pollUrl = cfg.relayUrl + "/poll?tab=" + tabIndex + "&timeout=25";
                conn = (HttpURLConnection) new URL(pollUrl).openConnection();
                activeConn.set(conn);
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(10_000);
                conn.setReadTimeout(35_000);
                conn.setRequestProperty("Authorization", "Bearer " + cfg.token);
                conn.setRequestProperty("Accept", "application/json");

                int code = conn.getResponseCode();
                if (code == 204) {
                    statusMessage = "待機中（接続OK）";
                    backoffMs = 2000L;
                    conn.disconnect();
                    activeConn.compareAndSet(conn, null);
                    continue;
                }
                if (code == 200) {
                    String body = readAll(conn.getInputStream());
                    conn.disconnect();
                    activeConn.compareAndSet(conn, null);
                    backoffMs = 2000L;

                    JSONObject cmd = new JSONObject(body);
                    long cmdTs = cmd.optLong("ts", 0L);
                    long nowSec = System.currentTimeMillis() / 1000L;
                    if (cmdTs <= 0 || Math.abs(nowSec - cmdTs) > 300L) {
                        continue;
                    }
                    String cmdId = cmd.optString("id", "");
                    if (!cmdId.isEmpty()) {
                        boolean duplicate;
                        synchronized (processedGasCmdIds) {
                            duplicate = processedGasCmdIds.contains(cmdId);
                            if (!duplicate) {
                                processedGasCmdIds.add(cmdId);
                                while (processedGasCmdIds.size() > MAX_PROCESSED_CMD_IDS) {
                                    java.util.Iterator<String> it = processedGasCmdIds.iterator();
                                    it.next();
                                    it.remove();
                                }
                            }
                        }
                        if (duplicate) continue; // replay: never re-execute
                    }
                    String action = cmd.optString("action", "");
                    statusMessage = "実行中: " + action;

                    TabWebViewHolder holder = TabWebViewHolder.getOrCreate(appContext, tabIndex);
                    JSONObject result = executeWithHeartbeat(holder, cfg, cmd);
                    String postErr = postCustomResultWithRetry(cfg, cmdId, result);
                    statusMessage = postErr == null
                            ? ("待機中（最終実行: " + action + "）")
                            : ("結果送信失敗: " + postErr);
                    recordOperation(action, postErr == null && result.optBoolean("ok", false),
                            operationDetail(cmd, result));
                    continue;
                }
                statusMessage = (code == 401 || code == 403)
                        ? ("認証エラー (" + code + ")")
                        : ("中継サーバー応答エラー (" + code + ")");
                conn.disconnect();
                activeConn.compareAndSet(conn, null);
            } catch (Exception e) {
                if (!running) break;
                statusMessage = "再接続待機中 (" + e.getClass().getSimpleName() + ")";
            } finally {
                activeConn.compareAndSet(conn, null);
            }
            sleepInterruptible(backoffMs);
            backoffMs = Math.min(15_000L, backoffMs * 2L);
        }
    }

    private String postCustomResultWithRetry(BridgeConfig cfg, String cmdId, JSONObject result) {
        String lastErr = "unknown";
        for (int attempt = 1; attempt <= 3; attempt++) {
            HttpURLConnection conn = null;
            try {
                JSONObject payload = new JSONObject();
                payload.put("id", cmdId);
                payload.put("tab", tabIndex);
                payload.put("result", result);
                byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);

                conn = (HttpURLConnection) new URL(cfg.relayUrl + "/result").openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(10_000);
                conn.setReadTimeout(15_000);
                conn.setRequestProperty("Authorization", "Bearer " + cfg.token);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
                int code = conn.getResponseCode();
                if (code >= 200 && code < 300) return null;
                lastErr = "HTTP " + code;
            } catch (Exception e) {
                lastErr = e.getClass().getSimpleName();
            } finally {
                if (conn != null) conn.disconnect();
            }
            sleepInterruptible(1000L * attempt);
        }
        return lastErr;
    }

    private void sleepInterruptible(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static String readAll(InputStream is) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line);
            }
        }
        return sb.toString();
    }
}
