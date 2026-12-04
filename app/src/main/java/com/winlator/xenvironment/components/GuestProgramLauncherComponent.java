package com.winlator.xenvironment.components;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;

import androidx.preference.PreferenceManager;

import com.winlator.box64.Box64Preset;
import com.winlator.box64.Box64PresetManager;
import com.winlator.core.Callback;
import com.winlator.core.DefaultVersion;
import com.winlator.core.EnvVars;
import com.winlator.core.FileUtils;
import com.winlator.core.GeneralComponents;
import com.winlator.core.LocaleHelper;
import com.winlator.core.ProcessHelper;
import com.winlator.widget.LogView;
import com.winlator.xconnector.UnixSocketConfig;
import com.winlator.xenvironment.EnvironmentComponent;
import com.winlator.xenvironment.RootFS;

import java.io.File;
import java.util.List;

public class GuestProgramLauncherComponent extends EnvironmentComponent {
    private String guestExecutable;
    private File workingDir;
    private static int pid = -1;
    private EnvVars envVars;
    private String box64Preset = Box64Preset.CONSERVATIVE;
    private Callback<Integer> terminationCallback;
    private static final Object lock = new Object();

    @Override
    public void start() {
        synchronized (lock) {
            ProcessHelper.paLog("组件 start() 进入");
            stop();
            extractBox64File();
            // 必须在 extractBox64File 之后：它会把 box64 重新解包成原版，
            // 把 PT_INTERP 覆盖回旧包名，导致 exec 直接 ENOENT。
            patchBox64Interp();
            copyDefaultBox64RCFile();
            ProcessHelper.paLog("即将调用 execGuestProgram()");
            pid = execGuestProgram();
            ProcessHelper.paLog("execGuestProgram() 返回 pid=" + pid);
        }
    }

    /** 紧挨着 exec 之前，最后一次确认解释器路径和写死的 rootfs 路径都正确 */
    private void patchBox64Interp() {
        try {
            com.winlator.game.GameProvisioner p =
                    new com.winlator.game.GameProvisioner(environment.getContext());
            p.patchCriticalBinaries();
            p.patchHardcodedPaths();
        }
        catch (Throwable t) {
            android.util.Log.e("PAExec", "patchBox64Interp 失败: " + t);
        }
    }

    @Override
    public void stop() {
        synchronized (lock) {
            if (pid != -1) {
                Process.killProcess(pid);
                pid = -1;
            }
        }
    }

    public Callback<Integer> getTerminationCallback() {
        return terminationCallback;
    }

    public void setTerminationCallback(Callback<Integer> terminationCallback) {
        this.terminationCallback = terminationCallback;
    }

    public String getGuestExecutable() {
        return guestExecutable;
    }

    public void setGuestExecutable(String guestExecutable) {
        this.guestExecutable = guestExecutable;
    }

    /** 设置 guest 的工作目录。必须设成目标程序所在目录，
     *  否则程序找不到同目录下的资源文件，会静默退出。 */
    public void setWorkingDir(File workingDir) {
        this.workingDir = workingDir;
    }

    public EnvVars getEnvVars() {
        return envVars;
    }

    public void setEnvVars(EnvVars envVars) {
        this.envVars = envVars;
    }

    public String getBox64Preset() {
        return box64Preset;
    }

    public void setBox64Preset(String box64Preset) {
        this.box64Preset = box64Preset;
    }

