package com.winlator.security;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import com.winlator.license.DeviceId;
import com.winlator.license.LicenseApi;
import com.winlator.license.LicenseContract;
import com.winlator.license.LicenseStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 校验日志回传（docs 11.7）：把「这台机器现在什么状态」写进服务端，后台据此封人。
 *
 * 上报时机：
 *   1) verify 结果不是 intact → 立刻报一次；
 *   2) intact → 每次启动报一次（服务端会做 10 分钟合并）；
 *   3) 失败 3 次指数退避（1s / 4s / 15s），仍失败就存本地，下次启动补报。
 *
 * 响应 action：none / flag / blocked。blocked 时带封禁原因与到期时间，客户端必须停止一切下载。
 */
public final class LogReporter {
    private static final String TAG = "GPTSEC";
    private static final String QUEUE_FILE = "report-queue.json";
    private static final int MAX_EVENTS = 50;
    private static final int MAX_FILES = 200;

    public static final class Result {
        public boolean ok;
        public String result = "";
        public String level = "";
        public String action = "";
        public final java.util.List<String> flags = new java.util.ArrayList<>();
        public boolean blocked;
        public String banScope = "";
        public String banReason = "";
        public String banUntil = "";
        public String caseNo = "";
        public int daysLeft;
        public boolean permanent;
        public String error = "";
        public String serverTimeIso = "";
        public boolean queued;        // 是否已存本地待补发
        public int httpCode;
        public int bodyBytes;         // 上报报文大小（证据用）
        public String envText = "";   // 环境取证摘要

        public String summary() {
            if (!ok) return "上报失败：" + error;
            StringBuilder sb = new StringBuilder();
            sb.append("level=").append(level)
              .append(" · action=").append(action.isEmpty() ? "none" : action);
            if (!flags.isEmpty()) sb.append(" · flags=").append(String.join(",", flags));
            if (bodyBytes > 0) sb.append(" · 报文 ").append(bodyBytes).append(" B");
            if (!envText.isEmpty()) sb.append(" · 环境 " ).append(envText);
            return sb.toString();
        }
    }

    private LogReporter() {}

    public static Result report(Context context,
                                String result,
                                int moduleVersion,
                                int intact, int missing, int modified, int extra,
                                JSONArray badFiles,
                                JSONArray extraFiles,
                                List<String> events,
                                String note) {
        return report(context, result, moduleVersion, intact, missing, modified, extra,
                badFiles, extraFiles, events, note, null);
    }

    public static Result report(Context context,
                                String result,
                                int moduleVersion,
                                int intact, int missing, int modified, int extra,
                                JSONArray badFiles,
                                JSONArray extraFiles,
                                List<String> events,
                                String note,
                                JSONObject env) {
        Result r = new Result();
        JSONObject body = buildBody(context, result, moduleVersion, intact, missing, modified,
                extra, badFiles, extraFiles, events, note, env);
        if (body == null) { r.error = "组装报文失败"; return r; }
        r.bodyBytes = body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (env != null) {
            r.envText = "sandbox=" + env.optBoolean("sandbox")
                    + " hook=" + env.optBoolean("hook")
                    + " debugger=" + env.optBoolean("debugger")
                    + " root=" + env.optBoolean("root");
        }

        // 先补发上次没发成功的
        flushQueue(context);

        LicenseApi api = new LicenseApi(new LicenseStore(context));
        LicenseApi.Outcome out = null;
        long[] backoff = {1000, 4000, 15000};
        for (int attempt = 0; attempt <= backoff.length; attempt++) {
            out = api.postPath(LicenseContract.P_MODULE_REPORT, body);
            if (out.ok && out.json != null) break;
            // 5xx / 4xx 是服务端的问题，重试没用，直接放弃；只对网络错误和 429 退避重试
            if (out.http >= 400 && out.http != 429) break;
            if (attempt < backoff.length) {
                try { Thread.sleep(backoff[attempt]); } catch (InterruptedException ignored) { }
            }
        }

        if (out == null || !out.ok || out.json == null) {
            r.httpCode = out == null ? 0 : out.http;
            r.error = out == null ? "无响应" : ("HTTP " + out.http + " " + out.userMessage());
            // 只有网络错误（0）和限流（429）值得补发；4xx/5xx 是服务端的问题，重放也是白费
            boolean retryLater = out == null || out.http == 0 || out.http == 429;
            if (retryLater) {
                enqueue(context, body);
                r.queued = true;
            }
            Log.w(TAG, "校验日志上报失败: " + r.error + (r.queued ? "（已存本地待补发）" : "（本次跳过）"));
            return r;
        }

        JSONObject json = out.json;
        r.ok = true;
        r.result = json.optString("result", "");
        r.serverTimeIso = json.optString("server_time", "");
        r.level = json.optString("level", "");
        r.action = json.optString("action", "none");
        JSONArray flags = json.optJSONArray("flags");
        if (flags != null) {
            for (int i = 0; i < flags.length() && i < 12; i++) r.flags.add(flags.optString(i));
        }
        if ("banned".equals(r.result) || "blocked".equals(r.action)) {
            r.blocked = true;
            r.banScope = json.optString("scope", "machine");
            r.banReason = json.optString("reason", "");
            r.banUntil = json.optString("until", "");
            r.caseNo = json.optString("case_no", "");
            r.daysLeft = json.optInt("days_left", 0);
            r.permanent = json.optBoolean("permanent", false);
        }
        Log.i(TAG, "校验日志已上报: " + r.summary()
                + (r.blocked ? " · 已封禁(" + r.banScope + "): " + r.banReason : ""));
        return r;
    }

