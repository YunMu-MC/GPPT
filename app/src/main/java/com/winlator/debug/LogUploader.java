package com.winlator.debug;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.winlator.core.Callback;
import com.winlator.license.AppUpdater;
import com.winlator.license.DeviceId;
import com.winlator.license.LicenseApi;
import com.winlator.license.LicenseStore;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.util.zip.GZIPOutputStream;

/**
 * DEBUG 日志上传：POST /api/v1/app/feedback
 *
 * 与常规 JSON 接口不同，这个接口的 body 就是日志原文（text/plain），
 * 元数据全走 query；body 可 gzip（推荐，能省一个数量级）。
 *
 *   POST /api/v1/app/feedback?device_id=..&title=..&level=error&...
 *   Content-Type: text/plain; charset=utf-8
 *   Content-Encoding: gzip
 *
 *   成功：{"ok":true,"id":8,"size":27019,"lines":352}
 *   失败：no_device / empty / bad_gzip / too_large(413) /
 *         bad_encoding(415) / too_many(429) / write_failed(500)
 *
 * 服务端限流：单机器码 10 条/小时、单 IP 40 条/小时；单条 8 MB（gzip 解压后 24 MB）。
 * 客户端这边把原文封在 {@link #MAX_RAW_BYTES}，gzip 后通常只有原文的 5%~15%。
 */
public final class LogUploader {

    /** 日志上报接口 */
    public static final String PATH_FEEDBACK = "/api/v1/app/feedback";

    /** 单次上传的日志原文上限（服务端限制的是 gzip 后的 8 MB / 解压后 24 MB） */
    private static final int MAX_RAW_BYTES = 8 * 1024 * 1024;

    /** 大 body 上传给足读超时，默认 15 s 偏紧 */
    private static final int READ_TIMEOUT_MS = 60 * 1000;

    public static final class Outcome {
        public boolean ok;
        public String message = "";
        public String result = "";
        public int http;
        public long id;
        public int bytes;
        public int lines;
        public boolean gzipped;
        public boolean truncated;

        public String summary() {
            if (ok) {
                return "已上传 · #" + id + " · " + bytes + " B · " + lines + " 行";
            }
            return "上传失败：" + (message.isEmpty() ? ("HTTP " + http) : message);
        }
    }

    /**
     * 上传互斥 + 最小间隔。
     *
     * 实测一次点击到结果回来约 0.4 秒，用户看到按钮没反应就会接着点，
     * 一份日志被连传 7 次（#47~#53），每次都重新读整份日志、gzip 234 KB、
     * 走一次网络。服务端对单机器码限 10 条/小时，这样点几下就耗光了配额。
     */
    private static final java.util.concurrent.atomic.AtomicBoolean UPLOADING =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private static final long MIN_INTERVAL_MS = 60 * 1000L;
    private static volatile long lastUploadAt;

    private LogUploader() {}

    /**
     * 同步上传。**必须在后台线程调用**（内部是阻塞 HTTP）。
     */
    public static Outcome upload(Context ctx) {
        Outcome out = new Outcome();

        if (!UPLOADING.compareAndSet(false, true)) {
            out.message = "正在上传，请稍候";
            return out;
        }
        try {
            return uploadLocked(ctx, out);
        }
        finally {
            UPLOADING.set(false);
        }
    }

