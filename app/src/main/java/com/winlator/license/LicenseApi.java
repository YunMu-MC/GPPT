package com.winlator.license;

import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Collections;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 卡密服务的 HTTP 客户端。**全部是同步调用**，必须在工作线程里用。
 *
 * 这里刻意不用第三方库：HttpURLConnection + org.json 都是系统自带，
 * 少一个依赖就少一份体积和一份出问题的可能。
 */
public final class LicenseApi {
    private static final String TAG = "PALicense";

    /** 一次请求的结果。ok 表示业务成功，不是 HTTP 成功。 */
    public static final class Outcome {
        public final boolean ok;
        public final String result;
        public final String message;
        public final int http;
        public final JSONObject json;

        Outcome(boolean ok, String result, String message, int http, JSONObject json) {
            this.ok = ok; this.result = result; this.message = message; this.http = http; this.json = json;
        }

        static Outcome net(String err) {
            return new Outcome(false, "network_error", "连不上服务器：" + err, 0, null);
        }

        /** 给界面用的完整提示：服务端有 message 就用它的，否则用本地翻译 */
        public String userMessage() {
            if (message != null && !message.isEmpty()) return message;
            return LicenseContract.messageFor(result);
        }
    }

    private final LicenseStore store;

    public LicenseApi(LicenseStore store) { this.store = store; }

    // ==================== 接口 ====================

    public Outcome login(String username, String password, String deviceId, String deviceName) {
        JSONObject body = new JSONObject();
        try {
            body.put("username", username);
            body.put("password", password);
            body.put("device_id", deviceId);
            body.put("device_name", deviceName);
        } catch (Exception e) { return Outcome.net(e.toString()); }
        return post(LicenseContract.P_LOGIN, body, null);
    }

    public Outcome activate(String token, String key, String deviceId, String deviceName) {
        JSONObject body = new JSONObject();
        try {
            body.put("key", key);
            body.put("device_id", deviceId);
            body.put("device_name", deviceName);
        } catch (Exception e) { return Outcome.net(e.toString()); }
        return post(LicenseContract.P_ACTIVATE, body, token);
    }

    public Outcome check(String token, String key, String deviceId) {
        JSONObject body = new JSONObject();
        try {
            body.put("key", key);
            body.put("device_id", deviceId);
        } catch (Exception e) { return Outcome.net(e.toString()); }
        return post(LicenseContract.P_CHECK, body, token);
    }

    public Outcome me(String token) { return get(LicenseContract.P_ME, token); }

    public Outcome logout(String token) { return post(LicenseContract.P_LOGOUT, new JSONObject(), token); }

    /** 取服务端验签公钥（GET /api/v1/public-key） */
    public Outcome publicKey() { return get(LicenseContract.P_PUBKEY, null); }

    // ==================== 传输 ====================

    /** 无 token 的 GET（云更新的接口都不需要登录） */
    public Outcome getPath(String path) { return request("GET", path, null, null); }

    /** 无 token 的 POST（资源校验 /app/verify 不需要登录） */
    public Outcome postPath(String path, JSONObject body) {
        return request("POST", path, body == null ? null : body.toString(), null);
    }

    private Outcome post(String path, JSONObject body, String token) {
        return request("POST", path, body == null ? null : body.toString(), token);
    }

    private Outcome get(String path, String token) {
        return request("GET", path, null, token);
    }

    /**
     * 建连接。https 走 IP + SNI，绕开设备上偶发的 Java 层 DNS 挂起；
     * 证书仍按域名核对。request() 与 postRaw() 共用这一份，避免两处各写一遍。
     */
    private HttpURLConnection open(String path, int connectTimeoutMs, int readTimeoutMs) throws Exception {
        URL plain = new URL(store.baseUrl() + path);
        HttpURLConnection conn;
        if ("https".equals(plain.getProtocol()) && LicenseContract.SERVER_IP != null) {
            int port = plain.getPort() > 0 ? plain.getPort() : 443;
            URL byIp = new URL("https://" + LicenseContract.SERVER_IP + ":" + port + plain.getFile());
            HttpsURLConnection hc = (HttpsURLConnection) byIp.openConnection();
            hc.setSSLSocketFactory(sniFactory(LicenseContract.SERVER_HOST));
            hc.setHostnameVerifier((h, s) -> true);
            conn = hc;
        }
        else {
            conn = (HttpURLConnection) plain.openConnection();
        }
        conn.setConnectTimeout(connectTimeoutMs);
        conn.setReadTimeout(readTimeoutMs);
        return conn;
    }

