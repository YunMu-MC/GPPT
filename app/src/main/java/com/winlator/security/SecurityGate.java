package com.winlator.security;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.util.Log;

import com.winlator.license.DeviceId;
import com.winlator.license.Integrity;
import com.winlator.license.LicenseStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * 安全门（SecurityGate）。
 *
 * 拦截（FATAL）：原生模块缺失/自检失败、签名不符、重下后仍与线上清单不符（篡改）、
 *                清单外出现可执行文件（注入）、服务端判定封禁（banned）。
 * 不拦截（WARN）：文件缺失/损坏（自动修复）、没网、非可执行的多余文件、debug 包。
 *
 * 结尾把全部检查项作为 events 回传 /api/v1/app/module/report，
 * 服务端据此打 level/flags，管理员在后台按情况封 IP 或机器码。
 */
public final class SecurityGate {
    private static final String TAG = "GPTSEC";

    public static final int LEVEL_OK = 0;
    public static final int LEVEL_WARN = 1;
    public static final int LEVEL_FATAL = 2;

    public static final class Step {
        public final String name;
        public final int level;
        public final String detail;

        Step(String name, int level, String detail) {
            this.name = name;
            this.level = level;
            this.detail = detail;
        }

        public boolean ok() { return level == LEVEL_OK; }
    }

    public interface Listener {
        void onStep(Step step);
        void onFinish(boolean passed, List<String> failures, List<String> warnings);

        /**
         * 拦截原因是不是「卡密问题」。
         * 卡密问题不该把人锁死在退出按钮上 —— 用户得能进卡密页去输入/续费。
         * 默认返回 false，只有真的走过授权复核的检查页才需要关心它。
         */
        default boolean isLicenseBlocked() { return false; }
    }

    /** 本次检查里卡密是否被判为不合格（供检查页决定跳去卡密页而不是直接退出）。
     *  run() 是静态方法，所以只能存静态；每次 run 开始时重置，不同界面共享同一进程无碍。 */
    private static volatile boolean licenseBlocked = false;
    /** 卡密判定的具体原因，给检查页展示 */
    private static volatile String licensingIssue = null;

    /** 上一次 check 是否因卡密问题被拦截 */
    public static boolean isLicenseBlocked() { return licenseBlocked; }

    /** 上一次卡密判定的原因（没有则为 null） */
    public static String licensingIssue() { return licensingIssue; }

    private static boolean nativeReady = false;

    static {
        try {
            System.loadLibrary("gptsec");
            nativeReady = true;
        }
        catch (Throwable t) {
            Log.w(TAG, "原生安全模块未加载: " + t);
        }
    }

    private static native boolean nativeSignatureAllowed(String fp);
    private static native boolean nativeSelfCheck();
    private static native int nativeEnvFlags();
    private static native String nativeEnvReport();

    /** 反沙箱信号位（见 SandboxDetector.NATIVE_BITS） */
    static native int nativeSandboxSignals();

    private SecurityGate() {}

