package com.qqcache.cleaner;

import android.app.Activity;
import android.content.Intent;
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
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#f7f3f8"));
        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#f7f3f8"));
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        applySystemBars(false);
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

    private final class Bridge {
        @JavascriptInterface public void setSystemBars(final boolean dark) {
            runOnUiThread(() -> applySystemBars(dark));
        }
    }

    private void applySystemBars(boolean dark) {
        try {
            String bg = dark ? "#141218" : "#f7f3f8";
            int color = Color.parseColor(bg);
            android.view.Window w = getWindow();
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.setStatusBarColor(color);
            w.setNavigationBarColor(color);
            View decor = w.getDecorView();
            int flags = decor.getSystemUiVisibility();
            if (!dark) flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            else flags &= ~(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            decor.setSystemUiVisibility(flags);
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
