package com.winlator.license;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 离线可用的访问控制：本地封禁缓存 + 卡密/登录的离线复核 + 系统时间篡改检测。
 *
 * 设计取舍：
 *  - 封禁要"离线也生效"，所以联网拿到 banned 后写入本地；离线时按本地时间判断是否仍有效。
 *  - 只有联网拿到"没被封"的响应才清除本地记录 —— 断网永远不清，避免拔网线洗白。
 *  - 时间倒计时用系统时间，但同时记一个"锚点"（上次联网时的服务端时间 + 本地时间 + 开机毫秒）。
 *    下次启动用开机毫秒推算"本应该到几点"，跟实际系统时间比：
 *      回拨超过 10 分钟 → 判定篡改时间（这会直接延长离线宽限，属于作弊）。
 *    重启手机后 elapsedRealtime 归零，降级为"只跟服务端时间比"，不误报。
 */
public final class AccessGuard {
    private static final String TAG = "PALicense";
    private static final long ROLLBACK_TOLERANCE_MS = 10 * 60_000L;   // 回拨超过 10 分钟算篡改
    private static final long FORWARD_SUSPICIOUS_MS = 7 * 86400_000L; // 往前跳超过 7 天

    public static final class Item {
        public final String name;
        public final int level;     // 0 正常 / 1 提示 / 2 拦截
        public final String detail;

        Item(String name, int level, String detail) {
            this.name = name;
            this.level = level;
            this.detail = detail;
        }
    }

    private AccessGuard() {}

    /** 本地（不联网）能判定的四件事：登录、卡密、封禁、时间 */
    public static List<Item> localChecks(Context ctx) {
        List<Item> out = new ArrayList<>();
        LicenseStore store = new LicenseStore(ctx);
        long now = System.currentTimeMillis();

        // 1) 登录状态
        String token = store.token();
        long tokenExp = store.tokenExpiresAt();
        if (token == null || token.isEmpty()) {
            out.add(new Item("登录状态", 1, "未登录（进入后请登录）"));
        }
        else if (tokenExp > 0 && tokenExp < now) {
            out.add(new Item("登录状态", 1, "登录已过期（" + fmt(tokenExp) + "），进入后请重新登录"));
        }
        else {
            String left = tokenExp > 0 ? "，有效期至 " + fmt(tokenExp) : "";
            out.add(new Item("登录状态", 0, "已登录 " + safe(store.username()) + left));
        }

        // 2) 卡密状态（缓存里的 status / expires_at 用系统时间算倒计时）
        JSONObject lic = parse(store.licenseJson());
        String key = store.key();
        if (key == null || key.isEmpty()) {
            out.add(new Item("卡密状态", 1, "本机还没有激活卡密（进入后输入卡密）"));
        }
        else if (lic == null) {
            out.add(new Item("卡密状态", 1, "有卡密记录但缺缓存，需要联网复核一次"));
        }
        else {
            String status = lic.optString("status", "unknown");
            long expires = parseIso(lic.optString("expires_at", ""));
            int daysLeft = lic.optInt("remaining_days", -1);
            if ("banned".equals(status) || "suspended".equals(status)) {
                out.add(new Item("卡密状态", 1, "卡密已被封停（status=" + status + "），进入后可换卡或联系客服"));
            }
            else if ("revoked".equals(status) || "cancelled".equals(status)) {
                out.add(new Item("卡密状态", 1, "卡密已被注销（status=" + status + "），进入后可重新激活"));
            }
            else if (expires > 0 && expires < now) {
                out.add(new Item("卡密状态", 1, "卡密已过期（" + fmt(expires) + "），进入后续费或换卡"));
            }
            else if (expires > 0) {
                long days = Math.max(0, (expires - now) / 86400_000L);
                long hours = Math.max(0, (expires - now) / 3600_000L);
                String left = days > 0 ? ("剩余 " + days + " 天") : ("剩余约 " + hours + " 小时");
                out.add(new Item("卡密状态", 0, "有效 · " + left + " · 到期 " + fmt(expires)
                        + (daysLeft >= 0 && Math.abs(daysLeft - days) > 1 ? "（缓存 " + daysLeft + " 天）" : "")));
            }
            else {
                out.add(new Item("卡密状态", 1, "缓存里没有到期时间，按离线宽限处理"));
            }
        }

        // 3) 本地封禁记录（联网后才会刷新/解除）
        JSONObject ban = parse(store.banJson());
        if (ban == null) {
            out.add(new Item("本地封禁记录", 0, "无封禁记录"));
        }
        else {
            boolean permanent = ban.optBoolean("permanent", false);
            long until = parseIso(ban.optString("until", ""));
            String scope = "ip".equals(ban.optString("scope", "")) ? "IP" : "机器码";
            String reason = safe(ban.optString("reason", ""));
            String caseNo = ban.optString("case_no", "");
            if (permanent || until == 0 || until > now) {
                out.add(new Item("本地封禁记录", 2,
                        "已被封禁（" + scope + "）：" + reason
                                + " · 到期 " + (permanent ? "永久" : fmt(until))
                                + (caseNo.isEmpty() ? "" : " · 案号 " + caseNo)));
            }
            else {
                out.add(new Item("本地封禁记录", 0,
                        "记录已到期（" + fmt(until) + "），联网后确认解封状态"));
            }
        }

        // 4) 时间校准
        out.add(clockCheck(store, now));
        return out;
    }

