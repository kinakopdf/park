package jp.kinako.house;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Receives ACTION_SEND (text/plain) from other apps' share sheets
 * (Chrome, X, Amazon, news apps, ...). Extracts the first URL from the
 * shared text, asks which tab to open it in, and hands the URL to that
 * tab's in-app browser via BaseTabActivity.EXTRA_OPEN_URL.
 *
 * Runs in the main process and never touches a WebView; it only reads
 * tabnames.properties (same file BaseTabActivity maintains) and starts
 * the chosen tab Activity.
 */
public class ShareReceiverActivity extends Activity {

    private static final Pattern URL_PATTERN =
            Pattern.compile("https?://[^\\s<>\"'「」『』]+");

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        String url = extractUrl(getIntent());
        if (url == null) {
            Toast.makeText(this,
                    "共有されたテキストに URL が見つかりませんでした",
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        final String target = url;

        CharSequence[] items = new CharSequence[3];
        for (int i = 1; i <= 3; i++) {
            String name = tabName(i);
            items[i - 1] = (name != null)
                    ? "タブ" + i + "（" + name + "）"
                    : "タブ" + i;
        }

        new AlertDialog.Builder(this)
                .setTitle("開くタブを選んでください")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        chooseAction(which + 1, target);
                    }
                })
                .setOnCancelListener(new DialogInterface.OnCancelListener() {
                    @Override
                    public void onCancel(DialogInterface dialog) {
                        finish();
                    }
                })
                .show();
    }

    /** Second step: open in the tab browser, or copy + jump to Muse. */
    private void chooseAction(final int tab, final String url) {
        CharSequence[] actions = new CharSequence[]{
                "タブ内ブラウザで開く",
                "URLをコピーして Muse 画面へ",
        };
        new AlertDialog.Builder(this)
                .setTitle("タブ" + tab + "でどうしますか？")
                .setItems(actions, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (which == 1) {
                            copyAndOpenClaude(tab, url);
                        } else {
                            openInTab(tab, url);
                        }
                    }
                })
                .setOnCancelListener(new DialogInterface.OnCancelListener() {
                    @Override
                    public void onCancel(DialogInterface dialog) {
                        finish();
                    }
                })
                .show();
    }

    private Class<?> tabClass(int tab) {
        switch (tab) {
            case 2: return Tab2Activity.class;
            case 3: return Tab3Activity.class;
            default: return Tab1Activity.class;
        }
    }

    private void openInTab(int tab, String url) {
        Intent intent = new Intent(this, tabClass(tab));
        intent.putExtra(BaseTabActivity.EXTRA_OPEN_URL, url);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(intent);
        finish();
    }

    private void copyAndOpenClaude(int tab, String url) {
        android.content.ClipboardManager cm = (android.content.ClipboardManager)
                getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(android.content.ClipData.newPlainText("url", url));
        }
        Intent intent = new Intent(this, tabClass(tab));
        intent.putExtra(BaseTabActivity.EXTRA_SHOW_CLAUDE, true);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(intent);
        finish();
    }

    /**
     * First http(s) URL in the shared text, with trailing punctuation and
     * unmatched closing brackets trimmed (shared text is often
     * "title + newline + URL" and the URL may be followed by Japanese
     * punctuation or a closing parenthesis).
     */
    private static String extractUrl(Intent intent) {
        if (intent == null) return null;
        String text = intent.getStringExtra(Intent.EXTRA_TEXT);
        if (text == null) return null;
        Matcher m = URL_PATTERN.matcher(text);
        if (!m.find()) return null;
        String url = m.group();
        while (url.length() > 0) {
            char c = url.charAt(url.length() - 1);
            if (c == '。' || c == '、' || c == '！' || c == '？' || c == '・'
                    || c == '.' || c == ',' || c == '!' || c == '?'
                    || c == ';' || c == ':') {
                url = url.substring(0, url.length() - 1);
            } else if (c == ')' || c == '）' || c == ']' || c == '］'
                    || c == '}' || c == '｝') {
                char open = (c == ')' || c == '）') ? '('
                        : (c == ']' || c == '］') ? '[' : '{';
                if (countChar(url, c) > countChar(url, open)) {
                    url = url.substring(0, url.length() - 1);
                } else {
                    break;
                }
            } else {
                break;
            }
        }
        return url.length() > 0 ? url : null;
    }

    private static int countChar(String s, char target) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == target) n++;
        }
        return n;
    }

    /** Same tabnames.properties BaseTabActivity maintains; null when unset. */
    private String tabName(int i) {
        Properties p = new Properties();
        File f = new File(getFilesDir(), "tabnames.properties");
        if (f.exists()) {
            try (FileInputStream in = new FileInputStream(f)) {
                p.load(in);
            } catch (Exception ignored) {
            }
        }
        String name = p.getProperty("tab" + i);
        if (name == null || name.trim().isEmpty()) return null;
        return name.trim();
    }
}
