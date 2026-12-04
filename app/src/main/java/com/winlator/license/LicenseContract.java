package com.winlator.license;

/**
 * 与服务端约定的常量（见 docs/software-integration.md）。
 *
 * 这份文件集中了所有"会变的东西"，改服务端地址/公钥只改这里。
 */
public final class LicenseContract {
    private LicenseContract() {}

    /**
     * 生产地址。
     *
     * 必须用 8443：只有这个端口没有 WAF。
     *   - 443 会返回 HTTP 468（雷池人机验证，要执行 JS，原生 App 过不去）
     *   - 191.40.41.81:8787 只监听本机，外部是 502/超时
     * 8443 只开放 /api/v1/* 和 /api/health，其余路径 404。
     */
    public static final String BASE_URL = "https://ugcc.top:8443";

    /** 服务器域名与直连 IP。HTTPS 走 IP + SNI，绕开设备上会挂起的系统 DNS 解析。 */
    public static final String SERVER_HOST = "ugcc.top";
    public static final String SERVER_IP = "191.40.41.81";

    public static final String P_LOGIN    = "/api/v1/auth/login";
    public static final String P_ACTIVATE = "/api/v1/license/activate";
    public static final String P_CHECK    = "/api/v1/license/check";
    public static final String P_ME       = "/api/v1/auth/me";
    public static final String P_LOGOUT   = "/api/v1/auth/logout";
    public static final String P_PUBKEY   = "/api/v1/public-key";
    // 云更新（不需要登录，靠响应签名防伪）
    public static final String P_APP_UPDATE   = "/api/v1/app/update";
    public static final String P_APP_MANIFEST = "/api/v1/app/manifest";
    /** 引擎模块清单（累积式，只返回需更新的文件地址） */
    /** 模块在线核验：客户端报本地清单，服务端只回有问题的路径 */
    /** 校验日志回传：服务端据此标记/封禁 */
    public static final String P_MODULE_REPORT = "/api/v1/app/module/report";

    public static final String P_MODULE_VERIFY = "/api/v1/app/module/verify";

    public static final String P_APP_MODULE = "/api/v1/app/module";

    public static final String P_APP_VERIFY   = "/api/v1/app/verify";

    /**
     * 内置的验签公钥（PEM），取自 2026-11-23 生产站 /api/v1/public-key。
     * kid = 9080ee2b5498d34d。
     *
     * 内置之后，只有这把钥匙签出来的响应才算数：抓包改包、或者伪造一个
     * 自己的 /public-key 端点来换钥匙，都会验签失败。
     */
    public static final String PUBLIC_KEY_PEM =
            "-----BEGIN PUBLIC KEY-----\n" +
            "MCowBQYDK2VwAyEA2aNPwTIgKqIab9xD+f5yaNoZgV2FpdoVtERnADpebhM=\n" +
            "-----END PUBLIC KEY-----\n";

    /** 期望的密钥指纹。服务端换了钥匙（换 kid）说明可能被替换，验签会直接失败。 */
    public static final String PUBLIC_KEY_KID = "9080ee2b5498d34d";

    /** 断网宽限期：拿不到服务端时，距离上次成功复核多久之内仍允许进入。 */
    public static final long OFFLINE_GRACE_MS = 72L * 60 * 60 * 1000;

    /** token 有效期 30 天，本地只留一点余量判断是否需要重新登录 */
    public static final long TOKEN_TTL_MS = 30L * 24 * 60 * 60 * 1000;

    public static final int TIMEOUT_CONNECT_MS = 12000;
    public static final int TIMEOUT_READ_MS = 15000;

    /** 把 result 码翻成用户看得懂的话（文档 §七）。 */
    public static String messageFor(String result) {
        if (result == null) return "未知错误";
        switch (result) {
            case "expired":     return "卡密已到期，请续费后重新登录";
            case "banned":      return "卡密已封停，请联系客服";
            case "suspended":   return "卡密暂停中，请联系客服";
            case "not_owner":   return "这张卡密不属于当前账号，换回自己的账号或联系客服";
            case "not_bound":   return "这台设备还没有激活过这张卡密";
            case "invalid_key": return "卡密不存在，检查一下是不是输错了";
            case "invalid_format": return "卡密格式不对，检查一下是不是漏了一位";
            case "device_limit": return "这台设备不在授权名单里，设备数已满";
            case "bad_credentials": return "用户名或密码不对";
            case "locked":      return "密码错误次数太多，账号被临时锁定，过一会再试";
            case "disabled":    return "账号已被停用，请联系管理员";
            case "banned_account": return "账号已被封禁";
            case "rate_limited": return "操作太频繁，稍后再试";
            case "device_mismatch": return "设备信息变了，请重新登录";
            case "unauthorized": return "登录已过期，请重新登录";
            case "bad_device":  return "无法读取设备信息（设备码格式不对）";
            case "unavailable": return "服务器暂时连不上，稍后重试";
            default:            return "操作失败（" + result + "）";
        }
    }
}