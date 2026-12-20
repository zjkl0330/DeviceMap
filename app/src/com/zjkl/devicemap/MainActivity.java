package com.zjkl.devicemap;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 设备地图：WebView 壳。
 *
 * 页面本体由本机 Python 服务提供（默认 127.0.0.1:8787）。
 * 服务没起来时给一句人话提示，不白屏。
 */
public class MainActivity extends Activity {

    private static final String HOST = "http://127.0.0.1:8787";
    private static final int REQ_LOC = 1001;

    private WebView web;
    private ProgressBar bar;
    private TextView tip;
    private FrameLayout root;
    private GeolocationPermissions.Callback geoCallback;
    private String geoOrigin;
    private NativeLocation locTask;
    private LocalServer server;
    private android.widget.Button satBtn;
    private android.widget.Button themeBtn;
    private android.widget.Button homeBtn;
    /** 页面是否已加载完，用于决定何时启动实时定位。 */
    private boolean pageReady;
    /** 本次启动是否已经主动申请过定位权限，避免反复弹窗。 */
    private boolean askedLocPermission;
    /** 正在登录的平台（vivo/oppo），非空表示处在登录流程中。 */
    private String loginPlatform;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // 首次启动导入预置的真实账号，装完即可用
        coordPref = new CoordPref(this);
        Store st = new Store(this);
        Seed.run(this, st);

        // 先起内置服务，页面和接口都由 App 自己提供
        server = new LocalServer(this);
        server.start();