    private int execGuestProgram() {
        RootFS rootFS = environment.getRootFS();
        File rootDir = rootFS.getRootDir();

        EnvVars envVars = new EnvVars();
        addBox64EnvVars(envVars);
        LocaleHelper.setEnvVars(envVars);

        envVars.put("HOME", rootDir+RootFS.HOME_PATH);
        envVars.put("USER", RootFS.USER);
        envVars.put("TMPDIR", rootDir+"/tmp");
        // XServer 的 unix socket 建在 rootfs/tmp/.X11-unix/X0，而 winex11 默认连
        // 绝对路径 /tmp/.X11-unix/X0；app 无权在 /tmp 下建目录，所以两端对不上，
        // 表现为 lock_display_devices / nodrv_CreateWindow，游戏拿不到窗口。
        // X11 支持 unix:<绝对路径> 形式直接指定 socket，绕开默认路径。
        envVars.put("DISPLAY", "unix:"+rootDir+UnixSocketConfig.XSERVER_PATH);
        envVars.put("PATH", rootDir+rootFS.getWinePath()+"/bin:"+rootDir+"/usr/local/bin:"+rootDir+"/usr/bin");
        envVars.put("LD_LIBRARY_PATH", rootFS.getLibDir().getPath());
        envVars.put("BOX64_LD_LIBRARY_PATH", rootDir+"/lib/x86_64-linux-gnu");
        envVars.put("ANDROID_SYSVSHM_SERVER", rootDir+UnixSocketConfig.SYSVSHM_SERVER_PATH);

        // Android 15+/17 拒绝把 file-backed 的 PE 段 mprotect 成可执行（W^X），
        // wine 的 ntdll map_image_into_view 因此失败，报
        // "failed to set 60000020 protection ... noexec filesystem?" 与
        // "could not load kernel32.dll, status c0000135"。
        // libexeccompat.so 拦截 mprotect：失败时把该段拷到同地址的匿名内存再置
        // 可执行（box64 dynarec 也是靠匿名可执行内存跑起来的）。
        // 注意 box64-39bit 走 rootfs 的 glibc 解释器，所以该库不依赖任何 libc。
        //
        // 为什么不能直接用 nativeLibraryDir 里的那份：
        // 那个目录是 /data/app/~~xxx==/com.ugcc.gpt-xxx==/lib/arm64，
        // 由 system 属主、属于安装目录。guest 进程是 glibc + box64，
        // 不是由 Android linker 加载的，走的是 rootfs 的 ld.so，
        // 在这个 SELinux 域里打不开该路径，ld.so 会报
        //   "from LD_PRELOAD cannot be preloaded (cannot open shared object file): ignored"
        // 然后 shim 就静默失效（表现为 wine 一行输出都没有、直接 status=0）。
        // 所以先复制到应用私有目录（files/，应用自己可读可执行），再 preload。
        File execCompatSrc = new File(environment.getContext().getApplicationInfo().nativeLibraryDir, "libexeccompat.so");
        File execCompat = new File(rootDir.getParentFile(), "libexeccompat.so");
        if (execCompatSrc.isFile()) {
            try {
                if (!execCompat.isFile() || execCompat.length() != execCompatSrc.length()) {
                    FileUtils.copy(execCompatSrc, execCompat);
                }
                execCompat.setReadable(true, false);
                execCompat.setExecutable(true, false);
                String preload = execCompat.getAbsolutePath();
                String userPreload = envVars.get("LD_PRELOAD");
                if (userPreload != null && !userPreload.isEmpty()) preload = preload+" "+userPreload;
                envVars.put("LD_PRELOAD", preload);
                ProcessHelper.paLog("LD_PRELOAD=" + preload
                        + " 存在=" + execCompat.isFile()
                        + " 大小=" + execCompat.length());
            }
            catch (Exception e) {
                ProcessHelper.paLog("复制 libexeccompat.so 失败: " + e);
            }
        }
        else {
            ProcessHelper.paLog("缺少 libexeccompat.so: " + execCompatSrc.getAbsolutePath());
        }

        if (this.envVars != null) envVars.putAll(this.envVars);

        File shmDir = new File(rootDir, "/tmp/shm");
        if (!shmDir.isDirectory()) shmDir.mkdirs();

        // 诊断：确认共享内存/X socket 服务端确实在监听
        String shmSock = rootDir + UnixSocketConfig.SYSVSHM_SERVER_PATH;
        File shmFile = new File(shmSock);
        File xSock = new File(rootDir + UnixSocketConfig.XSERVER_PATH);
        android.util.Log.e("PAExec", "sysvshm=" + shmSock
                + " exists=" + shmFile.exists()
                + " | xsock=" + xSock.getAbsolutePath() + " exists=" + xSock.exists()
                + " | shmdir=" + shmDir.isDirectory()
                + " | tmpdir=" + envVars.get("TMPDIR"));

        // 先杀掉上一次残留的 wine/box64 进程。
        // 关键：这些进程是应用自己起的，必须由应用自己杀。
        // 从 run-as 的 shell 里杀会得到 "Operation not permitted"（不同 SELinux 域），
        // 但应用以自身 uid 调 Os.kill 是允许的。
        int killed = killStaleWineProcesses(rootDir.getAbsolutePath());
        android.util.Log.e("PAExec", "清理残留 wine 进程: " + killed + " 个");

        // 清掉上一次运行残留的 wineserver 运行时目录。
        // 安卓会随时杀进程，wineserver 来不及清理，留下死 socket 会让下一次启动
        // 要么报 "could not load kernel32.dll"，要么直接静默退出。
        File tmpDir = new File(rootDir, "/tmp");
        File[] stale = tmpDir.listFiles((d, name) -> name.startsWith(".wine-"));
        int cleaned = 0;
        if (stale != null) {
            for (File f : stale) {
                if (FileUtils.delete(f)) cleaned++;
            }
        }
        android.util.Log.e("PAExec", "清理残留 wineserver 目录: " + cleaned + " 个");

        // 优先使用带 39 位地址空间修复的 box64。
        // 原 box64 可能被残留 wineserver 锁住（ETXTBSY）无法替换，所以用独立文件名。
        String box64Path = rootDir+"/usr/local/bin/box64";
        File box64Fixed = new File(rootDir, "/usr/local/bin/box64-39bit");
        if (box64Fixed.isFile() && box64Fixed.canExecute()) {
            box64Path = box64Fixed.getAbsolutePath();
        }

        String command = box64Path+" "+guestExecutable;
        ProcessHelper.paLog("准备执行: " + command);
        // 逐项打印拆分结果：wine 收到的是 argv，不是一整条字符串，
        // 反斜杠/引号在拆分环节出错会直接变成 "C:\windowsexplorer.exe" 这种找不到的路径。
        String[] argvCheck = ProcessHelper.splitCommand(command);
        ProcessHelper.paLog("argv 段数=" + argvCheck.length);
        for (int i = 0; i < argvCheck.length; i++) {
            ProcessHelper.paLog("argv[" + i + "]=" + argvCheck[i]);
        }

        // 关键环境快照：App 内启动与 run-as 手跑的区别全在环境变量上，
        // 之前 explorer 静默 status=0 退出就是因为缺了某一项，逐一打出来便于比对。
        for (String k : new String[]{"DISPLAY", "WINEPREFIX", "WINEDLLPATH", "WINEDEBUG",
                "LD_PRELOAD", "LD_LIBRARY_PATH", "BOX64_LD_LIBRARY_PATH",
                "HOME", "TMPDIR", "PATH", "USER", "ANDROID_SYSVSHM_SERVER"}) {
            String v = envVars.get(k);
            android.util.Log.e("PAExec", "env " + k + "=" + (v == null ? "<未设置>" : v));
        }

        File workDir = (workingDir != null && workingDir.isDirectory()) ? workingDir : rootDir;
        android.util.Log.e("PAExec", "guest 工作目录=" + workDir);

        return ProcessHelper.exec(command, envVars, workDir, (status) -> {
            synchronized (lock) {
                pid = -1;
            }
            if (terminationCallback != null) terminationCallback.call(status);
        });
    }