    private static Outcome uploadLocked(Context ctx, Outcome out) {
        long now = System.currentTimeMillis();
        long since = now - lastUploadAt;
        if (lastUploadAt > 0 && since < MIN_INTERVAL_MS) {
            long wait = (MIN_INTERVAL_MS - since) / 1000;
            out.message = "刚传过，请 " + Math.max(1, wait) + " 秒后再试";
            DebugLog.i("LogUploader", "跳过重复上传 · 距上次 " + (since / 1000) + " 秒");
            return out;
        }

        String text = DebugLog.readTail(ctx, MAX_RAW_BYTES);
        if (text.isEmpty()) {
            out.message = "还没有日志，请先开启详细日志并运行一次";
            return out;
        }
        out.truncated = text.startsWith("…（前 ");

        final boolean hasError = looksLikeError(text);
        final String level = hasError ? "error" : "info";

        byte[] raw;
        try {
            raw = text.getBytes("UTF-8");
        }
        catch (Exception e) {
            out.message = "日志编码失败";
            return out;
        }
        out.bytes = raw.length;
        out.lines = countLines(text);

        byte[] gz = gzip(raw);
        // 只有确实变小才 gzip，压缩比异常（很小的日志）就不折腾
        final boolean useGzip = gz != null && gz.length < raw.length;
        out.gzipped = useGzip;
        byte[] body = useGzip ? gz : raw;

        final String query = buildQuery(ctx, level, useGzip, out.bytes, out.lines);
        DebugLog.i("LogUploader", "开始上传 · level=" + level
                + " · 原文=" + raw.length + " B → 发出=" + body.length + " B"
                + " · gzip=" + useGzip + " · " + out.lines + " 行");

        LicenseApi api = new LicenseApi(new LicenseStore(ctx));
        LicenseApi.Outcome res = api.postRaw(PATH_FEEDBACK + "?" + query, body,
                "text/plain; charset=utf-8", useGzip ? "gzip" : null, READ_TIMEOUT_MS);

        out.http = res.http;
        out.result = res.result == null ? "" : res.result;

        if (res.ok) {
            out.ok = true;
            lastUploadAt = System.currentTimeMillis();
            if (res.json != null) {
                out.id = res.json.optLong("id", 0);
                int size = res.json.optInt("size", 0);
                int lines = res.json.optInt("lines", 0);
                if (size > 0) out.bytes = size;
                if (lines > 0) out.lines = lines;
            }
            out.message = res.message == null ? "" : res.message;
            DebugLog.i("LogUploader", "上传成功 " + out.summary());
        }
        else {
            out.ok = false;
            out.message = describeError(out.result, res.http, res.message);
            DebugLog.w("LogUploader", "上传失败 http=" + out.http
                    + " result=" + out.result + " msg=" + out.message);
        }
        return out;
    }

