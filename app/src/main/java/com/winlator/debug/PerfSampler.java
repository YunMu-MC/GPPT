package com.winlator.debug;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.winlator.widget.FrameRating;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/**
 * 性能调试采样器。
 *
 * 每 2 秒采集一行数据，同时写 logcat（tag=PA_PERF）和 files/perf-<时间>.csv。
 * 采集内容：
 *   - 每个 CPU 核心的占用率（/proc/stat 增量）
 *   - 系统内存与可用内存（/proc/meminfo）
 *   - 本应用 PSS（ActivityManager）
 *   - 游戏进程（PA64.exe）的 CPU 占用与 RSS ── 同 uid 可直接读 /proc
 *   - GPU 型号必有；占用率/频率在多数小米机型上被 SELinux 拒绝，会记 na 并附原因
 *   - 帧率（取 FrameRating 的 20 次滑动平均）
 *
 * 为什么放在应用内而不是靠 adb：adb 只能在连着电脑时看，而卡顿发生在实际游玩中。
 * 文件留在应用私有目录，随时可用 run-as 取出来。
 */
public class PerfSampler implements Runnable {

    private static final String TAG = "PA_PERF";
    /** 调试模式总开关：发布正式版时改 false 即可完全停掉采样（不读文件、不写日志） */
    public static final boolean PERF_SAMPLING_ENABLED = true;

    /* ---- 给屏幕 HUD 读的最新快照（每 2 秒刷新一次）---- */
    public static volatile String hudCores = "na";
    public static volatile String hudFreq = "na";
    public static volatile long hudMemUsedMb = -1;
    public static volatile long hudMemFreeMb = -1;
    public static volatile long hudAppPssMb = -1;
    public static volatile int hudGamePid = -1;
    public static volatile float hudGameCpu = -1;
    public static volatile long hudGameRssMb = -1;
    public static volatile String hudThreads = "na";
    public static volatile String hudGpuModel = "na";
    public static volatile String hudGpuBusy = "na";
    public static volatile long hudUpdatedAt = 0;
    private static final long PERIOD_MS = 2000;
    private static final String[] GPU_BUSY_PATHS = {
        "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
        "/sys/class/kgsl/kgsl-3d0/devfreq/gpu_load",
    };
    private static final String[] GPU_CLK_PATHS = {
        "/sys/class/kgsl/kgsl-3d0/gpuclk",
        "/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq",
    };

    private static PerfSampler instance;

    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final int cores;
    /** 上一轮的 idle 累计值（微秒），-1 表示还没建立基准 */
    private long[] prevCoreIdle;
    private long prevCoreWall = 0;
    private long prevPa64Cpu = -1;
    private long prevWall = 0;
    private int lastPa64Pid = -1;
    private long prevThreadWall = 0;
    private final java.util.HashMap<Long, Long> prevThreadCpu = new java.util.HashMap<>();
    private final java.util.HashMap<Long, String> threadNames = new java.util.HashMap<>();
    private OutputStreamWriter writer;
    private File logFile;
    private int sampleCount = 0;
    private String gpuNote = null;

    private PerfSampler(Context context) {
        this.context = context.getApplicationContext();
        this.cores = Runtime.getRuntime().availableProcessors();
        this.prevCoreIdle = new long[cores];
        for (int i = 0; i < cores; i++) prevCoreIdle[i] = -1;
    }

    public static synchronized void start(Context context) {
        if (instance != null) return;
        instance = new PerfSampler(context);
        instance.openFile();
        instance.handler.post(instance);
        Log.i(TAG, "perf sampler started cores=" + instance.cores);
    }

    /** HUD 打开时确保采样在跑（即使 CSV 记录被关掉） */
    public static synchronized void ensureRunning(Context context) {
        if (instance == null) start(context);
    }

    public static synchronized boolean isRunning() {
        return instance != null;
    }

    public static synchronized void stop() {
        if (instance == null) return;
        instance.handler.removeCallbacks(instance);
        instance.closeFile();
        instance = null;
    }

    private void openFile() {
        try {
            File dir = new File(context.getFilesDir(), "perf");
            if (!dir.isDirectory()) dir.mkdirs();
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
            logFile = new File(dir, "perf-" + stamp + ".csv");
            writer = new OutputStreamWriter(new FileOutputStream(logFile, true), StandardCharsets.UTF_8);
            writer.write("time_ms,fps,cpu_cores,cpu_freq_mhz,mem_used_mb,mem_free_mb,app_pss_mb,"
                    + "pa64_pid,pa64_cpu_pct,pa64_rss_mb,gpu_model,gpu_busy_pct,gpu_clk_mhz,pa64_top_threads\n");
            writer.flush();
            Log.i(TAG, "log file " + logFile.getAbsolutePath());
        }
        catch (Exception e) {
            Log.e(TAG, "open log file failed", e);
        }
    }

