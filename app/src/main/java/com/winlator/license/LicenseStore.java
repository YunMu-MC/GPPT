package com.winlator.license;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 授权信息的本地存放。
 *
 * 铁律（文档 §九）：**绝不存密码**。这里只有 token、卡密、上次复核时间这些。
 * token 等于 30 天登录凭证，所以不进日志、不导出。
 */
public final class LicenseStore {
    private static final String FILE = "license_prefs";

    private static final String K_TOKEN = "token";
    private static final String K_TOKEN_EXP = "token_expires_ms";
    private static final String K_KEY = "license_key";
    private static final String K_LICENSE_JSON = "license_json";
    private static final String K_LAST_OK = "last_check_ok_ms";
    private static final String K_USERNAME = "username";
    private static final String K_BASE_URL = "base_url";
    private static final String K_PUBKEY = "pinned_public_pem";
    private static final String K_PUBKEY_KID = "pinned_public_kid";
    private static final String K_BAN_JSON = "ban_json";
    private static final String K_CLOCK_SERVER = "clock_server";
    private static final String K_CLOCK_LOCAL = "clock_local_ms";
    private static final String K_CLOCK_ELAPSED = "clock_elapsed_ms";

    private static final String K_ENFORCE = "enforce";

    private final SharedPreferences sp;

    public LicenseStore(Context ctx) {
        sp = ctx.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    // ---- token ----
    public String token() { return sp.getString(K_TOKEN, null); }
    public long tokenExpiresAt() { return sp.getLong(K_TOKEN_EXP, 0L); }
    public void saveToken(String token, long expiresAtMs) {
        sp.edit().putString(K_TOKEN, token).putLong(K_TOKEN_EXP, expiresAtMs).apply();
    }
    public boolean hasValidToken() {
        String t = token();
        return t != null && !t.isEmpty() && tokenExpiresAt() > System.currentTimeMillis();
    }
    public void clearToken() { sp.edit().remove(K_TOKEN).remove(K_TOKEN_EXP).remove(K_USERNAME).apply(); }

    // ---- 卡密与许可证 ----
    public String key() { return sp.getString(K_KEY, null); }
    public String licenseJson() { return sp.getString(K_LICENSE_JSON, null); }
    public void saveLicense(String key, String licenseJson) {
        sp.edit().putString(K_KEY, key).putString(K_LICENSE_JSON, licenseJson).apply();
    }
    public void clearLicense() { sp.edit().remove(K_KEY).remove(K_LICENSE_JSON).remove(K_LAST_OK).apply(); }

    /** 上次成功复核（或激活）的时间。断网宽限靠它判断。 */
    public long lastOkAt() { return sp.getLong(K_LAST_OK, 0L); }
    public void markOk() { sp.edit().putLong(K_LAST_OK, System.currentTimeMillis()).apply(); }

    public String username() { return sp.getString(K_USERNAME, null); }
    public void saveUsername(String name) { sp.edit().putString(K_USERNAME, name).apply(); }

    // ---- 服务端地址（测试用；正式包默认用 LicenseContract.BASE_URL）----
    /** 本地封禁缓存（离线也生效；只有联网确认未封才清） */
    public String banJson() { return sp.getString(K_BAN_JSON, null); }
    public void saveBan(String json) { sp.edit().putString(K_BAN_JSON, json).apply(); }
    public void clearBan() { sp.edit().remove(K_BAN_JSON).apply(); }

    /** 时间锚点：上次联网时的服务端时间 + 本地时间 + 开机毫秒 */
    public String clockServerTime() { return sp.getString(K_CLOCK_SERVER, ""); }
    public long clockLocalMs() { return sp.getLong(K_CLOCK_LOCAL, 0L); }
    public long clockElapsedMs() { return sp.getLong(K_CLOCK_ELAPSED, 0L); }
    public void saveClockAnchor(String serverTime, long localMs, long elapsedMs) {
        sp.edit().putString(K_CLOCK_SERVER, serverTime)
                .putLong(K_CLOCK_LOCAL, localMs)
                .putLong(K_CLOCK_ELAPSED, elapsedMs).apply();
    }

    public String baseUrl() {
        String v = sp.getString(K_BASE_URL, null);
        return (v == null || v.isEmpty()) ? LicenseContract.BASE_URL : v;
    }
    public void setBaseUrl(String url) {
        if (url == null || url.isEmpty()) sp.edit().remove(K_BASE_URL).apply();
        else sp.edit().putString(K_BASE_URL, url).apply();
    }

    // ---- 公钥固定（TOFU：第一次收到就记住，之后变了就报警）----
    public String pinnedPubPem() { return sp.getString(K_PUBKEY, null); }
    public String pinnedPubKid() { return sp.getString(K_PUBKEY_KID, null); }
    public void pinPubKey(String pem, String kid) {
        sp.edit().putString(K_PUBKEY, pem).putString(K_PUBKEY_KID, kid).apply();
    }

    // ---- 开关：是否真的强制拦截 ----
    // 默认**开**：没登录 / 没卡密 / 卡密到期 / 被封 → 不允许开始游戏。
    // 曾经默认关，是因为生产站 API 被 WAF 挡着（HTTP 468），强制拦截会让装好的游戏打不开；
    // 现在在线校验 8443 直连 HTTP 200 正常，开关放回开启状态。
    //
    // 注意：旧的安装里 K_ENFORCE 已经被明确写过 false，只改默认值对它们无效，
    // 所以用 K_ENFORCE_VERSION 做一次性迁移 —— 低于当前版本的值一律重置为 true。
    private static final String K_ENFORCE_VERSION = "license_enforce_ver";
    private static final int ENFORCE_VERSION = 2;

    public boolean enforced() {
        int v = sp.getInt(K_ENFORCE_VERSION, 0);
        if (v < ENFORCE_VERSION) {
            sp.edit().putBoolean(K_ENFORCE, true).putInt(K_ENFORCE_VERSION, ENFORCE_VERSION).apply();
            return true;
        }
        return sp.getBoolean(K_ENFORCE, true);
    }
    public void setEnforced(boolean on) { sp.edit().putBoolean(K_ENFORCE, on).apply(); }

}