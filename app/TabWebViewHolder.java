package jp.kinako.house;

import android.content.Context;
import android.content.MutableContextWrapper;
import android.os.Handler;
import android.os.Looper;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/**
 * Process-local holder for a tab's two WebViews:
 *  1) museWebView    - https://muse.ai/ chat & workspace
 *  2) browserWebView - built-in in-app browser sharing this tab's isolated session
 *
 * Holding WebViews outside the Activity (with MutableContextWrapper) lets them
 * survive Activity backgrounding / screen-off when Foreground Keep-Alive is ON.
 */
public final class TabWebViewHolder {

    public interface KeepAliveStateListener {
        void onKeepAliveStateChanged(boolean enabled);
    }

    private static TabWebViewHolder instance;
    private static boolean suffixSet;

    private final int tabIndex;
    private final MutableContextWrapper museContextWrapper;
    private final MutableContextWrapper browserContextWrapper;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private WebView museWebView;
    private WebView browserWebView;
    private boolean museLoaded;
    private volatile boolean keepAliveEnabled;
    private boolean browserVisible;
    private KeepAliveStateListener stateListener;

    private TabWebViewHolder(Context appContext, int tabIndex) {
        this.tabIndex = tabIndex;
        ensureDataDirectorySuffix(tabIndex);
        Context app = appContext.getApplicationContext();
        this.museContextWrapper = new MutableContextWrapper(app);
        this.browserContextWrapper = new MutableContextWrapper(app);
        this.museWebView = createConfiguredWebView(museContextWrapper);
        this.browserWebView = createConfiguredWebView(browserContextWrapper);
    }

    public static synchronized TabWebViewHolder getOrCreate(Context context, int tabIndex) {
        if (instance == null) {
            instance = new TabWebViewHolder(context, tabIndex);
        }
        return instance;
    }

    public static synchronized TabWebViewHolder peek() {
        return instance;
    }

    public static void ensureDataDirectorySuffix(int tabIndex) {
        if (!suffixSet) {
            try {
                WebView.setDataDirectorySuffix("tab" + tabIndex);
            } catch (IllegalStateException ignored) {
                // Already initialized in this process.
            }
            suffixSet = true;
        }
    }

    private static WebView createConfiguredWebView(Context ctx) {
        WebView wv = new WebView(ctx);
        WebSettings settings = wv.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        // Hardening: block unsolicited local file / content provider reads
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        // Enable window.open() / target="_blank" so OAuth popups & links work
        settings.setSupportMultipleWindows(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setMediaPlaybackRequiresUserGesture(false);

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(wv, true);
        return wv;
    }

    public int getTabIndex() {
        return tabIndex;
    }

    public WebView getMuseWebView() {
        return museWebView;
    }

    public WebView getBrowserWebView() {
        return browserWebView;
    }

    public boolean isMuseLoaded() {
        return museLoaded;
    }

    public void markMuseLoaded() {
        this.museLoaded = true;
    }

    public boolean isKeepAliveEnabled() {
        return keepAliveEnabled;
    }

    public void setKeepAliveEnabled(final boolean enabled) {
        this.keepAliveEnabled = enabled;
        final KeepAliveStateListener listener = this.stateListener;
        if (listener != null) {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    listener.onKeepAliveStateChanged(enabled);
                }
            });
        }
    }

    public void setKeepAliveStateListener(KeepAliveStateListener listener) {
        this.stateListener = listener;
    }

    public boolean isBrowserVisible() {
        return browserVisible;
    }

    public void setBrowserVisible(boolean visible) {
        this.browserVisible = visible;
    }

    public void attachContext(Context activityContext) {
        museContextWrapper.setBaseContext(activityContext);
        browserContextWrapper.setBaseContext(activityContext);
    }

    /**
     * Detaches Activity context AND replaces Activity-bound clients/listeners with
     * safe headless defaults so no destroyed Activity is leaked or invoked off-screen.
     */
    public void detachFromActivity(Context appContext) {
        this.stateListener = null;
        Context app = appContext.getApplicationContext();
        museContextWrapper.setBaseContext(app);
        browserContextWrapper.setBaseContext(app);
        if (museWebView != null) {
            museWebView.setWebViewClient(new WebViewClient());
            museWebView.setWebChromeClient(new WebChromeClient());
            museWebView.setDownloadListener(null);
        }
        if (browserWebView != null) {
            browserWebView.setWebViewClient(new WebViewClient());
            browserWebView.setWebChromeClient(new WebChromeClient());
            browserWebView.setDownloadListener(null);
        }
    }

    public void keepWebViewsRunning() {
        if (museWebView != null) {
            museWebView.onResume();
            museWebView.resumeTimers();
        }
        if (browserWebView != null) {
            browserWebView.onResume();
            browserWebView.resumeTimers();
        }
    }

    public void pauseWebViews() {
        if (museWebView != null) {
            museWebView.onPause();
        }
        if (browserWebView != null) {
            browserWebView.onPause();
        }
    }

    public static synchronized void destroyInstance() {
        if (instance != null) {
            instance.stateListener = null;
            if (instance.museWebView != null) {
                instance.museWebView.destroy();
                instance.museWebView = null;
            }
            if (instance.browserWebView != null) {
                instance.browserWebView.destroy();
                instance.browserWebView = null;
            }
            instance = null;
        }
    }
}