    private void closeFile() {
        try {
            if (writer != null) writer.close();
        }
        catch (Exception ignored) {}
        writer = null;
    }

    @Override
    public void run() {
        try {
            sample();
        }
        catch (Throwable t) {
            Log.e(TAG, "sample failed", t);
        }
        handler.postDelayed(this, PERIOD_MS);
    }

    private void sample() {
        long wall = System.currentTimeMillis();

        // ---- 每核 CPU ----
        String coresText = readCoreUsage();
        int busyCores = 0;
        if (coresText != null) {
            for (String s : coresText.split(" ")) {
                if (s.isEmpty()) continue;
                if (Float.parseFloat(s) >= 50f) busyCores++;
            }
            coresText = coresText.replace(' ', '/');
        }
        else coresText = "na";

        // ---- 内存 ----
        long memTotalKb = 0, memAvailKb = 0;
        for (String[] kv : readProcPairs("/proc/meminfo")) {
            if (kv[0].equals("MemTotal:")) memTotalKb = parseLong(kv[1]);
            else if (kv[0].equals("MemAvailable:")) memAvailKb = parseLong(kv[1]);
        }
        long memUsedMb = memTotalKb > 0 ? (memTotalKb - memAvailKb) / 1024 : -1;
        long memFreeMb = memAvailKb / 1024;

        // ---- 本应用 PSS ----
        long appPssMb = -1;
        try {
            android.app.ActivityManager am =
                    (android.app.ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            android.os.Debug.MemoryInfo[] mi = am.getProcessMemoryInfo(new int[]{android.os.Process.myPid()});
            if (mi != null && mi.length > 0) appPssMb = mi[0].getTotalPss() / 1024;
        }
        catch (Exception ignored) {}

        // ---- 游戏进程 ----
        int pa64Pid = findGamePid();
        float pa64CpuPct = -1f;
        long pa64RssMb = -1;
        if (pa64Pid != lastPa64Pid) {
            // 进程换了（重启/重开游戏），旧基准作废，否则会算出负数
            prevPa64Cpu = -1;
            lastPa64Pid = pa64Pid;
        }
        if (pa64Pid > 0) {
            long[] st = readProcStat(pa64Pid);
            if (st != null) {
                long cpuTicks = st[0] + st[1];
                if (prevPa64Cpu >= 0 && prevWall > 0) {
                    long dCpu = cpuTicks - prevPa64Cpu;
                    long dWall = wall - prevWall;
                    if (dWall > 0 && dCpu >= 0) {
                        pa64CpuPct = dCpu * 100f / (dWall / 10f);   // USER_HZ=100
                    }
                }
                prevPa64Cpu = cpuTicks;
                pa64RssMb = st[2] * 4 / 1024;                                  // pages(4K) -> MB
            }
        }
        prevWall = wall;

        // ---- GPU ----
        String gpuBusy = readSysFirst(GPU_BUSY_PATHS);
        String gpuClk = readSysFirst(GPU_CLK_PATHS);
        String gpuModel = readSysFirst(new String[]{"/sys/class/kgsl/kgsl-3d0/gpu_model"});
        if (gpuBusy == null && gpuNote == null) {
            gpuNote = "gpu nodes denied by SELinux (need root; shizuku=shell 同样受限)";
            Log.w(TAG, gpuNote);
        }

        // 帧率超过 2 秒没更新说明游戏没在出帧（被挂起/加载中），报 0 而不是旧值
        float fps = FrameRating.latestAvg;
        if (System.currentTimeMillis() - FrameRating.latestAvgTime > 2000) fps = 0;

        String threads = pa64Pid > 0 ? readTopThreads(pa64Pid, 3) : "na";
        String freqs = readCoreFreqs();

        // 同步一份给屏幕 HUD
        hudCores = coresText;
        hudFreq = freqs;
        hudMemUsedMb = memUsedMb;
        hudMemFreeMb = memFreeMb;
        hudAppPssMb = appPssMb;
        hudGamePid = pa64Pid;
        hudGameCpu = pa64CpuPct;
        hudGameRssMb = pa64RssMb;
        hudThreads = threads;
        hudGpuModel = gpuModel == null ? "na" : gpuModel;
        hudGpuBusy = gpuBusy == null ? "na" : gpuBusy;
        hudUpdatedAt = System.currentTimeMillis();

        String line = String.format(Locale.US,
                "%d,%.1f,%s,%s,%d,%d,%d,%d,%.1f,%d,%s,%s,%s,%s",
                wall, fps, coresText, freqs, memUsedMb, memFreeMb, appPssMb,
                pa64Pid, pa64CpuPct, pa64RssMb,
                gpuModel == null ? "na" : gpuModel,
                gpuBusy == null ? "na" : gpuBusy,
                gpuClk == null ? "na" : gpuClk, threads);

        Log.i(TAG, "S" + (++sampleCount) + " " + line
                + " busyCores=" + busyCores + "/" + cores
                + (fps <= 0 ? " (waiting frames)" : ""));

        if (writer != null) {
            try {
                writer.write(line + "\n");
                writer.flush();
            }
            catch (Exception ignored) {}
        }
    }

    /** 返回每个核心的占用百分比，空格分隔。
     *
     *  Android 10+ 禁止应用读 /proc/stat（EACCES，连自己的 uid 都不行），Shizuku 在本机也被限制，
     *  所以改用 cpuidle 计数器反推：每核各 idle 状态 time 之和 / 墙钟时间 = 空闲占比。
     *  实测与 /proc/stat 的结果误差 1~3 个百分点，完全够用，且不需要任何权限。
     */
    private String readCoreUsage() {
        long now = System.currentTimeMillis();
        long dWall = prevCoreWall > 0 ? now - prevCoreWall : PERIOD_MS;
        prevCoreWall = now;
        if (dWall <= 0) dWall = PERIOD_MS;

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cores; i++) {
            long idleUs = readIdleMicros(i);
            float busy = 0f;
            if (prevCoreIdle[i] >= 0 && idleUs > 0) {
                long dIdle = idleUs - prevCoreIdle[i];
                if (dIdle < 0) dIdle = 0;
                busy = 100f - (dIdle * 100f / (dWall * 1000f));   // cpuidle 是微秒
            }
            if (idleUs > 0) prevCoreIdle[i] = idleUs;
            busy = Math.max(0f, Math.min(100f, busy));
            if (i > 0) sb.append(' ');
            sb.append(String.format(Locale.US, "%.0f", busy));
        }
        return sb.toString();
    }