    public static void run(final Context context, final Listener listener) {
        new Thread(() -> {
            final List<String> fatals = new ArrayList<>();
            final List<String> warnings = new ArrayList<>();
            final List<String> events = new ArrayList<>();
            licenseBlocked = false;
            licensingIssue = null;

            if (nativeReady) {
                post(listener, events, new Step("加载原生安全模块", LEVEL_OK, "libgptsec.so 已加载"));
            }
            else {
                post(listener, events, new Step("加载原生安全模块", LEVEL_FATAL, "libgptsec.so 缺失或被替换"));
                fatals.add("原生模块缺失");
            }

            boolean selfOk = nativeReady && nativeSelfCheck();
            post(listener, events, new Step("原生常量自检", selfOk ? LEVEL_OK : LEVEL_FATAL,
                    selfOk ? "加密常量解密一致" : "常量区被改动（校验逻辑已被改）"));
            if (!selfOk) fatals.add("原生常量自检失败");

            // 2.5 运行环境：虚拟机 / 模拟器 / 沙箱 → 拒绝进入（命中即详细取证并上报）
            int envFlags = nativeReady ? nativeEnvFlags() : 0;
            String nativeEnv = nativeReady ? nativeEnvReport() : "原生取证不可用";
            AntiVm.Finding vmFinding = AntiVm.detect(context);
            SandboxDetector.Result sd = SandboxDetector.detect(context);
            boolean isVm = (envFlags & 1) != 0 || vmFinding.vm || sd.sandboxed;
            boolean isDebugged = (envFlags & 2) != 0;
            boolean isHooked = (envFlags & 4) != 0;
            boolean isRoot = (envFlags & 8) != 0;

            String deviceLine = Build.MANUFACTURER + " " + Build.MODEL
                    + " · Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")"
                    + " · " + Build.SUPPORTED_ABIS[0]
                    + " · 指纹 " + shortFp(Build.FINGERPRINT);

            String vmDetail;
            if (isVm) {
                StringBuilder sb = new StringBuilder();
                sb.append("判定：虚拟机/模拟器/沙箱环境，拒绝运行");
                sb.append("\n命中信号 ").append(sd.hits.size()).append(" 项：")
                  .append(sd.hits.isEmpty() ? "（原生位掩码命中）" : String.join("、", sd.hits));
                if (vmFinding.vm) sb.append("\n启发式：").append(vmFinding.summary());
                sb.append("\n原生取证：").append(nativeEnv);
                sb.append("\n原生标志位：0x").append(Integer.toHexString(envFlags))
                  .append("（1=虚拟机 2=调试器 4=注入 8=Root）");
                sb.append("\n设备：").append(deviceLine);
                vmDetail = sb.toString();
            } else {
                vmDetail = "真实设备 · 14 项信号均未命中 · " + deviceLine
                        + "\n原生取证：" + nativeEnv;
            }
            post(listener, events, new Step("运行环境检查（反虚拟机/沙箱）",
                    isVm ? LEVEL_FATAL : LEVEL_OK, vmDetail));
            if (isVm) fatals.add("运行在虚拟机/模拟器/沙箱中（" + sd.hits.size() + " 项信号命中）");

            // 供上报使用：环境取证（服务端据此把 sandbox 记为 critical）
            JSONObject envReport = new JSONObject();
            try {
                envReport.put("sandbox", isVm);
                envReport.put("debugger", isDebugged);
                envReport.put("hook", isHooked);
                envReport.put("root", isRoot);
                envReport.put("native_flags", envFlags);
                JSONArray sigs = new JSONArray();
                for (String h : sd.hits) sigs.put(h);
                for (String h : vmFinding.reasons) sigs.put(h);
                envReport.put("signals", sigs);
                envReport.put("native", nativeEnv);
                envReport.put("device", deviceLine);
                if (isVm) envReport.put("detail", vmDetail);
            }
            catch (Exception ignored) { }

            String hookWhy = isDebugged ? "检测到调试器（TracerPid≠0 / ptrace 附加）"
                    : isHooked ? "检测到注入框架（Frida / Xposed / Substrate）"
                    : isRoot ? "检测到 Root 环境（su / Magisk）"
                    : null;
            post(listener, events, new Step("调试与注入检查",
                    hookWhy == null ? LEVEL_OK : LEVEL_FATAL,
                    hookWhy == null ? "无调试器、无注入框架、无 Root 痕迹 · " + nativeEnv
                            : hookWhy + " · " + nativeEnv));
            if (hookWhy != null) fatals.add(hookWhy);

            long t0 = System.currentTimeMillis();
            String fp = signatureSha256(context);
            boolean fpOk = fp != null && nativeReady && nativeSignatureAllowed(fp);
            post(listener, events, new Step("安装包签名校验", fpOk ? LEVEL_OK : LEVEL_FATAL,
                    fp == null ? "读不到签名"
                            : ("SHA-256 " + shortFp(fp) + (fpOk ? " · 与内置基准一致" : " · 不在许可列表（重打包）")
                                    + " · " + (System.currentTimeMillis() - t0) + " ms")));
            if (!fpOk) fatals.add("签名不符（疑似重打包）");

            boolean notDebuggable = (context.getApplicationInfo().flags
                    & ApplicationInfo.FLAG_DEBUGGABLE) == 0;
            post(listener, events, new Step("调试标记检查", notDebuggable ? LEVEL_OK : LEVEL_WARN,
                    notDebuggable ? "release 包（不可调试）" : "debug 包（开发期允许，正式包会拦截）"));

            // 授权与封禁：本地即可判（离线也生效），联网后再刷新
            for (com.winlator.license.AccessGuard.Item item
                    : com.winlator.license.AccessGuard.localChecks(context)) {
                int lv = item.level == 2 ? LEVEL_FATAL : item.level == 1 ? LEVEL_WARN : LEVEL_OK;
                post(listener, events, new Step(item.name, lv, item.detail));
                if (lv == LEVEL_FATAL) fatals.add(item.name + "：" + item.detail);
                else if (lv == LEVEL_WARN) warnings.add(item.name);
            }

            // 虚拟机环境：不做完整性/在线核验（真机才有意义，也避免在沙箱里触发 171MB 修复）
            long t1 = System.currentTimeMillis();
            // 本地校验只看「有没有被换掉」：内容不符 / 清单外可执行文件。
            // 文件缺失不算篡改，不进 localBad（那是安装/更新的事）。
            Integrity.Result inv = isVm ? null : awaitIntegrity(context);
            int localBad = inv == null ? -1 : (inv.damaged.size() + inv.extra.size());
            if (isVm) {
                post(listener, events, new Step("本地完整性（离线）", LEVEL_WARN,
                        "虚拟机环境 → 跳过（只上报环境取证，不下载修复）"));
            }
            else if (inv == null) {
                post(listener, events, new Step("本地完整性（离线）", LEVEL_WARN, "校验超时，跳过"));
                warnings.add("本地校验超时");
            }
            else if (localBad == 0) {
                post(listener, events, new Step("本地完整性（离线）", LEVEL_OK,
                        inv.total + " 个文件逐个 sha256 比对，没有被替换 · "
                                + (System.currentTimeMillis() - t1) + " ms"
                                + (inv.extra.isEmpty() ? "" : " · 清单外 " + inv.extra.size())
                                + (inv.absent.isEmpty() ? "" : " · 未安装 " + inv.absent.size())));
            }
            else {
                post(listener, events, new Step("本地完整性（离线）", LEVEL_WARN,
                        inv.total + " 个文件中 " + localBad + " 个被替换（损坏 " + inv.damaged.size()
                                + " / 清单外 " + inv.extra.size() + "）→ 交给在线核验修复"));
                warnings.add("本地 " + localBad + " 个文件被替换");
            }

            String verifyResult = "unknown";
            int intactN = 0, missingN = 0, modifiedN = 0, extraN = 0;
            JSONArray badFiles = null, extraFiles = null;
            boolean reportable = isVm;   // 虚拟机：没有在线核验也要把环境取证报上去

            if (!isVm && inv != null && inv.inventory.length() > 0) {
                OnlineVerify.Result ov = OnlineVerify.verify(context, inv.inventory,
                        inv.moduleVersion, DeviceId.get(context));
                if (!ov.reachable) {
                    post(listener, events, new Step("在线核验（服务器比对)", LEVEL_WARN,
                            "连不上服务器：" + ov.error + " → 本次只做离线校验"));
                    warnings.add("离线：无法在线核验");
                }
                else {
                    reportable = true;
                    verifyResult = ov.result;
                    // 用服务器时间做时间锚点（下次启动据此判断系统时间有没有被回拨）
                    com.winlator.license.AccessGuard.anchorClock(context, ov.serverTime);
                    intactN = ov.intact; missingN = ov.missing;
                    modifiedN = ov.modified; extraN = ov.extra;
                    if (ov.intact()) {
                        Integrity.adoptServerShas(context, inv.inventory);
                        post(listener, events, new Step("在线核验（服务器比对)", LEVEL_OK,
                                ov.summary() + " · " + ov.evidence()));
                    }
                    else if (!"tampered".equals(ov.result)) {
                        // incomplete：只是本地没装全（比如引擎组件还没下），不是被改过。
                        // 不当篡改、不下载修复 —— 交给引擎模块/资源同步按需补齐。
                        post(listener, events, new Step("在线核验（服务器比对)", LEVEL_WARN,
                                ov.summary() + " · 有文件未安装，不算篡改（由更新流程补齐）"));
                        warnings.add("在线：有 " + ov.missing + " 个文件未安装");
                        verifyResult = "incomplete";
                        // 只有客户端明确带了本机实际 sha 的文件才算进基准，避免把未判定的当已确认
                        JSONArray ok = new JSONArray();
                        for (int i = 0; i < inv.inventory.length(); i++) {
                            JSONObject e = inv.inventory.optJSONObject(i);
                            if (e != null) ok.put(e);
                        }
                        Integrity.adoptServerShas(context, ok);
                    }
                    else {
                        // 真篡改：不修复，直接拦。
                        // 悄悄把文件复原等于替改文件的人擦痕迹，用户根本不知道发生过什么；
                        // 这里必须说清楚是哪几个文件，然后停住。
                        int n = ov.badFiles == null ? 0 : ov.badFiles.length();
                        StringBuilder names = new StringBuilder();
                        for (int i = 0; i < n && i < 5; i++) {
                            JSONObject f = ov.badFiles.optJSONObject(i);
                            if (f == null) continue;
                            if (names.length() > 0) names.append("、");
                            names.append(f.optString("path", "?"));
                        }
                        if (n > 5) names.append(" 等 ").append(n).append(" 个");
                        post(listener, events, new Step("在线核验（服务器比对)", LEVEL_FATAL,
                                ov.summary() + " → 内容与线上清单不符 " + n + " 个："
                                        + names + " · 判定篡改，不修复、禁止进入"));
                        fatals.add("检测到篡改：" + n + " 个文件内容与线上清单不符");
                        verifyResult = "tampered";
                        badFiles = ov.badFiles;
                    }
                }
            }
            else {
                post(listener, events, new Step("在线核验（服务器比对)", LEVEL_WARN, "本地无清单，跳过"));
            }

            boolean licenseOk;
            String licenseDetail;
            try {
                LicenseStore store = new LicenseStore(context);
                licenseOk = true;
                licenseDetail = store.hasValidToken() ? "本地授权数据可读（已登录）" : "本地授权数据可读（未登录）";
            }
            catch (Throwable t) {
                licenseOk = false;
                licenseDetail = "授权模块异常：" + t;
            }
            post(listener, events, new Step("授权模块自检", licenseOk ? LEVEL_OK : LEVEL_WARN, licenseDetail));
            if (!licenseOk) warnings.add("授权模块异常");

            if (reportable) {
                LogReporter.Result rep = LogReporter.report(context, verifyResult,
                        inv == null ? 0 : inv.moduleVersion,
                        intactN, missingN, modifiedN, extraN,
                        badFiles, extraFiles, events,
                        fatals.isEmpty() ? null : String.join("；", fatals), envReport);
                if (rep.blocked) {
                    String untilText = rep.permanent ? "永久"
                            : (rep.banUntil.isEmpty() ? "未知" : rep.banUntil + "（剩 " + rep.daysLeft + " 天）");
                    post(listener, events, new Step("账号/机器状态", LEVEL_FATAL,
                            "已被封禁（" + ("ip".equals(rep.banScope) ? "IP" : "机器码") + "）："
                                    + rep.banReason + " · 到期 " + untilText
                                    + (rep.caseNo.isEmpty() ? "" : " · 案号 " + rep.caseNo)));
                    fatals.add("设备已被封禁：" + rep.banReason);
                    // 写进本地：拔网线也照样拦
                    try {
                        org.json.JSONObject ban = new org.json.JSONObject();
                        ban.put("scope", rep.banScope);
                        ban.put("reason", rep.banReason);
                        ban.put("case_no", rep.caseNo);
                        ban.put("until", rep.banUntil);
                        ban.put("permanent", rep.permanent);
                        com.winlator.license.AccessGuard.applyBanState(context, ban);
                    }
                    catch (Exception ignored) { }
                }
                else if (!rep.ok) {
                    String tail = rep.queued ? "已存本地，下次启动补发"
                            : (rep.httpCode >= 500 ? "服务端后台异常，本次跳过（不影响使用）"
                            : "服务端拒绝，本次跳过");
                    post(listener, events, new Step("校验日志上报", LEVEL_WARN,
                            rep.summary() + " · " + tail));
                }
                else {
                    post(listener, events, new Step("校验日志上报", LEVEL_OK, rep.summary()));
                    com.winlator.license.AccessGuard.anchorClock(context, rep.serverTimeIso);
                    // 服务端明确没封 → 清本地封禁记录（离线时的那条到这里才解）
                    com.winlator.license.AccessGuard.applyBanState(context, null);
                }
            }

            // 在线复核授权：卡密是否被注销 / 封停 / 过期，以服务器为准
            try {
                long t3 = System.currentTimeMillis();
                com.winlator.license.LicenseGuard.Result lg =
                        com.winlator.license.LicenseGuard.evaluate(context);
                // 卡密状态分级（用户要求：到期 / 无卡密都不能启动游戏）：
                //   ALLOW                       → 正常放行
                //   OFFLINE_ALLOW               → 放行但有提示（网络不稳时的宽限）
                //   NEED_LOGIN / NEED_ACTIVATE  → 拦截，但转到卡密页让用户登录/输卡密
                //   DENIED（含 expired/banned…）→ 拦截，同样转到卡密页续费/换卡
                // 关键：这些用户必须能进卡密页，否则「拦住」就变成「彻底进不来」。
                com.winlator.license.LicenseGuard.State st = lg.state;
                boolean pass = lg.allowed();
                int lv = st == com.winlator.license.LicenseGuard.State.ALLOW ? LEVEL_OK : LEVEL_WARN;
                if (!pass) {
                    lv = LEVEL_FATAL;
                    licenseBlocked = true;
                    licensingIssue = lg.message;
                }
                post(listener, events, new Step("在线授权复核", lv,
                        lg.message + " · " + (System.currentTimeMillis() - t3) + " ms"));
                if (!pass) fatals.add("授权状态：" + lg.message);
                else if (lv == LEVEL_WARN) warnings.add("授权状态：" + lg.message);
                // 服务器说卡密无效/不存在/过期 → 清掉本地缓存，别让界面继续显示"生效中"
                if (st == com.winlator.license.LicenseGuard.State.DENIED) {
                    new LicenseStore(context).clearLicense();
                    Log.i(TAG, "在线复核判定卡密无效，已清除本地卡密缓存");
                }
            }
            catch (Throwable t) {
                post(listener, events, new Step("在线授权复核", LEVEL_WARN, "复核异常，按离线结果放行：" + t));
                warnings.add("在线授权复核异常");
            }

            Log.i(TAG, "结论: 拦截=" + fatals.size() + " 提示=" + warnings.size());
            postFinish(listener, fatals.isEmpty(), fatals, warnings);
        }, "security-gate").start();
    }

    private static Integrity.Result awaitIntegrity(Context context) {
        final Object lock = new Object();
        final Integrity.Result[] holder = {null};
        final boolean[] done = {false};
        Integrity.check(context, (r, err) -> {
            holder[0] = r;
            synchronized (lock) { done[0] = true; lock.notifyAll(); }
        });
        synchronized (lock) {
            try { if (!done[0]) lock.wait(60000); }
            catch (InterruptedException ignored) { }
        }
        return holder[0];
    }

    private static void post(Listener l, List<String> events, Step s) {
        Log.i(TAG, "[" + (s.level == LEVEL_OK ? "OK" : s.level == LEVEL_WARN ? "WARN" : "FAIL")
                + "] " + s.name + " — " + s.detail);
        if (events != null) events.add(s.name + " · " + s.detail);
        if (l != null) {
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> l.onStep(s));
        }
    }

    private static void postFinish(Listener l, boolean passed, List<String> f, List<String> w) {
        if (l != null) {
            new android.os.Handler(android.os.Looper.getMainLooper())
                    .post(() -> l.onFinish(passed, f, w));
        }
    }

    public static String signatureSha256(Context context) {
        try {
            PackageManager pm = context.getPackageManager();
            PackageInfo pi;
            if (Build.VERSION.SDK_INT >= 28) {
                pi = pm.getPackageInfo(context.getPackageName(),
                        PackageManager.GET_SIGNING_CERTIFICATES);
                if (pi.signingInfo == null) return null;
                Signature[] sigs = pi.signingInfo.getApkContentsSigners();
                if (sigs == null || sigs.length == 0) return null;
                return sha256(sigs[0].toByteArray());
            }
            pi = pm.getPackageInfo(context.getPackageName(), PackageManager.GET_SIGNATURES);
            if (pi.signatures == null || pi.signatures.length == 0) return null;
            return sha256(pi.signatures[0].toByteArray());
        }
        catch (Exception e) {
            Log.w(TAG, "读签名失败: " + e);
            return null;
        }
    }

    private static String sha256(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest(data);
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static String shortFp(String fp) {
        return fp.length() > 16 ? fp.substring(0, 8) + "…" + fp.substring(fp.length() - 8) : fp;
    }
}