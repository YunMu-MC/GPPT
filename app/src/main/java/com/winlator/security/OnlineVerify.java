package com.winlator.security;

import android.content.Context;
import android.util.Log;

import com.winlator.license.LicenseApi;
import com.winlator.license.LicenseContract;
import com.winlator.license.LicenseStore;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 在线清单核验：把本地每个文件的 path/size/sha256 报给服务端，
 * 服务端拿线上清单逐条比对，只返回有问题的那几个。
 *
 * POST /api/v1/app/module/verify → intact / incomplete / tampered
 */
public final class OnlineVerify {
    private static final String TAG = "GPTSEC";
    private static final String APP_ID = "gppt";
    private static final String MODULE = "engine";

    public static final class Result {
        public boolean reachable;
        public String result = "unknown";
        public int expectedCount;
        public int clientCount;
        public int intact;
        public int missing;
        public int modified;
        public int extra;
        public long rttMs;             // 整个请求往返耗时
        public int httpCode;
        public int responseBytes;      // 响应体字节数（证明真的收到数据）
        public String serverTime = ""; // 服务端时间戳（证明是真服务器回的）
        public int serverVersion;      // 服务端清单版本
        public JSONArray badFiles;      // missing / modified
        public JSONArray extraFiles;    // 清单外（疑似注入）
        public String error;

        public boolean intact() {
            return "intact".equals(result);
        }

        public String summary() {
            return result + "（期望 " + expectedCount + " / 本地 " + clientCount
                    + " · 完好 " + intact + " · 缺失 " + missing
                    + " · 损坏 " + modified + " · 多余 " + extra + "）";
        }

        /** 给界面用的一行证据：耗时 / 字节 / 服务端时间 */
        public String evidence() {
            return "HTTP " + httpCode + " · " + rttMs + " ms · " + responseBytes + " B"
                    + (serverTime.isEmpty() ? "" : " · 服务端时间 " + serverTime)
                    + (serverVersion > 0 ? " · 清单 v" + serverVersion : "");
        }
    }

    private OnlineVerify() {}

    public static Result verify(Context context, JSONArray inventory, int clientVersion, String deviceId) {
        Result r = new Result();
        long t0 = System.currentTimeMillis();
        try {
            JSONObject body = new JSONObject();
            body.put("app", APP_ID);
            body.put("module", MODULE);
            // channel 必须和服务端一致，否则用 stable 的清单核验 preview 的客户端，
            // 结果永远是 incomplete
            body.put("channel", com.winlator.license.AppUpdater.channel(context));
            body.put("version", clientVersion);
            if (deviceId != null && !deviceId.isEmpty()) body.put("device_id", deviceId);
            body.put("files", inventory == null ? new JSONArray() : inventory);
            int sentBytes = body.toString().getBytes("UTF-8").length;

            LicenseApi api = new LicenseApi(new LicenseStore(context));
            LicenseApi.Outcome out = api.postPath(LicenseContract.P_MODULE_VERIFY, body);
            r.rttMs = System.currentTimeMillis() - t0;
            r.httpCode = out.http;
            if (!out.ok) {
                r.reachable = out.http > 0;
                r.error = "HTTP " + out.http + " " + out.userMessage();
                Log.w(TAG, "在线校验失败: " + r.error + "（" + r.rttMs + " ms）");
                return r;
            }
            r.reachable = true;
            JSONObject json = out.json;
            if (json == null) {
                r.error = "响应为空";
                return r;
            }
            r.responseBytes = json.toString().getBytes("UTF-8").length;
            if (!LicenseApi.acceptable(api.verifySignature(json, null))) {
                r.error = "响应验签失败（可能是中间人）";
                return r;
            }
            r.result = json.optString("result", "unknown");
            r.expectedCount = json.optInt("expected_count", 0);
            r.clientCount = json.optInt("client_count", 0);
            r.serverTime = json.optString("server_time", "");
            r.serverVersion = json.optInt("version", 0);
            JSONObject counts = json.optJSONObject("counts");
            if (counts != null) {
                r.intact = counts.optInt("intact", 0);
                r.missing = counts.optInt("missing", 0);
                r.modified = counts.optInt("modified", 0);
                r.extra = counts.optInt("extra", 0);
            }
            r.badFiles = json.optJSONArray("files");
            r.extraFiles = json.optJSONArray("extra");
            Log.i(TAG, "在线校验: " + r.summary());
            Log.i(TAG, "在线校验证据: 上报 " + inventory.length() + " 条/" + sentBytes + " B, "
                    + r.evidence());
        }
        catch (Exception e) {
            r.rttMs = System.currentTimeMillis() - t0;
            r.error = String.valueOf(e.getMessage());
            Log.w(TAG, "在线校验异常: " + e);
        }
        return r;
    }

    /**
     * 按服务端给的 url 重下覆盖（只下这几条）。
     * @return 下载/校验失败的条数（成功 = 0）
     */
    public static int repair(Context context, JSONArray badFiles) {
        if (badFiles == null) return 0;
        int failed = 0;
        for (int i = 0; i < badFiles.length(); i++) {
            JSONObject f = badFiles.optJSONObject(i);
            if (f == null) continue;
            String path = f.optString("path", "");
            String want = f.optString("sha256", "");
            String rel = f.optString("url", "");
            if (path.isEmpty() || rel.isEmpty()) { failed++; continue; }
            String url = rel.startsWith("http") ? rel : LicenseContract.BASE_URL + rel;
            java.io.File target = com.winlator.core.AssetSource.moduleFile(context, path);
            java.io.File part = new java.io.File(target.getAbsolutePath() + ".part");
            long t0 = System.currentTimeMillis();
            try {
                target.getParentFile().mkdirs();
                java.net.HttpURLConnection conn =
                        (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(120000);
                conn.setRequestProperty("Accept-Encoding", "identity");
                int code = conn.getResponseCode();
                if (code != 200) { failed++; Log.w(TAG, "修复 " + path + " HTTP " + code); continue; }
                long total = conn.getContentLengthLong();
                long got = 0;
                try (java.io.InputStream in = conn.getInputStream();
                     java.io.FileOutputStream out = new java.io.FileOutputStream(part)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        got += n;
                    }
                    out.flush();
                    out.getFD().sync();
                }
                if (total > 0 && got != total) {
                    failed++;
                    Log.w(TAG, "修复 " + path + " 长度不符 " + got + "/" + total);
                    continue;
                }
                String actual = com.winlator.license.AppUpdater.sha256(part);
                if (!want.isEmpty() && !want.equalsIgnoreCase(actual)) {
                    failed++;
                    Log.w(TAG, "修复 " + path + " 校验失败 have=" + actual.substring(0, 12)
                            + " want=" + want.substring(0, 12));
                    continue;
                }
                if (!part.renameTo(target)) { failed++; continue; }
                com.winlator.license.Integrity.adoptServerShas(context, new JSONArray().put(f));
                Log.i(TAG, "已修复 " + path + " · " + got + " B · " + (System.currentTimeMillis() - t0) + " ms");
            }
            catch (Exception e) {
                failed++;
                Log.w(TAG, "修复 " + path + " 异常: " + e);
            }
            finally {
                if (part.isFile()) part.delete();
            }
        }
        return failed;
    }
}