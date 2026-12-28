package com.qqcache.cleaner;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Privacy-safe diagnostic report & zip exporter (no chat text, no DB keys, UIDs redacted). */
final class DebugReport {
    private static final Pattern UID_RE = Pattern.compile("u_[A-Za-z0-9_-]{18,32}");

    static String redact(String s) {
        if (s == null || s.isEmpty()) return "";
        return UID_RE.matcher(s).replaceAll("u_***");
    }

    static String buildSummary(Context ctx, boolean runProbe) {
        StringBuilder info = new StringBuilder();
        info.append("time=").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append("\n");
        info.append("package=").append(ctx.getPackageName()).append("\n");
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            info.append("appVersion=").append(pi.versionName).append(" (").append(pi.versionCode).append(")\n");
        } catch (Exception e) { info.append("appVersion=unknown\n"); }
        info.append("android=").append(Build.VERSION.RELEASE).append(" sdk=").append(Build.VERSION.SDK_INT)
            .append(" device=").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append("\n");
        try {
            PackageInfo qq = ctx.getPackageManager().getPackageInfo("com.tencent.mobileqq", 0);
            info.append("qqVersion=").append(qq.versionName).append(" (").append(qq.versionCode).append(")\n");
        } catch (Exception e) { info.append("qqVersion=unknown\n"); }
        File work = CacheScanner.workDir(ctx);
        info.append("storage.usable=").append(CacheScanner.fmtSize(work.getUsableSpace()))
            .append(" total=").append(CacheScanner.fmtSize(work.getTotalSpace())).append("\n");
        Runtime rt = Runtime.getRuntime();
        long heapUsed = rt.totalMemory() - rt.freeMemory();
        info.append("heap.used=").append(CacheScanner.fmtSize(heapUsed))
            .append(" total=").append(CacheScanner.fmtSize(rt.totalMemory()))
            .append(" max=").append(CacheScanner.fmtSize(rt.maxMemory())).append("\n");
        info.append("debugLog=").append(CacheScanner.debugEnabled(ctx)).append("\n");
        if (runProbe) {
            info.append("\n").append(CacheScanner.collectDiagnostics(ctx));
        } else {
            String prev = CacheScanner.readText(new File(CacheScanner.debugDir(ctx), "last-diag.txt"));
            if (prev != null && !prev.isEmpty()) info.append("\n").append(prev);
        }
        String lastLog = CacheScanner.readText(CacheScanner.logFile(ctx));
        if (lastLog != null && !lastLog.isEmpty()) {
            info.append("\n=== last-scan.log ===\n").append(lastLog);
        }
        return redact(info.toString());
    }

    static void write(Context ctx, OutputStream os) throws Exception {
        ZipOutputStream z = new ZipOutputStream(os);
        put(z, "debug-info.txt", buildSummary(ctx, true));
        addRedactedFile(z, "last-scan.log", CacheScanner.logFile(ctx));
        File d = CacheScanner.debugDir(ctx);
        addRedactedFile(z, "last-diag.txt", new File(d, "last-diag.txt"));
        addRedactedFile(z, "scan-history.log", new File(d, "scan-history.log"));
        addRedactedFile(z, "client-errors.log", new File(d, "client-errors.log"));
        addRedactedFile(z, "crash.log", new File(d, "crash.log"));
        z.finish();
        z.flush();
    }

    private static void put(ZipOutputStream z, String name, String text) throws Exception {
        z.putNextEntry(new ZipEntry(name));
        z.write(text.getBytes(StandardCharsets.UTF_8));
        z.closeEntry();
    }

    private static void addRedactedFile(ZipOutputStream z, String name, File src) throws Exception {
        if (src == null || !src.isFile()) return;
        String text = CacheScanner.readText(src);
        if (text == null) return;
        put(z, name, redact(text));
    }
}
