package jp.kinako.house;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Properties;

/**
 * Per-tab bridge configuration.
 *
 * v2.7.0: two GAS-protocol relay channels can be registered (gasUrl / workersUrl).
 * Priority is automatic (no manual switch):
 *  - workersUrl set        -> Workers is the main channel
 *  - gasUrl also set       -> Apps Script becomes the sub channel (slow watch)
 *  - only gasUrl set       -> Apps Script is the main channel
 * Legacy single relayUrl configs keep working: a GAS or workers.dev relayUrl is
 * adopted into the matching channel field; ntfy.sh / custom relays stay legacy.
 */
public final class BridgeConfig {

    public static final String DEFAULT_NTFY_BASE = "https://ntfy.sh";

    public final boolean enabled;
    public final String relayUrl;
    public final String token; // shared secret (GAS / ntfy E2EE) or Bearer token (custom relay)
    public final boolean allowEval;
    public final String gasUrl;
    public final String workersUrl;
    /**
     * Browser compatibility mode: strip "; wv" from the in-app browser's
     * User-Agent so sites that reject embedded WebViews (notably Google
     * sign-in) treat it like Chrome. Default ON.
     */
    public final boolean uaCompat;
    /**
     * Optional domain allowlist for bridge operations, comma-separated
     * (e.g. "amazon.co.jp, x.com"). Empty = unrestricted. When set, the
     * bridge may only open / operate on those domains (subdomains included).
     * The user's own manual browsing is not affected.
     */
    public final String allowedDomains;
    /**
     * Simple ad/tracker blocking for the in-app browser only (never the
     * Muse view, never main-frame navigations). Default ON.
     */
    public final boolean adBlock;
    /**
     * Human-like operation tempo: smooth scroll + jittered real touch
     * events for clicks, chunked typing, stepped scrolling, and pauses
     * between recipe steps. Default OFF (proven instant path stays default).
     */
    public final boolean humanMode;

    public BridgeConfig(boolean enabled, String relayUrl, String token, boolean allowEval) {
        this(enabled, relayUrl, token, allowEval, "", "", true, "", true, false);
    }

    public BridgeConfig(boolean enabled, String relayUrl, String token, boolean allowEval,
                        String gasUrl, String workersUrl) {
        this(enabled, relayUrl, token, allowEval, gasUrl, workersUrl, true, "", true, false);
    }

    public BridgeConfig(boolean enabled, String relayUrl, String token, boolean allowEval,
                        String gasUrl, String workersUrl, boolean uaCompat) {
        this(enabled, relayUrl, token, allowEval, gasUrl, workersUrl, uaCompat, "", true, false);
    }

    public BridgeConfig(boolean enabled, String relayUrl, String token, boolean allowEval,
                        String gasUrl, String workersUrl, boolean uaCompat,
                        String allowedDomains) {
        this(enabled, relayUrl, token, allowEval, gasUrl, workersUrl, uaCompat,
                allowedDomains, true, false);
    }

    public BridgeConfig(boolean enabled, String relayUrl, String token, boolean allowEval,
                        String gasUrl, String workersUrl, boolean uaCompat,
                        String allowedDomains, boolean adBlock) {
        this(enabled, relayUrl, token, allowEval, gasUrl, workersUrl, uaCompat,
                allowedDomains, adBlock, false);
    }

    public BridgeConfig(boolean enabled, String relayUrl, String token, boolean allowEval,
                        String gasUrl, String workersUrl, boolean uaCompat,
                        String allowedDomains, boolean adBlock, boolean humanMode) {
        this.enabled = enabled;
        this.token = token != null ? token.trim() : "";
        this.allowEval = allowEval;
        this.uaCompat = uaCompat;
        this.adBlock = adBlock;
        this.humanMode = humanMode;
        this.allowedDomains = allowedDomains != null ? allowedDomains.trim() : "";
        String g = normalizeUrl(gasUrl);
        String w = normalizeUrl(workersUrl);
        String r = normalizeUrl(relayUrl);
        if (g.isEmpty() && isGasUrl(r)) {
            g = r;
        }
        if (w.isEmpty() && isWorkersUrl(r)) {
            w = r;
        }
        this.gasUrl = g;
        this.workersUrl = w;
        this.relayUrl = r;
    }

    public static boolean isGasUrl(String u) {
        return u != null && (u.startsWith("https://script.google.com/")
                || u.startsWith("https://script.googleusercontent.com/"));
    }

    public static boolean isWorkersUrl(String u) {
        if (u == null || !u.startsWith("https://")) {
            return false;
        }
        return u.contains(".workers.dev/") || u.endsWith(".workers.dev");
    }

    public BridgeConfig withUaCompat(boolean value) {
        return new BridgeConfig(enabled, relayUrl, token, allowEval,
                gasUrl, workersUrl, value, allowedDomains, adBlock, humanMode);
    }