    /** 该核所有 idle 状态的累计时长（微秒） */
    private long readIdleMicros(int core) {
        File dir = new File("/sys/devices/system/cpu/cpu" + core + "/cpuidle");
        File[] states = dir.listFiles();
        if (states == null) return 0;
        long sum = 0;
        for (File st : states) {
            if (!st.isDirectory()) continue;
            try (BufferedReader r = new BufferedReader(new FileReader(new File(st, "time")))) {
                String v = r.readLine();
                if (v != null) sum += parseLong(v.trim());
            }
            catch (Exception ignored) {}
        }
        return sum;
    }

    /** 进程内最吃 CPU 的几个线程："name:pct|name:pct|…"
     *
     *  GPU 占用率节点被 SELinux 挡住（无 root 读不到），线程级数据是最接近的替代：
     *  GLThread 代表图形提交开销，X server 线程代表 Wine→X 协议转发开销。
     */
    private String readTopThreads(int pid, int topN) {
        File[] tasks = new File("/proc/" + pid + "/task").listFiles();
        if (tasks == null) return "na";

        long now = System.currentTimeMillis();
        long dWall = prevThreadWall > 0 ? now - prevThreadWall : PERIOD_MS;
        prevThreadWall = now;
        if (dWall <= 0) dWall = PERIOD_MS;

        ArrayList<String> names = new ArrayList<>();
        ArrayList<Float> pcts = new ArrayList<>();

        for (File t : tasks) {
            long tid;
            try {
                tid = Long.parseLong(t.getName());
            }
            catch (Exception e) {
                continue;
            }
            // 明确走 /proc/<pid>/task/<tid>/stat，避免和进程级 /proc/<pid>/stat 混淆
            long[] st = readStatFile("/proc/" + pid + "/task/" + tid + "/stat");
            if (st == null) continue;

            long cpu = st[0] + st[1];
            Long prev = prevThreadCpu.get(tid);
            prevThreadCpu.put(tid, cpu);
            if (prev == null) continue;

            long d = cpu - prev;
            if (d <= 0) continue;

            float pct = d * 100f / (dWall / 10f);      // ticks/秒 -> 单核百分比
            if (pct < 1f) continue;
            if (pct > 100f) pct = 100f;                // 单线程不可能超过一个核

            String name = threadNames.get(tid);
            if (name == null) {
                // 线程名多数只显示进程名，带上 tid 才能区分
                name = readComm(tid) + "#" + tid;
                threadNames.put(tid, name);
            }
            names.add(name);
            pcts.add(pct);
        }

        if (names.isEmpty()) return "na";

        // 按占用从高到低，取前 topN
        StringBuilder sb = new StringBuilder();
        for (int n = 0; n < topN && !names.isEmpty(); n++) {
            int best = 0;
            for (int i = 1; i < pcts.size(); i++) {
                if (pcts.get(i) > pcts.get(best)) best = i;
            }
            if (sb.length() > 0) sb.append('|');
            sb.append(String.format(Locale.US, "%s:%.0f", names.get(best), pcts.get(best)));
            names.remove(best);
            pcts.remove(best);
        }
        return sb.toString();
    }