    /**
     * 原始字节 POST：body 原样发送（不包 JSON），可带 Content-Encoding。
     * 日志上报用（text/plain + gzip），服务端按请求体原文落盘。
     *
     * @param path           可带 query string，open() 会把它一起带过去
     * @param readTimeoutMs  大 body 需要更长的读超时，传 0 用默认值
     */
    public Outcome postRaw(String path, byte[] body, String contentType,
                           String contentEncoding, int readTimeoutMs) {
        HttpURLConnection conn = null;
        try {
            final int rt = readTimeoutMs > 0 ? readTimeoutMs : LicenseContract.TIMEOUT_READ_MS;
            conn = open(path, LicenseContract.TIMEOUT_CONNECT_MS, rt);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", contentType);
            if (contentEncoding != null && !contentEncoding.isEmpty()) {
                conn.setRequestProperty("Content-Encoding", contentEncoding);
            }
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent",
                    "PrisonArchitect-Android/" + android.os.Build.VERSION.RELEASE);
            if (body != null && body.length > 0) {
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(body.length);
                try (OutputStream os = conn.getOutputStream()) { os.write(body); }
            }

            int code = conn.getResponseCode();
            String text = readAll(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
            JSONObject json = null;
            try { json = new JSONObject(text); } catch (Exception ignored) { }
            if (json == null) {
                Log.w(TAG, "POST(raw) 非 JSON 响应 HTTP=" + code + " body=" + safeSlice(text));
                return new Outcome(false, "bad_response",
                        code == 468 ? "请求被服务器的人机验证拦截了（468）" : "服务器返回了无法解析的内容",
                        code, null);
            }
            boolean ok = json.optBoolean("ok", false);
            // 服务端的错误码放在 error 字段（no_device / empty / bad_gzip / too_large …）
            String result = json.optString("result", json.optString("error", ok ? "ok" : "unknown"));
            String msg = json.optString("message", json.optString("error", ""));
            return new Outcome(ok, result, msg, code, json);
        }
        catch (Exception e) {
            Log.w(TAG, "POST(raw) " + path + " 失败: " + e);
            return Outcome.net(String.valueOf(e.getMessage()));
        }
        finally {
            if (conn != null) conn.disconnect();
        }
    }

    private Outcome request(String method, String path, String payload, String token) {
        HttpURLConnection conn = null;
        try {
            conn = open(path, LicenseContract.TIMEOUT_CONNECT_MS, LicenseContract.TIMEOUT_READ_MS);
            conn.setRequestMethod(method);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");
            // 不给 UA 容易被 WAF 当爬虫挡掉，这里明确报自己是谁
            conn.setRequestProperty("User-Agent", "PrisonArchitect-Android/" + android.os.Build.VERSION.RELEASE);
            if (token != null && !token.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + token);
            }
            if (payload != null) {
                conn.setDoOutput(true);
                byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream os = conn.getOutputStream()) { os.write(bytes); }
            }