    /** 时间篡改检测：用"上次联网锚点 + 开机毫秒"推算应有的本地时间 */
    private static Item clockCheck(LicenseStore store, long now) {
        String serverTime = store.clockServerTime();
        long anchorLocal = store.clockLocalMs();
        long anchorElapsed = store.clockElapsedMs();
        if (anchorLocal == 0) {
            return new Item("时间校准", 0, "首次运行，还没有联网基准");
        }
        long elapsedNow = SystemClock.elapsedRealtime();
        long expected;
        boolean sameBoot = anchorElapsed > 0 && elapsedNow >= anchorElapsed;
        if (sameBoot) {
            expected = anchorLocal + (elapsedNow - anchorElapsed);
        }
        else {
            // 重启过：开机毫秒归零，只能拿服务端时间当参照
            long serverMs = parseIso(serverTime);
            expected = serverMs > 0 ? serverMs : anchorLocal;
        }
        long drift = now - expected;
        long serverMs = parseIso(serverTime);
        long driftVsServer = serverMs > 0 ? (now - serverMs) : drift;

        if (drift < -ROLLBACK_TOLERANCE_MS) {
            return new Item("时间校准", 1,
                    "检测到系统时间被回拨（比推算值慢 " + mins(-drift)
                            + " 分钟）：离线宽限已作废，必须联网复核");
        }
        if (driftVsServer < -ROLLBACK_TOLERANCE_MS) {
            return new Item("时间校准", 1,
                    "系统时间比服务器慢 " + mins(-driftVsServer)
                            + " 分钟（疑似改时间来延长卡密）：离线宽限已作废，需联网复核");
        }
        if (drift > FORWARD_SUSPICIOUS_MS) {
            return new Item("时间校准", 1,
                    "系统时间比推算值快 " + (drift / 86400_000L) + " 天（会自动作废离线宽限）");
        }
        String ref = serverMs > 0 ? ("，服务端时间 " + fmt(serverMs)) : "";
        return new Item("时间校准", 0,
                "正常（本地与推算值差 " + mins(Math.abs(drift)) + " 分钟" + ref + "）");
    }

    /**
     * 联网成功后记锚点：服务端时间 + 本地时间 + 开机毫秒。
     * 任何一个联网响应都能拿来校准（verify / report / check 都带 server_time）。
     */
    public static void anchorClock(Context ctx, String serverTimeIso) {
        if (serverTimeIso == null || serverTimeIso.isEmpty()) return;
        long serverMs = parseIso(serverTimeIso);
        if (serverMs <= 0) return;
        LicenseStore store = new LicenseStore(ctx);
        store.saveClockAnchor(serverTimeIso, System.currentTimeMillis(), SystemClock.elapsedRealtime());
        Log.i(TAG, "时间锚点已记录: 服务端 " + serverTimeIso + " · 本地偏差 "
                + (System.currentTimeMillis() - serverMs) + " ms");
    }

    /** 联网拿到封禁 → 写本地；联网确认没封 → 清本地 */
    public static void applyBanState(Context ctx, JSONObject banOrNull) {
        LicenseStore store = new LicenseStore(ctx);
        if (banOrNull == null) {
            if (store.banJson() != null) {
                store.clearBan();
                Log.i(TAG, "在线确认未封禁，已清除本地封禁记录");
            }
        }
        else {
            store.saveBan(banOrNull.toString());
            Log.i(TAG, "封禁状态已写入本地: " + banOrNull.optString("reason", ""));
        }
    }

    private static JSONObject parse(String s) {
        if (s == null || s.isEmpty()) return null;
        try { return new JSONObject(s); }
        catch (Exception e) { return null; }
    }

    private static String safe(String s) { return s == null ? "" : s; }

    private static long parseIso(String iso) {
        if (iso == null || iso.isEmpty()) return 0;
        String[] patterns = {"yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd'T'HH:mm:ssXXX"};
        for (String p : patterns) {
            try {
                SimpleDateFormat f = new SimpleDateFormat(p, Locale.US);
                f.setTimeZone(TimeZone.getTimeZone("UTC"));
                Date d = f.parse(iso);
                if (d != null) return d.getTime();
            }
            catch (Exception ignored) { }
        }
        return 0;
    }

    private static String fmt(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
        return f.format(new Date(ms));
    }

    private static long mins(long ms) { return Math.max(1, ms / 60_000L); }
}