    private static JSONObject buildBody(Context context, String result, int moduleVersion,
                                        int intact, int missing, int modified, int extra,
                                        JSONArray badFiles, JSONArray extraFiles,
                                        List<String> events, String note, JSONObject env) {
        try {
            JSONObject body = new JSONObject();
            body.put("app", "gppt");
            body.put("module", "engine");
            if (moduleVersion > 0) body.put("version", moduleVersion);
            body.put("device_id", DeviceId.get(context));

            JSONObject device = new JSONObject();
            device.put("model", Build.MODEL == null ? "unknown" : Build.MODEL);
            device.put("os", "Android " + Build.VERSION.RELEASE);
            device.put("abi", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "unknown");
            try {
                android.content.pm.PackageInfo pi = context.getPackageManager()
                        .getPackageInfo(context.getPackageName(), 0);
                device.put("app_version", pi.versionName == null ? "" : pi.versionName);
                device.put("version_code", pi.getLongVersionCode());
            }
            catch (Exception ignored) { }
            body.put("device", device);

            body.put("result", result);
            JSONObject counts = new JSONObject();
            counts.put("intact", intact);
            counts.put("missing", missing);
            counts.put("modified", modified);
            counts.put("extra", extra);
            body.put("counts", counts);

            if (badFiles != null) {
                JSONArray files = new JSONArray();
                for (int i = 0; i < badFiles.length() && files.length() < MAX_FILES; i++) {
                    JSONObject f = badFiles.optJSONObject(i);
                    if (f == null) continue;
                    JSONObject item = new JSONObject();
                    item.put("path", f.optString("path", ""));
                    item.put("status", f.optString("status", "modified"));
                    if (f.has("client_sha256")) item.put("client_sha256", f.optString("client_sha256", ""));
                    files.put(item);
                }
                body.put("files", files);
            }
            if (extraFiles != null) {
                JSONArray extraArr = new JSONArray();
                for (int i = 0; i < extraFiles.length() && extraArr.length() < MAX_FILES; i++) {
                    JSONObject f = extraFiles.optJSONObject(i);
                    if (f == null) continue;
                    JSONObject item = new JSONObject();
                    item.put("path", f.optString("path", ""));
                    if (f.has("client_sha256")) item.put("client_sha256", f.optString("client_sha256", ""));
                    extraArr.put(item);
                }
                body.put("extra", extraArr);
            }
            if (events != null && !events.isEmpty()) {
                JSONArray arr = new JSONArray();
                SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
                fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
                String at = fmt.format(new Date());
                for (int i = 0; i < events.size() && arr.length() < MAX_EVENTS; i++) {
                    String msg = events.get(i);
                    if (msg == null) continue;
                    if (msg.length() > 200) msg = msg.substring(0, 200);
                    JSONObject e = new JSONObject();
                    e.put("at", at);
                    e.put("kind", "verify");
                    e.put("msg", msg);
                    arr.put(e);
                }
                body.put("events", arr);
            }
            if (note != null && !note.isEmpty()) body.put("note", note);
            if (env != null) body.put("env", env);
            return body;
        }
        catch (Exception e) {
            Log.w(TAG, "组装上报报文失败: " + e);
            return null;
        }
    }

    private static File queueFile(Context context) {
        return new File(context.getFilesDir(), QUEUE_FILE);
    }

    private static void enqueue(Context context, JSONObject body) {
        try {
            JSONArray arr = new JSONArray();
            File f = queueFile(context);
            if (f.isFile()) {
                try { arr = new JSONArray(readAll(f)); } catch (Exception ignored) { }
            }
            arr.put(body);
            while (arr.length() > 5) arr.remove(0);   // 只留最近 5 条，别无限长
            writeAll(f, arr.toString());
        }
        catch (Exception e) {
            Log.w(TAG, "存本地队列失败: " + e);
        }
    }

    /** 补发本地队列（成功一条删一条） */
    private static void flushQueue(Context context) {
        File f = queueFile(context);
        if (!f.isFile()) return;
        try {
            JSONArray arr = new JSONArray(readAll(f));
            if (arr.length() == 0) { f.delete(); return; }
            JSONArray left = new JSONArray();
            LicenseApi api = new LicenseApi(new LicenseStore(context));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject body = arr.optJSONObject(i);
                if (body == null) continue;
                LicenseApi.Outcome out = api.postPath(LicenseContract.P_MODULE_REPORT, body);
                if (!out.ok) left.put(body);
            }
            if (left.length() == 0) f.delete();
            else writeAll(f, left.toString());
        }
        catch (Exception e) {
            Log.w(TAG, "补发队列失败: " + e);
        }
    }

    private static String readAll(File f) throws Exception {
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int n = in.read(buf);
            return new String(buf, 0, Math.max(n, 0), "UTF-8");
        }
    }

    private static void writeAll(File f, String text) throws Exception {
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
            out.write(text.getBytes("UTF-8"));
        }
    }
}