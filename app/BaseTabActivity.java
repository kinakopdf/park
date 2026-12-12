package jp.kinako.house;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Message;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.SeekBar;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Properties;

/**
 * One tab = one Activity + one KeepAliveService in its own process (:tab1..:tab3),
 * with an isolated WebView data directory (setDataDirectorySuffix).
 *
 * v2.0 upgrades:
 *  - Built-in In-App Browser (per-tab isolated cookies/session, URL bar, nav controls)
 *  - Foreground Service Keep-Alive toggle (keeps Muse & In-App Browser alive with screen off)
 *  - Atomic multi-process tabnames.properties writes
 *  - DownloadManager support, window.open() handling, mic permission dialog
 *  - Deterministic WindowInsets (API 30+), Predictive Back (API 33+), leak-free onDestroy()
 */
public abstract class BaseTabActivity extends Activity {

    protected abstract int tabIndex(); // 1..3

    private static final int FILE_CHOOSER_REQUEST = 1001;
    private static final int CHAT_BG_IMAGE_REQUEST = 1004;
    private static final int NOTIF_PERM_REQUEST = 1002;
    private static final int MEDIA_PERM_REQUEST = 1003;

    private static final String DEFAULT_BROWSER_URL = "https://www.google.com/";

    /** Extra key ShareReceiverActivity uses to hand a shared URL to a tab. */
    public static final String EXTRA_OPEN_URL = "park_open_url";

    /**
     * Extra key ShareReceiverActivity uses for "copy URL and open the Muse
     * view": the URL is already on the clipboard; just show Muse + toast.
     */
    public static final String EXTRA_SHOW_CLAUDE = "park_show_claude";

    private TabWebViewHolder holder;
    private WebView museWebView;
    private WebView browserWebView;
    private FrameLayout webContainer;

    // Chat background layers behind museWebView (theme color / wallpaper)
    private ImageView chatBgImage;
    private View chatBgOverlay;
    private ChatBgConfig chatBgCfg;
    private Bitmap chatBgBitmap;
    private long chatBgBitmapMtime = -1;
    private String chatBgCssKey = "";
    private TextView chatBgImageStatus;

    // In-App Browser top toolbar
    private LinearLayout browserToolbar;
    private EditText urlInput;
    private ProgressBar browserProgress;
    private Button btnBack;
    private Button btnForward;

    // Keep-Alive status strip & bottom tab bar
    private TextView keepAliveBanner;
    private Button[] tabButtons = new Button[3];
    private Button browserToggleButton;
    private Button menuButton;

    private boolean openedBrowserFromMuseLink;
    private ValueCallback<Uri[]> filePathCallback;
    private PermissionRequest pendingPermissionRequest;
    private Object backInvokedCallback; // OnBackInvokedCallback on API 33+

    private static Properties cachedNames;
    private static long cachedNamesMtime = -1;
    private static long cachedNamesSize = -1;

    private static Class<?> activityClassForTab(int i) {
        switch (i) {
            case 2: return Tab2Activity.class;
            case 3: return Tab3Activity.class;
            default: return Tab1Activity.class;
        }
    }

    private static Class<?> serviceClassForTab(int i) {
        switch (i) {
            case 2: return Tab2KeepAliveService.class;
            case 3: return Tab3KeepAliveService.class;
            default: return Tab1KeepAliveService.class;
        }
    }

