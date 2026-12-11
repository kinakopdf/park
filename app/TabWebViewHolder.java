package jp.kinako.house;

import android.content.Context;
import android.content.MutableContextWrapper;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayInputStream;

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

    /** Notified (on the UI thread) after a dead-renderer WebView was replaced. */
    public interface WebViewRecreatedListener {
        void onWebViewRecreated(boolean browser);
    }

    /** Notified (on the UI thread) when bridge pause state / last operation changes. */
    public interface BridgeStateListener {
        void onBridgeStateChanged();
    }

    private static TabWebViewHolder instance;
    private static boolean suffixSet;

    private final int tabIndex;
    private final Context appContext;
    private final MutableContextWrapper museContextWrapper;
    private final MutableContextWrapper browserContextWrapper;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private WebView museWebView;
    private WebView browserWebView;
    private boolean museLoaded;
    private volatile boolean keepAliveEnabled;
    private boolean browserVisible;
    /** Cached BridgeConfig.adBlock; refreshed on toggle (see refreshAdBlock). */
    private volatile boolean adBlockEnabled = true;
    private KeepAliveStateListener stateListener;
    private WebViewRecreatedListener recreatedListener;
    private BridgeStateListener bridgeStateListener;
    // Last known URLs, used to restore a view after its renderer dies.
    private String lastMuseUrl;
    private String lastBrowserUrl;
    private long lastMuseRecreateMs;
    private long lastBrowserRecreateMs;

    private TabWebViewHolder(Context context, int tabIndex) {
        this.tabIndex = tabIndex;
        ensureDataDirectorySuffix(tabIndex);
        Context app = context.getApplicationContext();
        this.appContext = app;
        this.museContextWrapper = new MutableContextWrapper(app);
        this.browserContextWrapper = new MutableContextWrapper(app);
        this.museWebView = createConfiguredWebView(museContextWrapper);
        this.browserWebView = createConfiguredWebView(browserContextWrapper);
        applyBrowserUserAgent(browserWebView);
        refreshAdBlock();
    }

    /** Re-reads BridgeConfig.adBlock into the cache used by maybeBlockAd. */
    public void refreshAdBlock() {
        adBlockEnabled = BridgeConfig.load(appContext, tabIndex).adBlock;
    }

    public static final String[] AD_DOMAINS = {
            "doubleclick.net", "googlesyndication.com", "googleadservices.com",
            "googletagmanager.com", "google-analytics.com", "adservice.google.com",
            "amazon-adsystem.com", "ads-twitter.com", "criteo.com",
            "taboola.com", "outbrain.com",
    };

    /**
     * Simple ad/tracker blocking for the in-app browser only. Main-frame
     * navigations are never blocked, and the Muse view is never touched.
     * Returns an empty response for blocked subresource requests, else null
     * (let the request proceed normally).
     */
    public WebResourceResponse maybeBlockAd(boolean browser, WebResourceRequest request) {
        if (!browser || !adBlockEnabled || request == null || request.isForMainFrame()) {
            return null;
        }
        String host = request.getUrl() != null ? request.getUrl().getHost() : null;
        if (host == null) return null;
        if (isAdHost(host)) {
            return new WebResourceResponse("text/plain", "utf-8",
                    new ByteArrayInputStream(new byte[0]));
        }
        return null;
    }

    /**
     * Applies the browser compatibility User-Agent (see BridgeConfig.uaCompat):
     * the default WebView UA with "; wv" removed, or the untouched default
     * when the toggle is OFF. Called at creation, after renderer-death
     * recreation, and when the user flips the toggle.
     */
    public void applyBrowserUserAgent(WebView wv) {
        if (wv == null) return;
        BridgeConfig cfg = BridgeConfig.load(appContext, tabIndex);
        if (cfg.uaCompat) {
            String ua = WebSettings.getDefaultUserAgent(appContext);
            wv.getSettings().setUserAgentString(ua.replace("; wv", ""));
        } else {
            wv.getSettings().setUserAgentString(null);
        }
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

    public void setWebViewRecreatedListener(WebViewRecreatedListener listener) {
        this.recreatedListener = listener;
    }

    public void setBridgeStateListener(BridgeStateListener listener) {
        this.bridgeStateListener = listener;
    }

    /** Safe to call from any thread; the listener runs on the UI thread. */
    public void notifyBridgeStateChanged() {
        final BridgeStateListener listener = bridgeStateListener;
        if (listener != null) {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    listener.onBridgeStateChanged();
                }
            });
        }
    }

    /** Remembers the current page so a renderer crash can restore it. */
    public void noteUrl(boolean browser, String url) {
        if (url == null) return;
        if (!url.startsWith("https://") && !url.startsWith("http://")) return;
        if (browser) {
            lastBrowserUrl = url;
        } else {
            lastMuseUrl = url;
        }
    }

    /** True when the host is a known ad/tracker domain (subdomains included). */
    public static boolean isAdHost(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(java.util.Locale.ROOT);
        for (String domain : AD_DOMAINS) {
            if (h.equals(domain) || h.endsWith("." + domain)) return true;
        }
        return false;
    }

    /**
     * Client used while no Activity is attached (keep-alive headless state).
     * Must still recover from renderer death, otherwise Android kills the
     * whole tab process (bridge included) when the renderer goes away.
     */
    public WebViewClient newHeadlessClient(final boolean browser) {
        return new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view,
                                                              WebResourceRequest request) {
                return maybeBlockAd(browser, request);
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                handleRenderProcessGone(browser, view);
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                noteUrl(browser, url);
            }
        };
    }

    /**
     * Renderer process died (crash or system memory reclaim). The dead
     * WebView is unusable: destroy it, create a fresh one with the same
     * session, restore the last page, and let the Activity (if alive)
     * swap it into its layout. Returning true from onRenderProcessGone
     * keeps this tab process (and the bridge) alive.
     * Must be called on the UI thread (onRenderProcessGone is).
     */
    public void handleRenderProcessGone(boolean browser, WebView dead) {
        long now = System.currentTimeMillis();
        long lastRecreate = browser ? lastBrowserRecreateMs : lastMuseRecreateMs;
        // A page that kills the renderer repeatedly must not loop forever:
        // on a rapid second death, recreate blank instead of restoring.
        boolean rapidRepeat = now - lastRecreate < 60_000;
        if (browser) {
            lastBrowserRecreateMs = now;
        } else {
            lastMuseRecreateMs = now;
        }

        String restoreUrl = null;
        if (!rapidRepeat) {
            try {
                restoreUrl = dead != null ? dead.getUrl() : null;
            } catch (Exception ignored) {
            }
            if (restoreUrl == null
                    || (!restoreUrl.startsWith("https://")
                        && !restoreUrl.startsWith("http://"))) {
                restoreUrl = browser ? lastBrowserUrl : lastMuseUrl;
            }
        }
        if (!browser && restoreUrl == null && !rapidRepeat) {
            restoreUrl = "https://muse.ai/";
        }

        if (dead != null) {
            if (dead.getParent() instanceof ViewGroup) {
                ((ViewGroup) dead.getParent()).removeView(dead);
            }
            try {
                dead.destroy();
            } catch (Exception ignored) {
            }
        }

        WebView fresh = createConfiguredWebView(
                browser ? browserContextWrapper : museContextWrapper);
        if (browser) {
            applyBrowserUserAgent(fresh);
        }
        fresh.setWebViewClient(newHeadlessClient(browser));
        fresh.setWebChromeClient(new WebChromeClient());
        if (browser) {
            browserWebView = fresh;
        } else {
            museWebView = fresh;
            // If we restore now, the next Activity must not load again.
            // If we skipped (crash loop), let the next Activity load muse.ai.
            museLoaded = restoreUrl != null;
        }
        if (restoreUrl != null) {
            fresh.loadUrl(restoreUrl);
        }

        WebViewRecreatedListener listener = recreatedListener;
        if (listener != null) {
            listener.onWebViewRecreated(browser);
        }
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
        this.recreatedListener = null;
        this.bridgeStateListener = null;
        Context app = appContext.getApplicationContext();
        museContextWrapper.setBaseContext(app);
        browserContextWrapper.setBaseContext(app);
        if (museWebView != null) {
            museWebView.setWebViewClient(newHeadlessClient(false));
            museWebView.setWebChromeClient(new WebChromeClient());
            museWebView.setDownloadListener(null);
        }
        if (browserWebView != null) {
            browserWebView.setWebViewClient(newHeadlessClient(true));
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
