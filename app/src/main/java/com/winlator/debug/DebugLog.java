package com.winlator.debug;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import com.winlator.core.NetworkHelper;
import com.winlator.license.DeviceId;
import com.winlator.security.AntiVm;
import com.winlator.security.SandboxDetector;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * DEBUG 模式的日志采集器（开关打开才工作，关着时所有方法立即返回，零开销）。
 *
 * 采两路：
 *   1) 本进程 logcat（--pid 自己，Android 7+ 只允许读本 uid 的日志，不越权）；
 *      抓不到就记一条降级说明，不影响其它功能。
 *   2) 应用自己的打点 DebugLog.i/w/e(...)：主流程、更新、授权、解包、游戏启动。
 *   3) 游戏进程输出由 ProcessHelper 的回调转进来（见 XServerDisplayActivity）。
 *
 * 写盘策略：所有写入走单线程 + 有界队列，队列满就丢弃并计数，绝不阻塞 UI 或游戏主线程。
 * 文件滚动：单文件超过 8 MB 就轮转成 .old（只留一代），总量上限 16 MB。
 */
public final class DebugLog {

    /** SharedPreferences 里的开关键，SettingsFragment 与启动流程共用。 */
    public static final String PREF_ENABLED = "debug_mode";

    private static final String TAG = "GPTDebug";
    private static final String DIR_NAME = "debug";
    private static final String FILE_NAME = "gpt-debug.log";
    private static final String ROTATED_NAME = "gpt-debug.old.log";

    private static final long MAX_FILE_BYTES = 8L * 1024 * 1024;
    private static final int QUEUE_CAPACITY = 8192;

    private static final AtomicBoolean enabled = new AtomicBoolean(false);
    private static final AtomicBoolean started = new AtomicBoolean(false);
    private static final AtomicLong dropped = new AtomicLong(0);

