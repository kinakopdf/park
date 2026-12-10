package jp.kinako.house;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * On-device audit log of bridge operations, one file per tab.
 * Lets the user review what Muse actually did in this tab's browser.
 * Stored only in the app's private files dir; never sent anywhere.
 * Lines: epochMs \t action \t ok(1/0) \t detail
 */
public final class AuditLog {

    private static final int MAX_LINES = 200;
    private static final long TRIM_THRESHOLD_BYTES = 64 * 1024L;
    private static final int MAX_DETAIL_CHARS = 200;

    private AuditLog() {}

    private static File logFile(Context ctx, int tabIndex) {
        return new File(ctx.getApplicationContext().getFilesDir(),
                "audit_tab" + tabIndex + ".log");
    }

    public static synchronized void append(Context ctx, int tabIndex,
                                           String action, boolean ok, String detail) {
        try {
            String safeDetail = detail == null ? "" : detail
                    .replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim();
            if (safeDetail.length() > MAX_DETAIL_CHARS) {
                safeDetail = safeDetail.substring(0, MAX_DETAIL_CHARS);
            }
            String line = System.currentTimeMillis() + "\t"
                    + (action == null ? "" : action) + "\t"
                    + (ok ? "1" : "0") + "\t" + safeDetail + "\n";
            File f = logFile(ctx, tabIndex);
            try (FileOutputStream out = new FileOutputStream(f, true)) {
                out.write(line.getBytes(StandardCharsets.UTF_8));
            }
            if (f.length() > TRIM_THRESHOLD_BYTES) {
                List<String> lines = readLines(f);
                if (lines.size() > MAX_LINES) {
                    lines = lines.subList(lines.size() - MAX_LINES, lines.size());
                    try (FileOutputStream out = new FileOutputStream(f, false)) {
                        for (String l : lines) {
                            out.write((l + "\n").getBytes(StandardCharsets.UTF_8));
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // Auditing must never break command execution.
        }
    }

    /** Formatted entries, newest first. Empty list when nothing recorded yet. */
    public static synchronized List<String> readRecent(Context ctx, int tabIndex, int max) {
        List<String> out = new ArrayList<>();
        try {
            List<String> lines = readLines(logFile(ctx, tabIndex));
            SimpleDateFormat fmt = new SimpleDateFormat("MM/dd HH:mm", Locale.JAPAN);
            for (int i = lines.size() - 1; i >= 0 && out.size() < max; i--) {
                String[] parts = lines.get(i).split("\t", 4);
                if (parts.length < 3) continue;
                long ts;
                try {
                    ts = Long.parseLong(parts[0]);
                } catch (NumberFormatException e) {
                    continue;
                }
                StringBuilder sb = new StringBuilder();
                sb.append(fmt.format(new Date(ts))).append(' ')
                        .append(parts[1]).append(' ')
                        .append("1".equals(parts[2]) ? "✓" : "✗");
                if (parts.length > 3 && !parts[3].isEmpty()) {
                    sb.append(' ').append(parts[3]);
                }
                out.add(sb.toString());
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static List<String> readLines(File f) throws Exception {
        List<String> lines = new ArrayList<>();
        if (!f.exists()) return lines;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isEmpty()) lines.add(line);
            }
        }
        return lines;
    }
}