    /** 后台上传，结果回主线程。 */
    public static void uploadAsync(final Context ctx, final Callback<Outcome> callback) {
        final Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        new Thread(new Runnable() {
            @Override
            public void run() {
                final Outcome out = upload(app);
                if (callback == null) return;
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        callback.call(out);
                    }
                });
            }
        }, "gpt-debug-upload").start();
    }

    // ---------------------------------------------------------------- 报文

    private static String buildQuery(Context ctx, String level, boolean gz,
                                     int rawBytes, int lines) {
        StringBuilder sb = new StringBuilder(512);
        String deviceId = DeviceId.get(ctx);

        add(sb, "device_id", deviceId);                      // 必填，服务端靠它认机器
        add(sb, "machine_id", deviceId);                     // 同一个值，两边字段服务端都用得上
        add(sb, "title", title(ctx, level));
        add(sb, "level", level);
        add(sb, "contact", contact(ctx));

        add(sb, "version_code", String.valueOf(versionCode(ctx)));
        add(sb, "version_name", versionName(ctx));
        add(sb, "channel", safeChannel(ctx));
        add(sb, "os", "Android " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")");
        String model = (Build.MANUFACTURER == null ? "" : Build.MANUFACTURER) + " "
                + (Build.MODEL == null ? "" : Build.MODEL);
        add(sb, "model", model.trim());

        JSONObject meta = new JSONObject();
        try {
            meta.put("gzip", gz);
            meta.put("raw_bytes", rawBytes);
            meta.put("lines", lines);
            meta.put("app", "gppt");
            meta.put("debug_log", true);
        }
        catch (Exception ignored) { }
        add(sb, "meta", meta.toString());

        return sb.toString();
    }

    private static void add(StringBuilder sb, String key, String value) {
        if (value == null) value = "";
        if (sb.length() > 0) sb.append('&');
        sb.append(key).append('=');
        try {
            sb.append(URLEncoder.encode(value, "UTF-8"));
        }
        catch (Exception ignored) {
            sb.append(value.replace(' ', '+'));
        }
    }

    private static String title(Context ctx, String level) {
        String prefix = "error".equals(level) ? "报错日志" : "运行日志";
        return prefix + " · " + versionName(ctx);
    }

    /** 有登录账号就给客服一个能对上人的线索；取不到就退化成设备名 */
    private static String contact(Context ctx) {
        try {
            LicenseStore store = new LicenseStore(ctx);
            String token = store.token();
            if (token != null && !token.isEmpty()) {
                String acc = store.username();
                if (acc != null && !acc.isEmpty()) return acc;
                return "已登录（token 有效）";
            }
        }
        catch (Throwable ignored) { }
        try {
            return DeviceId.describe(ctx);
        }
        catch (Throwable ignored) { }
        return "";
    }

    private static String safeChannel(Context ctx) {
        try {
            return AppUpdater.channel(ctx);
        }
        catch (Throwable ignored) { }
        return "";
    }

    private static String versionName(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi.versionName == null ? "" : pi.versionName;
        }
        catch (Throwable ignored) { }
        return "";
    }

    private static long versionCode(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            // 用 versionCode 而不是 getLongVersionCode()：后者 API 28 才有，本包 minSdk 26
            return pi.versionCode;
        }
        catch (Throwable ignored) { }
        return 0;
    }

    // ---------------------------------------------------------------- 工具

    /** 日志里有没有错误级别的内容，用来决定 level 与标题 */
    private static boolean looksLikeError(String text) {
        return text.contains("] E/")
                || text.contains("FATAL")
                || text.contains("Error initializing")
                || text.contains("Exception")
                || text.contains("崩溃");
    }

    private static int countLines(String text) {
        int n = 1;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') n++;
        }
        return n;
    }

    /** gzip 压缩；失败返回 null（调用方退回明文发送） */
    private static byte[] gzip(byte[] data) {
        ByteArrayOutputStream bos = null;
        GZIPOutputStream gz = null;
        try {
            bos = new ByteArrayOutputStream(Math.max(1024, data.length / 6));
            gz = new GZIPOutputStream(bos);
            gz.write(data);
            gz.finish();
            return bos.toByteArray();
        }
        catch (Throwable th) {
            return null;
        }
        finally {
            try { if (gz != null) gz.close(); } catch (Throwable ignored) { }
            try { if (bos != null) bos.close(); } catch (Throwable ignored) { }
        }
    }

    /** 把服务端错误码翻成人话，客服看得懂 */
    private static String describeError(String result, int http, String serverMsg) {
        if (result != null) {
            switch (result) {
                case "no_device":   return "缺少设备码（device_id）";
                case "empty":       return "日志内容为空";
                case "bad_gzip":    return "压缩数据损坏，已重传会失败";
                case "too_large":   return "日志超过服务器上限（8 MB）";
                case "bad_encoding":return "编码不被支持";
                case "too_many":    return "上传太频繁：单机器码限 10 条/小时，请稍后再试";
                case "write_failed":return "服务器写入失败，请稍后重试";
            }
        }
        switch (http) {
            case 413: return "日志超过服务器上限（8 MB）";
            case 415: return "编码不被支持";
            case 429: return "上传太频繁：单机器码限 10 条/小时，请稍后再试";
            case 468: return "请求被服务器的人机验证拦截了";
        }
        if (serverMsg != null && !serverMsg.isEmpty()) return serverMsg;
        return "HTTP " + http + "（" + (result == null ? "" : result) + "）";
    }
}