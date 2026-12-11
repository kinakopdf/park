package jp.kinako.house;

import android.content.Context;
import android.content.res.Configuration;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Properties;

/**
 * Per-tab chat background settings (theme color / wallpaper image),
 * stored next to the bridge config in the app's private files dir.
 *
 * The wallpaper itself lives in chat_bg_tab<N>.jpg (downscaled JPEG,
 * written by BaseTabActivity); this class only holds the small settings.
 */
public final class ChatBgConfig {

    public static final String MODE_OFF = "off";
    public static final String MODE_COLOR = "color";
    public static final String MODE_IMAGE = "image";

    public final String mode;
    public final String color;
    /** "light" = white overlay, "dark" = black overlay (image mode). */
    public final String overlayTone;
    /** Overlay opacity percent, 0-85. */
    public final int overlayAlpha;

    public ChatBgConfig(String mode, String color, String overlayTone, int overlayAlpha) {
        this.mode = MODE_COLOR.equals(mode) || MODE_IMAGE.equals(mode) ? mode : MODE_OFF;
        this.color = color != null && color.matches("#[0-9a-fA-F]{6}")
                ? color.toUpperCase(java.util.Locale.ROOT) : "#F5ECD7";
        this.overlayTone = "dark".equals(overlayTone) ? "dark" : "light";
        this.overlayAlpha = Math.max(0, Math.min(85, overlayAlpha));
    }

    public boolean isActive() {
        return !MODE_OFF.equals(mode);
    }

    private static File propsFile(Context ctx, int tab) {
        return new File(ctx.getFilesDir(), "chat_bg_tab" + tab + ".properties");
    }

    public static File imageFile(Context ctx, int tab) {
        return new File(ctx.getFilesDir(), "chat_bg_tab" + tab + ".jpg");
    }

    public static File tempImageFile(Context ctx, int tab) {
        return new File(ctx.getFilesDir(), "chat_bg_tab" + tab + ".tmp.jpg");
    }

    public static ChatBgConfig load(Context ctx, int tab) {
        boolean night = (ctx.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        String mode = MODE_OFF;
        String color = "#F5ECD7";
        String tone = night ? "dark" : "light";
        int alpha = 55;
        File f = propsFile(ctx, tab);
        if (f.exists()) {
            Properties p = new Properties();
            FileInputStream in = null;
            try {
                in = new FileInputStream(f);
                p.load(in);
                mode = p.getProperty("mode", mode);
                color = p.getProperty("color", color);
                tone = p.getProperty("overlayTone", tone);
                alpha = Integer.parseInt(p.getProperty("overlayAlpha", "55"));
            } catch (Exception ignored) {
            } finally {
                if (in != null) {
                    try { in.close(); } catch (Exception ignored) {}
                }
            }
        }
        return new ChatBgConfig(mode, color, tone, alpha);
    }

    public static void save(Context ctx, int tab, ChatBgConfig cfg) {
        Properties p = new Properties();
        p.setProperty("mode", cfg.mode);
        p.setProperty("color", cfg.color);
        p.setProperty("overlayTone", cfg.overlayTone);
        p.setProperty("overlayAlpha", String.valueOf(cfg.overlayAlpha));
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(propsFile(ctx, tab));
            p.store(out, "park chat background tab " + tab);
        } catch (Exception ignored) {
        } finally {
            if (out != null) {
                try { out.close(); } catch (Exception ignored) {}
            }
        }
    }
}
