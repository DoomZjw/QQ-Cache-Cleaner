package com.qqcache.cleaner;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

public final class MainActivity extends Activity {
    private static final String PREFS = "qqcache_prefs";
    private static final String LIGHT_BG = "#f4f8f6";
    private static final String DARK_BG = "#101413";

    private FrameLayout root;
    private WebView web;
    private LocalServer server;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Intent intent = getIntent();
        if (intent != null) {
            String testRoot = intent.getStringExtra("cacheRoot");
            if (testRoot != null) {
                testRoot = testRoot.trim();
                if (testRoot.startsWith("/data/local/tmp/qqcache-test")) {
                    while (testRoot.length() > 1 && testRoot.endsWith("/")) testRoot = testRoot.substring(0, testRoot.length() - 1);
                    CacheScanner.CUSTOM_ROOT = testRoot;
                }
            }
        }
        boolean initDark = readInitialDark();
        int initColor = Color.parseColor(initDark ? DARK_BG : LIGHT_BG);
        root = new FrameLayout(this);
        root.setBackgroundColor(initColor);
        web = new WebView(this);
        web.setBackgroundColor(initColor);
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        applySystemBars(initDark);
        WebView.setWebContentsDebuggingEnabled(true);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                Uri u = request.getUrl();
                String h = u == null ? null : u.getHost();
                if (h == null || (!"127.0.0.1".equals(h) && !"localhost".equals(h))) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) {}
                    return true;
                }
                return false;
            }
        });
        web.addJavascriptInterface(new Bridge(), "QQCacheBridge");
        try {
            server = new LocalServer(this);
            web.loadUrl(server.url());
        } catch (Exception e) {
            Toast.makeText(this, "本地服务启动失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private boolean readInitialDark() {
        try {
            SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
            if (sp.contains("dark")) return sp.getBoolean("dark", false);
            int mode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
            return mode == Configuration.UI_MODE_NIGHT_YES;
        } catch (Exception e) { return false; }
    }

    private final class Bridge {
        @JavascriptInterface public void setSystemBars(final boolean dark) {
            try { getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("dark", dark).apply(); } catch (Exception ignored) {}
            runOnUiThread(() -> applySystemBars(dark));
        }
    }

    private void applySystemBars(boolean dark) {
        try {
            int color = Color.parseColor(dark ? DARK_BG : LIGHT_BG);
            android.view.Window w = getWindow();
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.setStatusBarColor(color);
            w.setNavigationBarColor(color);
            View decor = w.getDecorView();
            int flags = decor.getSystemUiVisibility();
            if (!dark) flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            else flags &= ~(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            decor.setSystemUiVisibility(flags);
            if (root != null) root.setBackgroundColor(color);
            if (web != null) web.setBackgroundColor(color);
        } catch (Exception ignored) {}
    }

    @Override public void onBackPressed() {
        if (web == null) { super.onBackPressed(); return; }
        web.evaluateJavascript("(window.qqcacheBack && window.qqcacheBack()) ? true : false", value -> {
            if ("true".equals(value)) return;
            if (web.canGoBack()) web.goBack(); else MainActivity.super.onBackPressed();
        });
    }

    @Override protected void onDestroy() {
        if (server != null) server.stop();
        super.onDestroy();
    }
}
