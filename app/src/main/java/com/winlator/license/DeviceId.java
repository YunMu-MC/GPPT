package com.winlator.license;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;

import java.security.MessageDigest;
import java.util.Locale;

/**
 * 设备码：稳定、唯一、8~128 位 a-z0-9._:-（文档 §六）。
 *
 * 注意不能用的东西：随机数（每次启动都变）、IP（会变）、用户名（多用户冲突）、MAC（虚拟机会变）。
 * 这里用 ANDROID_ID + 机型 + 应用包名 做 sha256，取前 32 位十六进制。
 * ANDROID_ID 对同一设备 + 同一签名 + 同一用户是稳定的，卸载重装不变。
 */
public final class DeviceId {
    private DeviceId() {}

    public static String get(Context ctx) {
        String id = compute(ctx);
        // 打印一次方便排查：设备码是客服定位问题的第一信息（不是敏感数据）
        if (!logged) {
            logged = true;
            android.util.Log.i("PALicense", "device_id=" + id + " (" + describe(ctx) + ")");
        }
        return id;
    }

    private static boolean logged = false;

    private static String compute(Context ctx) {
        try {
            String androidId = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ANDROID_ID);
            if (androidId == null || androidId.isEmpty()) androidId = "no-android-id";
            String raw = "pa64|" + androidId + "|" + Build.MANUFACTURER + "|" + Build.MODEL
                    + "|" + ctx.getPackageName();
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(raw.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < 16; i++) sb.append(String.format(Locale.US, "%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            // 兜底：宁可退化成一个偏弱但稳定的值，也不要返回空导致登录直接 400
            return "pa64-fallback-" + Integer.toHexString(("" + Build.MODEL).hashCode());
        }
    }

    /** 给后台看的人类可读设备名，例如 "Xiaomi 25098PN5AC · Android 17" */
    public static String describe(Context ctx) {
        return Build.MANUFACTURER + " " + Build.MODEL + " · Android " + Build.VERSION.RELEASE;
    }
}