    public BridgeConfig withAdBlock(boolean value) {
        return new BridgeConfig(enabled, relayUrl, token, allowEval,
                gasUrl, workersUrl, uaCompat, allowedDomains, value, humanMode);
    }

    public BridgeConfig withHumanMode(boolean value) {
        return new BridgeConfig(enabled, relayUrl, token, allowEval,
                gasUrl, workersUrl, uaCompat, allowedDomains, adBlock, value);
    }

    public boolean isGasMode() {
        return isGasUrl(relayUrl);
    }

    public boolean isNtfyMode() {
        return relayUrl.isEmpty() || relayUrl.equals(DEFAULT_NTFY_BASE);
    }

    /** Main GAS-protocol channel URL (Workers wins), or "" if none is registered. */
    public String mainChannelUrl() {
        if (!workersUrl.isEmpty()) return workersUrl;
        if (!gasUrl.isEmpty()) return gasUrl;
        return "";
    }

    /** Sub GAS-protocol channel URL (the other one), or "" in single-channel setups. */
    public String subChannelUrl() {
        if (!workersUrl.isEmpty() && !gasUrl.isEmpty()) return gasUrl;
        return "";
    }

    public boolean hasRelayChannels() {
        return !mainChannelUrl().isEmpty();
    }

    public String channelLabel(String url) {
        return url != null && url.equals(workersUrl) ? "Workers" : "Apps Script";
    }

    /** Human-readable summary of the automatic main/sub decision, for the settings UI. */
    public String modeSummary() {
        if (!workersUrl.isEmpty() && !gasUrl.isEmpty()) {
            return "メイン：Workers / サブ：Apps Script";
        }
        if (!workersUrl.isEmpty()) {
            return "メイン：Workers";
        }
        if (!gasUrl.isEmpty()) {
            return "メイン：Apps Script";
        }
        if (isNtfyMode()) {
            return "ntfy.sh（従来モード）";
        }
        if (!relayUrl.isEmpty()) {
            return "カスタム中継（従来モード）";
        }
        return "未設定";
    }

    public boolean isReady() {
        if (!enabled || token.isEmpty()) {
            return false;
        }
        return hasRelayChannels() || isNtfyMode() || relayUrl.startsWith("https://");
    }

    private static String normalizeUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static File configFile(Context ctx, int tabIndex) {
        return new File(ctx.getApplicationContext().getFilesDir(),
                "bridge_tab" + tabIndex + ".properties");
    }

    public static BridgeConfig load(Context ctx, int tabIndex) {
        File f = configFile(ctx, tabIndex);
        Properties p = new Properties();
        if (f.exists()) {
            try (FileInputStream in = new FileInputStream(f)) {
                p.load(in);
            } catch (Exception ignored) {
            }
        }
        boolean enabled = "true".equals(p.getProperty("enabled", "false"));
        String url = p.getProperty("relayUrl", "");
        String token = p.getProperty("token", "");
        boolean allowEval = "true".equals(p.getProperty("allowEval", "false"));
        String gas = p.getProperty("gasUrl", "");
        String workers = p.getProperty("workersUrl", "");
        boolean uaCompat = !"false".equals(p.getProperty("uaCompat", "true"));
        String allowedDomains = p.getProperty("allowedDomains", "");
        boolean adBlock = !"false".equals(p.getProperty("adBlock", "true"));
        boolean humanMode = "true".equals(p.getProperty("humanMode", "false"));
        return new BridgeConfig(enabled, url, token, allowEval, gas, workers,
                uaCompat, allowedDomains, adBlock, humanMode);
    }

    public static void save(Context ctx, int tabIndex, BridgeConfig cfg) {
        File target = configFile(ctx, tabIndex);
        File tmp = new File(ctx.getApplicationContext().getFilesDir(),
                "bridge_tab" + tabIndex + ".properties.tmp." + android.os.Process.myPid());
        Properties p = new Properties();
        p.setProperty("enabled", cfg.enabled ? "true" : "false");
        p.setProperty("relayUrl", cfg.relayUrl);
        p.setProperty("token", cfg.token);
        p.setProperty("allowEval", cfg.allowEval ? "true" : "false");
        p.setProperty("gasUrl", cfg.gasUrl);
        p.setProperty("workersUrl", cfg.workersUrl);
        p.setProperty("uaCompat", cfg.uaCompat ? "true" : "false");
        p.setProperty("allowedDomains", cfg.allowedDomains);
        p.setProperty("adBlock", cfg.adBlock ? "true" : "false");
        p.setProperty("humanMode", cfg.humanMode ? "true" : "false");
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                p.store(out, "House bridge config tab" + tabIndex);
                out.getFD().sync();
            }
            if (!tmp.renameTo(target)) {
                try (FileOutputStream out = new FileOutputStream(target)) {
                    p.store(out, "House bridge config tab" + tabIndex);
                }
                tmp.delete();
            }
        } catch (Exception ignored) {
            if (tmp.exists()) tmp.delete();
        }
    }
}