    /**
     * 杀掉本应用残留的 wine / box64 进程。
     * 安卓上 run-as 处于不同 SELinux 域，杀不掉这些进程；
     * 但应用以自身 uid 调用 Os.kill 是可以的。
     */
    public static int killStaleWineProcesses(String rootDir) {
        int count = 0;
        String[] names = new File("/proc").list();
        if (names == null) return 0;
        int myPid = android.os.Process.myPid();
        for (String name : names) {
            if (name.isEmpty() || !Character.isDigit(name.charAt(0))) continue;
            int pid;
            try {
                pid = Integer.parseInt(name);
            }
            catch (NumberFormatException e) {
                continue;
            }
            if (pid == myPid) continue;
            try {
                java.io.FileInputStream in = new java.io.FileInputStream("/proc/"+name+"/cmdline");
                byte[] buf = new byte[1024];
                int n = in.read(buf);
                in.close();
                if (n <= 0) continue;
                String cmd = new String(buf, 0, n).replace('\0', ' ').trim();
                if (!cmd.contains(rootDir)) continue;
                if (!cmd.contains("wineserver") && !cmd.contains("box64") && !cmd.contains("wine")) continue;
                android.system.Os.kill(pid, android.system.OsConstants.SIGKILL);
                count++;
            }
            catch (Exception ignored) {
            }
        }
        return count;
    }
    private void extractBox64File() {
        Context context = environment.getContext();
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
        String box64Version = preferences.getString("box64_version", DefaultVersion.BOX64);
        String currentBox64Version = preferences.getString("current_box64_version", "");

        if (!box64Version.equals(currentBox64Version)) {
            GeneralComponents.extractFile(GeneralComponents.Type.BOX64, context, box64Version, DefaultVersion.BOX64);
            preferences.edit().putString("current_box64_version", box64Version).apply();
        }
    }