    private static final ArrayBlockingQueue<String> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);

    private static volatile Context appContext;
    private static volatile Thread writerThread;
    private static volatile Thread logcatThread;
    private static volatile Process logcatProcess;

    private static final SimpleDateFormat LINE_FMT = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);
    private static final SimpleDateFormat ISO_FMT = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US);

    private DebugLog() {}

    // ---------------------------------------------------------------- 开关

    public static boolean isEnabled(Context ctx) {
        if (ctx == null) return false;
        return pref(ctx).getBoolean(PREF_ENABLED, false);
    }

    /** 只改开关值，不动采集状态（给设置页在用户点确认时用）。 */
    public static void persistEnabled(Context ctx, boolean on) {
        if (ctx == null) return;
        pref(ctx).edit().putBoolean(PREF_ENABLED, on).apply();
    }

    /** 改开关并立即启停采集。 */
    public static void setEnabled(Context ctx, boolean on) {
        if (ctx == null) return;
        persistEnabled(ctx, on);
        if (on) start(ctx);
        else stop();
    }

    /** 启动时调用：读开关，开着就拉起采集并把头信息写进新一段日志。 */
    public static void init(Context ctx) {
        if (ctx == null) return;
        appContext = ctx.getApplicationContext();
        if (isEnabled(appContext)) start(appContext);
    }

    // ---------------------------------------------------------------- 打点

    public static void i(String tag, String msg) {
        write(tag, 'I', msg);
    }

    public static void w(String tag, String msg) {
        write(tag, 'W', msg);
    }

    public static void e(String tag, String msg) {
        write(tag, 'E', msg);
    }

    public static void e(String tag, String msg, Throwable t) {
        StringBuilder sb = new StringBuilder(msg == null ? "" : msg);
        if (t != null) {
            sb.append(" | ").append(t.getClass().getName());
            if (t.getMessage() != null) sb.append(": ").append(t.getMessage());
            StackTraceElement[] st = t.getStackTrace();
            int n = Math.min(st.length, 8);
            for (int k = 0; k < n; k++) sb.append("\n    at ").append(st[k]);
        }
        write(tag, 'E', sb.toString());
    }

    /**
     * 原样写入一行（游戏进程输出走这里）。
     * 不再加级别前缀，避免把 wine 的多行输出搅乱。
     */
    public static void raw(String source, String line) {
        if (!enabled.get() || line == null) return;
        String clean = line.length() > 2000 ? line.substring(0, 2000) + "…(截断)" : line;
        enqueue("[" + timeNow() + "] [" + source + "] " + clean);
    }

    private static void write(String tag, char level, String msg) {
        if (!enabled.get() || msg == null) return;
        String t = tag == null ? TAG : tag;
        String clean = msg.length() > 2000 ? msg.substring(0, 2000) + "…(截断)" : msg;
        enqueue("[" + timeNow() + "] " + level + "/" + t + ": " + clean);
    }

    /**
     * 已知的系统级刷屏噪音，直接丢弃。
     *
     * `InputTransport: channel '...' ~ receive message failed, errno=11` 是
     * Android 输入通道在空轮询时的固定输出：errno=11 就是 EAGAIN（暂无数据），
     * 属于正常现象，但系统会为同一个 channel 每秒打几十行。
     *
     * 实测一份 1375 行的日志里 1266 行（92%）是它，直接后果有两个：
     *   1) 触发系统 LOGLIMIT，把游戏退出瞬间的真实日志丢弃（实测 dropped 193 行）；
     *   2) 上传时体积几乎全是噪音，真正的错误被埋在中间。
     */
    private static boolean isNoise(String line) {
        return line.contains("InputTransport: channel ")
                && line.contains("receive message failed");
    }

    /** 连续相同内容折叠：超过这个条数后只计不写 */
    private static final int FOLD_AFTER = 3;

    private static String foldKey;
    private static int foldCount;
    private static long foldedTotal;

    /** 去掉时间戳 / 线程号 / 递增序号，让「同一件事」能比出相等 */
    private static String foldKeyOf(String line) {
        String s = line;
        // [logcat] 12-05 21:57:21.234  4842  4842 E Tag: msg  →  E Tag: msg
        int idx = s.indexOf("] ");
        if (idx > 0 && idx < 12) s = s.substring(idx + 2);
        s = s.replaceAll("\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}", "");
        s = s.replaceAll("\\s+\\d+\\s+\\d+\\s+", " ");
        s = s.replaceAll("seq = \\d+", "seq = N");
        s = s.replaceAll("\\bid=\\d+\\b", "id=N");
        return s.trim();
    }

    private static void enqueue(String line) {
        if (line == null) return;
        if (isNoise(line)) return;

        String key = foldKeyOf(line);
        synchronized (DebugLog.class) {
            if (key.equals(foldKey)) {
                foldCount++;
                if (foldCount > FOLD_AFTER) {
                    foldedTotal++;
                    return;
                }
            }
            else {
                if (foldCount > FOLD_AFTER) {
                    foldedTotal += foldCount - FOLD_AFTER;
                }
                foldKey = key;
                foldCount = 0;
            }
        }
        if (!queue.offer(line)) {
            dropped.incrementAndGet();
        }
    }

    /** 折叠掉了多少行，写进上传元数据，免得看日志的人以为记录不全 */
    public static long foldedLines() {
        synchronized (DebugLog.class) {
            return foldedTotal;
        }
    }

    // ---------------------------------------------------------------- 启停

    private static synchronized void start(Context ctx) {
        Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        appContext = app;
        enabled.set(true);
        // 已经在采且写线程还活着就不重复拉起；写线程意外死掉时重建。
        if (started.get()) {
            Thread w = writerThread;
            if (w != null && w.isAlive()) return;
        }
        started.set(true);

        installCrashHandler(app);
        startWriter(app);
        startLogcat();
    }

    private static synchronized void stop() {
        if (!started.getAndSet(false)) { enabled.set(false); return; }
        enabled.set(false);

        Thread w = writerThread;
        if (w != null) {
            try { w.join(2000); } catch (InterruptedException ignored) { }
        }
        writerThread = null;

        // writer 退出后再落关闭标记：此时没有别的线程在写同一个文件，
        // 不会有交错；队列路径在关闭后已不可靠，所以这里直接同步写。
        Context ctx = appContext;
        if (ctx != null) {
            try {
                File dir = new File(ctx.getFilesDir(), DIR_NAME);
                if (dir.isDirectory()) {
                    appendBlock(new File(dir, FILE_NAME),
                            "[" + timeNow() + "] I/" + TAG + ": ===== 采集已关闭 =====");
                }
            }
            catch (Throwable ignored) { }
        }

        Process p = logcatProcess;
        logcatProcess = null;
        if (p != null) {
            try { p.destroy(); } catch (Throwable ignored) { }
        }
        Thread lt = logcatThread;
        logcatThread = null;
        if (lt != null) {
            try { lt.interrupt(); } catch (Throwable ignored) { }
        }
    }

    public static void shutdown() {
        stop();
    }

    // ---------------------------------------------------------------- 写盘

    private static void startWriter(final Context ctx) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                final File dir = new File(ctx.getFilesDir(), DIR_NAME);
                if (!dir.isDirectory() && !dir.mkdirs()) {
                    android.util.Log.w(TAG, "无法创建日志目录: " + dir);
                    return;
                }
                final File file = new File(dir, FILE_NAME);
                appendBlock(file, sessionHeader(ctx));

                OutputStream out = null;
                File openedFor = null;
                long fileBytes = file.length();
                long lastDropReport = 0;
                int sinceFlush = 0;
                while (true) {
                    try {
                        String line = queue.poll(50, TimeUnit.MILLISECONDS);
                        if (line == null) {
                            if (!enabled.get()) break;
                            // 空闲时把缓冲区刷盘：既保证「刚发生的事」能立刻被读到，
                            // 又不必为每行都付一次 flush 的系统调用。
                            if (out != null && sinceFlush > 0) {
                                try { out.flush(); } catch (IOException ignored) { }
                                sinceFlush = 0;
                            }
                            long d = dropped.get();
                            if (d > 0 && System.currentTimeMillis() - lastDropReport > 5000) {
                                lastDropReport = System.currentTimeMillis();
                                queue.offer("[" + timeNow() + "] W/" + TAG + ": 队列拥塞，已丢弃 " + d + " 行");
                            }
                            continue;
                        }

                        // 用累加计数而不是每次 file.length()：游戏日志峰值上千行/秒，
                        // 每行一次 stat 是白白多出来的系统调用。
                        byte[] data = line.getBytes("UTF-8");
                        if (fileBytes + data.length + 1L > MAX_FILE_BYTES) {
                            if (out != null) { try { out.close(); } catch (IOException ignored) { } out = null; openedFor = null; }
                            rotate(dir);
                            fileBytes = 0;
                        }

                        if (out == null || openedFor != file) {
                            out = new FileOutputStream(file, true);
                            openedFor = file;
                        }
                        out.write(data);
                        out.write('\n');
                        fileBytes += data.length + 1L;
                        if (++sinceFlush >= 20) {
                            out.flush();
                            sinceFlush = 0;
                        }
                    }
                    catch (InterruptedException ie) {
                        if (!enabled.get()) break;
                    }
                    catch (Throwable th) {
                        android.util.Log.w(TAG, "写日志失败: " + th);
                        try { Thread.sleep(500); } catch (InterruptedException ignored) { }
                    }
                }
                if (out != null) { try { out.close(); } catch (IOException ignored) { } }
            }
        }, "gpt-debug-writer");
        t.setDaemon(true);
        writerThread = t;
        t.start();
    }

    private static void appendBlock(File file, String block) {
        if (block == null || block.isEmpty()) return;
        try (FileOutputStream fos = new FileOutputStream(file, true)) {
            fos.write(block.getBytes("UTF-8"));
            fos.write('\n');
            fos.flush();
        }
        catch (Throwable th) {
            android.util.Log.w(TAG, "写日志头失败: " + th);
        }
    }

    private static void rotate(File dir) {
        File cur = new File(dir, FILE_NAME);
        File old = new File(dir, ROTATED_NAME);
        if (old.isFile()) old.delete();
        if (cur.isFile()) cur.renameTo(old);
    }

    // ---------------------------------------------------------------- logcat

    private static void startLogcat() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                BufferedReader reader = null;
                try {
                    String[] cmd = {"logcat", "-v", "threadtime", "--pid=" + android.os.Process.myPid()};
                    Process p = Runtime.getRuntime().exec(cmd);
                    logcatProcess = p;
                    reader = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
                    String line;
                    while (enabled.get() && (line = reader.readLine()) != null) {
                        if (line.isEmpty()) continue;
                        // logcat 行自带时间戳，这里只加来源标记，避免双重时间戳占宽度
                        enqueue("[logcat] " + line);
                    }
                }
                catch (Throwable th) {
                    // Android 高版本收紧后可能拿不到；降级成只记自有打点，不影响主流程
                    enqueue("[" + timeNow() + "] W/" + TAG + ": logcat 不可用（" + th.getClass().getSimpleName() + "），仅记录应用打点");
                }
                finally {
                    try { if (reader != null) reader.close(); } catch (Throwable ignored) { }
                    logcatProcess = null;
                }
            }
        }, "gpt-debug-logcat");
        t.setDaemon(true);
        logcatThread = t;
        t.start();
    }

    // ---------------------------------------------------------------- 崩溃

    private static void installCrashHandler(final Context ctx) {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable ex) {
                try {
                    String head = "[" + timeNow() + "] E/" + TAG + ": ===== 未捕获异常 thread="
                            + thread.getName() + " =====";
                    StringBuilder sb = new StringBuilder(head).append('\n');
                    sb.append(ex.getClass().getName()).append(": ").append(ex.getMessage()).append('\n');
                    StackTraceElement[] st = ex.getStackTrace();
                    int n = Math.min(st.length, 40);
                    for (int i = 0; i < n; i++) sb.append("    at ").append(st[i]).append('\n');
                    Throwable cause = ex.getCause();
                    if (cause != null) {
                        sb.append("Caused by: ").append(cause.getClass().getName())
                          .append(": ").append(cause.getMessage()).append('\n');
                        StackTraceElement[] cs = cause.getStackTrace();
                        int m = Math.min(cs.length, 20);
                        for (int i = 0; i < m; i++) sb.append("    at ").append(cs[i]).append('\n');
                    }
                    // 崩溃时队列可能来不及落盘，直接同步写
                    appendBlock(new File(new File(ctx.getFilesDir(), DIR_NAME), FILE_NAME), sb.toString());
                }
                catch (Throwable ignored) { }
                if (previous != null) previous.uncaughtException(thread, ex);
            }
        });
    }

    // ---------------------------------------------------------------- 头部

    /**
     * 每段采集的头部：机器码、网络、系统与硬件信息。
     * 服务端靠这几行定位设备，所以字段名保持稳定，别随手改。
     */
    public static String sessionHeader(Context ctx) {
        StringBuilder sb = new StringBuilder(2048);
        sb.append("================ GPPT DEBUG SESSION ================\n");
        sb.append("begin_at   : ").append(isoNow()).append('\n');
        sb.append("device_id  : ").append(safe(() -> DeviceId.get(ctx))).append('\n');
        sb.append("device_name: ").append(safe(() -> DeviceId.describe(ctx))).append('\n');

        // 网络：局域网 IP 现在能取；外网 IP 由服务端按来源地址判定，客户端侧留位
        String lanIp = "unknown";
        try {
            NetworkHelper nh = new NetworkHelper(ctx);
            String v4 = nh.getIPv4Address();
            if (v4 != null && !v4.isEmpty()) lanIp = v4;
        }
        catch (Throwable ignored) { }
        sb.append("lan_ip     : ").append(lanIp).append('\n');
        sb.append("public_ip  : (服务端按请求来源判定)\n");

        String vName = "unknown";
        long vCode = 0;
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            vName = pi.versionName == null ? "unknown" : pi.versionName;
            // 用 versionCode 而不是 getLongVersionCode()：后者 API 28 才加，
            // 本包 minSdk 26，Android 8/9 上调用会 NoSuchMethodError。
            vCode = pi.versionCode;
        }
        catch (Throwable ignored) { }
        sb.append("app        : ").append(ctx.getPackageName()).append(' ').append(vName)
          .append(" (").append(vCode).append(")\n");

        sb.append("---- system ----\n");
        sb.append("os         : Android ").append(Build.VERSION.RELEASE)
          .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("patch      : ").append(Build.VERSION.SECURITY_PATCH).append('\n');
        sb.append("incremental: ").append(Build.VERSION.INCREMENTAL).append('\n');
        sb.append("manufacture: ").append(Build.MANUFACTURER).append('\n');
        sb.append("brand/model: ").append(Build.BRAND).append(" / ").append(Build.MODEL).append('\n');
        sb.append("device/prod: ").append(Build.DEVICE).append(" / ").append(Build.PRODUCT).append('\n');
        sb.append("board/hw   : ").append(Build.BOARD).append(" / ").append(Build.HARDWARE).append('\n');
        sb.append("abi        : ").append(join(Build.SUPPORTED_ABIS)).append('\n');
        sb.append("abis32/64  : ").append(join(Build.SUPPORTED_32_BIT_ABIS))
          .append(" | ").append(join(Build.SUPPORTED_64_BIT_ABIS)).append('\n');
        sb.append("fingerprint: ").append(Build.FINGERPRINT).append('\n');
        sb.append("display    : ").append(Build.DISPLAY).append('\n');
        sb.append("bootloader : ").append(Build.BOOTLOADER).append('\n');
        sb.append("cpu_cores  : ").append(Runtime.getRuntime().availableProcessors()).append('\n');

        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            sb.append("mem_total  : ").append(mi.totalMem / (1024L * 1024L)).append(" MB\n");
            sb.append("mem_avail  : ").append(mi.availMem / (1024L * 1024L)).append(" MB\n");
            sb.append("low_memory : ").append(mi.lowMemory).append('\n');
        }
        catch (Throwable ignored) { }

        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            DisplayMetrics dm = new DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(dm);
            sb.append("screen     : ").append(dm.widthPixels).append('x').append(dm.heightPixels)
              .append(" @").append(dm.densityDpi).append("dpi\n");
        }
        catch (Throwable ignored) { }

        sb.append("locale/tz  : ").append(Locale.getDefault().toString())
          .append(" / ").append(TimeZone.getDefault().getID()).append('\n');

        try {
            sb.append("avm/emul   : ").append(AntiVm.detect(ctx).summary()).append('\n');
        }
        catch (Throwable ignored) { }
        try {
            sb.append("sandbox    : ").append(SandboxDetector.detect(ctx).detail()).append('\n');
        }
        catch (Throwable ignored) { }

        sb.append("================ END HEADER ================");
        return sb.toString();
    }

    // ---------------------------------------------------------------- 读取

    public static File logFile(Context ctx) {
        return new File(new File(ctx.getFilesDir(), DIR_NAME), FILE_NAME);
    }

    public static File rotatedFile(Context ctx) {
        return new File(new File(ctx.getFilesDir(), DIR_NAME), ROTATED_NAME);
    }

    /** 取最近 maxBytes 字节的日志（上传用，避免把 16 MB 全塞进请求）。 */
    public static String readTail(Context ctx, int maxBytes) {
        File f = logFile(ctx);
        if (!f.isFile()) return "";
        try (FileInputStream in = new FileInputStream(f)) {
            long len = f.length();
            long skip = Math.max(0, len - maxBytes);
            long skipped = 0;
            while (skipped < skip) {
                long n = in.skip(skip - skipped);
                if (n <= 0) break;
                skipped += n;
            }
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            String text = new String(bos.toByteArray(), "UTF-8");
            if (skip > 0) text = "…（前 " + (skip / 1024) + " KB 已省略）\n" + text;
            return text;
        }
        catch (Throwable th) {
            return "(读取日志失败: " + th.getClass().getSimpleName() + ")";
        }
    }

    public static void clear(Context ctx) {
        File f = logFile(ctx);
        if (f.isFile()) f.delete();
        File r = rotatedFile(ctx);
        if (r.isFile()) r.delete();
    }

    // ---------------------------------------------------------------- 工具

    private static SharedPreferences pref(Context ctx) {
        return androidx.preference.PreferenceManager.getDefaultSharedPreferences(ctx);
    }

    private static String timeNow() {
        return LINE_FMT.format(new Date());
    }

    private static String isoNow() {
        return ISO_FMT.format(new Date());
    }

    private static String join(String[] arr) {
        if (arr == null || arr.length == 0) return "none";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(arr[i]);
        }
        return sb.toString();
    }

    private interface Supplier {
        String get();
    }

    private static String safe(Supplier s) {
        try {
            String v = s.get();
            return v == null ? "unknown" : v;
        }
        catch (Throwable th) {
            return "unknown";
        }
    }
}
