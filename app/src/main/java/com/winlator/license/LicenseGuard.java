package com.winlator.license;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

/**
 * 授权状态机（照 docs/software-integration.md §七 实现）。
 *
 * 启动流程：
 *   有 token 且没过期 → check()
 *       valid                 → 放行，缓存许可证
 *       not_bound             → 让用户输卡密（activate）
 *       expired/banned/...    → 明确拒绝
 *       401 unauthorized      → 清 token，回登录页
 *   没有 token → 登录页
 *
 * 断网：如果上次成功复核在宽限期内（默认 72 小时），允许进入但标记「离线模式」。
 * 服务器连不上 ≠ 卡密无效，这两件事在提示文案上必须分开。
 */
public final class LicenseGuard {
    private static final String TAG = "PALicense";

    public enum State {
        ALLOW,          // 正常放行
        OFFLINE_ALLOW,  // 断网但在宽限期内放行
        NEED_LOGIN,     // 没有有效 token
        NEED_ACTIVATE,  // 登录了但没卡密 / 本机未绑定
        DENIED          // 卡密失效、账号停用等硬性拒绝
    }

    public static final class Result {
        public final State state;
        public final String message;
        public final JSONObject license;
        public final String username;

        Result(State state, String message, JSONObject license, String username) {
            this.state = state; this.message = message; this.license = license; this.username = username;
        }

        public boolean allowed() {
            return state == State.ALLOW || state == State.OFFLINE_ALLOW;
        }
    }

    private LicenseGuard() {}

    /**
     * 是否启用拦截。
     *
     * 默认**关**。原因很实际：现在生产站的 API 被 WAF 的人机验证挡着（HTTP 468），
     * 强制拦截会让已装好的游戏直接打不开。等服务端放行后再打开这个开关（设置里可切）。
     */
    public static boolean isEnforced(Context ctx) {
        return new LicenseStore(ctx).enforced();
    }

    /** 启动时的判定。**必须放在工作线程**，内部会发网络请求。 */
    public static Result evaluate(Context ctx) {
        LicenseStore store = new LicenseStore(ctx);
        LicenseApi api = new LicenseApi(store);
        String deviceId = DeviceId.get(ctx);

        // 1) 没有可用 token → 必须登录
        if (!store.hasValidToken()) {
            return new Result(State.NEED_LOGIN, "请先登录账号", null, store.username());
        }

        String key = store.key();
        if (key == null || key.isEmpty()) {
            return new Result(State.NEED_ACTIVATE, "登录成功，还差一步：输入卡密", null, store.username());
        }

        // 2) 复核：每次启动都走 check，不重复 activate（activate 会消耗设备名额）
        LicenseApi.Outcome out = api.check(store.token(), key, deviceId);

        if (out.ok && "valid".equals(out.result)) {
            JSONObject json = out.json == null ? new JSONObject() : out.json;
            JSONObject lic = json.optJSONObject("license");
            store.saveLicense(key, lic == null ? "{}" : lic.toString());
            store.markOk();
            checkSignature(api, store, json);
            return new Result(State.ALLOW, "授权有效", lic, store.username());
        }

        // 3) 网络问题：走离线宽限，绝不当成"卡密无效"
        if ("network_error".equals(out.result) || "bad_response".equals(out.result)) {
            // 离线时也要看卡密本身的到期时间：断网不能成为绕过到期的办法
            JSONObject cached = parse(store.licenseJson());
            if (cached != null) {
                long exp = parseIso(cached.optString("expires_at", ""));
                if (exp > 0 && exp < System.currentTimeMillis()) {
                    return new Result(State.DENIED,
                            "卡密已到期（" + cached.optString("expires_at", "") + "），请联网续费", null, store.username());
                }
            }
            long last = store.lastOkAt();
            long age = System.currentTimeMillis() - last;
            if (last > 0 && age < LicenseContract.OFFLINE_GRACE_MS) {
                long hoursLeft = Math.max(0, (LicenseContract.OFFLINE_GRACE_MS - age) / 3600000L);
                return new Result(State.OFFLINE_ALLOW,
                        "离线模式：连不上服务器，还剩约 " + hoursLeft + " 小时需要重新联网验证",
                        cached, store.username());
            }
            return new Result(State.DENIED,
                    "连不上服务器，且已超过离线上限，请联网后重试", null, store.username());
        }

        // 4) token 失效
        if (out.http == 401 || "unauthorized".equals(out.result)) {
            store.clearToken();
            return new Result(State.NEED_LOGIN, "登录已过期，请重新登录", null, null);
        }
        if ("device_mismatch".equals(out.result)) {
            store.clearToken();
            return new Result(State.NEED_LOGIN, "设备信息变了，请重新登录", null, null);
        }

        // 5) 没绑定 / 换机器 → 让用户激活
        if ("not_bound".equals(out.result)) {
            return new Result(State.NEED_ACTIVATE, "这台设备还没有激活这张卡密", null, store.username());
        }

        // 6) 硬性拒绝：过期、封停、暂停、不属于本账号
        if ("expired".equals(out.result) || "banned".equals(out.result)
                || "suspended".equals(out.result) || "not_owner".equals(out.result)
                || "invalid_key".equals(out.result)) {
            return new Result(State.DENIED, out.userMessage(), null, store.username());
        }

        return new Result(State.DENIED, out.userMessage(), null, store.username());
    }

    private static JSONObject parse(String s) {
        if (s == null || s.isEmpty()) return null;
        try { return new JSONObject(s); } catch (Exception e) { return null; }
    }

    /** 和服务端一致的 ISO 时间解析（AccessGuard 里有一份同样的，保持口径统一） */
    private static long parseIso(String iso) {
        if (iso == null || iso.isEmpty()) return 0;
        String[] patterns = {"yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd'T'HH:mm:ssXXX"};
        for (String p : patterns) {
            try {
                java.text.SimpleDateFormat f = new java.text.SimpleDateFormat(p, java.util.Locale.US);
                f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
                java.util.Date d = f.parse(iso);
                if (d != null) return d.getTime();
            }
            catch (Exception ignored) { }
        }
        return 0;
    }

    /**
     * 验签。结果只记日志，不阻断：文档明确写这步是可选的，
     * 且 HTTPS 已经挡住了公网篡改。真要严格可以在 DENIED 里改。
     */
    private static void checkSignature(LicenseApi api, LicenseStore store, JSONObject json) {
        String pem = null;
        try {
            LicenseApi.Outcome pk = api.publicKey();
            if (pk.ok && pk.json != null) {
                pem = pk.json.optString("publicKey", "");
                if (!pem.isEmpty()) {
                    String kid = pk.json.optString("kid", "");
                    String pinnedKid = store.pinnedPubKid();
                    // 第一次收到就记住（TOFU）；之后 kid 变了只记日志，真正的拒绝在验签那步
                    if (pinnedKid == null || pinnedKid.isEmpty()) store.pinPubKey(pem, kid);
                }
            }
        } catch (Exception ignored) { }

        LicenseApi.SigResult r = api.verifySignature(json, pem);
        switch (r) {
            case OK:          Log.i(TAG, "响应验签通过"); break;
            case BAD:         Log.e(TAG, "响应验签失败！可能是抓包篡改或公钥被替换"); break;
            case UNAVAILABLE: Log.i(TAG, "本机不支持 Ed25519（Android 12 及以下），本次未验签"); break;
        }
    }
}