    private void copyDefaultBox64RCFile() {
        Context context = environment.getContext();
        RootFS rootFS = environment.getRootFS();
        FileUtils.copy(context, "box64/default.box64rc", new File(rootFS.getRootDir(), "/etc/config.box64rc"));
    }

    private void addBox64EnvVars(EnvVars envVars) {
        Context context = environment.getContext();
        RootFS rootFS = environment.getRootFS();
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
        int box64Logs = preferences.getInt("box64_logs", 0);
        boolean saveToFile = preferences.getBoolean("save_logs_to_file", false);

        envVars.put("BOX64_NOBANNER", box64Logs >= 1 ? "0" : "1");
        envVars.put("BOX64_DYNAREC", "1");
        envVars.put("BOX64_UNITYPLAYER", "0");
        envVars.put("BOX64_DYNACACHE", "0");

        if (box64Logs >= 1) {
            envVars.put("BOX64_LOG", "1");
            envVars.put("BOX64_DYNAREC_MISSING", "1");

            if (box64Logs == 2) {
                envVars.put("BOX64_SHOWSEGV", "1");
                envVars.put("BOX64_DLSYM_ERROR", "1");
                envVars.put("BOX64_TRACE_FILE", "stderr");

                if (saveToFile) {
                    File parent = (new File(preferences.getString("log_file", LogView.getLogFile().getPath()))).getParentFile();
                    if (parent != null && parent.isDirectory()) {
                        File traceDir = new File(parent, "trace");
                        if (!traceDir.isDirectory()) traceDir.mkdirs();
                        FileUtils.clear(traceDir);

                        envVars.put("BOX64_TRACE_FILE", traceDir+"/box64-%pid.txt");
                    }
                }
            }
        }

        envVars.putAll(Box64PresetManager.getEnvVars(context, box64Preset));

        File box64RCFile = new File(rootFS.getRootDir(), "/etc/config.box64rc");
        envVars.put("BOX64_RCFILE", box64RCFile.getPath());
    }

    @Override
    public void onPause() {
        synchronized (lock) {
            if (pid != -1) {
                List<ProcessHelper.PStat> processes = ProcessHelper.getChildProcesses();
                for (int i = processes.size()-1; i >= 0; i--) {
                    ProcessHelper.PStat process = processes.get(i);
                    if (process.guestProcess && process.state != ProcessHelper.PState.STOPPED) {
                        ProcessHelper.suspendProcess(process.pid);
                    }
                }
            }
        }
    }

    @Override
    public void onResume() {
        synchronized (lock) {
            if (pid != -1) {
                List<ProcessHelper.PStat> processes = ProcessHelper.getChildProcesses();
                for (int i = 0; i < processes.size(); i++) {
                    ProcessHelper.PStat process = processes.get(i);
                    if (process.guestProcess && process.state == ProcessHelper.PState.STOPPED) {
                        ProcessHelper.resumeProcess(process.pid);
                    }
                }
            }
        }
    }
}