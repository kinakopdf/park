package jp.kinako.house;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Properties;

/**
 * Per-tab bridge configuration supporting 3 modes automatically by relayUrl:
 *  1) GAS E2EE mode (recommended, zero server rental):
 *     relayUrl starts with https://script.google.com/
 *  2) ntfy.sh E2EE mode (zero account):
 *     relayUrl is empty or https://ntfy.sh
 *  3) Custom HTTPS relay mode (relay_server.py):
 *     any other https:// URL
 */
public final class BridgeConfig {

    public static final String DEFAULT_NTFY_BASE = "https://ntfy.sh";

    public final boolean enabled;
    public final String relayUrl;
    public final String token; // shared secret (GAS / ntfy E2EE) or Bearer token (custom relay)
    public final boolean allowEval;

    public BridgeConfig(boolean enabled, String relayUrl, String token, boolean allowEval) {
        this.enabled = enabled;
        this.relayUrl = normalizeUrl(relayUrl);
        this.token = token != null ? token.trim() : "";
        this.allowEval = allowEval;
    }

    public boolean isGasMode() {
        return relayUrl.startsWith("https://script.google.com/")
                || relayUrl.startsWith("https://script.googleusercontent.com/");
    }

    public boolean isNtfyMode() {
        return relayUrl.isEmpty() || relayUrl.equals(DEFAULT_NTFY_BASE);
    }

    public boolean isReady() {
        if (!enabled || token.isEmpty()) {
            return false;
        }
        return isGasMode() || isNtfyMode() || relayUrl.startsWith("https://");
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
        return new BridgeConfig(enabled, url, token, allowEval);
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
