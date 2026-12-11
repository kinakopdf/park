package jp.kinako.house;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.graphics.Insets;
import android.view.WindowInsets;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.io.ByteArrayInputStream;

/**
 * 忍ブラウザ (stealth browser): a throwaway private browser in its own
 * process (":stealth"), fully isolated from tabs 1-3.
 *
 * - No keep-alive service; the process exists only while open.
 * - Dedicated WebView data directory ("stealth"), so cookies/storage
 *   never touch the logged-in tab sessions.
 * - FLAG_SECURE keeps the content out of task-switcher thumbnails.
 * - Everything (cookies, web storage, cache, form data, history) is
 *   wiped on the 煙玉 button and again in onDestroy().
 */
public class StealthBrowserActivity extends Activity {

    private WebView webView;
    private EditText urlInput;
    private boolean wiped;
    private Object backInvokedCallback; // OnBackInvokedCallback on API 33+

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE);

        // Must run before any WebView exists in this process.
        try {
            WebView.setDataDirectorySuffix("stealth");
        } catch (IllegalStateException ignored) {
            // Already initialized in this process (relaunch after finish).
        }

        // Inherit the browser toggles from tab 1's config (stealth itself
        // is tab-independent).
        BridgeConfig cfg = BridgeConfig.load(this, 1);
        final boolean adBlock = cfg.adBlock;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#263238"));

        // Edge-to-edge on Android 15/16: keep the toolbar clear of the
        // status bar (same approach as BaseTabActivity).
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override
                public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    Insets bars = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                    v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                    return insets;
                }
            });
        }

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(8, 8, 8, 8);
        bar.setBackgroundColor(Color.parseColor("#263238"));

        TextView label = new TextView(this);
        label.setText("忍");
        label.setTextColor(Color.WHITE);
        label.setTextSize(18f);
        label.setPadding(8, 0, 8, 0);
        bar.addView(label);

        Button back = barButton("←");
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (webView != null && webView.canGoBack()) webView.goBack();
            }
        });
        bar.addView(back);

        Button forward = barButton("→");
        forward.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (webView != null && webView.canGoForward()) webView.goForward();
            }
        });
        bar.addView(forward);

        urlInput = new EditText(this);
        urlInput.setHint("URLを入力（シークレット）");
        urlInput.setTextColor(Color.WHITE);
        urlInput.setHintTextColor(Color.parseColor("#90A4AE"));
        urlInput.setSingleLine(true);
        urlInput.setImeOptions(EditorInfo.IME_ACTION_GO);
        urlInput.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        urlInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_GO
                        || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                    loadFromInput();
                    return true;
                }
                return false;
            }
        });
        bar.addView(urlInput);

        Button smoke = barButton("煙玉");
        smoke.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                wipe();
                Toast.makeText(StealthBrowserActivity.this,
                        "忍ブラウザの履歴・Cookie を全消去しました",
                        Toast.LENGTH_LONG).show();
                finish();
            }
        });
        bar.addView(smoke);
        root.addView(bar);

        webView = new WebView(this);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        if (cfg.uaCompat) {
            String ua = WebSettings.getDefaultUserAgent(this);
            settings.setUserAgentString(ua.replace("; wv", ""));
        }
        webView.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view,
                                                              WebResourceRequest request) {
                if (adBlock && request != null && !request.isForMainFrame()
                        && request.getUrl() != null
                        && TabWebViewHolder.isAdHost(request.getUrl().getHost())) {
                    return new WebResourceResponse("text/plain", "utf-8",
                            new ByteArrayInputStream(new byte[0]));
                }
                return null;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view,
                                                    WebResourceRequest request) {
                if (!request.isForMainFrame()) return false;
                Uri uri = request.getUrl();
                String scheme = uri.getScheme();
                // Stay inside the stealth browser; drop app-intent schemes.
                return !("http".equals(scheme) || "https".equals(scheme)
                        || "about".equals(scheme));
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                syncUrlBar(url);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                syncUrlBar(url);
            }
        });
        root.addView(webView);
        setContentView(root);
        webView.loadUrl("about:blank");

        // enableOnBackInvokedCallback=true means onBackPressed() is not
        // called on Android 13+; register the gesture callback instead.
        if (Build.VERSION.SDK_INT >= 33) {
            OnBackInvokedCallback cb = new OnBackInvokedCallback() {
                @Override
                public void onBackInvoked() {
                    if (webView != null && webView.canGoBack()) {
                        webView.goBack();
                    } else {
                        finish();
                    }
                }
            };
            backInvokedCallback = cb;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
        }
    }

    private Button barButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.TRANSPARENT);
        return b;
    }

    private void syncUrlBar(String url) {
        if (urlInput != null && !urlInput.hasFocus()
                && url != null && !"about:blank".equals(url)) {
            urlInput.setText(url);
        }
    }

    private void loadFromInput() {
        String raw = urlInput.getText().toString().trim();
        if (raw.isEmpty() || webView == null) return;
        String url = (raw.startsWith("https://") || raw.startsWith("http://"))
                ? raw : "https://" + raw;
        webView.loadUrl(url);
        webView.requestFocus();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    /** Erases every trace this browser left in its isolated data directory. */
    private void wipe() {
        if (wiped) return;
        wiped = true;
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.removeAllCookies(null);
            cm.flush();
        } catch (Exception ignored) {
        }
        try {
            WebStorage.getInstance().deleteAllData();
        } catch (Exception ignored) {
        }
        if (webView != null) {
            try {
                webView.clearCache(true);
                webView.clearFormData();
                webView.clearHistory();
                webView.loadUrl("about:blank");
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    protected void onDestroy() {
        if (Build.VERSION.SDK_INT >= 33
                && backInvokedCallback instanceof OnBackInvokedCallback) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(
                    (OnBackInvokedCallback) backInvokedCallback);
            backInvokedCallback = null;
        }
        wipe();
        if (webView != null) {
            try {
                webView.destroy();
            } catch (Exception ignored) {
            }
            webView = null;
        }
        super.onDestroy();
    }
}