        // 全屏：内容延伸到状态栏/导航栏，页面自己用 safe-area 留白
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 21) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            getWindow().setNavigationBarDividerColor(Color.TRANSPARENT);
            getWindow().setStatusBarContrastEnforced(false);
            getWindow().setNavigationBarContrastEnforced(false);
        }

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0d1117"));

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0d1117"));
        FrameLayout.LayoutParams wlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        root.addView(web, wlp);

        // 顶部细进度条
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setIndeterminate(false);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(3));
        bar.setLayoutParams(blp);
        bar.setVisibility(View.GONE);
        root.addView(bar);

        // 兜底提示
        tip = new TextView(this);
        tip.setTextColor(Color.parseColor("#8b949e"));
        tip.setTextSize(14);
        tip.setPadding(dp(28), dp(28), dp(28), dp(28));
        tip.setVisibility(View.GONE);
        root.addView(tip, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 原生悬浮按钮：卫星 / 主题。不经过 WebView，缓存与否都能看到。
        satBtn = makeFab("🛰", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (web == null) return;
                web.evaluateJavascript(
                        "(typeof window.__toggleLayer==='function')"
                                + " ? (window.__toggleLayer(),'ok') : 'missing'",
                        new android.webkit.ValueCallback<String>() {
                            @Override
                            public void onReceiveValue(String val) {
                                if (val != null && val.contains("missing")) {
                                    Toast.makeText(MainActivity.this,
                                            "页面是旧缓存，正在重新加载…",
                                            Toast.LENGTH_SHORT).show();
                                    reloadClean();
                                }
                            }
                        });
            }
        });
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(dp(44), dp(44));
        slp.gravity = android.view.Gravity.END | android.view.Gravity.TOP;
        slp.setMargins(0, dp(96), dp(14), 0);
        root.addView(satBtn, slp);

        // 「回 App」浮动按钮：只在离开自家页面时出现。
        // 用户点了 vivo / OPPO 登录，登录完停在云服务里，需要一个明确的出口。
        homeBtn = makeFab("⌂", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                loginPlatform = null;
                if (web != null) {
                    web.loadUrl(HOST + "/?v=" + System.currentTimeMillis());
                }
            }
        });
        homeBtn.setVisibility(View.GONE);
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(dp(46), dp(46));
        hlp.rightMargin = dp(14);
        hlp.topMargin = dp(70);
        hlp.gravity = android.view.Gravity.TOP | android.view.Gravity.RIGHT;
        root.addView(homeBtn, hlp);

        themeBtn = makeFab("🌙", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (web == null) return;
                web.evaluateJavascript(
                        "(typeof window.__cycleTheme==='function')"
                                + " ? (window.__cycleTheme(),'ok') : 'missing'",
                        new android.webkit.ValueCallback<String>() {
                            @Override
                            public void onReceiveValue(String val) {
                                if (val != null && val.contains("missing")) {
                                    Toast.makeText(MainActivity.this,
                                            "页面是旧缓存，正在重新加载…",
                                            Toast.LENGTH_SHORT).show();
                                    reloadClean();
                                }
                            }
                        });
            }
        });
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(dp(44), dp(44));
        tlp.gravity = android.view.Gravity.END | android.view.Gravity.TOP;
        tlp.setMargins(0, dp(150), dp(14), 0);
        root.addView(themeBtn, tlp);

        setContentView(root);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setGeolocationEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setAppCacheEnabled(false);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);

        // 开 WebView 调试口：登录页拿到 Cookie 后，本机服务可直接读取并保存账号，
        // 不必绕道 Edge。只在调试用途下开启，不对外暴露。
        if (Build.VERSION.SDK_INT >= 19) {
            WebView.setWebContentsDebuggingEnabled(true);
        }

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        if (Build.VERSION.SDK_INT >= 21) {
            cm.setAcceptThirdPartyCookies(web, true);
        }

        // 原生定位桥：页面里 window.NativeLoc.get() 直接拿系统坐标
        web.addJavascriptInterface(new LocBridge(), "NativeLoc");
        web.addJavascriptInterface(new BuildInfo(), "AppBuild");
        web.addJavascriptInterface(new LoginBridge(), "AppLogin");
        web.addJavascriptInterface(new UiBridge(), "AppUi");
        web.addJavascriptInterface(new CookieBridge(), "AppCookie");
        web.addJavascriptInterface(new NavBridge(), "AppNav");
        web.addJavascriptInterface(new CoordBridge(), "AppCoord");

        web.setWebChromeClient(new WebChromeClient() {            @Override
            public void onProgressChanged(WebView v, int p) {
                bar.setVisibility(p < 100 ? View.VISIBLE : View.GONE);
                bar.setProgress(p);
                if (p >= 100) bar.setVisibility(View.GONE);
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin,
                                                           GeolocationPermissions.Callback cb) {
                geoCallback = cb;
                geoOrigin = origin;
                if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                        == PackageManager.PERMISSION_GRANTED) {
                    cb.invoke(origin, true, false);
                } else {
                    requestPermissions(new String[]{
                            android.Manifest.permission.ACCESS_FINE_LOCATION,
                            android.Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOC);
                }
            }

            @Override
            public void onPermissionRequest(final PermissionRequest req) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        req.grant(req.getResources());
                    }
                });
            }
        });

        web.setWebViewClient(new WebViewClient() {
            @Override
            public android.webkit.WebResourceResponse shouldInterceptRequest(WebView v,
                                                                            WebResourceRequest req) {
                return null;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return handleUrl(r.getUrl().toString());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, String url) {
                return handleUrl(url);
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                bar.setVisibility(View.GONE);
                tip.setVisibility(View.GONE);

                // 登录流程结束：已经从账号页跳到云服务首页了，自动回家。
                // 否则用户会停在 OPPO/vivo 的云服务界面里，退不出来也不知道怎么回。
                if (loginPlatform != null && isLoginDone(url)) {
                    loginPlatform = null;
                    v.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            toastCenter("登录成功，正在返回");
                            if (web != null) {
                                web.loadUrl(HOST + "/?v=" + System.currentTimeMillis());
                            }
                        }
                    }, 1200);
                    return;
                }

                // 只在自家页面置位，登录页不算
                if (url != null && url.startsWith(HOST)) {
                    pageReady = true;
                }
                // 离开自家页面才显示「回 App」，页面上不挡操作
                if (homeBtn != null) {
                    homeBtn.setVisibility(
                            url != null && url.startsWith(HOST) ? View.GONE : View.VISIBLE);
                }
                // 页面就绪后再起实时定位，否则推过去的坐标页面还收不到
                startLiveLocation();
                // 把状态栏/导航栏实际高度交给页面，页面据此留白（不放大黑边）
                injectSafeArea(v);
                // 问一次当前主题，让原生按钮对上界面的配色
                v.evaluateJavascript(
                        "(function(){"
                                + "var t=document.documentElement.getAttribute('data-theme');"
                                + "if(window.AppUi&&window.AppUi.themeLight)window.AppUi.themeLight(t==='light');"
                                + "return t;})()", null);
            }

            @Override
            public void onReceivedError(WebView v, int code, String desc, String failingUrl) {
                showTip();
            }
        });

        // 清掉旧缓存，避免装新版后还跑旧页面
        try {
            web.clearCache(true);
            web.clearHistory();
            android.webkit.CookieManager.getInstance().flush();
        } catch (Exception ignored) {
        }

        // 先要权限。没有权限时 startLiveLocation 会直接静默返回，
        // 页面就永远只能等用户手动点「我在这」——这正是之前位置一直不动的原因。
        ensureLocationPermission();

        String start = getIntent().getStringExtra("url");
        // 带缓存戳，确保拿到 assets 里的最新页面
        String url = start != null ? start : (HOST + "/?v=" + System.currentTimeMillis());
        web.loadUrl(url);
    }

    /** 屏幕中下方一条短提示。 */
    private void toastCenter(String msg) {
        Toast t = Toast.makeText(this, msg, Toast.LENGTH_SHORT);
        t.setGravity(android.view.Gravity.BOTTOM, 0, dp(120));
        t.show();
    }

    private void showTip() {
        tip.setVisibility(View.VISIBLE);
        tip.setText("连不上本机服务。\n\n"
                + "在终端里运行：\nsh /root/workspace/vivo_distance/start.sh\n\n"
                + "然后再打开这个 App。\n\n"
                + "（服务地址 " + HOST + "）");
    }

    /** vivo 登录等外链留在 App 内，其余交给浏览器。 */
    /** 这些域名留在 App 内，不跳系统浏览器。 */
    private static boolean isInAppDomain(String url) {
        if (url == null) return false;
        String[] keep = {
                "vivo.com.cn", "vivo.com",
                "heytap.com", "heytapmobi.com",
                "oppo.com", "ocloud",
                "id.heytap.com", "cloud.heytap.com", "find.heytap.com",
                "passport.vivo.com.cn", "find.vivo.com.cn", "webcloud.vivo.com.cn",
        };
        for (String d : keep) {
            if (url.contains(d)) return true;
        }
        return false;
    }

    /**
     * 登录成功后该落回哪些页面。
     * 用户登录完停在云服务的设备列表里，会找不到回 App 的路，
     * 所以命中这些页就自动带回家。
     */
    private static boolean isLoginDone(String url) {
        if (url == null) return false;
        return url.contains("find.vivo.com.cn")
                || url.contains("cloud.heytap.com")
                || url.contains("pagemodule");
    }

    private boolean handleUrl(String url) {
        if (url == null) return false;
        if (url.startsWith(HOST)) return false;
        if (isInAppDomain(url)) return false;   // 两家登录与接口都留在 App 内
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception ignored) {
        }
        return true;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == REQ_LOC) {
            boolean ok = res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED;
            if (geoCallback != null) {
                geoCallback.invoke(geoOrigin, ok, false);
                geoCallback = null;
            }
            if (ok) {
                // 拿到权限立刻起实时定位，不用等用户手动操作
                startLiveLocation();
            } else {
                Toast.makeText(this, "没定位权限，地图上只显示设备位置", Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 用户可能刚从系统设置里打开定位或授予权限，回来就补一次
        ensureLocationPermission();
        if (NativeLocation.hasPermission(this) && NativeLocation.isLocationEnabled(this)) {
            startLiveLocation();
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent e) {
        if (keyCode == KeyEvent.KEYCODE_BACK && web.canGoBack()) {
            web.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, e);
    }

    @Override
    protected void onDestroy() {
        if (liveStop != null) {
            try { liveStop.run(); } catch (Exception ignored) {}
        }
        if (server != null) server.stop();
        if (web != null) {
            root.removeView(web);
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    /**
     * 暴露给网页的原生定位接口（异步）。
     *
     * 页面调 NativeLoc.get() 立即返回，定位完成后通过
     * window.__onNativeLocation(json) 回推，避免阻塞 UI 线程。
     */
    private class LocBridge {
        @android.webkit.JavascriptInterface
        public void get() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (locTask != null) locTask.cancel();
                    locTask = new NativeLocation(MainActivity.this);
                    locTask.request(20000, new NativeLocation.Callback() {
                        @Override
                        public void onLocation(double lat, double lon, double acc, String provider) {
                            // 按机型/校准结果决定是否把 WGS-84 转成 GCJ-02
                            double[] g = coordPref.needsConvert()
                                    ? CoordConv.wgs2gcj(lat, lon)
                                    : new double[]{lat, lon};
                            pushLocation("{\"ok\":true,\"lat\":" + g[0]
                                    + ",\"lon\":" + g[1]
                                    + ",\"accuracy\":" + acc
                                    + ",\"provider\":\"" + provider + "\"}");
                        }

                        @Override
                        public void onFail(String reason) {
                            pushLocation("{\"ok\":false,\"reason\":\""
                                    + reason.replace("\"", "").replace("\n", " ") + "\"}");
                        }
                    });
                }
            });
        }

        @android.webkit.JavascriptInterface
        public String status() {
            boolean perm = NativeLocation.hasPermission(MainActivity.this);
            boolean on = NativeLocation.isLocationEnabled(MainActivity.this);
            return "{\"permission\":" + perm + ",\"enabled\":" + on + "}";
        }
    }

    /**
     * 登录桥：App 内打开 vivo 登录页，页面登录成功后把 document.cookie
     * 交回来，App 自己存。完全不依赖 Edge 或其它浏览器。
     */
    private class LoginBridge {
        @android.webkit.JavascriptInterface
        public void submit(String cookieString, String name) {
            try {
                org.json.JSONArray arr = new org.json.JSONArray();
                org.json.JSONObject acc = new Store(MainActivity.this)
                        .upsertAccount(CookieUtil.parse(cookieString), name);
                pushJs("window.__onLoginSaved && window.__onLoginSaved(" + acc.toString() + ")");
            } catch (Exception e) {
                String msg = e.getMessage() == null ? "保存失败" : e.getMessage();
                try {
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("ok", false);
                    o.put("error", msg);
                    pushJs("window.__onLoginSaved && window.__onLoginSaved(" + o.toString() + ")");
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** 执行一段页面 JS。 */
    private void pushJs(final String js) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (web == null) return;
                if (Build.VERSION.SDK_INT >= 19) {
                    web.evaluateJavascript(js, null);
                } else {
                    web.loadUrl("javascript:" + js);
                }
            }
        });
    }

    /** 版本信息，供界面显示，确认装的是新包。 */
    /**
     * Cookie 桥：直接从 WebView 的 CookieManager 读，不受同源限制。
     * 登录页在 App 内完成后，调这个就能拿到完整 Cookie。
     */
    /** 用主 WebView 打开登录页（iframe 常被登录页拦）。 */
    private class NavBridge {
        @android.webkit.JavascriptInterface
        public void open(final String url) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    // 记下正在登录哪家，登录完成后好自动带回家
                    if (url != null) {
                        loginPlatform = url.contains("heytap") || url.contains("oppo")
                                ? "oppo" : "vivo";
                    }
                    if (web != null) web.loadUrl(url);
                }
            });
        }

        /** 记下正在登录哪家平台。 */
        @android.webkit.JavascriptInterface
        public void platform(final String p) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    loginPlatform = p;
                }
            });
        }

        /** 回到 App 首页 */
        @android.webkit.JavascriptInterface
        public void home() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (web != null) web.loadUrl(HOST + "/?v=" + System.currentTimeMillis());
                }
            });
        }
    }

    private class CookieBridge {
        @android.webkit.JavascriptInterface
        public String all() {
            try {
                StringBuilder sb = new StringBuilder();
                android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
                for (String url : new String[]{
                        "https://find.vivo.com.cn",
                        "https://webcloud.vivo.com.cn",
                        "https://cloud.heytap.com",
                        "https://find.heytap.com",
                }) {
                    String c = cm.getCookie(url);
                    if (c != null && c.length() > 0) {
                        if (sb.length() > 0) sb.append("; ");
                        sb.append(c);
                    }
                }
                return sb.toString();
            } catch (Exception e) {
                return "";
            }
        }

        /** 只取 OPPO 域的 */
        @android.webkit.JavascriptInterface
        public String oppo() {
            try {
                StringBuilder sb = new StringBuilder();
                android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
                for (String url : new String[]{
                        "https://cloud.heytap.com",
                        "https://find.heytap.com",
                        "https://id.heytap.com",
                }) {
                    String c = cm.getCookie(url);
                    if (c != null && c.length() > 0) {
                        if (sb.length() > 0) sb.append("; ");
                        sb.append(c);
                    }
                }
                return sb.toString();
            } catch (Exception e) {
                return "";
            }
        }

        /** 只取 vivo 域的 */
        @android.webkit.JavascriptInterface
        public String vivo() {
            try {
                StringBuilder sb = new StringBuilder();
                android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
                for (String url : new String[]{
                        "https://find.vivo.com.cn",
                        "https://webcloud.vivo.com.cn",
                        "https://passport.vivo.com.cn",
                }) {
                    String c = cm.getCookie(url);
                    if (c != null && c.length() > 0) {
                        if (sb.length() > 0) sb.append("; ");
                        sb.append(c);
                    }
                }
                return sb.toString();
            } catch (Exception e) {
                return "";
            }
        }
    }

    /** 坐标判定桥 */
    private class CoordBridge {
        @android.webkit.JavascriptInterface
        public boolean needsConvert() {
            return coordPref.needsConvert();
        }

        @android.webkit.JavascriptInterface
        public void setNeedsConvert(boolean v) {
            coordPref.setNeedsConvert(v);
        }

        @android.webkit.JavascriptInterface
        public boolean calibrated() {
            return coordPref.isCalibrated();
        }

        @android.webkit.JavascriptInterface
        public String brand() {
            return Build.BRAND + " " + Build.MODEL;
        }
    }

    private class UiBridge {
        @android.webkit.JavascriptInterface
        public void themeLight(final boolean light) {
            syncThemeIcon(light);
        }
    }

    private class BuildInfo {
        @android.webkit.JavascriptInterface
        public String version() {
            return "3.2.0";
        }

        @android.webkit.JavascriptInterface
        public String buildTime() {
            return BUILD_TIME;
        }

        @android.webkit.JavascriptInterface
        public String platform() {
            return "android";
        }
    }

    private static final String BUILD_TIME = "2026-12-20 09:11";

    /** 把定位结果推回网页。 */
    private void pushLocation(final String json) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (web == null) return;
                String js = "window.__onNativeLocation && window.__onNativeLocation("
                        + json + ")";
                if (Build.VERSION.SDK_INT >= 19) {
                    web.evaluateJavascript(js, null);
                } else {
                    web.loadUrl("javascript:" + js);
                }
            }
        });
    }

    private Runnable liveStop;
    private CoordPref coordPref;

    /**
     * 确保拿到定位权限。
     *
     * 之前只有页面里的 geolocation 被调用时才会走
     * onGeolocationPermissionsShowPrompt 申请权限，但这个 App 用的是
     * NativeLoc 桥直接问系统，压根不经过那条路径，于是权限永远没申请过，
     * 定位一直静默失败。
     */
    private void ensureLocationPermission() {
        if (Build.VERSION.SDK_INT < 23) {
            // 6.0 以下权限在安装时授予
            return;
        }
        if (NativeLocation.hasPermission(this)) {
            return;
        }
        if (askedLocPermission) {
            return;
        }
        askedLocPermission = true;
        requestPermissions(new String[]{
                android.Manifest.permission.ACCESS_FINE_LOCATION,
                android.Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOC);
    }

    /** 实时定位：位置有变化就推给页面，页面自动更新距离。 */
    private void startLiveLocation() {
        if (!pageReady) {
            // 页面还没就绪，推过去也没人收
            return;
        }
        if (!NativeLocation.hasPermission(this) || !NativeLocation.isLocationEnabled(this)) {
            return;
        }
        if (liveStop != null) {
            // 已经在监听，别重复注册
            return;
        }
        NativeLocation nl = new NativeLocation(this);
        liveStop = nl.watch(5000, new NativeLocation.Callback() {
            @Override
            public void onLocation(double lat, double lon, double acc, String provider) {
                double[] g = coordPref.needsConvert()
                        ? CoordConv.wgs2gcj(lat, lon)
                        : new double[]{lat, lon};
                String json = "{ok:true,lat:" + g[0] + ",lon:" + g[1]
                        + ",accuracy:" + acc + ",provider:\"" + provider + "\"}";
                pushJs("window.__onLiveLocation && window.__onLiveLocation(" + json + ")");
            }

            @Override
            public void onFail(String reason) {
            }
        });
    }

    /** 把系统栏高度写进页面 CSS 变量。 */
    private void injectSafeArea(WebView v) {
        int statusBar = 0, navBar = 0;
        try {
            int rid = getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (rid > 0) statusBar = getResources().getDimensionPixelSize(rid);
        } catch (Exception ignored) {
        }
        try {
            if (Build.VERSION.SDK_INT >= 21) {
                int rid = getResources().getIdentifier("navigation_bar_height", "dimen", "android");
                if (rid > 0) navBar = getResources().getDimensionPixelSize(rid);
            }
        } catch (Exception ignored) {
        }
        final float density = getResources().getDisplayMetrics().density;
        final int sb = Math.round(statusBar / density);
        final int nb = Math.round(navBar / density);
        v.evaluateJavascript(
                "(function(){var r=document.documentElement.style;"
                        + "r.setProperty('--safe-t','" + sb + "px','important');"
                        + "r.setProperty('--safe-b','" + nb + "px','important');})();", null);
    }

    /** 清缓存并重新加载页面。 */
    private void reloadClean() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (web == null) return;
                try {
                    web.clearCache(true);
                    web.clearHistory();
                    web.clearFormData();
                } catch (Exception ignored) {
                }
                web.loadUrl(HOST + "/?v=" + System.currentTimeMillis());
            }
        });
    }

    /** 圆角悬浮按钮。 */
    private android.widget.Button makeFab(String text, View.OnClickListener l) {
        android.widget.Button b = new android.widget.Button(this);
        b.setText(text);
        b.setTextSize(18);
        b.setPadding(0, 0, 0, 0);
        b.setTextColor(0xFFE6EDF3);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        b.setElevation(dp(3));

        // 圆角矩形 + 半透明底 + 细描边，贴合整体风格
        android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
        bg.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(13));
        bg.setColor(0xF01A2029);
        bg.setStroke(dp(1), 0x802B3444);
        b.setBackground(bg);

        b.setOnClickListener(l);
        return b;
    }

    /** 原生按钮同步主题图标。 */
    private void syncThemeIcon(final boolean light) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                // 图标指示点击后的效果：亮色时点它去暗色，所以显示月亮
                if (themeBtn != null) themeBtn.setText(light ? "🌙" : "☀️");
                int fill = light ? 0xF2FFFFFF : 0xF01A2029;
                int stroke = light ? 0xFFD8DFE8 : 0x802B3444;
                int txt = light ? 0xFF1B2430 : 0xFFE6EDF3;
                styleFab(satBtn, fill, stroke, txt);
                styleFab(themeBtn, fill, stroke, txt);
            }
        });
    }

    private void styleFab(android.widget.Button b, int fill, int stroke, int txt) {
        if (b == null) return;
        android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
        bg.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(13));
        bg.setColor(fill);
        bg.setStroke(dp(1), stroke);
        b.setBackground(bg);
        b.setTextColor(txt);
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }
}
