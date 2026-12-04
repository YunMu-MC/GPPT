package com.winlator.security;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.StatFs;
import android.telephony.TelephonyManager;
import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 反虚拟机 / 沙箱 / 模拟器检测（Java 侧）。
 *
 * 用法：与原生层的 nativeEnvFlags() 合并判断，命中即拒绝进入。
 * 原则：只看"正常真机不可能出现"的强信号，避免误伤（用户是在真机上跑 Wine 容器）。
 *  - 多个弱信号同时出现才算：型号含 SDK/Emulator + 传感器极少 + 电池温度异常等。
 */
public final class AntiVm {
    private static final String TAG = "GPTSEC";

    public static final class Finding {
        public final boolean vm;
        public final boolean hookOrRoot;
        public final List<String> reasons = new ArrayList<>();

        Finding(boolean vm, boolean hookOrRoot) {
            this.vm = vm;
            this.hookOrRoot = hookOrRoot;
        }

        public String summary() {
            return reasons.isEmpty() ? "正常真机环境" : String.join("；", reasons);
        }
    }

    /** 常见的虚拟空间 / 多开 / 模拟器包名（装了不一定是作弊，但配合其它信号一起看） */
    private static final String[] SANDBOX_PKGS = {
            "com.vmos.pro", "com.vmos.lite", "io.va.exposed", "com.lbe.parallel",
            "com.excelliance.multiaccounts", "com.parallel.space.lite",
            "com.genymotion.superuser", "com.bluestacks.home", "com.windroy.compat",
            "com.ldmnq.launcher", "com.bignox.app.store.hd", "com.mumu.launcher",
            "org.sandbox", "com.sandvxp", "com.tiann.hook", "de.robv.android.xposed.installer",
            "org.meowcat.edxposed.manager", "com.topjohnwu.magisk",
    };

    private AntiVm() {}

    public static Finding detect(Context context) {
        List<String> vmReasons = new ArrayList<>();
        List<String> hookReasons = new ArrayList<>();

        // ---- 1. 构建信息 ----
        String model = safe(Build.MODEL).toLowerCase();
        String brand = safe(Build.BRAND).toLowerCase();
        String product = safe(Build.PRODUCT).toLowerCase();
        String hardware = safe(Build.HARDWARE).toLowerCase();
        String fingerprint = safe(Build.FINGERPRINT).toLowerCase();

        String[] emulatorMarks = {"sdk", "emulator", "android sdk", "google_sdk", "vbox",
                "genymotion", "virtualbox", "vmware", "nox", "ldplayer", "mumu", "bluestacks",
                "andy", "memu", "droid4x"};
        for (String m : emulatorMarks) {
            if (model.contains(m) || product.contains(m) || hardware.contains(m)
                    || fingerprint.contains(m) || brand.contains(m)) {
                vmReasons.add("构建信息含模拟器标记（" + m + "）");
                break;
            }
        }
        if ("goldfish".equals(hardware) || "ranchu".equals(hardware)) {
            vmReasons.add("Build.HARDWARE=" + hardware);
        }

        // ---- 2. 架构：x86 设备极少（国产真机都是 arm64），x86 ABI 基本是模拟器 ----
        boolean onlyX86 = true;
        for (String abi : Build.SUPPORTED_ABIS) {
            if (abi.startsWith("arm")) onlyX86 = false;
        }
        if (onlyX86 && Build.SUPPORTED_ABIS.length > 0) {
            vmReasons.add("只有 x86 ABI（" + Build.SUPPORTED_ABIS[0] + "），真机少见");
        }

        // ---- 3. 传感器数量：模拟器通常 0~2 个 ----
        int sensorCount = 0;
        try {
            SensorManager sm = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
            if (sm != null) {
                List<Sensor> sensors = sm.getSensorList(Sensor.TYPE_ALL);
                sensorCount = sensors == null ? 0 : sensors.size();
            }
        }
        catch (Throwable ignored) { }
        if (sensorCount > 0 && sensorCount <= 2) {
            vmReasons.add("传感器仅 " + sensorCount + " 个");
        }

        // ---- 4. 电话 / 电池 / 存储等"真机才有的东西" ----
        try {
            TelephonyManager tm = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
            if (tm != null && tm.getPhoneType() == TelephonyManager.PHONE_TYPE_NONE && sensorCount <= 2) {
                vmReasons.add("无蜂窝电话功能");
            }
        }
        catch (Throwable ignored) { }

        // ---- 5. 关键文件 ----
        String[] vmFiles = {"/dev/qemu_pipe", "/dev/goldfish_pipe", "/system/bin/qemu-props",
                "/system/lib/libc_malloc_debug_qemu.so", "/system/app/Genymotion",
                "/system/bin/ldinit", "/system/bin/nemu"};
        for (String p : vmFiles) {
            if (new File(p).exists()) { vmReasons.add("存在模拟器文件 " + p); break; }
        }

        // ---- 6. 装了虚拟空间/多开/注入管理器（单独不作为拒绝理由，仅记录） ----
        try {
            PackageManager pm = context.getPackageManager();
            for (String pkg : SANDBOX_PKGS) {
                try {
                    pm.getPackageInfo(pkg, 0);
                    hookReasons.add("装有沙箱/注入相关应用 " + pkg);
                    break;
                }
                catch (PackageManager.NameNotFoundException ignored) { }
            }
        }
        catch (Throwable ignored) { }

        // ---- 7. 可调试标记 ----
        if ((context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            hookReasons.add("应用处于可调试状态");
        }

        // ---- 8. /proc 里的 su / magisk 痕迹（真机 root 才可能有） ----
        String[] rootPaths = {"/system/bin/su", "/system/xbin/su", "/sbin/su",
                "/data/local/su", "/data/adb/magisk", "/system/app/Superuser.apk"};
        for (String p : rootPaths) {
            if (new File(p).exists()) { hookReasons.add("存在 Root 文件 " + p); break; }
        }

        // 结论：虚拟机信号 ≥1 个强信号即可；hook/root 只记录（不因此拒绝）
        Finding f = new Finding(!vmReasons.isEmpty(), !hookReasons.isEmpty());
        f.reasons.addAll(vmReasons);
        f.reasons.addAll(hookReasons);
        if (!vmReasons.isEmpty()) {
            Log.w(TAG, "虚拟机/模拟器信号: " + vmReasons);
        }
        return f;
    }

    private static String safe(String s) { return s == null ? "" : s; }
}