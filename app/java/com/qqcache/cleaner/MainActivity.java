package com.qqcache.cleaner;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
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
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public final class MainActivity extends Activity {
    private static final String PREFS = CacheScanner.PREFS;
    private static final String LIGHT_BG = "#f4f8f6";
    private static final String DARK_BG = "#101413";
    private static final int REQ_DEBUG = 7201;

    private FrameLayout root;
    private WebView web;
    private LocalServer server;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        final Thread.UncaughtExceptionHandler prevCrash = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                if (CacheScanner.debugEnabled(MainActivity.this)) {
                    java.io.StringWriter sw = new java.io.StringWriter();
                    e.printStackTrace(new java.io.PrintWriter(sw));
                    String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
                    CacheScanner.appendDebugLog(MainActivity.this, "crash.log", ts + " thread=" + t.getName() + "\n" + sw + "\n");
                }
            } catch (Exception ignored) {}
            if (prevCrash != null) prevCrash.uncaughtException(t, e);
        });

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
        @JavascriptInterface public void copyText(final String text) {
            runOnUiThread(() -> {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("QQCache", text == null ? "" : text));
                        Toast.makeText(MainActivity.this, "已复制到剪贴板", Toast.LENGTH_SHORT).show();
                    }
                } catch (Exception e) { Toast.makeText(MainActivity.this, "复制失败", Toast.LENGTH_SHORT).show(); }
            });
        }
        @JavascriptInterface public void exportDebugLog() {
            runOnUiThread(() -> {
                if (exportingDebug) { Toast.makeText(MainActivity.this, "诊断日志正在打包中…", Toast.LENGTH_SHORT).show(); return; }
                try {
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("application/zip");
                    String name = "qqcache-debug-" + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new Date()) + ".zip";
                    i.putExtra(Intent.EXTRA_TITLE, name);
                    startActivityForResult(i, REQ_DEBUG);
                } catch (Exception e) { Toast.makeText(MainActivity.this, "无法打开保存对话框", Toast.LENGTH_SHORT).show(); }
            });
        }
        @JavascriptInterface public void openUrl(final String url) {
            if (url == null || (!url.startsWith("https://") && !url.startsWith("http://"))) return;
            runOnUiThread(() -> {
                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); }
                catch (Exception e) { Toast.makeText(MainActivity.this, "无法打开链接", Toast.LENGTH_SHORT).show(); }
            });
        }
        @JavascriptInterface public void installUpdateApk() {
            runOnUiThread(() -> {
                try {
                    java.io.File apk = AppUpdater.updateApkFile(MainActivity.this);
                    if (!apk.isFile()) { Toast.makeText(MainActivity.this, "安装包未就绪", Toast.LENGTH_SHORT).show(); return; }
                    Uri uri = Uri.parse("content://" + VideoProvider.AUTHORITY + "/update.apk");
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setDataAndType(uri, "application/vnd.android.package-archive");
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "无法拉起安装器: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        }
        @JavascriptInterface public void openExternalVideo(final String fileId) {
            new Thread(() -> {
                try {
                    String[] mp = CacheStore.resolveMediaPath(MainActivity.this, fileId, true, true);
                    if (mp == null) throw new RuntimeException("找不到视频文件");
                    long sz = 0; try { sz = Long.parseLong(mp[2]); } catch (Exception ignored) {}
                    CacheScanner.preparePreviewVideo(MainActivity.this, mp[1], sz);
                    runOnUiThread(() -> {
                        try {
                            Uri uri = Uri.parse("content://" + VideoProvider.AUTHORITY + "/preview.mp4");
                            Intent vi = new Intent(Intent.ACTION_VIEW);
                            vi.setDataAndType(uri, "video/mp4");
                            vi.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            startActivity(Intent.createChooser(vi, "选择播放器观看视频"));
                        } catch (Exception e) {
                            Toast.makeText(MainActivity.this, "无法调用外部播放器: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                        }
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "准备视频失败: " + e.getMessage(), Toast.LENGTH_SHORT).show());
                }
            }, "qqcache-extvid").start();
        }
    }

    private volatile boolean exportingDebug = false;

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_DEBUG && res == RESULT_OK && data != null && data.getData() != null) {
            if (exportingDebug) { Toast.makeText(this, "诊断日志正在打包中…", Toast.LENGTH_SHORT).show(); return; }
            exportingDebug = true;
            final Uri uri = data.getData();
            Toast.makeText(this, "正在打包诊断日志…", Toast.LENGTH_SHORT).show();
            new Thread(() -> {
                try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                    if (os == null) throw new RuntimeException("无法写入");
                    DebugReport.write(MainActivity.this, os);
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "诊断日志已导出", Toast.LENGTH_SHORT).show());
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "导出失败: " + e.getMessage(), Toast.LENGTH_LONG).show());
                } finally {
                    exportingDebug = false;
                }
            }, "qqcache-debug-export").start();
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
        CacheScanner.clearPreviewVideo(this);
        CacheScanner.closeRootReaders();
        CacheStore.closeDb();
        if (server != null) server.stop();
        super.onDestroy();
    }
}