    // Chrome colors, chosen per system dark/light mode in onCreate.
    // (Dialogs/menus follow the theme; WebView content follows each site.)
    private int colorRootBg;
    private LinearLayout bottomBar;
    private boolean chatBgTintActive;
    private int chatBgTintColor;
    private int colorToolbarBg;
    private int colorBarText;
    private int colorInputBg;
    private int colorInputText;
    private int colorHighlight;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        boolean night = (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        colorRootBg = Color.parseColor(night ? "#1E1A16" : "#F3E9D7");
        colorToolbarBg = Color.parseColor(night ? "#2A241E" : "#EDE3D2");
        colorBarText = Color.parseColor(night ? "#E8DCC8" : "#5B4636");
        colorInputBg = Color.parseColor(night ? "#2A241E" : "#FFFFFF");
        colorInputText = Color.parseColor(night ? "#F0E6D6" : "#212121");
        colorHighlight = Color.parseColor(night ? "#4A3B28" : "#E7CD9F");

        getWindow().setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        holder = TabWebViewHolder.getOrCreate(getApplicationContext(), tabIndex());
        holder.attachContext(this);
        museWebView = holder.getMuseWebView();
        browserWebView = holder.getBrowserWebView();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(colorRootBg);

        // On API 30+, opt into edge-to-edge explicitly so systemBars + ime insets
        // are applied once without double-padding. On API 26-29, standard adjustResize handles it.
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override
                public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    Insets sys = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                    v.setPadding(sys.left, sys.top, sys.right, sys.bottom);
                    return WindowInsets.CONSUMED;
                }
            });
        }

        // 1) パークブラウザ status strip / single on-off switch (always visible)
        keepAliveBanner = new TextView(this);
        keepAliveBanner.setText("○ パークブラウザ停止中（タップで開始）");
        keepAliveBanner.setTextColor(Color.WHITE);
        keepAliveBanner.setBackgroundColor(Color.parseColor("#2E7D32"));
        keepAliveBanner.setTextSize(11f);
        keepAliveBanner.setGravity(Gravity.CENTER);
        keepAliveBanner.setPadding(12, 4, 12, 4);
        // The banner is the single パークブラウザ switch: always visible,
        // tap toggles the keep-alive service (bridge included) on/off.
        keepAliveBanner.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (holder.isKeepAliveEnabled()) {
                    stopKeepAliveService();
                } else {
                    requestStartKeepAlive();
                }
            }
        });
        root.addView(keepAliveBanner, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 2) In-App Browser toolbar (visible only when in Browser mode)
        buildBrowserToolbar(root);

        // 3) Main container holding Muse WebView and In-App Browser WebView
        webContainer = new FrameLayout(this);
        chatBgImage = new ImageView(this);
        chatBgImage.setScaleType(ImageView.ScaleType.CENTER_CROP);
        chatBgImage.setVisibility(View.GONE);
        webContainer.addView(chatBgImage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        chatBgOverlay = new View(this);
        chatBgOverlay.setVisibility(View.GONE);
        webContainer.addView(chatBgOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        detachFromParent(museWebView);
        detachFromParent(browserWebView);
        webContainer.addView(museWebView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        webContainer.addView(browserWebView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(webContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 4) Bottom tab bar
        buildBottomBar(root);

        setContentView(root);

        // Configure WebView clients for both Muse and In-App Browser
        configureMuseWebView();
        configureBrowserWebView();
        applyChatBg(true);

        // Sync UI immediately if the user taps "停止" on the foreground notification
        holder.setKeepAliveStateListener(new TabWebViewHolder.KeepAliveStateListener() {
            @Override
            public void onKeepAliveStateChanged(boolean enabled) {
                if (!isFinishing() && !isDestroyed()) {
                    syncUiState();
                }
            }
        });

        // Keep the banner's pause state / last-operation line current.
        holder.setBridgeStateListener(new TabWebViewHolder.BridgeStateListener() {
            @Override
            public void onBridgeStateChanged() {
                if (!isFinishing() && !isDestroyed()) {
                    syncUiState();
                }
            }
        });

        // If a renderer dies, the holder has already created a fresh WebView
        // and started restoring the page; swap it into the layout here.
        holder.setWebViewRecreatedListener(new TabWebViewHolder.WebViewRecreatedListener() {
            @Override
            public void onWebViewRecreated(boolean browser) {
                if (isFinishing() || isDestroyed()) return;
                if (browser) {
                    browserWebView = holder.getBrowserWebView();
                    detachFromParent(browserWebView);
                    webContainer.addView(browserWebView, new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT));
                    configureBrowserWebView();
                } else {
                    museWebView = holder.getMuseWebView();
                    detachFromParent(museWebView);
                    webContainer.addView(museWebView, new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT));
                    configureMuseWebView();
                    chatBgCssKey = "";
                    applyChatBg(true);
                }
                syncUiState();
                Toast.makeText(BaseTabActivity.this,
                        "画面の描画が落ちたため復旧しました",
                        Toast.LENGTH_SHORT).show();
            }
        });

        if (!holder.isMuseLoaded()) {
            if (savedInstanceState != null) {
                museWebView.restoreState(savedInstanceState);
            } else {
                // Restore this tab's last chat instead of the root page,
                // so tab switches after a process restart do not land
                // on the main chat (mis-send risk).
                museWebView.loadUrl(rememberedMuseUrl());
            }
            holder.markMuseLoaded();
        }

        // Predictive Back (API 33+, enabled via android:enableOnBackInvokedCallback="true")
        if (Build.VERSION.SDK_INT >= 33) {
            OnBackInvokedCallback cb = new OnBackInvokedCallback() {
                @Override
                public void onBackInvoked() {
                    handleBackNavigation();
                }
            };
            backInvokedCallback = cb;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
        }

        syncUiState();

        // A URL may have been handed over from the share sheet (cold start).
        handleSharedUrl(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // singleTask: a share-sheet handover while this tab already exists
        // arrives here instead of onCreate().
        handleSharedUrl(intent);
    }

    /**
     * Opens a URL handed over via the system share sheet
     * (ShareReceiverActivity) in this tab's in-app browser.
     * Only http/https URLs are accepted; every other scheme
     * (javascript:, file:, content:, ...) is dropped. The extra is
     * consumed so a recreation cannot load the same URL twice.
     */
    private void handleSharedUrl(Intent intent) {
        if (intent == null) return;
        if (intent.getBooleanExtra(EXTRA_SHOW_CLAUDE, false)) {
            intent.removeExtra(EXTRA_SHOW_CLAUDE);
            setBrowserVisible(false);
            Toast.makeText(this,
                    "URLをコピーしました。そのまま Muse に貼り付けられます",
                    Toast.LENGTH_LONG).show();
            return;
        }
        String url = intent.getStringExtra(EXTRA_OPEN_URL);
        if (url == null) return;
        intent.removeExtra(EXTRA_OPEN_URL);
        if (url.regionMatches(true, 0, "https://", 0, 8)
                || url.regionMatches(true, 0, "http://", 0, 7)) {
            openInAppBrowser(url);
        }
    }

    private void buildBrowserToolbar(LinearLayout root) {
        browserToolbar = new LinearLayout(this);
        browserToolbar.setOrientation(LinearLayout.VERTICAL);
        browserToolbar.setBackgroundColor(colorToolbarBg);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(6, 4, 6, 4);

        btnBack = makeSmallBarButton("←");
        btnBack.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (browserWebView != null && browserWebView.canGoBack()) {
                    browserWebView.goBack();
                }
            }
        });
        row.addView(btnBack);

        btnForward = makeSmallBarButton("→");
        btnForward.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (browserWebView != null && browserWebView.canGoForward()) {
                    browserWebView.goForward();
                }
            }
        });
        row.addView(btnForward);

        urlInput = new EditText(this);
        urlInput.setSingleLine(true);
        urlInput.setHint("URL または検索語");
        urlInput.setTextSize(13f);
        urlInput.setImeOptions(EditorInfo.IME_ACTION_GO);
        urlInput.setBackgroundColor(colorInputBg);
        urlInput.setTextColor(colorInputText);
        urlInput.setHintTextColor(Color.parseColor("#9E9E9E"));
        urlInput.setPadding(16, 10, 16, 10);
        urlInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_GO
                        || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                        && event.getAction() == KeyEvent.ACTION_DOWN)) {
                    navigateBrowserInput(v.getText().toString());
                    return true;
                }
                return false;
            }
        });
        LinearLayout.LayoutParams urlLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        urlLp.setMargins(6, 0, 6, 0);
        row.addView(urlInput, urlLp);

        Button btnChrome = makeSmallBarButton("↗");
        btnChrome.setContentDescription("外部ブラウザで開く");
        btnChrome.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                openCurrentBrowserUrlExternally();
            }
        });
        row.addView(btnChrome);

        Button btnClose = makeSmallBarButton("×");
        btnClose.setContentDescription("Museに戻る");
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                setBrowserVisible(false);
            }
        });
        row.addView(btnClose);

        browserToolbar.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        browserProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        browserProgress.setMax(100);
        browserProgress.setVisibility(View.GONE);
        browserToolbar.addView(browserProgress, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 6));

        browserToolbar.setVisibility(View.GONE);
        root.addView(browserToolbar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private Button makeSmallBarButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(14f);
        b.setFocusable(false);
        b.setFocusableInTouchMode(false);
        b.setPadding(12, 4, 12, 4);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setTextColor(colorBarText);
        return b;
    }

    private void buildBottomBar(LinearLayout root) {
        LinearLayout bar = new LinearLayout(this);
        bottomBar = bar;
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(colorRootBg);
        bar.setGravity(Gravity.CENTER_VERTICAL);

        for (int i = 1; i <= 3; i++) {
            final int target = i;
            Button b = new Button(this);
            b.setFocusable(false);
            b.setFocusableInTouchMode(false);
            b.setSingleLine(true);
            b.setEllipsize(TextUtils.TruncateAt.END);
            b.setLayoutParams(new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (i != tabIndex()) {
                b.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { switchTab(target); }
                });
            } else {
                b.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (holder.isBrowserVisible()) {
                            setBrowserVisible(false);
                        }
                    }
                });
            }
            b.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    showRenameDialog(target);
                    return true;
                }
            });
            tabButtons[i - 1] = b;
            bar.addView(b);
        }

        browserToggleButton = new Button(this);
        browserToggleButton.setFocusable(false);
        browserToggleButton.setFocusableInTouchMode(false);
        browserToggleButton.setText("🌐");
        browserToggleButton.setTextColor(colorBarText);
        browserToggleButton.setBackgroundColor(Color.TRANSPARENT);
        browserToggleButton.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.55f));
        browserToggleButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                toggleInAppBrowser();
            }
        });
        bar.addView(browserToggleButton);

        menuButton = new Button(this);
        menuButton.setFocusable(false);
        menuButton.setFocusableInTouchMode(false);
        menuButton.setText("⋮");
        menuButton.setTextSize(18f);
        menuButton.setTextColor(colorBarText);
        menuButton.setBackgroundColor(Color.TRANSPARENT);
        menuButton.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.45f));
        menuButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showActionMenu(v);
            }
        });
        bar.addView(menuButton);

        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void rememberMuseUrl(String url) {
        if (url == null) return;
        String host = Uri.parse(url).getHost();
        if (host == null || !(host.equals("muse.ai")
                || host.endsWith(".muse.ai"))) {
            return;
        }
        getSharedPreferences("park_tab_state", Context.MODE_PRIVATE)
                .edit()
                .putString("muse_url_tab" + tabIndex(), url)
                .apply();
    }

    private String rememberedMuseUrl() {
        String url = getSharedPreferences("park_tab_state", Context.MODE_PRIVATE)
                .getString("muse_url_tab" + tabIndex(), null);
        return url != null && url.startsWith("https://") ? url : "https://muse.ai/";
    }

    private void configureMuseWebView() {
        museWebView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (!request.isForMainFrame()) {
                    return false;
                }
                Uri uri = request.getUrl();
                String scheme = uri.getScheme();
                if ("http".equals(scheme) || "https".equals(scheme)) {
                    if (isInternalHost(uri.getHost())) {
                        return false; // stay inside Muse WebView
                    }
                    if (request.isRedirect()) {
                        String currentHost = view.getUrl() != null
                                ? Uri.parse(view.getUrl()).getHost() : null;
                        boolean fromContent = currentHost != null
                                && (currentHost.equals("muse.ai")
                                || currentHost.endsWith(".muse.ai"));
                        if (!fromContent) {
                            return false; // sign-in detour redirect stays inside
                        }
                    }
                    // Open external links in the built-in In-App Browser
                    openedBrowserFromMuseLink = true;
                    openInAppBrowser(uri.toString());
                    return true;
                }
                openExternalUri(uri);
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                holder.noteUrl(false, url);
                rememberMuseUrl(url);
                applyChatBg(true);
                injectKeyboardCloseHelper(view, url);
                injectBlobDownloadHelper(view, url);
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url,
                                               boolean isReload) {
                super.doUpdateVisitedHistory(view, url, isReload);
                // SPA chat switches change the URL without a page load.
                rememberMuseUrl(url);
                if (chatBgTintActive) {
                    museWebView.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (!isFinishing() && !isDestroyed()) {
                                applyChatBg(true);
                            }
                        }
                    }, 250);
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // Holder replaces the dead view and restores the page;
                // returning true keeps this tab process alive.
                holder.handleRenderProcessGone(false, view);
                return true;
            }
        });
        museWebView.setWebChromeClient(createSharedChromeClient(false));
        museWebView.setDownloadListener(createDownloadListener());
        museWebView.addJavascriptInterface(new ParkDownloadBridge(), "ParkDownload");
    }

    private void configureBrowserWebView() {
        browserWebView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view,
                                                              WebResourceRequest request) {
                return holder.maybeBlockAd(true, request);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (!request.isForMainFrame()) {
                    return false;
                }
                Uri uri = request.getUrl();
                String scheme = uri.getScheme();
                if ("http".equals(scheme) || "https".equals(scheme)) {
                    return false; // navigate inside In-App Browser
                }
                openExternalUri(uri);
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                syncBrowserAddressBar(url);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                holder.noteUrl(true, url);
                syncBrowserAddressBar(url);
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                super.doUpdateVisitedHistory(view, url, isReload);
                holder.noteUrl(true, url);
                syncBrowserAddressBar(url);
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                holder.handleRenderProcessGone(true, view);
                return true;
            }
        });
        browserWebView.setWebChromeClient(createSharedChromeClient(true));
        browserWebView.setDownloadListener(createDownloadListener());
    }

    private void syncBrowserAddressBar(String url) {
        if (urlInput != null && !urlInput.hasFocus() && url != null) {
            urlInput.setText(url);
        }
        updateBrowserNavButtons();
    }

    private WebChromeClient createSharedChromeClient(final boolean isBrowser) {
        return new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (isBrowser && browserProgress != null) {
                    browserProgress.setProgress(newProgress);
                    browserProgress.setVisibility(
                            newProgress >= 100 ? View.GONE : View.VISIBLE);
                }
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog,
                    boolean isUserGesture, Message resultMsg) {
                if (isFinishing() || isDestroyed()) {
                    return false;
                }
                // Capture target="_blank" / window.open() URL and route cleanly,
                // with a 10-second timeout fallback so un-navigated transportViews never leak.
                final WebView transportView = new WebView(getApplicationContext());
                final boolean[] destroyed = new boolean[]{false};
                final Runnable cleanup = new Runnable() {
                    @Override
                    public void run() {
                        if (!destroyed[0]) {
                            destroyed[0] = true;
                            transportView.destroy();
                        }
                    }
                };
                transportView.postDelayed(cleanup, 10_000L);
                transportView.setWebViewClient(new WebViewClient() {
                    @Override
                    public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                        Uri u = req.getUrl();
                        String url = u != null ? u.toString() : null;
                        if (url != null && !isFinishing() && !isDestroyed()) {
                            if (!isBrowser && isInternalHost(u.getHost())) {
                                museWebView.loadUrl(url);
                            } else {
                                if (!isBrowser) openedBrowserFromMuseLink = true;
                                openInAppBrowser(url);
                            }
                        }
                        v.removeCallbacks(cleanup);
                        cleanup.run();
                        return true;
                    }
                });
                WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
                transport.setWebView(transportView);
                resultMsg.sendToTarget();
                return true;
            }

            @Override
            public boolean onShowFileChooser(WebView view,
                    ValueCallback<Uri[]> callback,
                    FileChooserParams params) {
                if (isFinishing() || isDestroyed()) {
                    return false;
                }
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                if (params != null && params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                }
                try {
                    startActivityForResult(intent, FILE_CHOOSER_REQUEST);
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
                return true;
            }

            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            request.deny();
                            return;
                        }
                        handleWebPermissionRequest(request);
                    }
                });
            }
        };
    }

    private void handleWebPermissionRequest(final PermissionRequest request) {
        Uri origin = request.getOrigin();
        String host = origin != null ? origin.getHost() : "";
        boolean audioRequested = false;
        for (String res : request.getResources()) {
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res)) {
                audioRequested = true;
            }
        }
        if (!audioRequested) {
            request.deny();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("マイクの使用許可")
                .setMessage(host + " がマイクの使用を求めています。許可しますか？")
                .setPositiveButton("許可", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                                == PackageManager.PERMISSION_GRANTED) {
                            request.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                        } else {
                            if (pendingPermissionRequest != null) {
                                pendingPermissionRequest.deny();
                            }
                            pendingPermissionRequest = request;
                            requestPermissions(
                                    new String[]{Manifest.permission.RECORD_AUDIO},
                                    MEDIA_PERM_REQUEST);
                        }
                    }
                })
                .setNegativeButton("拒否", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        request.deny();
                    }
                })
                .setCancelable(false)
                .show();
    }

    /**
     * muse.ai serves attachments as blob: URLs, which Android WebView
     * never surfaces to DownloadListener (tapping does nothing). Intercept
     * blob/download anchor clicks, read the blob in-page, and hand the
     * bytes to ParkDownloadBridge to save into Downloads.
     */
    private void injectBlobDownloadHelper(WebView view, String url) {
        if (view == null || url == null) return;
        String host = Uri.parse(url).getHost();
        if (host == null || !(host.equals("muse.ai") || host.endsWith(".muse.ai"))) {
            return;
        }
        String js = "(function(){"
                + "if(window.__parkBlobDl) return; window.__parkBlobDl=true;"
                + "document.addEventListener('click', function(e){"
                + "  var a=e.target && e.target.closest ? e.target.closest('a') : null;"
                + "  if(!a || !a.href) return;"
                + "  var isBlob=a.href.indexOf('blob:')===0;"
                + "  var isData=a.href.indexOf('data:')===0;"
                + "  if(!isBlob && !isData) return;"
                + "  e.preventDefault(); e.stopPropagation();"
                + "  var name=a.getAttribute('download') || 'download';"
                + "  fetch(a.href).then(function(r){return r.blob();})"
                + "  .then(function(blob){"
                + "    if(blob.size>25000000){"
                + "      window.ParkDownload.error('ファイルが大きすぎます'); return;"
                + "    }"
                + "    var reader=new FileReader();"
                + "    reader.onload=function(){"
                + "      var b64=String(reader.result).split(',')[1] || '';"
                + "      window.ParkDownload.save(name, blob.type || '', b64);"
                + "    };"
                + "    reader.readAsDataURL(blob);"
                + "  }).catch(function(err){"
                + "    window.ParkDownload.error(String(err));"
                + "  });"
                + "}, true);"
                + "})()";
        try {
            view.evaluateJavascript(js, null);
        } catch (Exception ignored) {
        }
    }

    /** Saves blob-download bytes handed over from the muse.ai page. */
    public final class ParkDownloadBridge {
        private final java.util.concurrent.atomic.AtomicBoolean
                downloadInFlight = new java.util.concurrent.atomic.AtomicBoolean(false);

        private String sanitizeName(String name) {
            if (name == null) return "download";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < name.length() && sb.length() < 100; i++) {
                char c = name.charAt(i);
                int type = Character.getType(c);
                if (type == Character.CONTROL || type == Character.FORMAT) continue;
                if ("\\/:*?\"<>|".indexOf(c) >= 0) sb.append('_');
                else sb.append(c);
            }
            String out = sb.toString().trim();
            while (out.startsWith(".")) out = out.substring(1);
            if (out.isEmpty()) return "download";
            String lower = out.toLowerCase(java.util.Locale.US);
            String[] risky = {".apk", ".html", ".htm", ".svg", ".js",
                    ".exe", ".bat", ".sh", ".jar", ".msi", ".dmg"};
            for (String ext : risky) {
                if (lower.endsWith(ext)) return out + ".bin";
            }
            return out;
        }

        private String safeMime(String mime) {
            if (mime == null) return "application/octet-stream";
            String m = mime.trim().toLowerCase(java.util.Locale.US);
            String[] ok = {"image/", "audio/", "video/", "text/plain",
                    "text/csv", "text/markdown", "application/pdf",
                    "application/json", "application/zip",
                    "application/octet-stream"};
            if (m.equals("image/svg+xml")) return "application/octet-stream";
            for (String prefix : ok) {
                if (m.startsWith(prefix)) return m;
            }
            return "application/octet-stream";
        }

        @android.webkit.JavascriptInterface
        public void save(final String name, final String mime, final String base64) {
            // Only the muse.ai page itself may save attachments; the
            // bridge is visible to every frame in this WebView. The
            // origin check must run on the UI thread (WebView methods
            // are UI-thread only; the JS bridge runs elsewhere).
            final boolean[] originOk = {false};
            final java.util.concurrent.CountDownLatch latch =
                    new java.util.concurrent.CountDownLatch(1);
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    String pageUrl = museWebView != null
                            ? museWebView.getUrl() : null;
                    String host = pageUrl != null
                            ? Uri.parse(pageUrl).getHost() : null;
                    originOk[0] = host != null && (host.equals("muse.ai")
                            || host.endsWith(".muse.ai"));
                    latch.countDown();
                }
            });
            try {
                latch.await(3, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            if (!originOk[0]) {
                return;
            }
            if (base64 == null || base64.length() > 34_000_000) { // ~25MB
                error("ファイルが大きすぎます");
                return;
            }
            if (!downloadInFlight.compareAndSet(false, true)) {
                error("ダウンロード処理中です");
                return;
            }
            // The bridge is visible to every frame, so a save always
            // needs the user's confirmation on screen.
            final String displayName = sanitizeName(name);
            final String displayMime = safeMime(mime);
            final long approxBytes = base64.length() * 3L / 4L;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (isFinishing() || isDestroyed()) {
                        downloadInFlight.set(false);
                        return;
                    }
                    try {
                    new android.app.AlertDialog.Builder(BaseTabActivity.this)
                            .setTitle("ダウンロードしますか？")
                            .setMessage(displayName + "\n"
                                    + displayMime + " / 約"
                                    + Math.max(1, approxBytes / 1024) + " KB")
                            .setPositiveButton("保存",
                                    new android.content.DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(android.content.DialogInterface d, int w) {
                                            startSave(displayName, displayMime, base64);
                                        }
                                    })
                            .setNegativeButton("キャンセル",
                                    new android.content.DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(android.content.DialogInterface d, int w) {
                                            downloadInFlight.set(false);
                                        }
                                    })
                            .setOnCancelListener(
                                    new android.content.DialogInterface.OnCancelListener() {
                                        @Override
                                        public void onCancel(android.content.DialogInterface d) {
                                            downloadInFlight.set(false);
                                        }
                                    })
                            .show();
                    } catch (Throwable e) {
                        downloadInFlight.set(false);
                    }
                }
            });
        }

        private void startSave(final String name, final String mime,
                               final String base64) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        byte[] bytes = android.util.Base64.decode(base64,
                                android.util.Base64.DEFAULT);
                        if (bytes.length > 25_000_000) {
                            error("ファイルが大きすぎます");
                            return;
                        }
                        String safeName = sanitizeName(name);
                        final Uri saved = saveToDownloads(safeName,
                                safeMime(mime), bytes);
                        final String doneName = safeName;
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                Toast.makeText(BaseTabActivity.this,
                                        saved != null ? "ダウンロード完了: " + doneName
                                                : "ダウンロードに失敗しました",
                                        Toast.LENGTH_LONG).show();
                            }
                        });
                    } catch (Throwable e) {
                        error(e.getMessage());
                    } finally {
                        downloadInFlight.set(false);
                    }
                }
            }).start();
        }

        @android.webkit.JavascriptInterface
        public void error(final String message) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Toast.makeText(BaseTabActivity.this,
                            "ダウンロードに失敗しました: " + message,
                            Toast.LENGTH_LONG).show();
                }
            });
        }
    }

    private Uri saveToDownloads(String fileName, String mime, byte[] bytes)
            throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            android.content.ContentValues values = new android.content.ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            values.put(MediaStore.Downloads.MIME_TYPE, mime);
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = getContentResolver().insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) return null;
            try (java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
                out.write(bytes);
            }
            values.clear();
            values.put(MediaStore.Downloads.IS_PENDING, 0);
            getContentResolver().update(uri, values, null, null);
            return uri;
        }
        java.io.File dir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS);
        if (!dir.exists()) dir.mkdirs();
        java.io.File file = new java.io.File(dir, fileName);
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) {
            out.write(bytes);
        }
        return Uri.fromFile(file);
    }

    private DownloadListener createDownloadListener() {
        return new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent,
                    String contentDisposition, String mimetype, long contentLength) {
                if (url == null) return;
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    openExternalUri(Uri.parse(url));
                    return;
                }
                try {
                    DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
                    String cookies = CookieManager.getInstance().getCookie(url);
                    if (cookies != null) {
                        req.addRequestHeader("Cookie", cookies);
                    }
                    if (userAgent != null) {
                        req.addRequestHeader("User-Agent", userAgent);
                    }
                    String fileName = URLUtil.guessFileName(url, contentDisposition, mimetype);
                    req.setTitle(fileName);
                    req.setDescription("パークからダウンロード中");
                    req.setNotificationVisibility(
                            DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                    req.setDestinationInExternalPublicDir(
                            Environment.DIRECTORY_DOWNLOADS, fileName);
                    DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
                    if (dm != null) {
                        dm.enqueue(req);
                        Toast.makeText(BaseTabActivity.this,
                                "ダウンロード開始: " + fileName, Toast.LENGTH_SHORT).show();
                    }
                } catch (Exception e) {
                    openExternalUri(Uri.parse(url));
                }
            }
        };
    }

    private void openInAppBrowser(String url) {
        if (browserWebView != null && url != null) {
            browserWebView.loadUrl(url);
            if (urlInput != null) {
                urlInput.setText(url);
            }
        }
        setBrowserVisible(true);
    }

    private void toggleInAppBrowser() {
        boolean next = !holder.isBrowserVisible();
        if (next && (browserWebView.getUrl() == null || browserWebView.getUrl().isEmpty())) {
            browserWebView.loadUrl(DEFAULT_BROWSER_URL);
        }
        setBrowserVisible(next);
    }

    private void setBrowserVisible(boolean visible) {
        boolean returningToMuse = !visible && holder.isBrowserVisible() && openedBrowserFromMuseLink;
        if (!visible) {
            openedBrowserFromMuseLink = false;
        }
        holder.setBrowserVisible(visible);
        syncUiState();
        // Repair muse.ai blank page if a link tap left an empty intermediate state
        if (returningToMuse && museWebView != null) {
            final WebView wv = museWebView;
            wv.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (isFinishing() || isDestroyed()) return;
                    wv.evaluateJavascript(
                            "(function(){return document.body ? "
                                    + "document.body.innerText.trim().length : 0;})()",
                            new ValueCallback<String>() {
                                @Override
                                public void onReceiveValue(String value) {
                                    long len = -1;
                                    if ("null".equals(value)) {
                                        len = 0;
                                    } else {
                                        try {
                                            len = Long.parseLong(value);
                                        } catch (Exception ignored) {
                                        }
                                    }
                                    if (len >= 0 && len < 2) {
                                        if (wv.canGoBack()) {
                                            wv.goBack();
                                        } else {
                                            wv.reload();
                                        }
                                    }
                                }
                            });
                }
            }, 400);
        }
    }

    private void navigateBrowserInput(String raw) {
        if (raw == null) return;
        String q = raw.trim();
        if (q.isEmpty()) return;
        String targetUrl;
        if (q.startsWith("http://") || q.startsWith("https://")) {
            targetUrl = q;
        } else if (q.contains(".") && !q.contains(" ")) {
            targetUrl = "https://" + q;
        } else {
            targetUrl = "https://www.google.com/search?q=" + Uri.encode(q);
        }
        browserWebView.loadUrl(targetUrl);
    }

    private void openCurrentBrowserUrlExternally() {
        WebView active = holder.isBrowserVisible() ? browserWebView : museWebView;
        String url = active != null ? active.getUrl() : null;
        if (url != null && !url.isEmpty()) {
            openExternalUri(Uri.parse(url));
        }
    }

    private void openExternalUri(Uri uri) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (Exception ignored) {
        }
    }

    private void showActionMenu(View anchor) {
        PopupMenu popup = new PopupMenu(this, anchor);
        final int ID_RELOAD = 1;
        final int ID_BATTERY = 3;
        final int ID_CHROME = 4;
        final int ID_RENAME = 5;
        final int ID_BRIDGE = 6;
        final int ID_UA_COMPAT = 7;
        final int ID_AUDIT = 8;
        final int ID_ADBLOCK = 9;
        final int ID_HUMAN = 10;
        final int ID_CHAT_BG = 12;
        final int ID_PARTIAL_COPY = 13;

        popup.getMenu().add(0, ID_RELOAD, 0, "再読込");
        popup.getMenu().add(0, ID_PARTIAL_COPY, 0, "文章を部分コピー");
        popup.getMenu().add(0, ID_BRIDGE, 1, "自動操作ブリッジ設定（Muse VM連携）");
        popup.getMenu().add(0, ID_UA_COMPAT, 2,
                BridgeConfig.load(this, tabIndex()).uaCompat
                        ? "ブラウザ互換モード: ON（Googleログイン対策）"
                        : "ブラウザ互換モード: OFF（タップでON）");
        popup.getMenu().add(0, ID_ADBLOCK, 3,
                BridgeConfig.load(this, tabIndex()).adBlock
                        ? "広告・トラッカーブロック: ON"
                        : "広告・トラッカーブロック: OFF（タップでON）");
        popup.getMenu().add(0, ID_HUMAN, 4,
                BridgeConfig.load(this, tabIndex()).humanMode
                        ? "手動操作風モード: ON"
                        : "手動操作風モード: OFF（タップでON）");
        popup.getMenu().add(0, ID_BATTERY, 5, "バッテリー最適化を除外（Doze対策）");
        popup.getMenu().add(0, ID_CHROME, 6, "現在のページを外部ブラウザで開く");
        popup.getMenu().add(0, ID_AUDIT, 7, "操作履歴（監査ログ）");
        popup.getMenu().add(0, ID_RENAME, 8, "このタブの名前を変更");
        popup.getMenu().add(0, ID_CHAT_BG, 10, "チャット背景の設定");

        popup.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() {
            @Override
            public boolean onMenuItemClick(MenuItem item) {
                switch (item.getItemId()) {
                    case ID_RELOAD:
                        WebView active = holder.isBrowserVisible() ? browserWebView : museWebView;
                        if (active != null) active.reload();
                        return true;
                    case ID_BATTERY:
                        requestIgnoreBatteryOptimizations();
                        return true;
                    case ID_CHROME:
                        openCurrentBrowserUrlExternally();
                        return true;
                    case ID_BRIDGE:
                        showBridgeConfigDialog();
                        return true;
                    case ID_UA_COMPAT: {
                        BridgeConfig cur = BridgeConfig.load(
                                BaseTabActivity.this, tabIndex());
                        BridgeConfig next = cur.withUaCompat(!cur.uaCompat);
                        BridgeConfig.save(BaseTabActivity.this, tabIndex(), next);
                        holder.applyBrowserUserAgent(browserWebView);
                        if (browserWebView != null
                                && browserWebView.getUrl() != null
                                && !browserWebView.getUrl().isEmpty()) {
                            browserWebView.reload();
                        }
                        Toast.makeText(BaseTabActivity.this, next.uaCompat
                                ? "ブラウザ互換モードを ON にしました（Google ログイン対策）"
                                : "ブラウザ互換モードを OFF にしました（標準の UA に戻しました）",
                                Toast.LENGTH_SHORT).show();
                        return true;
                    }
                    case ID_ADBLOCK: {
                        BridgeConfig cur = BridgeConfig.load(
                                BaseTabActivity.this, tabIndex());
                        BridgeConfig next = cur.withAdBlock(!cur.adBlock);
                        BridgeConfig.save(BaseTabActivity.this, tabIndex(), next);
                        holder.refreshAdBlock();
                        if (browserWebView != null
                                && browserWebView.getUrl() != null
                                && !browserWebView.getUrl().isEmpty()) {
                            browserWebView.reload();
                        }
                        Toast.makeText(BaseTabActivity.this, next.adBlock
                                ? "広告・トラッカーブロックを ON にしました"
                                : "広告・トラッカーブロックを OFF にしました",
                                Toast.LENGTH_SHORT).show();
                        return true;
                    }
                    case ID_HUMAN: {
                        BridgeConfig cur = BridgeConfig.load(
                                BaseTabActivity.this, tabIndex());
                        BridgeConfig next = cur.withHumanMode(!cur.humanMode);
                        BridgeConfig.save(BaseTabActivity.this, tabIndex(), next);
                        Toast.makeText(BaseTabActivity.this, next.humanMode
                                ? "手動操作風モードを ON にしました"
                                : "手動操作風モードを OFF にしました",
                                Toast.LENGTH_SHORT).show();
                        return true;
                    }
                    case ID_AUDIT:
                        showAuditLogDialog();
                        return true;
                    case ID_CHAT_BG:
                        showChatBgDialog();
                        return true;
                    case ID_PARTIAL_COPY:
                        openPartialCopyDialog();
                        return true;
                    case ID_RENAME:
                        showRenameDialog(tabIndex());
                        return true;
                    default:
                        return false;
                }
            }
        });
        popup.show();
    }

    /** 文章を部分コピー: 吹き出し本文をネイティブ画面で選択可能に表示。 */
    private void openPartialCopyDialog() {
        WebView active = holder.isBrowserVisible() ? browserWebView : museWebView;
        if (active == null) return;
        final boolean browserVisible = holder.isBrowserVisible();
        String js = "(function(){"
                + "var out=[];"
                + (!browserVisible
                    ? "var els=document.querySelectorAll('[class*=\"bubble\"]');"
                      + "for(var i=els.length-1;i>=0&&out.length<15;i--){"
                      + "var el=els[i];"
                      + "if(el.querySelector('[class*=\"bubble\"]')) continue;"
                      + "var t=(el.innerText||'').trim();"
                      + "if(t) out.push(t.substring(0,30000));}"
                    : "")
                + "if(!out.length){"
                + "var b=document.body?document.body.innerText.trim():'';"
                + "if(b) out.push(b.substring(0,30000));}"
                + "return JSON.stringify(out);})()";
        active.evaluateJavascript(js, new android.webkit.ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                try {
                    String json = value;
                    if (json == null || json.equals("null")) {
                        throw new IllegalArgumentException("empty");
                    }
                    // evaluateJavascript returns a JSON-quoted string.
                    json = new org.json.JSONTokener(json).nextValue().toString();
                    org.json.JSONArray arr = new org.json.JSONArray(json);
                    java.util.List<String> texts =
                            new java.util.ArrayList<>();
                    for (int i = 0; i < arr.length(); i++) {
                        String t = arr.optString(i, "").trim();
                        if (!t.isEmpty()) texts.add(t);
                    }
                    if (texts.isEmpty()) {
                        throw new IllegalArgumentException("empty");
                    }
                    showPartialCopyDialog(texts);
                } catch (Exception e) {
                    if (!isFinishing() && !isDestroyed()) {
                        Toast.makeText(BaseTabActivity.this,
                                "コピーできる文章が見つかりませんでした",
                                Toast.LENGTH_SHORT).show();
                    }
                }
            }
        });
    }

    private void showPartialCopyDialog(final java.util.List<String> texts) {
        if (isFinishing() || isDestroyed()) return;
        final int[] index = {0};
        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (16 * density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        final android.widget.TextView counter =
                new android.widget.TextView(this);
        final android.widget.TextView body =
                new android.widget.TextView(this);
        body.setTextIsSelectable(true);
        body.setTextSize(15f);
        body.setLineSpacing(0f, 1.25f);
        body.setPadding(pad, pad, pad, pad);

        final android.widget.ScrollView scroll =
                new android.widget.ScrollView(this);
        if (texts.size() >= 2) {
            LinearLayout bar = new LinearLayout(this);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(android.view.Gravity.CENTER);
            android.widget.Button prev = new android.widget.Button(this);
            prev.setText("◀ 前の発言");
            counter.setGravity(android.view.Gravity.CENTER);
            counter.setPadding(pad, 0, pad, 0);
            android.widget.Button next = new android.widget.Button(this);
            next.setText("次の発言 ▶");
            bar.addView(prev);
            bar.addView(counter);
            bar.addView(next);
            root.addView(bar);
            prev.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (index[0] < texts.size() - 1) index[0]++;
                    body.setText(texts.get(index[0]));
                    counter.setText((index[0] + 1) + " / " + texts.size());
                    scroll.scrollTo(0, 0);
                }
            });
            next.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (index[0] > 0) index[0]--;
                    body.setText(texts.get(index[0]));
                    counter.setText((index[0] + 1) + " / " + texts.size());
                    scroll.scrollTo(0, 0);
                }
            });
        }
        counter.setText("1 / " + texts.size());
        body.setText(texts.get(0));

        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        new android.app.AlertDialog.Builder(this)
                .setTitle("文章を部分コピー")
                .setView(root)
                .setPositiveButton("全文コピー",
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(
                                    android.content.DialogInterface d, int w) {
                                android.content.ClipboardManager cm =
                                        (android.content.ClipboardManager)
                                                getSystemService(CLIPBOARD_SERVICE);
                                if (cm != null) {
                                    cm.setPrimaryClip(android.content.ClipData
                                            .newPlainText("park",
                                                    texts.get(index[0])));
                                }
                                Toast.makeText(BaseTabActivity.this,
                                        "全文をコピーしました",
                                        Toast.LENGTH_SHORT).show();
                            }
                        })
                .setNegativeButton("閉じる", null)
                .show();
    }

    private void requestStartKeepAlive() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    NOTIF_PERM_REQUEST);
            return;
        }
        startKeepAliveService();
    }

    private void startKeepAliveService() {
        Intent intent = new Intent(this, serviceClassForTab(tabIndex()));
        intent.setAction(BaseKeepAliveService.ACTION_START);
        intent.putExtra(BaseKeepAliveService.EXTRA_TAB_NAME, tabName(tabIndex()));
        try {
            startForegroundService(intent);
        } catch (RuntimeException e) {
            holder.setKeepAliveEnabled(false);
            syncUiState();
            Toast.makeText(this,
                    "OSの制限によりパークブラウザを開始できませんでした（時間をおいて再度お試しください）",
                    Toast.LENGTH_LONG).show();
            return;
        }
        holder.setKeepAliveEnabled(true);
        holder.keepWebViewsRunning();
        syncUiState();
        Toast.makeText(this,
                "パークブラウザを開始しました（通知からいつでも停止できます）",
                Toast.LENGTH_SHORT).show();
    }

    private void stopKeepAliveService() {
        Intent intent = new Intent(this, serviceClassForTab(tabIndex()));
        intent.setAction(BaseKeepAliveService.ACTION_STOP);
        startService(intent);
        holder.setKeepAliveEnabled(false);
        syncUiState();
        Toast.makeText(this, "パークブラウザを停止しました", Toast.LENGTH_SHORT).show();
    }

    private void showAuditLogDialog() {
        java.util.List<String> entries = AuditLog.readRecent(this, tabIndex(), 100);
        TextView text = new TextView(this);
        text.setPadding(36, 20, 36, 20);
        text.setTextSize(12f);
        if (entries.isEmpty()) {
            text.setText("まだ操作履歴がありません。\n"
                    + "ブリッジ経由の操作が実行されると、ここに記録されます。");
        } else {
            StringBuilder sb = new StringBuilder();
            for (String entry : entries) {
                sb.append(entry).append('\n');
            }
            text.setText(sb.toString().trim());
        }
        ScrollView scroll = new ScrollView(this);
        scroll.addView(text);
        new AlertDialog.Builder(this)
                .setTitle("操作履歴（タブ" + tabIndex() + "・新しい順）")
                .setView(scroll)
                .setPositiveButton("閉じる", null)
                .show();
    }

    /**
     * Parses a one-line bridge config import:
     *   park1:<token>|<gasUrl>|<workersUrl>
     * (either URL may be empty). A JSON object with token/gas/workers keys
     * is also accepted. Returns {token, gasUrl, workersUrl} or null.
     */
    private static String[] parseImportLine(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        String token = "";
        String gas = "";
        String workers = "";
        try {
            if (raw.startsWith("park1:")) {
                String[] parts = raw.substring("park1:".length()).split("\\|", -1);
                if (parts.length < 1 || parts.length > 3) return null;
                token = parts[0].trim();
                if (parts.length > 1) gas = parts[1].trim();
                if (parts.length > 2) workers = parts[2].trim();
            } else if (raw.startsWith("{")) {
                org.json.JSONObject o = new org.json.JSONObject(raw);
                token = o.optString("token", o.optString("secret", "")).trim();
                gas = o.optString("gas", o.optString("gasUrl", "")).trim();
                workers = o.optString("workers", o.optString("workersUrl", "")).trim();
            } else {
                return null;
            }
        } catch (Exception e) {
            return null;
        }
        if (token.length() < 16) return null;
        if (!gas.isEmpty() && !gas.startsWith("https://")) return null;
        if (!workers.isEmpty() && !workers.startsWith("https://")) return null;
        if (gas.isEmpty() && workers.isEmpty()) return null;
        return new String[]{token, gas, workers};
    }

    private void showBridgeConfigDialog() {
        BridgeConfig current = BridgeConfig.load(this, tabIndex());

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(36, 20, 36, 8);

        TextView statusView = new TextView(this);
        statusView.setText("現在の状態: " + BaseKeepAliveService.getCurrentBridgeStatus());
        statusView.setTextSize(12f);
        statusView.setTextColor(Color.parseColor("#2E7D32"));
        statusView.setPadding(0, 0, 0, 16);
        box.addView(statusView);

        TextView modeView = new TextView(this);
        modeView.setText("現在の経路: " + current.modeSummary()
                + "（両方入れると Workers がメイン、Apps Script が予備になります）");
        modeView.setTextSize(12f);
        modeView.setPadding(0, 0, 0, 16);
        box.addView(modeView);

        final EditText inputImport = new EditText(this);
        inputImport.setSingleLine(true);
        inputImport.setHint("設定を一括インポート（Muse が出した1行を貼り付け）");
        box.addView(inputImport);

        final Button importButton = new Button(this);
        importButton.setText("貼り付けた1行を読み込む");
        box.addView(importButton);

        final CheckBox cbEnable = new CheckBox(this);
        cbEnable.setText("自動操作ブリッジを有効化（パークブラウザを自動開始）");
        cbEnable.setChecked(current.enabled);
        box.addView(cbEnable);

        final EditText inputToken = new EditText(this);
        inputToken.setSingleLine(true);
        inputToken.setHint("合言葉 / トークン（必須）");
        inputToken.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        inputToken.setText(current.token);
        box.addView(inputToken);

        final EditText inputGasUrl = new EditText(this);
        inputGasUrl.setSingleLine(true);
        inputGasUrl.setHint("GAS URL (https://script.google.com/macros/s/.../exec)");
        inputGasUrl.setText(current.gasUrl);
        box.addView(inputGasUrl);

        final EditText inputWorkersUrl = new EditText(this);
        inputWorkersUrl.setSingleLine(true);
        inputWorkersUrl.setHint("Cloudflare Workers URL (https://...workers.dev)");
        inputWorkersUrl.setText(current.workersUrl);
        box.addView(inputWorkersUrl);

        final CheckBox cbEval = new CheckBox(this);
        cbEval.setText("任意の JS 実行 (eval) を許可（上級者向け）");
        cbEval.setChecked(current.allowEval);
        box.addView(cbEval);

        final EditText inputAllowedDomains = new EditText(this);
        inputAllowedDomains.setSingleLine(true);
        inputAllowedDomains.setHint("操作を許可するドメイン（任意・カンマ区切り、空欄=制限なし）");
        inputAllowedDomains.setText(current.allowedDomains);
        box.addView(inputAllowedDomains);

        importButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String[] parsed = parseImportLine(
                        inputImport.getText().toString().trim());
                if (parsed == null) {
                    Toast.makeText(BaseTabActivity.this,
                            "読み込めませんでした。Muse が出した1行（park1:...）を"
                                    + "そのまま貼り付けてください",
                            Toast.LENGTH_LONG).show();
                    return;
                }
                inputToken.setText(parsed[0]);
                inputGasUrl.setText(parsed[1]);
                inputWorkersUrl.setText(parsed[2]);
                cbEnable.setChecked(true);
                Toast.makeText(BaseTabActivity.this,
                        "読み込みました。内容を確認して「保存」を押してください",
                        Toast.LENGTH_LONG).show();
            }
        });

        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);
        new AlertDialog.Builder(this)
                .setTitle("自動操作ブリッジ設定（タブ" + tabIndex() + "）")
                .setView(scroll)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        boolean enabled = cbEnable.isChecked();
                        String gasUrl = inputGasUrl.getText().toString().trim();
                        String workersUrl = inputWorkersUrl.getText().toString().trim();
                        String tok = inputToken.getText().toString().trim();
                        boolean allowEval = cbEval.isChecked();
                        String allowedDomains =
                                inputAllowedDomains.getText().toString().trim();
                        if (enabled && tok.isEmpty()) {
                            Toast.makeText(BaseTabActivity.this,
                                    "有効化するには合言葉（トークン）を入力してください",
                                    Toast.LENGTH_LONG).show();
                            return;
                        }
                        if (enabled && tok.length() < 16) {
                            Toast.makeText(BaseTabActivity.this,
                                    "合言葉は16文字以上で入力してください（短い合言葉は推測されやすく危険です）",
                                    Toast.LENGTH_LONG).show();
                            return;
                        }
                        if (enabled && ((!gasUrl.isEmpty() && !gasUrl.startsWith("https://"))
                                || (!workersUrl.isEmpty() && !workersUrl.startsWith("https://")))) {
                            Toast.makeText(BaseTabActivity.this,
                                    "中継 URL は https:// で始めてください（空欄も可）",
                                    Toast.LENGTH_LONG).show();
                            return;
                        }
                        BridgeConfig next;
                        if (gasUrl.isEmpty() && workersUrl.isEmpty() && !current.hasRelayChannels()) {
                            // No relay channels before or now: keep the legacy single-URL config (ntfy / custom relay).
                            next = new BridgeConfig(enabled, current.relayUrl, tok, allowEval,
                                    "", "", current.uaCompat, allowedDomains, current.adBlock,
                                    current.humanMode);
                        } else {
                            BridgeConfig tmp = new BridgeConfig(enabled, "", tok, allowEval, gasUrl, workersUrl);
                            next = new BridgeConfig(enabled, tmp.mainChannelUrl(), tok, allowEval,
                                    gasUrl, workersUrl, current.uaCompat, allowedDomains,
                                    current.adBlock, current.humanMode);
                        }
                        BridgeConfig.save(BaseTabActivity.this, tabIndex(), next);
                        if (enabled) {
                            if (holder.isKeepAliveEnabled()) {
                                Intent reloadIntent = new Intent(BaseTabActivity.this,
                                        serviceClassForTab(tabIndex()));
                                reloadIntent.setAction(BaseKeepAliveService.ACTION_RELOAD_BRIDGE);
                                startService(reloadIntent);
                            } else {
                                requestStartKeepAlive();
                            }
                            Toast.makeText(BaseTabActivity.this,
                                    "ブリッジ設定を保存しました", Toast.LENGTH_SHORT).show();
                        } else if (holder.isKeepAliveEnabled()) {
                            Intent reloadIntent = new Intent(BaseTabActivity.this,
                                    serviceClassForTab(tabIndex()));
                            reloadIntent.setAction(BaseKeepAliveService.ACTION_RELOAD_BRIDGE);
                            startService(reloadIntent);
                            Toast.makeText(BaseTabActivity.this,
                                    "ブリッジを OFF にしました", Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .setNegativeButton("キャンセル", null)
                .show();
    }

    private void requestIgnoreBatteryOptimizations() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
            Toast.makeText(this, "すでにバッテリー最適化から除外されています", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
            }
        }
    }


    // ------------------------------------------------------------------
    // Chat background (theme color / wallpaper behind the muse.ai view)
    // ------------------------------------------------------------------

    /**
     * Applies the per-tab chat background: native layers behind museWebView
     * plus a lightweight CSS transparency injection for the page's outer
     * containers only. Hidden (and CSS removed) while the in-app browser
     * is showing or the mode is OFF.
     */
    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // Fold open/close resizes the WebView; re-apply the background
        // transparency after the page settles into the new layout.
        if (museWebView != null) {
            Runnable reapply = new Runnable() {
                @Override
                public void run() {
                    if (!isFinishing() && !isDestroyed()) applyChatBg(true);
                }
            };
            museWebView.postDelayed(reapply, 300);
            museWebView.postDelayed(reapply, 1000);
        }
    }

    private void applyChatBg(boolean forceCss) {
        if (webContainer == null || museWebView == null || holder == null) return;
        if (chatBgCfg == null) {
            chatBgCfg = ChatBgConfig.load(this, tabIndex());
        }
        boolean active = chatBgCfg.isActive() && !holder.isBrowserVisible();
        String key = active ? chatBgCfg.mode + "|" + chatBgCfg.color + "|"
                + chatBgCfg.overlayTone + "|" + chatBgCfg.overlayAlpha + "|"
                + ChatBgConfig.imageFile(this, tabIndex()).lastModified()
                : "off";
        if (active && ChatBgConfig.MODE_IMAGE.equals(chatBgCfg.mode)) {
            java.io.File img = ChatBgConfig.imageFile(this, tabIndex());
            if (img.exists()) {
                if (chatBgBitmap == null || chatBgBitmapMtime != img.lastModified()) {
                    Bitmap bmp = BitmapFactory.decodeFile(img.getAbsolutePath());
                    if (bmp != null) {
                        chatBgBitmap = bmp;
                        chatBgBitmapMtime = img.lastModified();
                        chatBgImage.setImageBitmap(bmp);
                    }
                }
                chatBgImage.setVisibility(View.VISIBLE);
                int base = "dark".equals(chatBgCfg.overlayTone)
                        ? Color.BLACK : Color.WHITE;
                chatBgOverlay.setBackgroundColor(Color.argb(
                        chatBgCfg.overlayAlpha * 255 / 100,
                        Color.red(base), Color.green(base), Color.blue(base)));
                chatBgOverlay.setVisibility(View.VISIBLE);
            } else {
                active = false;
                key = "off";
            }
        } else if (active) {
            chatBgImage.setVisibility(View.GONE);
            try {
                chatBgOverlay.setBackgroundColor(Color.parseColor(chatBgCfg.color));
            } catch (Exception e) {
                chatBgOverlay.setBackgroundColor(Color.parseColor("#F5ECD7"));
            }
            chatBgOverlay.setVisibility(View.VISIBLE);
        }
        if (!active) {
            chatBgImage.setVisibility(View.GONE);
            chatBgOverlay.setVisibility(View.GONE);
        }
        museWebView.setBackgroundColor(active ? Color.TRANSPARENT : colorRootBg);
        chatBgTintActive = active;
        // Theme colors are already pastel; wallpaper averages need softening.
        chatBgTintColor = chatBgCfg != null
                && ChatBgConfig.MODE_IMAGE.equals(chatBgCfg.mode)
                ? pastelOf(chatBgBaseColor()) : chatBgBaseColor();
        if (bottomBar != null) {
            bottomBar.setBackgroundColor(active ? chatBgTintColor : colorRootBg);
        }
        refreshTabLabels();
        if (forceCss || !key.equals(chatBgCssKey)) {
            chatBgCssKey = key;
            injectChatBgCss(active);
        }
    }

    /** Base color of the current chat background (theme color or the
     *  wallpaper's average color), used to tint the bottom tab bar. */
    private int chatBgBaseColor() {
        if (chatBgCfg != null
                && ChatBgConfig.MODE_IMAGE.equals(chatBgCfg.mode)
                && chatBgBitmap != null) {
            try {
                Bitmap small = Bitmap.createScaledBitmap(chatBgBitmap, 16, 16, true);
                long r = 0, g = 0, b = 0;
                for (int y = 0; y < 16; y++) {
                    for (int x = 0; x < 16; x++) {
                        int px = small.getPixel(x, y);
                        r += Color.red(px);
                        g += Color.green(px);
                        b += Color.blue(px);
                    }
                }
                if (small != chatBgBitmap) small.recycle();
                return Color.rgb((int) (r / 256), (int) (g / 256), (int) (b / 256));
            } catch (Exception ignored) {
            }
        }
        try {
            return Color.parseColor(chatBgCfg != null ? chatBgCfg.color : "#F5ECD7");
        } catch (Exception e) {
            return Color.parseColor("#F5ECD7");
        }
    }

    /** Slightly deeper version of a pastel tint, for the selected tab. */
    private static int pastelStrong(int pastel) {
        float k = 0.82f;
        return Color.rgb((int) (Color.red(pastel) * k),
                (int) (Color.green(pastel) * k),
                (int) (Color.blue(pastel) * k));
    }

    /** Mixes a color toward white to make a soft pastel tint. */
    private static int pastelOf(int color) {
        float white = 0.68f;
        int r = (int) (Color.red(color) * (1 - white) + 255 * white);
        int g = (int) (Color.green(color) * (1 - white) + 255 * white);
        int b = (int) (Color.blue(color) * (1 - white) + 255 * white);
        return Color.rgb(r, g, b);
    }

    private void injectChatBgCss(boolean active) {
        if (museWebView == null) return;
        String js;
        if (active) {
            // 3-point intersection (Gemini proposal): elements present at
            // all of 20%/45%/70% height along the composer's center line
            // are the true background containers; bubbles and images do
            // not span all three points.
            js = ""
                    + "(function(){"
                    + "  var id='park-chat-bg';"
                    + "  var el=document.getElementById(id);"
                    + "  if(!el){el=document.createElement('style');el.id=id;"
                    + "    (document.head||document.documentElement).appendChild(el);}"
                    + "  el.textContent='html,body,#__next,#root,main{background:transparent !important;}';"
                    + "  var blend=document.getElementById('park-blend-bg');"
                    + "  if(blend)blend.remove();"
                    + "  function guarded(n,cs){"
                    + "    var tag=n.tagName;"
                    + "    if(tag==='IMG'||tag==='VIDEO'||tag==='CANVAS'||tag==='ASIDE'"
                    + "        ||tag==='NAV'||tag==='HEADER'||tag==='FOOTER') return true;"
                    + "    var role=n.getAttribute&&n.getAttribute('role');"
                    + "    if(role==='dialog'||role==='navigation'||role==='menu'"
                    + "        ||role==='listbox'||role==='tooltip') return true;"
                    + "    if(cs.boxShadow&&cs.boxShadow!=='none') return true;"
                    + "    if(String(n.className).indexOf('bubble')>=0) return true;"
                    + "    var rad=Math.max(parseFloat(cs.borderTopLeftRadius)||0,"
                    + "        parseFloat(cs.borderTopRightRadius)||0,"
                    + "        parseFloat(cs.borderBottomLeftRadius)||0,"
                    + "        parseFloat(cs.borderBottomRightRadius)||0);"
                    + "    if(rad>=4){"
                    + "      var r=n.getBoundingClientRect();"
                    + "      var outer=r.width>=window.innerWidth*0.85"
                    + "          &&r.height>=window.innerHeight*0.85;"
                    + "      if(!outer) return true;"
                    + "    }"
                    + "    return false;"
                    + "  }"
                    + "  function clearEl(n){"
                    + "    var cs=getComputedStyle(n);"
                    + "    if(guarded(n,cs)) return;"
                    + "    var bg=cs.backgroundColor;"
                    + "    if(bg&&bg!=='transparent'&&bg!=='rgba(0, 0, 0, 0)'){"
                    + "      n.style.setProperty('background-color','transparent','important');"
                    + "      n.setAttribute('data-park-bg-cleared','1');"
                    + "    }"
                    + "    var bgImg=cs.backgroundImage;"
                    + "    if(bgImg&&bgImg.indexOf('gradient')>=0){"
                    + "      n.style.setProperty('background-image','none','important');"
                    + "      n.setAttribute('data-park-bg-cleared','1');"
                    + "    }"
                    + "  }"
                    + "  function clearBig(){"
                    + "    var vw=window.innerWidth, vh=window.innerHeight;"
                    + "    var comp=document.querySelector('textarea,[contenteditable=\"true\"]');"
                    + "    var cx=vw*0.5;"
                    + "    if(comp){"
                    + "      var cr=comp.getBoundingClientRect();"
                    + "      if(cr.width>0) cx=cr.left+cr.width*0.5;"
                    + "    }"
                    + "    var ys=[vh*0.20, vh*0.45, vh*0.70];"
                    + "    var stacks=ys.map(function(y){return document.elementsFromPoint(cx,y);});"
                    + "    var common=stacks[0].filter(function(n){"
                    + "      return stacks[1].indexOf(n)>=0&&stacks[2].indexOf(n)>=0;"
                    + "    });"
                    + "    common.forEach(clearEl);"
                    + "    var n=comp;"
                    + "    while(n&&n!==document.body){"
                    + "      if(n.nodeType===1) clearEl(n);"
                    + "      n=n.parentElement;"
                    + "    }"
                    + "  }"
                    + "  clearBig();"
                    + "  if(!window.__parkBgObserver){"
                    + "    var pending=false;"
                    + "    var schedule=function(){"
                    + "      if(pending) return; pending=true;"
                    + "      setTimeout(function(){pending=false;clearBig();},60);"
                    + "    };"
                    + "    var scheduleResize=function(){"
                    + "      setTimeout(clearBig,150);"
                    + "      setTimeout(clearBig,600);"
                    + "    };"
                    + "    window.__parkBgObserver=new MutationObserver(schedule);"
                    + "    window.__parkBgObserver.observe(document.documentElement,"
                    + "      {childList:true,subtree:true});"
                    + "    window.addEventListener('resize',scheduleResize);"
                    + "    window.addEventListener('orientationchange',scheduleResize);"
                    + "  }"
                    + "})()";
        } else {
            js = "(function(){"
                    + "var el=document.getElementById('park-chat-bg');"
                    + "if(el)el.remove();"
                    + "var blend=document.getElementById('park-blend-bg');"
                    + "if(blend)blend.remove();"
                    + "if(window.__parkBgObserver){window.__parkBgObserver.disconnect();"
                    + "window.__parkBgObserver=null;}"
                    + "var cleared=document.querySelectorAll('[data-park-bg-cleared]');"
                    + "for(var i=0;i<cleared.length;i++){"
                    + "  cleared[i].style.removeProperty('background-color');"
                    + "  cleared[i].style.removeProperty('background-image');"
                    + "  cleared[i].removeAttribute('data-park-bg-cleared');"
                    + "}"
                    + "})()";
        }
        try {
            museWebView.evaluateJavascript(js, null);
        } catch (Exception ignored) {
        }
    }

    /**
     * muse.ai keeps focus in the composer after sending, so the keyboard
     * stays open (same in Chrome). When a send clears the composer, blur
     * it so the keyboard closes. Enter inserts a newline instead of
     * sending (send via the button only), since phone keyboards have no
     * Shift+Enter. Harmless if the page structure changes.
     */
    private void injectKeyboardCloseHelper(WebView view, String url) {
        if (view == null || url == null) return;
        String host = Uri.parse(url).getHost();
        if (host == null || !(host.equals("muse.ai") || host.endsWith(".muse.ai"))) {
            return;
        }
        String js = "(function(){"
                + "if(window.__parkKbClose) return; window.__parkKbClose=true;"
                + "function composer(){"
                + "  var ae=document.activeElement;"
                + "  if(ae && (ae.tagName==='TEXTAREA' || ae.isContentEditable)) return ae;"
                + "  return document.querySelector('textarea');"
                + "}"
                + "function textOf(el){"
                + "  if(!el) return '';"
                + "  return (el.value!==undefined ? el.value : el.innerText) || '';"
                + "}"
                + "function maybeBlur(el){"
                + "  setTimeout(function(){"
                + "    if(el && textOf(el).trim()==='' && document.activeElement===el){"
                + "      el.blur();"
                + "    }"
                + "  }, 350);"
                + "}"
                + "document.addEventListener('click', function(e){"
                + "  var btn=e.target && e.target.closest ? e.target.closest('button') : null;"
                + "  if(!btn) return;"
                + "  var el=composer();"
                + "  if(el && textOf(el).trim()!=='') maybeBlur(el);"
                + "}, true);"
                + "document.addEventListener('keydown', function(e){"
                + "  if(e.key!=='Enter' || e.shiftKey || e.isComposing) return;"
                + "  var el=composer();"
                + "  if(!el || document.activeElement!==el) return;"
                + "  e.preventDefault(); e.stopPropagation();"
                + "  if(el.tagName==='TEXTAREA'){"
                + "    var st=el.selectionStart, en=el.selectionEnd;"
                + "    el.setRangeText('\\n', st, en, 'end');"
                + "    el.dispatchEvent(new Event('input',{bubbles:true}));"
                + "  } else {"
                + "    document.execCommand('insertText', false, '\\n');"
                + "  }"
                + "}, true);"
                + "})()";
        try {
            view.evaluateJavascript(js, null);
        } catch (Exception ignored) {
        }
    }

    private void showChatBgDialog() {
        final ChatBgConfig cur = ChatBgConfig.load(this, tabIndex());
        final String[] pendingMode = {cur.mode};
        final String[] pendingColor = {cur.color};
        final String[] pendingTone = {cur.overlayTone};

        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(48, 24, 48, 8);

        TextView modeLabel = new TextView(this);
        modeLabel.setText("モード");
        form.addView(modeLabel);
        RadioGroup modeGroup = new RadioGroup(this);
        modeGroup.setOrientation(RadioGroup.HORIZONTAL);
        final RadioButton rbOff = new RadioButton(this);
        rbOff.setText("OFF（標準）");
        final RadioButton rbColor = new RadioButton(this);
        rbColor.setText("テーマカラー");
        final RadioButton rbImage = new RadioButton(this);
        rbImage.setText("壁紙画像");
        modeGroup.addView(rbOff);
        modeGroup.addView(rbColor);
        modeGroup.addView(rbImage);
        if (ChatBgConfig.MODE_COLOR.equals(cur.mode)) rbColor.setChecked(true);
        else if (ChatBgConfig.MODE_IMAGE.equals(cur.mode)) rbImage.setChecked(true);
        else rbOff.setChecked(true);
        modeGroup.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup group, int checkedId) {
                if (rbColor.isChecked()) pendingMode[0] = ChatBgConfig.MODE_COLOR;
                else if (rbImage.isChecked()) pendingMode[0] = ChatBgConfig.MODE_IMAGE;
                else pendingMode[0] = ChatBgConfig.MODE_OFF;
            }
        });
        form.addView(modeGroup);

        TextView colorLabel = new TextView(this);
        colorLabel.setText("テーマカラー（タップで選択）");
        colorLabel.setPadding(0, 24, 0, 4);
        form.addView(colorLabel);
        final TextView selectedColorLabel = new TextView(this);
        selectedColorLabel.setText("選択中：" + cur.color);
        selectedColorLabel.setPadding(0, 4, 0, 4);
        String[][] pastels = {
                {"桜", "#FFD9E2"}, {"桃", "#FFE3D3"}, {"きなこ", "#F5ECD7"},
                {"檸檬", "#FFF3C4"}, {"若葉", "#DFF2D8"}, {"薄荷", "#D8F3E8"},
                {"そら", "#D6EEF8"}, {"藤", "#E3DCF7"}, {"薄紫", "#F0DFF5"},
                {"灰桜", "#F3E2E4"}, {"空色", "#CFE8F7"}, {"生成り", "#FAF3E3"}};
        final java.util.List<Button> swatches = new java.util.ArrayList<>();
        for (int row = 0; row < 3; row++) {
            LinearLayout swatchRow = new LinearLayout(this);
            swatchRow.setOrientation(LinearLayout.HORIZONTAL);
            for (int col = 0; col < 4; col++) {
                final String[] pastel = pastels[row * 4 + col];
                final Button b = new Button(this);
                b.setText(pastel[0]);
                b.setTextSize(12);
                b.setMinWidth(0);
                b.setMinimumWidth(0);
                b.setBackgroundColor(Color.parseColor(pastel[1]));
                b.setTextColor(Color.parseColor("#4A3B28"));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                lp.setMargins(4, 4, 4, 4);
                b.setLayoutParams(lp);
                b.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        pendingColor[0] = pastel[1];
                        selectedColorLabel.setText(
                                "選択中：" + pastel[0] + " " + pastel[1]);
                        rbColor.setChecked(true);
                        for (Button other : swatches) {
                            other.setTypeface(null, Typeface.NORMAL);
                        }
                        b.setTypeface(null, Typeface.BOLD);
                    }
                });
                if (pastel[1].equalsIgnoreCase(cur.color)) {
                    b.setTypeface(null, Typeface.BOLD);
                    selectedColorLabel.setText(
                            "選択中：" + pastel[0] + " " + pastel[1]);
                }
                swatches.add(b);
                swatchRow.addView(b);
            }
            form.addView(swatchRow);
        }
        form.addView(selectedColorLabel);

        TextView imageLabel = new TextView(this);
        imageLabel.setText("壁紙画像");
        imageLabel.setPadding(0, 24, 0, 4);
        form.addView(imageLabel);
        chatBgImageStatus = new TextView(this);
        chatBgImageStatus.setText(ChatBgConfig.imageFile(this, tabIndex()).exists()
                ? "画像：設定済み" : "画像：未設定");
        form.addView(chatBgImageStatus);
        Button pick = new Button(this);
        pick.setText("画像を選ぶ");
        pick.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                rbImage.setChecked(true);
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("image/*");
                try {
                    startActivityForResult(intent, CHAT_BG_IMAGE_REQUEST);
                } catch (Exception e) {
                    Toast.makeText(BaseTabActivity.this,
                            "画像を選べるアプリが見つかりません",
                            Toast.LENGTH_SHORT).show();
                }
            }
        });
        form.addView(pick);

        TextView toneLabel = new TextView(this);
        toneLabel.setText("壁紙の上の膜（読みやすさ調整）");
        toneLabel.setPadding(0, 24, 0, 4);
        form.addView(toneLabel);
        RadioGroup toneGroup = new RadioGroup(this);
        toneGroup.setOrientation(RadioGroup.HORIZONTAL);
        final RadioButton rbLight = new RadioButton(this);
        rbLight.setText("白系");
        final RadioButton rbDark = new RadioButton(this);
        rbDark.setText("黒系");
        toneGroup.addView(rbLight);
        toneGroup.addView(rbDark);
        if ("dark".equals(cur.overlayTone)) rbDark.setChecked(true);
        else rbLight.setChecked(true);
        toneGroup.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup group, int checkedId) {
                pendingTone[0] = rbDark.isChecked() ? "dark" : "light";
            }
        });
        form.addView(toneGroup);

        final TextView alphaLabel = new TextView(this);
        alphaLabel.setText("膜の濃さ：" + cur.overlayAlpha + "%");
        form.addView(alphaLabel);
        final SeekBar alphaBar = new SeekBar(this);
        alphaBar.setMax(85);
        alphaBar.setProgress(cur.overlayAlpha);
        alphaBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                alphaLabel.setText("膜の濃さ：" + progress + "%");
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        form.addView(alphaBar);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);

        new AlertDialog.Builder(this)
                .setTitle("チャット背景の設定（このタブ）")
                .setView(scroll)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        ChatBgConfig next = new ChatBgConfig(
                                pendingMode[0], pendingColor[0], pendingTone[0],
                                alphaBar.getProgress());
                        // Commit a freshly picked image, or clean up on OFF.
                        java.io.File tmp = ChatBgConfig.tempImageFile(
                                BaseTabActivity.this, tabIndex());
                        java.io.File dst = ChatBgConfig.imageFile(
                                BaseTabActivity.this, tabIndex());
                        if (tmp.exists()) {
                            if (dst.exists()) dst.delete();
                            tmp.renameTo(dst);
                            chatBgBitmapMtime = -1;
                        }
                        if (ChatBgConfig.MODE_OFF.equals(next.mode) && dst.exists()) {
                            dst.delete();
                            chatBgBitmap = null;
                            chatBgBitmapMtime = -1;
                        }
                        ChatBgConfig.save(BaseTabActivity.this, tabIndex(), next);
                        chatBgCfg = next;
                        chatBgCssKey = "";
                        applyChatBg(true);
                        Toast.makeText(BaseTabActivity.this,
                                "チャット背景を保存しました",
                                Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("キャンセル", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        java.io.File tmp = ChatBgConfig.tempImageFile(
                                BaseTabActivity.this, tabIndex());
                        if (tmp.exists()) tmp.delete();
                    }
                })
                .show();
    }

    /** Decodes the picked image, downscales to max 1280px, saves as JPEG. */
    private void saveChatBgImage(Uri uri) {
        java.io.InputStream in = null;
        java.io.FileOutputStream out = null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            in = getContentResolver().openInputStream(uri);
            BitmapFactory.decodeStream(in, null, bounds);
            in.close();
            int sample = 1;
            int longest = Math.max(bounds.outWidth, bounds.outHeight);
            while (longest / (sample * 2) >= 1280) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            in = getContentResolver().openInputStream(uri);
            Bitmap bmp = BitmapFactory.decodeStream(in, null, opts);
            in.close();
            in = null;
            if (bmp == null) throw new Exception("decode failed");
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            int max = Math.max(w, h);
            if (max > 1280) {
                float scale = 1280f / max;
                Bitmap scaled = Bitmap.createScaledBitmap(bmp,
                        Math.round(w * scale), Math.round(h * scale), true);
                if (scaled != bmp) bmp.recycle();
                bmp = scaled;
            }
            out = new java.io.FileOutputStream(
                    ChatBgConfig.tempImageFile(this, tabIndex()));
            bmp.compress(Bitmap.CompressFormat.JPEG, 80, out);
            out.close();
            out = null;
            bmp.recycle();
            if (chatBgImageStatus != null) {
                chatBgImageStatus.setText("画像：選択済み（保存で反映）");
            }
            Toast.makeText(this, "画像を選びました。保存で反映されます",
                    Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "画像を読み込めませんでした",
                    Toast.LENGTH_SHORT).show();
        } finally {
            if (in != null) {
                try { in.close(); } catch (Exception ignored) {}
            }
            if (out != null) {
                try { out.close(); } catch (Exception ignored) {}
            }
        }
    }

    private void syncUiState() {
        boolean browserMode = holder.isBrowserVisible();
        applyChatBg(false);
        if (museWebView != null) {
            museWebView.setVisibility(browserMode ? View.GONE : View.VISIBLE);
        }
        if (browserWebView != null) {
            browserWebView.setVisibility(browserMode ? View.VISIBLE : View.GONE);
        }
        if (browserToolbar != null) {
            browserToolbar.setVisibility(browserMode ? View.VISIBLE : View.GONE);
        }
        if (browserToggleButton != null) {
            browserToggleButton.setBackgroundColor(
                    browserMode ? colorHighlight : Color.TRANSPARENT);
        }
        if (keepAliveBanner != null) {
            if (!holder.isKeepAliveEnabled()) {
                keepAliveBanner.setText("○ パークブラウザ停止中（タップで開始）");
                keepAliveBanner.setBackgroundColor(Color.parseColor("#616161"));
            } else if (!BridgeConfig.load(this, tabIndex()).isReady()) {
                keepAliveBanner.setText("● パークブラウザ待機中（タップで停止）");
                keepAliveBanner.setBackgroundColor(Color.parseColor("#2E7D32"));
            } else {
                String lastOp = BaseKeepAliveService.getLastOperationSummary();
                keepAliveBanner.setText(lastOp != null
                        ? "● パークブラウザ待機中｜直近 " + lastOp + "（タップで停止）"
                        : "● パークブラウザ待機中｜自動操作OK（タップで停止）");
                keepAliveBanner.setBackgroundColor(Color.parseColor("#2E7D32"));
            }
        }
        if (browserMode && urlInput != null && !urlInput.hasFocus() && browserWebView.getUrl() != null) {
            urlInput.setText(browserWebView.getUrl());
        }
        updateBrowserNavButtons();
        refreshTabLabels();
    }

    private void updateBrowserNavButtons() {
        if (btnBack != null && browserWebView != null) {
            btnBack.setAlpha(browserWebView.canGoBack() ? 1.0f : 0.35f);
        }
        if (btnForward != null && browserWebView != null) {
            btnForward.setAlpha(browserWebView.canGoForward() ? 1.0f : 0.35f);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == NOTIF_PERM_REQUEST) {
            startKeepAliveService();
        } else if (requestCode == MEDIA_PERM_REQUEST && pendingPermissionRequest != null) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                pendingPermissionRequest.grant(
                        new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
            } else {
                pendingPermissionRequest.deny();
            }
            pendingPermissionRequest = null;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == CHAT_BG_IMAGE_REQUEST) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                saveChatBgImage(data.getData());
            }
            return;
        }
        if (requestCode != FILE_CHOOSER_REQUEST || filePathCallback == null) {
            return;
        }
        Uri[] results = null;
        if (resultCode == RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                int n = data.getClipData().getItemCount();
                results = new Uri[n];
                for (int i = 0; i < n; i++) {
                    results[i] = data.getClipData().getItemAt(i).getUri();
                }
            } else if (data.getData() != null) {
                results = new Uri[]{data.getData()};
            }
        }
        filePathCallback.onReceiveValue(results);
        filePathCallback = null;
    }

    private static boolean isInternalHost(String host) {
        if (host == null) return false;
        return host.equals("muse.ai") || host.endsWith(".muse.ai")
                || host.equals("meta.ai") || host.endsWith(".meta.ai")
                || host.equals("meta.com") || host.endsWith(".meta.com")
                || host.equals("facebook.com") || host.endsWith(".facebook.com")
                || host.equals("accounts.google.com")
                || host.equals("appleid.apple.com");
    }

    private File namesFile() {
        return new File(getFilesDir(), "tabnames.properties");
    }

    private Properties loadNames() {
        File f = namesFile();
        long mtime = f.exists() ? f.lastModified() : -1;
        long size = f.exists() ? f.length() : -1;
        if (cachedNames != null && mtime == cachedNamesMtime && size == cachedNamesSize) {
            return cachedNames;
        }
        Properties p = new Properties();
        if (f.exists()) {
            try (FileInputStream in = new FileInputStream(f)) {
                p.load(in);
            } catch (Exception ignored) {
            }
        }
        cachedNames = p;
        cachedNamesMtime = mtime;
        cachedNamesSize = size;
        return p;
    }

    private String tabName(int i) {
        String name = loadNames().getProperty("tab" + i);
        if (name == null || name.trim().isEmpty()) {
            return "タブ" + i;
        }
        return name;
    }

    /**
     * Atomic write (temp file + rename) so concurrent tab processes never read a half-written file.
     */
    private void saveTabName(int i, String name) {
        File target = namesFile();
        File tmp = new File(getFilesDir(), "tabnames.properties.tmp." + android.os.Process.myPid());
        try {
            Properties p = loadNames();
            p.setProperty("tab" + i, name);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                p.store(out, "Muse house tab names");
                out.getFD().sync();
            }
            if (!tmp.renameTo(target)) {
                try (FileOutputStream out = new FileOutputStream(target)) {
                    p.store(out, "Muse house tab names");
                }
                tmp.delete();
            }
            cachedNames = p;
            cachedNamesMtime = target.lastModified();
            cachedNamesSize = target.length();
        } catch (Exception ignored) {
            if (tmp.exists()) tmp.delete();
        }
    }

    private void refreshTabLabels() {
        for (int i = 1; i <= 3; i++) {
            Button b = tabButtons[i - 1];
            if (b == null) continue;
            if (i == tabIndex()) {
                b.setText("● " + tabName(i));
                b.setTypeface(null, Typeface.BOLD);
                b.setTextColor(colorBarText);
                b.setBackgroundColor(chatBgTintActive
                        ? pastelStrong(chatBgTintColor) : colorHighlight);
            } else {
                b.setText(tabName(i));
                b.setTypeface(null, Typeface.NORMAL);
                b.setTextColor(colorBarText);
                b.setBackgroundColor(Color.TRANSPARENT);
            }
        }
    }

    private void showRenameDialog(final int target) {
        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(tabName(target));
        input.setSelectAllOnFocus(true);
        new AlertDialog.Builder(this)
                .setTitle("タブ" + target + " の名前")
                .setMessage("そのタブで使う Muse の名前など、好きな名前を付けられます。")
                .setView(input)
                .setPositiveButton("変更", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        String name = input.getText().toString().trim();
                        if (!name.isEmpty()) {
                            if (name.codePointCount(0, name.length()) > 12) {
                                name = name.substring(0, name.offsetByCodePoints(0, 12));
                            }
                            saveTabName(target, name);
                            refreshTabLabels();
                        }
                    }
                })
                .setNegativeButton("キャンセル", null)
                .show();
    }

    private void switchTab(int target) {
        Intent intent = new Intent(this, activityClassForTab(target));
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
    }

    private void handleBackNavigation() {
        if (holder.isBrowserVisible()) {
            if (browserWebView != null && browserWebView.canGoBack()) {
                browserWebView.goBack();
            } else {
                setBrowserVisible(false);
            }
            return;
        }
        if (museWebView != null && museWebView.canGoBack()) {
            museWebView.goBack();
            return;
        }
        finish();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (Build.VERSION.SDK_INT < 33) {
            handleBackNavigation();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (museWebView != null) {
            museWebView.saveState(outState);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush();
        if (!holder.isKeepAliveEnabled()) {
            holder.pauseWebViews();
        } else {
            holder.keepWebViewsRunning();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyChatBg(true);
        holder.attachContext(this);
        holder.keepWebViewsRunning();
        syncUiState();
    }

    @Override
    protected void onDestroy() {
        if (filePathCallback != null) {
            filePathCallback.onReceiveValue(null);
            filePathCallback = null;
        }
        if (pendingPermissionRequest != null) {
            pendingPermissionRequest.deny();
            pendingPermissionRequest = null;
        }
        if (Build.VERSION.SDK_INT >= 33 && backInvokedCallback instanceof OnBackInvokedCallback) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(
                    (OnBackInvokedCallback) backInvokedCallback);
            backInvokedCallback = null;
        }
        detachFromParent(museWebView);
        detachFromParent(browserWebView);
        holder.detachFromActivity(getApplicationContext());
        if (isFinishing() && !holder.isKeepAliveEnabled()) {
            TabWebViewHolder.destroyInstance();
        }
        super.onDestroy();
    }

    private static void detachFromParent(View v) {
        if (v != null && v.getParent() instanceof ViewGroup) {
            ((ViewGroup) v.getParent()).removeView(v);
        }
    }
}