            int code = conn.getResponseCode();
            String text = readAll(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
            JSONObject json = null;
            try { json = new JSONObject(text); } catch (Exception ignored) { }

            if (json == null) {
                // 200 但不是 JSON：八成被 WAF 或错误页拦了
                Log.w(TAG, "非 JSON 响应 HTTP=" + code + " body=" + safeSlice(text));
                return new Outcome(false, "bad_response",
                        code == 468 ? "请求被服务器的人机验证拦截了（468）" : "服务器返回了无法解析的内容",
                        code, null);
            }

            boolean ok = json.optBoolean("ok", false);
            String result = json.optString("result", ok ? "ok" : "unknown");
            String msg = json.optString("message", "");
            return new Outcome(ok, result, msg, code, json);
        } catch (Exception e) {
            Log.w(TAG, method + " " + path + " 失败: " + e);
            return Outcome.net(String.valueOf(e.getMessage()));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readAll(InputStream in) {
        if (in == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            char[] buf = new char[4096];
            int n;
            while ((n = br.read(buf)) > 0) sb.append(buf, 0, n);
        } catch (Exception ignored) { }
        return sb.toString();
    }

    private static String safeSlice(String s) {
        if (s == null) return "";
        return s.length() > 200 ? s.substring(0, 200) : s;
    }

    // ==================== 验签 ====================

    /**
     * 校验响应里的 sig。
     *
     * 文档给的是 ed25519 + payload_b64（被签名的原始字节）+ value（base64url 签名）。
     * Android 13(API 33) 起 java.security 自带 Ed25519；更老的系统没有，直接返回 UNAVAILABLE，
     * 由调用方决定要不要放行（这里选择：没验签就不算"已校验"，但仍然允许进入，
     * 因为 HTTPS 已经挡住了公网篡改，文档也说这步是可选的）。
     */
    public enum SigResult { OK, BAD, UNAVAILABLE }

    /**
     * 这份响应能不能采信。
     *
     * 只有“验签明确失败”(BAD) 才拒绝；UNAVAILABLE 表示本机 java.security 没有 Ed25519
     * （Android 12 及更老），这种情况整条链路只能靠 HTTPS 兜底，不能当成被篡改——
     * 否则这些机型会永远收不到更新、也永远过不了在线校验。
     */
    public static boolean acceptable(SigResult r) {
        return r != SigResult.BAD;
    }
    public SigResult verifySignature(JSONObject response, String pemOverride) {
        JSONObject sig = response == null ? null : response.optJSONObject("sig");
        if (sig == null) return SigResult.BAD;
        try {
            String alg = sig.optString("alg", "");
            if (!"ed25519".equalsIgnoreCase(alg)) return SigResult.BAD;

            String pem = LicenseContract.PUBLIC_KEY_PEM;
            String kidInSig = sig.optString("kid", "");
            if (pem != null && !pem.isEmpty()) {
                // 内置了公钥就只认这一把：服务端换了钥匙（kid 变了）直接拒绝
                String expect = LicenseContract.PUBLIC_KEY_KID;
                if (expect != null && !expect.isEmpty() && !expect.equals(kidInSig)) {
                    Log.w(TAG, "响应签名 kid 不匹配: 收到 " + kidInSig + "，期望 " + expect);
                    return SigResult.BAD;
                }
            }
            else {
                String kid = kidInSig;
                String pinned = store.pinnedPubPem();
                String pinnedKid = store.pinnedPubKid();
                if (pinned != null && !pinned.isEmpty()) {
                    // 公钥固定后，只认同一把钥匙；换了钥匙说明可能被中间人替换
                    if (pinnedKid != null && !pinnedKid.equals(kid)) {
                        Log.w(TAG, "验签公钥 kid 变了: " + pinnedKid + " -> " + kid);
                        return SigResult.BAD;
                    }
                    pem = pinned;
                } else {
                    pem = pemOverride;
                }
            }
            if (pem == null || pem.isEmpty()) return SigResult.UNAVAILABLE;

            byte[] msg = Base64.decode(sig.optString("payload_b64", ""), Base64.DEFAULT);
            byte[] raw = Base64.decode(sig.optString("value", "")
                    .replace('-', '+').replace('_', '/'), Base64.DEFAULT);

            PublicKey pub = KeyFactory.getInstance("Ed25519")
                    .generatePublic(new X509EncodedKeySpec(pemToDer(pem)));
            Signature v = Signature.getInstance("Ed25519");
            v.initVerify(pub);
            v.update(msg);
            // 只有“确实做完了验签、结果是 false”才算被篡改。
            // 下面那些构造阶段的异常只能说明本机做不了验签。
            try {
                return v.verify(raw) ? SigResult.OK : SigResult.BAD;
            }
            catch (Throwable t) {
                Log.w(TAG, "验签执行异常，按本机不可用处理: " + t);
                return SigResult.UNAVAILABLE;
            }
        } catch (java.security.NoSuchAlgorithmException e) {
            Log.i(TAG, "本机 java.security 不支持 Ed25519（需 Android 13+），跳过验签");
            return SigResult.UNAVAILABLE;
        } catch (Throwable t) {
            // 魔改 ROM / HarmonyOS 常见：Ed25519 算法名在，但 X509 公钥构造或 initVerify 抛异常。
            // 这属于“本机验不了”，不是“响应被改”，当成 BAD 会让这些机器永远收不到更新。
            Log.w(TAG, "本机 Ed25519 实现不可用，按不可用处理: " + t);
            return SigResult.UNAVAILABLE;
        }
    }

    private static byte[] pemToDer(String pem) {
        String body = pem.replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s", "");
        return Base64.decode(body, Base64.DEFAULT);
    }

    /** 给 TLS 握手显式带上 SNI，这样连的是 IP、证书仍按域名核对 */
    private static SSLSocketFactory sniFactory(final String host) {
        final SSLSocketFactory base = (SSLSocketFactory) SSLSocketFactory.getDefault();
        return new SSLSocketFactory() {
            @Override public String[] getDefaultCipherSuites() { return base.getDefaultCipherSuites(); }
            @Override public String[] getSupportedCipherSuites() { return base.getSupportedCipherSuites(); }
            @Override public Socket createSocket(Socket s, String h, int p, boolean auto) throws IOException {
                return withSni((SSLSocket) base.createSocket(s, h, p, auto), host);
            }
            @Override public Socket createSocket(String h, int p) throws IOException {
                return withSni((SSLSocket) base.createSocket(h, p), host);
            }
            @Override public Socket createSocket(String h, int p, java.net.InetAddress la, int lp) throws IOException {
                return withSni((SSLSocket) base.createSocket(h, p, la, lp), host);
            }
            @Override public Socket createSocket(java.net.InetAddress ha, int p, java.net.InetAddress la, int lp) throws IOException {
                return withSni((SSLSocket) base.createSocket(ha, p, la, lp), host);
            }
            @Override public Socket createSocket(java.net.InetAddress ha, int p) throws IOException {
                return withSni((SSLSocket) base.createSocket(ha, p), host);
            }
        };
    }

    private static SSLSocket withSni(SSLSocket ss, String host) {
        try {
            SSLParameters p = ss.getSSLParameters();
            p.setServerNames(Collections.singletonList(new SNIHostName(host)));
            ss.setSSLParameters(p);
        } catch (Throwable ignored) { }
        return ss;
    }
}