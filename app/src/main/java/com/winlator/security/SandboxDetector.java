package com.winlator.security;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.opengl.GLES20;
import android.os.Build;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 反沙箱 / 模拟器检测。
 *
 * 思路：不靠单条特征下结论（单条容易误伤或容易绕过），而是多信号计分：
 *   强信号（命中即高度可疑）：qemu 管道文件、ro.kernel.qemu=1、goldfish/ranchu 硬件、
 *                            /dev/vboxguest、/proc/cpuinfo 里的 QEMU 字样
 *   弱信号（需要叠加）：Build 字段里含 sdk_gphone / generic / vbox、x86 ABI、
 *                      没有传感器、GL renderer 是 SwiftShader/llvmpipe/Android Emulator
 *
 * 命中 >= 2 个信号才判定为沙箱，避免把装了自定义 ROM 的真机拦掉。
 */
public final class SandboxDetector {
    private static final String TAG = "GPTSEC";

    public static final class Result {
        public final List<String> hits = new ArrayList<>();
        public boolean sandboxed;
        public String summary = "";

        /** 给日志用的一行说明 */
        public String detail() {
            if (hits.isEmpty()) return "真实设备（14 项信号均未命中）";
            StringBuilder sb = new StringBuilder();
            sb.append("命中 ").append(hits.size()).append(" 项信号：").append(String.join("、", hits));
            if (sandboxed) sb.append(" → 判定为沙箱/模拟器环境");
            else sb.append(" → 证据不足，按真机放行");
            return sb.toString();
        }
    }

    private SandboxDetector() {}

    /** 原生层信号位 → 可读名称 */
    private static final String[] NATIVE_BITS = {
            "ro.kernel.qemu=1",
            "ro.hardware=goldfish/ranchu/vbox",
            "/dev/qemu_pipe 存在",
            "/dev/socket/qemud 存在",
            "qemu-props / libc_malloc_debug_qemu.so 存在",
            "ro.build.characteristics 含 emulator",
            "ro.product.* 含 sdk_gphone/vbox86/goldfish",
            "/proc/cpuinfo 含 QEMU",
            "/dev/vboxguest 存在",
            "ro.boot.qemu=1",
    };

    public static Result detect(Context context) {
        Result r = new Result();
        List<String> strong = new ArrayList<>();
        List<String> weak = new ArrayList<>();

        // ---- 原生层信号（/proc /dev / system properties） ----
        int mask = 0;
        try {
            mask = SecurityGate.nativeSandboxSignals();
        }
        catch (Throwable t) {
            Log.w(TAG, "原生环境检测不可用: " + t);
        }
        for (int i = 0; i < NATIVE_BITS.length; i++) {
            if ((mask & (1 << i)) != 0) {
                r.hits.add(NATIVE_BITS[i]);
                // 1,2,4,7,8 位算强信号
                if (i == 0 || i == 1 || i == 3 || i == 7 || i == 8) strong.add(NATIVE_BITS[i]);
                else weak.add(NATIVE_BITS[i]);
            }
        }

        // ---- Build 字段 ----
        String buildBlob = (nz(Build.FINGERPRINT) + " " + nz(Build.MODEL) + " "
                + nz(Build.PRODUCT) + " " + nz(Build.DEVICE) + " "
                + nz(Build.HARDWARE) + " " + nz(Build.MANUFACTURER) + " "
                + nz(Build.BRAND)).toLowerCase(Locale.US);
        for (String marker : new String[]{"goldfish", "ranchu", "vbox", "sdk_gphone",
                "google_sdk", "emulator", "android sdk built for"}) {
            if (buildBlob.contains(marker)) {
                r.hits.add("Build 字段含 " + marker);
                weak.add(marker);
                break;
            }
        }
        if (buildBlob.contains("generic") && buildBlob.contains("x86")) {
            r.hits.add("Build 为 generic x86 组合");
            strong.add("generic+x86");
        }

        // ---- CPU 架构 ----
        for (String abi : Build.SUPPORTED_ABIS) {
            if ("x86".equals(abi) || "x86_64".equals(abi)) {
                r.hits.add("ABI 为 " + abi);
                weak.add(abi);
                break;
            }
        }

        // ---- 传感器数量（模拟器通常为 0） ----
        try {
            SensorManager sm = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
            int n = sm == null ? 0 : sm.getSensorList(Sensor.TYPE_ALL).size();
            if (n == 0) {
                r.hits.add("没有任何传感器");
                weak.add("sensors=0");
            }
        }
        catch (Throwable ignored) { }

        // ---- GPU 渲染器字符串：必须持有 EGL 上下文才能查，后台线程直接调会 SIGSEGV，
        //      这里不查 GL（反虚拟机已经有原生属性/设备节点/CPU 三条强信号，不差这一条） ----

        // ---- 判定：强信号 >=1 且总分 >=2，或弱信号 >=3 ----
        r.sandboxed = (!strong.isEmpty() && r.hits.size() >= 2) || weak.size() >= 3;
        r.summary = r.detail();
        Log.i(TAG, "环境检测: " + r.summary + "（原生 mask=0x" + Integer.toHexString(mask) + "）");
        return r;
    }

    private static String nz(String s) { return s == null ? "" : s; }
}