    /** 从指定路径读 {utime, stime, rssPages} */
    private long[] readStatFile(String path) {
        try (BufferedReader r = new BufferedReader(new FileReader(path))) {
            String line = r.readLine();
            if (line == null) return null;
            int close = line.lastIndexOf(')');
            if (close < 0 || close + 2 >= line.length()) return null;
            String[] f = line.substring(close + 2).trim().split("\\s+");
            if (f.length < 22) return null;
            return new long[]{parseLong(f[11]), parseLong(f[12]), parseLong(f[21])};
        }
        catch (Exception e) {
            return null;
        }
    }

    private String readComm(long tid) {
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/" + tid + "/comm"))) {
            String v = r.readLine();
            if (v != null && !v.trim().isEmpty()) return v.trim().replace(',', '_');
        }
        catch (Exception ignored) {}
        return "?";
    }

    /** 每核当前频率（MHz），这个不需要任何权限 */
    private String readCoreFreqs() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cores; i++) {
            if (i > 0) sb.append('/');
            long khz = 0;
            String p = "/sys/devices/system/cpu/cpu" + i + "/cpufreq/scaling_cur_freq";
            try (BufferedReader r = new BufferedReader(new FileReader(p))) {
                String v = r.readLine();
                if (v != null) khz = parseLong(v.trim());
            }
            catch (Exception ignored) {}
            sb.append(khz / 1000);
        }
        return sb.toString();
    }

    /** 扫描 /proc 找 PA64.exe（同 uid 才能读到 cmdline）
     *
     *  注意：不能用 cmdline 做子串匹配 ── explorer.exe 的命令行里会把 "PA64.exe" 当参数带着
     *  （/dir D: "PA64.exe"），会先于真进程命中。用 comm（进程真名）判断才准。
     */
    private int findGamePid() {
        File proc = new File("/proc");
        String[] names = proc.list();
        if (names == null) return -1;
        for (String name : names) {
            if (name.isEmpty() || !Character.isDigit(name.charAt(0))) continue;
            try (BufferedReader r = new BufferedReader(new FileReader("/proc/" + name + "/comm"))) {
                String comm = r.readLine();
                if (comm == null || !comm.trim().startsWith("PA64")) continue;
                int pid = Integer.parseInt(name);
                // 跳过僵尸进程（游戏重启时旧进程会残留在 /proc 里）
                try (BufferedReader s = new BufferedReader(new FileReader("/proc/" + name + "/stat"))) {
                    String st = s.readLine();
                    if (st != null) {
                        int i = st.lastIndexOf(')');
                        if (i > 0 && i + 2 < st.length() && st.charAt(i + 2) == 'Z') continue;
                    }
                }
                catch (Exception ignored) {}
                return pid;
            }
            catch (Exception ignored) {}
        }
        return -1;
    }

    /** 返回 {utime, stime, rssPages} */
    private long[] readProcStat(int pid) {
        return readStatFile("/proc/" + pid + "/stat");
    }

    private ArrayList<String[]> readProcPairs(String path) {
        ArrayList<String[]> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new FileReader(path))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] f = line.trim().split("\\s+");
                if (f.length >= 2) out.add(new String[]{f[0], f[1]});
            }
        }
        catch (Exception ignored) {}
        return out;
    }

    private String readSysFirst(String[] paths) {
        for (String p : paths) {
            try (BufferedReader r = new BufferedReader(new FileReader(p))) {
                String v = r.readLine();
                if (v != null && !v.trim().isEmpty()) return v.trim();
            }
            catch (Exception ignored) {}
        }
        return null;
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s);
        }
        catch (Exception e) {
            return 0;
        }
    }

    public File getLogFile() {
        return logFile;
    }
}