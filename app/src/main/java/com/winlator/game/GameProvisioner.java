package com.winlator.game;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import androidx.preference.PreferenceManager;

import com.winlator.container.Container;
import com.winlator.container.ContainerManager;
import com.winlator.container.GraphicsDrivers;
import com.winlator.core.FileUtils;
import com.winlator.core.ProcessHelper;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 负责把内置游戏准备好：解包 assets → 建容器 → 记住容器 id。
 * 全程只在后台线程做，UI 通过 Listener 收进度。
 */
public class GameProvisioner {

    public static final String PREFS = "pa_launcher";
    public static final String KEY_CONTAINER_ID = "container_id";
    public static final String KEY_PROVISIONED = "provisioned";
    public static final String KEY_VERSION = "game_version";

    public static final String GAME_ASSET_DIR = "prisonarchitect";
    public static final String GAME_FOLDER = "PrisonArchitect";
    public static final String GAME_EXE = "Prison Architect64.exe";
    public static final String GAME_EXE_ALIAS = "PA64.exe";
    public static final String CONTAINER_NAME = "监狱建筑师";
    /** 游戏文件解包后放在这里，同时作为容器 D: 盘 */
    public static final int GAME_VERSION = 2;

    /** 随 APK 一起分发的、经过优化的 box64 转译器 */
    private static final String ASSET_BOX64 = "box64/box64-39bit";
    private static final String KEY_BOX64_HASH = "box64_hash";

    /** 新容器默认分辨率；玩家在设置里改过的值不会被覆盖 */
    private static final String DEFAULT_SCREEN_SIZE = "1280x720";

    /**
     * 判断容器里存的分辨率是否可用。
     *
     * 注意：以前这里直接把 1280x720 强写回去，导致玩家在「游戏设置」里改成
     * 1080p 后，下一次启动又被悄悄改回 720p——分辨率变小会肉眼可见地变糊，
     * 属于实打实的画质回归。现在只在值缺失/格式错误时才补默认值。
     */
    private static boolean isValidScreenSize(String screenSize) {
        if (screenSize == null) return false;
        String s = screenSize.trim();
        return s.matches("\\d{3,5}x\\d{3,5}");
    }

    public interface Listener {
        void onProgress(int percent, String detail);
        void onReady(Container container, File exeFile);
        void onError(String message);
    }

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean running = new AtomicBoolean(false);

    public GameProvisioner(Context context) {
        this.context = context.getApplicationContext();
    }

    public static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static File getGameDir(Context context) {
        return new File(context.getFilesDir(), "games/" + GAME_FOLDER);
    }

    public static File getGameExe(Context context) {
        return new File(getGameDir(context), GAME_EXE);
    }

    /**
     * 启动入口：指向游戏本体的无空格别名。
     * wine 的命令行拆分器无法表达"含空格的单个参数"（引号会被当成字面字符塞回参数），
     * 所以这里建一个 PA64.exe 符号链接，让整条链路都不需要转义。
     */
    public static File getLaunchExe(Context context) {
        File dir = getGameDir(context);
        File real = new File(dir, GAME_EXE);
        if (!real.isFile()) return real;
        File alias = new File(dir, GAME_EXE_ALIAS);
        try {
            if (!alias.exists()) {
                android.system.Os.symlink(GAME_EXE, alias.getAbsolutePath());
            }
        }
        catch (Exception e) {
            return real;
        }
        return alias.isFile() ? alias : real;
    }

    /** 已经准备好、并且容器还在，才算完成 */
    public static boolean isReady(Context context) {
        SharedPreferences p = prefs(context);
        int v = p.getInt(KEY_VERSION, 0);
        int id = p.getInt(KEY_CONTAINER_ID, -1);
        boolean provisioned = p.getBoolean(KEY_PROVISIONED, false);
        File exe = getGameExe(context);
        if (!provisioned) { logReady(context, "provisioned=false"); return false; }
        if (v != GAME_VERSION) { logReady(context, "game_version=" + v + " 期望=" + GAME_VERSION); return false; }
        if (!exe.isFile()) { logReady(context, "exe 不存在: " + exe.getAbsolutePath()); return false; }
        if (id < 0) { logReady(context, "container_id=-1"); return false; }
        ContainerManager manager = new ContainerManager(context);
        Container c = manager.getContainerById(id);
        if (c == null) {
            StringBuilder sb = new StringBuilder("container_id=" + id + " 但容器读不到，现有容器: ");
            java.util.List<Container> all = manager.getContainers();
            for (Container x : all) sb.append("[").append(x.id).append(":").append(x.getName()).append("]");
            if (all.isEmpty()) sb.append("(空)");
            logReady(context, sb.toString());
            return false;
        }
        // 已就绪时不会再走 provision()，所以在这里把旧版本留下的错误配置校正掉。
        healContainerStatic(context, c);
        ensureBox64(context);
        // pops_api.dll 的修复同样必须在这里做：老设备上那份坏 dll 还在，
        // 不修就会一直停在 "Initializing dlls for D:\PA64.exe failed, status c0000005"。
        new GameProvisioner(context).replacePopsApi(getGameDir(context));
        return true;
    }

    /** isReady 失败原因写一行到 logcat，同时进 DEBUG 日志包 */
    private static void logReady(Context context, String reason) {
        android.util.Log.w("PAReady", "isReady=false · " + reason);
        try {
            com.winlator.debug.DebugLog.w("Ready", "isReady=false · " + reason);
        }
        catch (Throwable ignored) { }
    }

    /**
     * 把 APK 里带的优化版 box64 安装到 rootfs。
     *
     * 为什么不能直接覆盖写：运行中的二进制会被内核锁住（ETXTBSY），
     * cp 到这里会失败却不报错，结果"换了二进制其实没换"——之前测量踩过这个坑。
     * 正确做法是先写同目录的临时文件，再用 rename 原子替换。
     */
    public static void ensureBox64(Context context) {
        try {
            File rootfs = new File(context.getFilesDir(), "rootfs");
            if (!rootfs.isDirectory()) return;
            File dst = new File(rootfs, "usr/local/bin/box64-39bit");

            String wantHash = md5OfAsset(context, ASSET_BOX64);
            if (wantHash == null) return;                 // 这个 APK 没带二进制，保持原状

            SharedPreferences p = prefs(context);
            if (wantHash.equals(p.getString(KEY_BOX64_HASH, "")) && dst.isFile()) return;

            File tmp = new File(dst.getParentFile(), "box64-39bit.new");
            if (!copyAsset(context, ASSET_BOX64, tmp)) {
                android.util.Log.w("PAExec", "优化版 box64 解出失败，继续用现有的");
                return;
            }
            tmp.setExecutable(true, false);
            if (!tmp.renameTo(dst)) {          // rename 会原子覆盖，不需要删除目标
                tmp.delete();
                android.util.Log.w("PAExec", "优化版 box64 替换失败（目标可能被占用）");
                return;
            }
            dst.setReadable(true, false);
            dst.setExecutable(true, false);
            p.edit().putString(KEY_BOX64_HASH, wantHash).apply();
            android.util.Log.e("PAExec", "已安装优化版 box64 md5=" + wantHash.substring(0, 12));
        }
        catch (Exception e) {
            android.util.Log.w("PAExec", "box64 安装异常: " + e);
        }
    }

    private static String md5OfAsset(Context context, String asset) {
        try (java.io.InputStream in = context.getAssets().open(asset)) {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        }
        catch (Exception e) {
            return null;                        // assets 里没有这个文件是正常情况
        }
    }

    private static boolean copyAsset(Context context, String asset, File out) {
        try (java.io.InputStream in = context.getAssets().open(asset);
             java.io.OutputStream os = new java.io.FileOutputStream(out)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            os.flush();
            return true;
        }
        catch (Exception e) {
            android.util.Log.w("PAExec", "写 " + out.getName() + " 失败: " + e);
            return false;
        }
    }

    /**
     * 校正容器里会破坏画面的旧配置（驱动/分辨率/音频）。
     * 已就绪的设备不会重新走 provision()，所以启动流程必须在这里也校正一次。
     */
    private static void healContainerStatic(Context context, Container c) {
        boolean changed = false;
        // 允许用 pref 临时覆盖驱动，方便对比不同渲染链路（gladio / virgl / vortek,zink）
        String override = prefs(context).getString("pa_gfx_override", "");
        String want = (override != null && !override.trim().isEmpty())
                ? override.trim()
                : GraphicsDrivers.VORTEK + "," + GraphicsDrivers.ZINK;
        String cur = c.getGraphicsDriver();
        if (cur == null || !cur.trim().equalsIgnoreCase(want)) {
            c.setGraphicsDriver(want);
            changed = true;
            android.util.Log.w("PAExec", "修正图形驱动(容器): " + cur + " -> " + want);
            try { com.winlator.debug.DebugLog.w("Graphics", "修正图形驱动(容器): " + cur + " -> " + want); }
            catch (Throwable ignored) { }
        }
        // 只补默认值，不覆盖玩家自己选的分辨率（这里以前会无条件写回 1280x720，
        // 导致设置里改成 1080p 后每次启动又被改掉）。
        if (!isValidScreenSize(c.getScreenSize())) {
            c.setScreenSize(DEFAULT_SCREEN_SIZE);
            changed = true;
        }
        // 分辨率以设置里选的档位为准（480P / 720P / 1080P / 1.5K / 2K / 2.5K / 4K），
        // 宽度按设备宽高比换算，既铺满又不变形。
        int tier = context.getSharedPreferences(GameSettingsActivity.PREFS, Context.MODE_PRIVATE)
                .getInt(GameSettingsActivity.KEY_RESOLUTION, 2);
        String wanted = GameSettingsActivity.resolveSize(context, tier);
        if (!wanted.equals(c.getScreenSize())) {
            c.setScreenSize(wanted);
            changed = true;
        }
        // 早期版本写入的容器名被按 GBK 误读过，显示成乱码，这里就地修回来。
        String name = c.getName();
        if (name != null && name.contains("閻")) {
            c.setName("监狱建筑师");
            changed = true;
        }
        String env = c.getEnvVars();

        // 移除 SDL_AUDIODRIVER=dummy。
        //
        // 12-05 的日志证明 dumm​y 是错的：带着它的 1218 那一次运行，全程没有任何
        // AudioTrack 记录，音频链路根本没被调用过；而 1212~1217 每次启动都有
        // AudioTrackImpl [fine] + maxAmplitude ~1.2e9，是真实的非零音频数据。
        //
        // 也就是说 android_aserver → ALSAServer → AudioTrack 这条路本来就是通的，
        // 「能玩」和「有声音」从来不是互斥的。dummy 只会把声音关掉。
        if (env != null && env.contains("SDL_AUDIODRIVER=dummy")) {
            String cleaned = env.replaceAll("\\s*SDL_AUDIODRIVER=dummy\\s*", " ").trim();
            c.setEnvVars(cleaned);
            changed = true;
            android.util.Log.w("PAExec", "移除 SDL_AUDIODRIVER=dummy（它会关掉音频链路）");
            try { com.winlator.debug.DebugLog.w("Audio", "移除 SDL_AUDIODRIVER=dummy（它会关掉音频链路）"); }
            catch (Throwable ignored) { }
        }

        // 规范化环境变量串：把连续空白折叠成一个空格。
        //
        // 旧版 GameSettingsActivity 用 replaceAll("DXVK_FRAME_RATE=\\d+", "") 删帧率项，
        // 只删值不删两侧空格。一旦 DXVK_FRAME_RATE 不在串尾（用户后来又加过变量），
        // 就会在中间留下双空格；EnvVars 解析双空格会切出空片段，旧解析器对它
        // substring(0, -1) 直接抛 StringIndexOutOfBoundsException，
        // 启动链断在 setupXEnvironment —— 表现为切进 XServerDisplayActivity 后黑屏、
        // guest 进程从未出现，而且不会自愈（坏串一直留在容器里）。
        //
        // 解析端已加容错，这里再把已经写坏的串修回来，让踩过坑的用户升级后不必清数据。
        String normalized = c.getEnvVars();
        if (normalized != null) {
            String fixed = normalized.replaceAll("\\s+", " ").trim();
            if (!fixed.equals(normalized)) {
                c.setEnvVars(fixed);
                changed = true;
                android.util.Log.w("PAExec", "规范化环境变量: 折叠多余空白");
                try { com.winlator.debug.DebugLog.w("Graphics", "规范化环境变量: 折叠多余空白"); }
                catch (Throwable ignored) { }
            }
        }

        if (changed) c.saveData();

        // 游戏内界面大小（DPI）：每次启动都保证一次，prefix 后建也能补上
        applyUiScaleDpi(context);

        // 兜底：不管 prefix 是因为哪条路径丢的（rootfs 重装、旧版本删过、
        // 用户手动清了应用数据），只要 files/save-backup 里还有存档，
        // 每次启动都补一次。restoreSaves 只补缺失、不覆盖已有文件，幂等。
        try {
            File rootDir = com.winlator.xenvironment.RootFS.find(context).getRootDir();
            File prefix = findWinePrefix(rootDir);
            if (prefix != null && prefix.isDirectory()
                    && new File(prefix, "system.reg").isFile()) {
                restoreSaves(context, prefix);
            }
        }
        catch (Throwable ignored) { }
    }


    public static Container getContainer(Context context) {
        int id = prefs(context).getInt(KEY_CONTAINER_ID, -1);
        if (id < 0) return null;
        return new ContainerManager(context).getContainerById(id);
    }

    public void provision(final Listener listener) {
        if (!running.compareAndSet(false, true)) return;

        executor.execute(() -> {
            try {
                File gameDir = getGameDir(context);
                File exe = new File(gameDir, GAME_EXE);

                // 1) 解包游戏资源
                if (!exe.isFile() || prefs(context).getInt(KEY_VERSION, 0) != GAME_VERSION) {
                    post(listener, 0, "正在释放游戏文件…");
                    if (gameDir.exists()) com.winlator.core.FileUtils.delete(gameDir);
                    extractAssets(gameDir, listener);
                } else {
                    post(listener, 55, "游戏文件已就绪");
                }

                if (!exe.isFile()) {
                    fail(listener, "游戏文件释放失败：找不到 " + GAME_EXE);
                    return;
                }

                // 1.5) 修正 pops_api.dll（GOG 版自带的那份导出表全空 + 零重定位，
                //      PA64.exe 按名字导入 8 个 POPS_* 全落空，DllMain 阶段 c0000005）。
                //      这一步必须每次都做：旧版本装过的设备不会重新解包，缺陷 dll 会一直留着。
                replacePopsApi(gameDir);

                // 2) 运行组件：box64 是 x86→ARM64 翻译器，缺它游戏进程起不来
                post(listener, 56, "正在安装运行组件…");
                installBox64();

                // 2.5) rootfs 里的二进制把解释器路径写死成旧包名，必须改掉
                post(listener, 58, "正在适配运行环境…");
                patchCriticalBinaries();

                // 2.6) box64 下 Windows 加载器只认 prefix 里的 system32，
                //      rootfs 自带的 wine 把 DLL 放在 opt/wine/lib/wine/<arch>-windows。
                //      不做这一步，新起的进程一律 "could not load kernel32.dll"。
                linkSystemDlls();

                // 3) 容器
                post(listener, 60, "正在创建运行环境…");
                Container container = ensureContainer(gameDir, listener);
                if (container == null) {
                    fail(listener, "创建运行环境失败");
                    return;
                }

                // 3.1) 注册表里的 Shell Folders 可能指向 wineboot 首次初始化时的旧用户名，
                //      会让游戏「能存档、看不到存档」。容器建好后统一改回 xuser。
                fixUserShellFolders();

                // 3) 记录
                prefs(context).edit()
                        .putInt(KEY_CONTAINER_ID, container.id)
                        .putBoolean(KEY_PROVISIONED, true)
                        .putInt(KEY_VERSION, GAME_VERSION)
                        .apply();

                post(listener, 100, "准备完成");
                main.post(() -> listener.onReady(container, exe));
            } catch (Exception e) {
                fail(listener, "准备过程出错：" + e.getMessage());
            } finally {
                running.set(false);
            }
        });
    }

    private Container ensureContainer(File gameDir, Listener listener) {
        ensureBox64(context);
        SharedPreferences p = prefs(context);
        int existingId = p.getInt(KEY_CONTAINER_ID, -1);
        ContainerManager manager = new ContainerManager(context);

        if (existingId >= 0) {
            Container existing = manager.getContainerById(existingId);
            if (existing != null) {
                existing.setDrives("D:" + gameDir.getAbsolutePath());
                healContainer(existing);
                existing.saveData();
                return existing;
            }
        }

        // 复用同名容器，避免重复创建
        for (Container c : manager.getContainers()) {
            if (CONTAINER_NAME.equals(c.getName())) {
                c.setDrives("D:" + gameDir.getAbsolutePath());
                healContainer(c);
                c.saveData();
                return c;
            }
        }

        // 自己创建，避免 ContainerManager 内部静默吞掉异常
        try {
            File rootDir = com.winlator.xenvironment.RootFS.find(context).getRootDir();
            File homeDir = new File(rootDir, "home");
            if (!homeDir.exists() && !homeDir.mkdirs()) {
                log("home 目录创建失败: " + homeDir);
                return null;
            }

            int id = 1;
            File containerDir;
            while (true) {
                containerDir = new File(homeDir, com.winlator.xenvironment.RootFS.USER + "-" + id);
                if (!containerDir.exists()) break;

                // 目录在、但没有可读的容器配置 = 上一次解压或写入中断留下的残留。
                // 这种目录会让 ContainerManager 读不到容器（id 对不上），
                // 如果不清理，每点一次开始游戏就会多出一个 xuser-2、xuser-3……
                Container probe = new Container(id);
                probe.setRootDir(containerDir);
                File probeCfg = probe.getConfigFile();
                if (!probeCfg.isFile() || probeCfg.length() == 0) {
                    log("清理残留容器目录: " + containerDir.getName());
                    com.winlator.core.FileUtils.delete(containerDir);
                    break;
                }
                id++;
            }

            if (!containerDir.mkdirs()) {
                log("容器目录创建失败: " + containerDir);
                return null;
            }

            JSONObject data = new JSONObject();
            data.put("name", CONTAINER_NAME);
            data.put("screenSize", DEFAULT_SCREEN_SIZE);
            data.put("drives", "D:" + gameDir.getAbsolutePath());
            data.put("box64Preset", "PERFORMANCE");
            // 监狱建筑师是纯固定管线 OpenGL 1.x 游戏。实测 gladio（默认 OpenGL 驱动）能跑满
            // 50+ FPS，但它把固定管线翻译成 shader 时纹理坐标会错位，画面表现为墙面贴图全错
            // 并铺满拉伸的 "CELL" 字样；换成 zink 后同一场景贴图完全正确。因此这里显式指定
            // zink，保证新设备首次安装就得到可用配置，而不是继承默认的 gladio。
            data.put("graphicsDriver", GraphicsDrivers.VORTEK + "," + GraphicsDrivers.ZINK);
            data.put("startupSelection", (int) Container.STARTUP_SELECTION_ESSENTIAL);
            data.put("hudMode", 1);
            // 不能设 SDL_AUDIODRIVER=dummy：它会让 SDL 走丢弃型驱动，
            // 音频链路（android_aserver → ALSAServer → AudioTrack）完全不被调用。
            // 12-05 的日志对比过：带 dummy 的那次运行从头到尾没有一条 AudioTrack；
            // 不带 dummy 的版本每次都有 [fine] + maxAmplitude ~1.2e9 的真实数据。
            data.put("envVars", Container.DEFAULT_ENV_VARS);
            data.put("wincomponents", Container.DEFAULT_WINCOMPONENTS);
            data.put("dxwrapper", Container.DEFAULT_DXWRAPPER);
            data.put("audioDriver", Container.DEFAULT_AUDIO_DRIVER);
            data.put("extraData", new JSONObject());

            Container container = new Container(id);
            container.setRootDir(containerDir);
            try {
                container.loadData(data);
            } catch (Exception e) {
                log("loadData 失败: " + e);
                com.winlator.core.FileUtils.delete(containerDir);
                return null;
            }

            post(listener, 75, "正在展开运行环境…");
            boolean ok = com.winlator.core.TarCompressorUtils.extract(
                    com.winlator.core.TarCompressorUtils.Type.ZSTD,
                    context, "container_pattern.tzst", containerDir);
            if (!ok) {
                log("container_pattern.tzst 解包失败");
                com.winlator.core.FileUtils.delete(containerDir);
                return null;
            }

            container.saveData();
            post(listener, 90, "运行环境已创建");
            return container;
        } catch (Exception e) {
            log("创建容器异常: " + e);
            return null;
        }
    }

    /**
     * 修正已存在容器里会破坏画面的旧配置。
     *
     * 容器一旦建好，后续版本只会更新 drives 就返回；如果用户手机上留着旧版本建的容器
     * （当时默认 OpenGL 驱动是 gladio），升级后贴图依旧全是错的。这里每次进入都把关键项
     * 校正到当前正确的值，使其与全新安装的结果一致。
     */
    /**
     * 把「游戏内界面大小」写进 prefix 的 user.reg（Control Panel\Desktop\LogPixels）。
     *
     * 依据：Prison Architect 的 exe 自带 manifest dpiAware>true，并导入
     * GetDeviceCaps / GetDpiForMonitor —— 它是 DPI-aware 的，会按系统 DPI
     * 自己放大界面元素，而不需要系统做位图拉伸。
     *
     * 每次启动都调用一次（幂等）：首次安装时 prefix 还没建，写不进去，
     * 等 wineboot 建好之后的下一次启动就能补上。
     */
    public static void applyUiScaleDpi(Context context) {
        int idx = context.getSharedPreferences(GameSettingsActivity.PREFS, Context.MODE_PRIVATE)
                .getInt("opt_ui_scale", 0);
        int[] table = {96, 120, 144, 168, 192};
        int want = table[Math.max(0, Math.min(table.length - 1, idx))];
        try {
            File rootDir = com.winlator.xenvironment.RootFS.find(context).getRootDir();
            File prefix = findWinePrefix(rootDir);
            if (prefix == null || !new File(prefix, "system.reg").isFile()) return;
            File userReg = new File(prefix, "user.reg");
            if (!userReg.isFile()) return;
            try (com.winlator.core.WineRegistryEditor reg =
                         new com.winlator.core.WineRegistryEditor(userReg)) {
                Integer cur = reg.getDwordValue("Control Panel\\Desktop", "LogPixels", 96);
                if (cur != null && cur == want) return;
                reg.setDwordValue("Control Panel\\Desktop", "LogPixels", want);
                android.util.Log.e("PAScale", "界面缩放: LogPixels " + cur + " -> " + want);
                try { com.winlator.debug.DebugLog.e("Graphics", "界面缩放 LogPixels " + cur + " -> " + want); }
                catch (Throwable ignored) { }
            }
        }
        catch (Throwable t) {
            android.util.Log.w("PAScale", "写 LogPixels 失败: " + t);
        }
    }

    private void healContainer(Container c) {
        String want = GraphicsDrivers.VORTEK + "," + GraphicsDrivers.ZINK;
        String cur = c.getGraphicsDriver();
        if (cur == null || !cur.trim().equalsIgnoreCase(want)) {
            log("修正图形驱动: " + cur + " -> " + want);
            c.setGraphicsDriver(want);
        }
        if (!isValidScreenSize(c.getScreenSize())) {
            log("分辨率无效，补默认值: " + c.getScreenSize() + " -> " + DEFAULT_SCREEN_SIZE);
            c.setScreenSize(DEFAULT_SCREEN_SIZE);
        }
        String env = c.getEnvVars();
        // 老容器里如果残留 SDL_AUDIODRIVER=dummy（1210 及更早建的），要摘掉：
        // 它会让 SDL 用丢弃型驱动，音频链路完全不被调用，游戏从头到尾没声音。
        if (env != null && env.contains("SDL_AUDIODRIVER=dummy")) {
            String cleaned = env.replaceAll("\\s*SDL_AUDIODRIVER=dummy\\s*", " ").trim();
            log("移除 SDL_AUDIODRIVER=dummy（它会关掉音频链路）");
            c.setEnvVars(cleaned);
        }
    }

    /** 安装 box64（x86-64 → ARM64 翻译器）。原版靠安装向导，这里自动做。 */
    private void installBox64() {
        try {
            File rootDir = com.winlator.xenvironment.RootFS.find(context).getRootDir();
            // 注意：box64 解包到 usr/local/bin，不是 usr/bin。路径写错会导致每次
            // 都重新解包，把已经修补过的解释器路径又覆盖回旧包名。
            File box64 = new File(rootDir, "usr/local/bin/box64");
            if (box64.isFile() && box64.length() > 1024) {
                log("box64 已存在: " + box64.length() + " bytes");
                return;
            }

            com.winlator.core.GeneralComponents.extractFile(
                    com.winlator.core.GeneralComponents.Type.BOX64,
                    context,
                    com.winlator.core.DefaultVersion.BOX64,
                    com.winlator.core.DefaultVersion.BOX64);

            // 关键：标记为“已安装当前版本”，否则启动时会被重新解包，覆盖掉我们修补过的解释器路径
            android.content.SharedPreferences sp =
                    androidx.preference.PreferenceManager.getDefaultSharedPreferences(context);
            sp.edit()
                    .putString("box64_version", com.winlator.core.DefaultVersion.BOX64)
                    .putString("current_box64_version", com.winlator.core.DefaultVersion.BOX64)
                    .apply();

            File real = new File(rootDir, "usr/local/bin/box64");
            log("box64 解包完成, 实际路径存在=" + real.isFile() + " size=" + (real.isFile() ? real.length() : 0));
        } catch (Exception e) {
            log("box64 安装失败: " + e);
        }
    }

    // ==================== 包名适配（关键） ====================

    /** 旧的写死包名，rootfs 里大量二进制把它编译进了 PT_INTERP */
    private static final String OLD_PKG_PREFIX = "/data/data/com.winlator";
    /** 同上，用于改写 .rodata 里编译期写死的 rootfs 路径 */
    private static final String LEGACY_ROOTFS = "/data/data/com.winlator";
    private static final String NEW_ROOTFS = "/data/data/com.ugcc.gpt";
    /**
     * 我们自己的解释器入口。用 /data/user/0 而不是 /data/data：
     * 前者是应用命名空间里的规范路径，后者在部分系统上不一定可达。
     */
    private static final String NEW_INTERP = "/data/user/0/com.ugcc.gpt/files/ld.so";
    /**
     * 早期版本写进 PT_INTERP 的旧值。判定逻辑不靠精确匹配：
     * 只要解释器指向 /files/ld.so 但不是 NEW_INTERP，就重写。
     */
    private static final String LEGACY_INTERP = "/files/ld.so";
    private static final String LD_SO_TARGET = "rootfs/lib/ld-linux-aarch64.so.1";
    private static final String KEY_INTERP_DONE = "interp_patched";

    /**
     * rootfs 里的可执行文件（box64、wineserver、以及大量 .so）把解释器路径写死为
     * /data/data/com.winlator/files/rootfs/lib/ld-linux-aarch64.so.1。
     * 包名一变，内核就找不到解释器，进程直接起不来。
     * 这里建立一个短路径符号链接，并就地改写所有 ELF 的 PT_INTERP。
     *
     * 公开给启动流程调用：组件可能在容器创建之后重新解包 box64，
     * 所以「每次启动游戏前」都要过一遍，不能只靠首次准备。
     */
    public void patchRootfsInterp() {
        try {
            File rootDir = com.winlator.xenvironment.RootFS.find(context).getRootDir();
            String rfsVersion = String.valueOf(com.winlator.xenvironment.RootFS.find(context).getVersion());

            ensureLoaderLink();

            File realLd = new File(rootDir, "usr/lib/ld-linux-aarch64.so.1");
            if (!realLd.isFile()) {
                log("警告：找不到真正的 ld-linux-aarch64.so.1，路径 " + realLd);
            }

            // 不做「修补过就跳过」的守卫：box64 有可能被重新解包覆盖，
            // 每次启动都过一遍才安全。只扫可执行位为真的文件，跳过海量 .so/.dll。
            int[] stat = new int[]{0, 0, 0, 0}; // 扫描 / 命中 / 已修补 / 失败
            long t0 = System.currentTimeMillis();
            walkAndPatch(rootDir, stat);
            log("解释器修补: 扫描=" + stat[0] + " 命中=" + stat[1]
                    + " 已修补=" + stat[2] + " 失败=" + stat[3]
                    + " 耗时=" + (System.currentTimeMillis() - t0) + "ms");

            // 关键文件单独校验，失败必须能看见
            File box64 = new File(rootDir, "usr/local/bin/box64");
            String box64Interp = readElfInterp(box64);
            log("box64 解释器=" + box64Interp
                    + (NEW_INTERP.equals(box64Interp) ? " [OK]" : " [未修补!]"));
        } catch (Exception e) {
            log("解释器修补异常: " + e);
        }
    }

    /**
     * 只修真正会被内核直接 exec 的那几个 AArch64 二进制。
     * 不做全盘遍历——rootfs 里 .wine/dosdevices/z: 指向 /，遍历会顺着符号链接
     * 无限递归，把启动线程卡死。wine 自身是 x86-64，由 box64 模拟执行，
     * 解释器由 box64 负责，不需要改 PT_INTERP。
     */
    /**
     * 建 /files/ld.so → rootfs 里真实存在的加载器。
     *
     * 踩过的坑：rootfs 的加载器在 usr/lib/ld-linux-aarch64.so.1，但早期代码把链接
     * 写成了 rootfs/lib/...（该路径不存在）。悬空软链接会让 exec 直接报
     * error=2 No such file or directory，看起来像"二进制不存在"，实际是解释器找不到。
     * 这里每次启动都探测四种常见路径并重建，悬空链接一并修正。
     */
    private void ensureLoaderLink() {
        File ldLink = new File(context.getFilesDir(), "ld.so");
        String target = null;
        for (String rel : new String[]{"rootfs/lib/ld-linux-aarch64.so.1",
                "rootfs/usr/lib/ld-linux-aarch64.so.1",
                "rootfs/lib64/ld-linux-aarch64.so.1",
                "rootfs/usr/lib64/ld-linux-aarch64.so.1"}) {
            if (new File(context.getFilesDir(), rel).exists()) { target = rel; break; }
        }
        if (target == null) {
            log("警告：rootfs 里没有 ld-linux-aarch64.so.1，保持现有链接");
            return;
        }
        // 附带修一个历史坑：部分二进制（assets/box64/box64-39bit）的 PT_INTERP 段只有
        // 26 字节，内容被截成 "/data/data/com.ugcc.gpt/l"。段长不够写新路径，
        // 内核按 26 字节读到截断串 → exec 报 ENOENT。这里直接把 "l" 做成指向加载器的链接。
        ensureShortLoaderLink(target);

        String current = null;
        try {
            current = android.system.Os.readlink(ldLink.getAbsolutePath());
        } catch (Exception ignored) { }
        if (target.equals(current)) return;
        try {
            ldLink.delete();
        } catch (Exception ignored) { }
        try {
            android.system.Os.symlink(target, ldLink.getAbsolutePath());
            log("解释器链接已指向: " + target + "（原=" + current + "）");
        } catch (Exception e) {
            log("创建解释器链接失败: " + e);
        }
    }

    /**
     * /data/data/<pkg>/l → 真实加载器（给 PT_INTERP 段太短、写不进长路径的二进制用）。
     *
     * 注意相对路径的基准：链接在 /data/data/<pkg>/ 下，rootfs 在 files/rootfs，
     * 所以目标必须带 "files/" 前缀；少这一层就会解析到 /data/data/<pkg>/rootfs/...
     * （不存在）→ exec 依旧 ENOENT。这个坑踩过一次。
     */
    private void ensureShortLoaderLink(String target) {
        try {
            File shortLink = new File("/data/data/" + context.getPackageName() + "/l");
            String linkTarget = "files/" + target;
            String current = null;
            try { current = android.system.Os.readlink(shortLink.getAbsolutePath()); } catch (Exception ignored) { }
            if (linkTarget.equals(current)) return;
            if (current != null) shortLink.delete();
            android.system.Os.symlink(linkTarget, shortLink.getAbsolutePath());
            log("短解释器链接已建: " + shortLink.getAbsolutePath() + " -> " + linkTarget);
        }
        catch (Exception e) {
            log("短解释器链接失败: " + e);
        }
    }

    /**
     * 补齐 box64 用的 x86-64 glibc。
     *
     * box64 的 BOX64_LD_LIBRARY_PATH 指向 rootfs/lib/x86_64-linux-gnu，
     * wine 的 ntdll.so（x86-64）DT_NEEDED 里有 libc.so.6，这个目录缺库时
     * dlopen 直接失败，最终表现为 "could not load kernel32.dll, status c0000135"。
     * 这些库随 APK 放在 assets/x86libs，首次运行拷进 rootfs（目标已存在且大小一致就跳过）。
     */
    private void installX86Libs() {
        try {
            File dir = new File(com.winlator.xenvironment.RootFS.find(context).getRootDir(),
                    "lib/x86_64-linux-gnu");
            if (!dir.isDirectory() && !dir.mkdirs()) {
                log("x86 库目录创建失败: " + dir);
                return;
            }
            String[] names = context.getAssets().list("x86libs");
            if (names == null || names.length == 0) {
                log("assets/x86libs 为空，跳过");
                return;
            }
            int copied = 0;
            for (String name : names) {
                File dst = new File(dir, name);
                try (java.io.InputStream in = context.getAssets().open("x86libs/" + name)) {
                    if (dst.isFile() && dst.length() == in.available()) continue;
                    try (java.io.FileOutputStream out = new java.io.FileOutputStream(dst)) {
                        byte[] buf = new byte[1 << 16];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    }
                    com.winlator.core.FileUtils.chmod(dst, 0771);
                    copied++;
                }
            }
            log("x86-64 运行库就绪: 新增/更新 " + copied + " 个（共 " + names.length + "）");
        }
        catch (Exception e) {
            log("安装 x86-64 运行库失败: " + e);
        }
    }

    public void patchCriticalBinaries() {
        try {
            File rootDir = com.winlator.xenvironment.RootFS.find(context).getRootDir();

            ensureLoaderLink();
            installX86Libs();

            int[] stat = new int[]{0, 0, 0, 0};
            for (String rel : CRITICAL_BINARIES) {
                File f = new File(rootDir, rel);
                if (!f.isFile() || f.length() <= 64) continue;
                stat[0]++;
                int r = patchElfInterp(f, stat);
                if (r == 1) stat[2]++;
                else if (r == -1) stat[3]++;
            }
            log("关键二进制修补: 检查=" + stat[0] + " 已修补=" + stat[2]
                    + " 失败=" + stat[3]
                    + " | box64 解释器=" + readElfInterp(new File(rootDir, "usr/local/bin/box64")));

            // 音频链之外还有 165 个文件写死了旧包名，这里只修会让音频彻底失声的那几个
            patchRootfsPackagePaths(rootDir.getAbsolutePath());
        } catch (Throwable t) {
            log("关键二进制修补异常: " + t);
        }
    }

    /**
     * rootfs 自带的 wine 把 Windows DLL 放在 opt/wine/lib/wine/x86_64-windows，
     * 但 box64 下新起的进程解析 \??\C:\windows\system32\*.dll 时只查 prefix 里的
     * system32 目录，而 prefix 由 wineboot 建、默认是空的，于是每个新进程都在
     * kernel32 上失败（c0000135）。这里把 DLL / EXE / DRV 软链接进 system32。
     * 每次启动都补一遍：链接开销很小，且能修复旧版本装过的设备。
     */
    /**
     * 找出真正的 Wine prefix。
     * 不能写死 home/xuser —— 设备上实际建出来的是 home/xuser-1（用户名被占用时会加序号），
     * 写死的话所有针对 prefix 的修补（system32 链接、存档路径）全都静默跳过。
     */
    public static File findWinePrefix(File rootDir) {
        File direct = new File(rootDir, "home/xuser/.wine");
        if (direct.isDirectory()) return direct;
        File home = new File(rootDir, "home");
        File[] users = home.listFiles();
        if (users == null) return direct;
        for (File u : users) {
            File p = new File(u, ".wine");
            if (p.isDirectory()) return p;
        }
        return direct;   // 还没有 prefix，返回默认路径供上层建
    }

    public void linkSystemDlls() {
        try {
            File rootDir = com.winlator.xenvironment.RootFS.find(context).getRootDir();
            File prefix = findWinePrefix(rootDir);
            if (prefix == null) { log("system32 链接: 找不到 prefix 路径，跳过"); return; }

            // 关键：绝不能在没有注册表的情况下先把 system32 建出来。
            //
            // wine 判断「这个 prefix 是否已初始化」看的是 system.reg 能不能读。
            // 一旦 drive_c/windows/system32 存在而 system.reg 不存在，wine 会认为
            // prefix 存在但损坏，读不到 #arch 就按 win32 处理，然后：
            //   system.reg is not a valid registry file
            //   wine: '<prefix>' is a 32-bit installation, it cannot support 64-bit applications.
            //   guest 进程退出, status=1
            // PA64.exe 是 64 位程序，直接起不来。
            //
            // 所以顺序必须是 wineboot 先建 prefix，我们再把 DLL 链进去。
            // prefix 还没建的这一轮就先放过，下一次启动再补 —— 链接是幂等的。
            java.io.File reg = new java.io.File(prefix, "system.reg");
            String regHead = "";
            if (reg.isFile()) {
                // 只看开头：system.reg 可能上兆，没必要整份读进内存
                byte[] head = new byte[32];
                int n = 0;
                try (java.io.FileInputStream in = new java.io.FileInputStream(reg)) {
                    n = in.read(head);
                }
                catch (Throwable ignored) { }
                if (n > 0) regHead = new String(head, 0, n, java.nio.charset.StandardCharsets.UTF_8);
            }

            if (!regHead.startsWith("WINE REGISTRY")) {
                if (prefix.isDirectory()) {
                    // 已经有目录但没有可用注册表：这是被旧版本预建坏掉的 prefix，
                    // 留着只会让 wine 一直按 32 位处理，需要清掉重建。
                    //
                    // 但 prefix 里有玩家的存档（AppData/Local/Introversion/…），
                    // 直接 delete 就是「更新一次进度清零」。所以先备份到
                    // files/save-backup（在 prefix 之外），重建后由 restoreSaves 还原。
                    log("system32 链接: prefix 注册表缺失或损坏，备份存档后清除重建");
                    deletePrefixSafely(context, prefix);
                }
                else {
                    log("system32 链接: prefix 尚未建立，等 wineboot 建好后再补");
                }
                return;
            }

            // prefix 是有效的：如果之前在重建时备份过存档，这里补回去。
            // 必须是「只补缺失」——prefix 里已经有新存档时不能覆盖。
            restoreSaves(context, prefix);

            File system32 = new File(prefix, "drive_c/windows/system32");
            if (!system32.exists() && !system32.mkdirs()) {
                log("system32 链接: 无法创建 " + system32);
                return;
            }
            File srcDir = new File(rootDir, "opt/wine/lib/wine/x86_64-windows");
            File[] entries = srcDir.listFiles();
            if (entries == null) { log("system32 链接: 找不到 " + srcDir); return; }

            int linked = 0, skipped = 0, failed = 0;
            for (File entry : entries) {
                String name = entry.getName().toLowerCase(java.util.Locale.ROOT);
                if (!name.endsWith(".dll") && !name.endsWith(".exe")
                        && !name.endsWith(".drv") && !name.endsWith(".sys")) continue;
                File target = new File(system32, entry.getName());
                if (target.exists()) { skipped++; continue; }
                try {
                    java.nio.file.Files.createSymbolicLink(target.toPath(), entry.toPath());
                    linked++;
                } catch (Throwable t) {
                    failed++;
                }
            }
            log("system32 链接: 新建=" + linked + " 已存在=" + skipped + " 失败=" + failed);
        } catch (Throwable t) {
            log("system32 链接异常: " + t);
        }
    }

    /**
     * prefix 的注册表里 Explorer\Shell Folders 是 wineboot 首次初始化时固化的：
     * 那时拿到的 Windows 用户名可能不是 xuser（Wine 会回退到 Android 进程用户名
     * u0_xxxxx），于是 Shell Folders 里 "Personal" 指向 C:/users/u0_xxxxx/Documents，
     * 而 USERPROFILE 仍是 C:/users/xuser。
     * Prison Architect 用 SHGetFolderPath(CSIDL_APPDATA/CSIDL_PERSONAL) 定位存档：
     * 保存写进 xuser 那套目录，读存档列表却扫 u0_xxxxx 那套空目录 —— 存完看不到。
     * 这里把注册表里所有 C:/users/<旧名>\ 统一改回 xuser，并补齐对应目录。
     */
    public void fixUserShellFolders() {
        try {
            File rootDir = com.winlator.xenvironment.RootFS.find(context).getRootDir();
            File prefix = findWinePrefix(rootDir);
            if (prefix == null || !prefix.isDirectory()) { log("用户目录修正: prefix 尚未建立，跳过"); return; }

            int fixed = 0;
            for (String regName : new String[]{"user.reg", "userdef.reg"}) {
                File reg = new File(prefix, regName);
                if (!reg.isFile()) continue;
                String text = com.winlator.core.FileUtils.readString(reg);
                if (text == null) continue;
                String patched = USER_FOLDER_RE.matcher(text).replaceAll("C:\\\\\\\\users\\\\\\\\xuser\\\\\\\\");
                if (!patched.equals(text)) {
                    com.winlator.core.FileUtils.writeString(reg, patched);
                    fixed++;
                }
            }

            String[] wanted = {
                    "Documents", "Desktop", "Downloads", "Pictures", "Music", "Videos",
                    "Saved Games", "Contacts", "Links", "Searches", "Favorites",
                    "AppData/Local", "AppData/Roaming", "AppData/LocalLow",
                    "AppData/Local/Temp", "AppData/Local/Introversion",
            };
            int made = 0;
            File userDir = new File(prefix, "drive_c/users/xuser");
            for (String sub : wanted) {
                File dir = new File(userDir, sub);
                if (!dir.exists() && dir.mkdirs()) made++;
            }
            log("用户目录修正: 注册表改写=" + fixed + " 新建目录=" + made);
        } catch (Throwable t) {
            log("用户目录修正异常: " + t);
        }
    }

    /** 匹配 C:/users/u0_<hex>/ 形式（注册表里写作反斜杠，见下方常量字面量）。 */
    private static final java.util.regex.Pattern USER_FOLDER_RE =
            java.util.regex.Pattern.compile("C:\\\\\\\\users\\\\\\\\u0_[0-9a-fA-F]+\\\\\\\\");

    /**
     * rootfs 里有一批二进制在编译时就写进了 .rodata：
     * wineserver 的 socket 目录、wine 客户端的 server 目录、ifaddrs 目录。
     * 包名一改，它们就指向不存在的路径，wine 直接起不来。
     * 这里把这些字符串原地改写成我们自己的路径（长度不同，靠字符串后面的对齐零字节兜底）。
     */
    public void patchHardcodedPaths() {
        try {
            File rootDir = com.winlator.xenvironment.RootFS.find(context).getRootDir();

            // One-time guard: walks ~1700 files under opt/wine reading every binary.
            // Repeating it on every launch costs seconds for no benefit.
            final String stamp = "v2";
            final File marker = new File(rootDir, ".paths_patched");
            try {
                if (marker.isFile()) {
                    String prev = new String(java.nio.file.Files.readAllBytes(marker.toPath()), "UTF-8").trim();
                    if (stamp.equals(prev)) { log("path patch: already done, skipped"); return; }
                }
            } catch (Throwable ignored) { }
            int[] stat = new int[]{0, 0, 0, 0}; // 扫描 / 命中 / 改写 / 失败
            long t0 = System.currentTimeMillis();

            File wineDir = new File(rootDir, "opt/wine");
            if (wineDir.isDirectory()) walkPatch(wineDir, stat, 0);

            // 兜底：固定清单里可能有 opt/wine 之外的文件
            for (String rel : PATH_PATCH_FILES) {
                File f = new File(rootDir, rel);
                if (!f.isFile()) continue;
                stat[0]++;
                int r = rewritePaths(f);
                if (r < 0) stat[3]++;
                else if (r > 0) { stat[1]++; stat[2] += r; }
            }

            // 图形驱动目录：vortek / gladio 的 .so 以及 Vulkan ICD 清单同样可能写死旧包名路径，
            // 之前只覆盖 opt/wine，驱动层漏掉了。
            File[] extraDirs = {
                    new File(rootDir, "usr/lib"),
                    new File(rootDir, "usr/share/vulkan/icd.d"),
                    new File(rootDir, "usr/local/lib")
            };
            for (File d : extraDirs) {
                if (d.isDirectory()) walkPatchDrivers(d, stat, 0);
            }

            log("硬编码路径修补: 扫描=" + stat[0] + " 命中=" + stat[1]
                    + " 改写=" + stat[2] + " 失败=" + stat[3]
                    + " 耗时=" + (System.currentTimeMillis() - t0) + "ms");

            try {
                marker.delete();
                java.nio.file.Files.write(marker.toPath(), stamp.getBytes("UTF-8"));
            } catch (Throwable ignored) { }
        } catch (Throwable t) {
            log("硬编码路径修补异常: " + t);
        }
    }

    /**
     * 只扫驱动相关文件（.so / .json），跳过其余内容。
     * usr/lib 下文件数量大且多是运行库，全量读写会让首次启动明显变慢，
     * 而真正可能写死 rootfs 路径的只有图形驱动本体和 Vulkan ICD 清单。
     */
    private void walkPatchDrivers(File dir, int[] stat, int depth) {
        if (depth > 6) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) {
                if (!isSymlink(f)) walkPatchDrivers(f, stat, depth + 1);
            } else if (f.isFile()) {
                String name = f.getName();
                boolean relevant = name.contains(".so") || name.endsWith(".json");
                if (!relevant) continue;
                long len = f.length();
                if (len <= 64 || len > 8L * 1024 * 1024) continue;
                stat[0]++;
                int r = rewritePaths(f);
                if (r < 0) stat[3]++;
                else if (r > 0) { stat[1]++; stat[2] += r; }
            }
        }
    }

    private void walkPatch(File dir, int[] stat, int depth) {        if (depth > 8) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) {
                if (!isSymlink(f)) walkPatch(f, stat, depth + 1);
            } else if (f.isFile() && f.length() > 64) {
                stat[0]++;
                int r = rewritePaths(f);
                if (r < 0) stat[3]++;
                else if (r > 0) { stat[1]++; stat[2] += r; }
            }
        }
    }

    private static boolean isSymlink(File f) {
        try {
            File canon = f.getParentFile() == null ? f : new File(f.getParentFile().getCanonicalFile(), f.getName());
            return !canon.getCanonicalFile().equals(canon.getAbsoluteFile());
        } catch (Exception e) {
            return true;
        }
    }

    /** 编译期就写死了旧包名 rootfs 路径的文件（相对 rootfs） */
    private static final String[] PATH_PATCH_FILES = {
            "opt/wine/bin/wineserver",
            "opt/wine/lib/wine/x86_64-unix/ntdll.so",
            "opt/wine/lib/wine/x86_64-unix/nsiproxy.so"
    };

    /** 把一个文件里所有旧 rootfs 路径原地改写；返回改写条数，-1 表示失败 */
    private int rewritePaths(File file) {
        RandomAccessFile raf = null;
        try {
            byte[] needle = LEGACY_ROOTFS.getBytes("UTF-8");
            byte[] repl = NEW_ROOTFS.getBytes("UTF-8");
            int delta = repl.length - needle.length;
            // 包名长度是刻意选成 12 位的，所以这里 delta 恒为 0：
            // 等长原地覆盖，不需要任何空白，也不会破坏相邻字符串。
            if (delta < 0) return 0;

            raf = new RandomAccessFile(file, "rw");
            long flen = raf.length();
            if (flen > 32L * 1024 * 1024) return 0;
            byte[] data = new byte[(int) flen];
            raf.seek(0);
            raf.readFully(data);

            List<Integer> hits = new ArrayList<>();
            for (int i = 0; i + needle.length <= data.length; i++) {
                if (data[i] != needle[0]) continue;
                boolean ok = true;
                for (int j = 1; j < needle.length; j++) {
                    if (data[i + j] != needle[j]) { ok = false; break; }
                }
                if (ok) hits.add(i);
            }
            if (hits.isEmpty()) return 0;

            int count = 0;
            if (delta == 0) {
                // 等长：只覆盖前缀那 23 个字节，后面一个字节都不碰
                for (int idx = hits.size() - 1; idx >= 0; idx--) {
                    raf.seek(hits.get(idx));
                    raf.write(repl);
                    count++;
                }
                return count;
            }

            for (int idx = hits.size() - 1; idx >= 0; idx--) {
                int off = hits.get(idx);
                int e = off;
                while (e < data.length && data[e] != 0) e++;
                int tailLen = e - off - needle.length;
                if (tailLen < 0) continue;
                int slack = 0;
                int k = e + 1;
                while (k < data.length && data[k] == 0) { slack++; k++; }
                if (slack < delta) continue;

                int total = needle.length + delta + tailLen + 1 + (slack - delta);
                byte[] buf = new byte[total];
                System.arraycopy(repl, 0, buf, 0, repl.length);
                System.arraycopy(data, off + needle.length, buf, repl.length, tailLen);

                raf.seek(off);
                raf.write(buf);
                count++;
            }
            return count;
        } catch (Exception ex) {
            log("路径改写失败 " + file.getName() + ": " + ex);
            return -1;
        } finally {
            if (raf != null) try { raf.close(); } catch (Exception ignored) { }
        }
    }

    /** 会被直接 exec 的 AArch64 可执行文件（相对 rootfs） */
    private static final String[] CRITICAL_BINARIES = {
            "usr/local/bin/box64",
            "usr/local/bin/winpreexec",
            "usr/bin/locale",
            "usr/bin/localedef",
            "usr/lib/libc.so.6"
    };

    /**
     * rootfs 里有 165 个文件把旧包名的 rootfs 路径编译进了字节里。
     *
     * 其中音频链上的几个是致命的：
     *   usr/lib/libasound.so.2.0.0 → ALSA 配置目录、dmix 临时目录
     *   usr/lib/libpulse.so.0.24.3 / etc/pulse/client.conf → PulseAudio 的 socket 与模块目录
     * 换包名之后这些路径全部指向不存在的 /data/data/com.winlator/files/rootfs/...，
     * 于是 winealsa 读不到 alsa.conf、建不出 dmix 目录，只能在 WINEDEBUG 下安静地失败。
     * 表现就是"注册表写了 alsa、ALSAServer 也起来了，但游戏一点声音都没有"。
     *
     * patchElfInterp 只改 PT_INTERP 段，管不到这些 .rodata 字符串，所以单独处理。
     * LEGACY_ROOTFS 和 NEW_ROOTFS 等长，可以原地等长替换，不破坏 ELF 布局。
     *
     * @return 实际改写的文件数，-1 表示包名长度不一致无法原地替换
     */
    private int patchRootfsPackagePaths(String rootDirPath) {
        byte[] from = (LEGACY_ROOTFS + "/files/rootfs").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] to = (NEW_ROOTFS + "/files/rootfs").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (from.length != to.length) return -1;

        int changed = 0, missing = 0, failed = 0, scanned = 0;
        for (String rel : PKG_PATH_FILES) {
            File f = new File(rootDirPath, rel);
            if (!f.isFile() || f.length() <= 0) { missing++; continue; }
            try {
                scanned++;
                if (replaceInFile(f, from, to) > 0) changed++;
            }
            catch (Throwable t) {
                failed++;
            }
        }

        // alsa.conf 就在上面的 PKG_PATH_FILES 里，已经按 from → to 正向改写了。
        // 不要再对它做任何「恢复成旧包名」的反向操作 —— 1217 那样做过一次，
        // 结果 pcm.!default 消失、winealsa 报 Unknown PCM default、声音全没了。

        log("音频路径修补: 已改写=" + changed + " 扫描=" + scanned + " 缺失=" + missing
                + " 失败=" + failed
                + " | 换名 " + new String(from, java.nio.charset.StandardCharsets.UTF_8)
                + " -> " + new String(to, java.nio.charset.StandardCharsets.UTF_8));
        return changed;
    }

    /** 原地等长字节替换，返回替换处数；不改变文件长度与权限 */
    private static int replaceInFile(File f, byte[] from, byte[] to) throws java.io.IOException {
        if (from.length != to.length) throw new IllegalArgumentException("长度必须一致");
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "rw")) {
            long len = raf.length();
            if (len > 32L * 1024 * 1024) return 0;   // 异常大的文件不动
            byte[] data = new byte[(int) len];
            raf.seek(0);
            raf.readFully(data);

            int count = 0;
            int end = data.length - from.length;
            for (int i = 0; i <= end; i++) {
                if (data[i] != from[0]) continue;
                int j = 1;
                while (j < from.length && data[i + j] == from[j]) j++;
                if (j != from.length) continue;
                System.arraycopy(to, 0, data, i, to.length);
                count++;
                i += from.length - 1;
            }
            if (count == 0) return 0;

            raf.seek(0);
            raf.write(data);
            return count;
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // 存档保护
    //
    // 症结：linkSystemDlls() 里一旦判定 system.reg 不可读，会 FileUtils.delete(prefix)
    // 整个删掉。prefix 正是存档所在地：
    //   prefix/drive_c/users/xuser/AppData/Local/Introversion/Prison Architect/
    // 所以那个「修复」等于把玩家的进度一起修没了。
    //
    // 现在改成：删之前先把存档和相关配置拷到 prefix 外面的独立目录，
    // 重建后再拷回去。备份目录不在 prefix 里，删 prefix 不会波及。
    // ─────────────────────────────────────────────────────────────────────

    /** 相对于 prefix 的存档与配置路径 */
    private static final String[] SAVE_RELATIVE_PATHS = {
            "drive_c/users/xuser/AppData/Local/Introversion",
            "drive_c/users/xuser/AppData/Roaming/Introversion",
            "drive_c/users/xuser/Documents/Introversion",
            "drive_c/users/xuser/Saved Games",
            "drive_c/users/xuser/Documents/My Games",
    };

    private static final String SAVE_BACKUP_DIR = "save-backup";

    private static File saveBackupRoot(Context context) {
        return new File(context.getFilesDir(), SAVE_BACKUP_DIR);
    }

    /**
     * 把 prefix 里的存档拷到 prefix 之外的备份目录。
     * @return 备份下来的顶层条目数；0 表示没有存档可备份
     */
    public static int backupSaves(Context context, File prefix) {
        if (prefix == null || !prefix.isDirectory()) return 0;
        File backupRoot = saveBackupRoot(context);
        int copied = 0;
        for (String rel : SAVE_RELATIVE_PATHS) {
            File src = new File(prefix, rel);
            if (!src.exists()) continue;
            File dst = new File(backupRoot, rel);
            try {
                // 备份目录里已有的不覆盖：那是更早、可能更完整的版本
                if (dst.exists()) continue;
                if (src.isDirectory()) {
                    copyDirRec(src, dst);
                }
                else {
                    dst.getParentFile().mkdirs();
                    copyFile(src, dst);
                }
                copied++;
            }
            catch (Throwable t) {
                android.util.Log.w("PASave", "备份失败 " + rel + ": " + t);
            }
        }
        if (copied > 0) {
            android.util.Log.e("PASave", "存档已备份 " + copied + " 项到 " + backupRoot);
            try { com.winlator.debug.DebugLog.e("Save", "存档已备份 " + copied + " 项"); }
            catch (Throwable ignored) { }
        }
        return copied;
    }

    /**
     * 把备份目录里的存档还原回 prefix。只补缺失的，不覆盖新存档。
     * @return 还原的顶层条目数
     */
    public static int restoreSaves(Context context, File prefix) {
        if (prefix == null || !prefix.isDirectory()) return 0;
        File backupRoot = saveBackupRoot(context);
        if (!backupRoot.isDirectory()) return 0;
        int restored = 0;
        for (String rel : SAVE_RELATIVE_PATHS) {
            File src = new File(backupRoot, rel);
            if (!src.exists()) continue;
            File dst = new File(prefix, rel);
            try {
                // 目标已存在就说明这一轮重建后已经有内容（可能是玩家刚存的），不覆盖
                if (dst.exists()) continue;
                dst.getParentFile().mkdirs();
                if (src.isDirectory()) {
                    copyDirRec(src, dst);
                }
                else {
                    copyFile(src, dst);
                }
                restored++;
            }
            catch (Throwable t) {
                android.util.Log.w("PASave", "还原失败 " + rel + ": " + t);
            }
        }
        if (restored > 0) {
            android.util.Log.e("PASave", "存档已还原 " + restored + " 项");
            try { com.winlator.debug.DebugLog.e("Save", "存档已还原 " + restored + " 项"); }
            catch (Throwable ignored) { }
        }
        return restored;
    }

    /** 删除 prefix 前调用：有存档就先备份，没存档返回 false 也不影响删除 */
    public static void deletePrefixSafely(Context context, File prefix) {
        if (prefix == null || !prefix.isDirectory()) return;
        int backed = backupSaves(context, prefix);
        android.util.Log.e("PASave", "重建 prefix：已备份 " + backed + " 项存档，开始删除 " + prefix);
        try { com.winlator.debug.DebugLog.e("Save", "重建 prefix：已备份 " + backed + " 项存档"); }
        catch (Throwable ignored) { }
        com.winlator.core.FileUtils.delete(prefix);
    }

    private static void copyFile(File src, File dst) throws java.io.IOException {
        try (java.io.FileInputStream in = new java.io.FileInputStream(src);
             java.io.FileOutputStream out = new java.io.FileOutputStream(dst)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static void copyDirRec(File srcDir, File dstDir) throws java.io.IOException {
        if (!dstDir.exists() && !dstDir.mkdirs()) throw new java.io.IOException("mkdirs 失败 " + dstDir);
        File[] kids = srcDir.listFiles();
        if (kids == null) return;
        for (File kid : kids) {
            File target = new File(dstDir, kid.getName());
            if (kid.isDirectory()) copyDirRec(kid, target);
            else copyFile(kid, target);
        }
    }

    /** walkAndPatch 用不到，单独列出音频链上必须正确的文件 */    private static final String[] PKG_PATH_FILES = {
            "usr/lib/libasound.so.2.0.0",
            "usr/lib/libpulse.so.0.24.3",
            "usr/lib/libpulsecommon-17.0.so",
            "etc/pulse/client.conf",
            "etc/pulse/daemon.conf",
            "etc/ld.so.cache",
            // 这一份是声音的来源：它 @hooks 加载 android_aserver.conf，
            // 而那个文件定义了 pcm.!default { type android_aserver }，
            // 把 ALSA 请求转发到 ALSAServer → AudioTrack。
            // 不改它就会报 Unknown PCM default，游戏完全没声音。
            "usr/share/alsa/alsa.conf",
    };

    private void walkAndPatch(File dir, int[] stat) {
        walkAndPatch(dir, stat, 0);
    }

    private void walkAndPatch(File dir, int[] stat, int depth) {
        // 深度上限：rootfs 里存在 .wine/dosdevices/z: -> / 这类符号链接，
        // 不设上限会无限递归。
        if (depth > 12) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) {
                walkAndPatch(f, stat, depth + 1);
            } else if (f.isFile() && f.length() > 64 && f.canExecute()) {
                stat[0]++;
                int r = patchElfInterp(f, stat);
                if (r == 1) stat[2]++;
                else if (r == -1) stat[3]++;
            }
        }
    }

    /** 只读解析 ELF 的 PT_INTERP，不做修改；用于修补后的校验 */
    private String readElfInterp(File file) {
        if (file == null || !file.isFile()) return "(文件不存在)";
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "r")) {
            byte[] ident = new byte[16];
            raf.readFully(ident);
            if (ident[0] != 0x7f || ident[1] != 'E' || ident[2] != 'L' || ident[3] != 'F') return "(非 ELF)";
            if (ident[4] != 2) return "(非 64 位)";

            byte[] hdr = new byte[48];
            raf.seek(16);
            raf.readFully(hdr);
            long phoff = readLong(hdr, 16);
            int phentsize = readShort(hdr, 38);
            int phnum = readShort(hdr, 40);
            if (phentsize <= 0 || phnum <= 0 || phnum > 4096) return "(头部异常)";

            byte[] ph = new byte[phentsize];
            for (int i = 0; i < phnum; i++) {
                raf.seek(phoff + (long) i * phentsize);
                raf.readFully(ph);
                if ((int) readInt(ph, 0) != 3) continue;

                long pOffset = readLong(ph, 8);
                long pFilesz = readLong(ph, 32);
                if (pFilesz <= 0 || pFilesz > 4096) return "(PT_INTERP 长度异常)";

                byte[] cur = new byte[(int) pFilesz];
                raf.seek(pOffset);
                raf.readFully(cur);
                return new String(cur, 0, indexOfNul(cur), "UTF-8");
            }
            return "(无 PT_INTERP)";
        } catch (Exception e) {
            return "(读取失败: " + e + ")";
        }
    }

    /**
     * 就地改写单个 ELF 的 PT_INTERP。
     * @return 1=已改写, 0=无需处理, -1=需要但放不下/写失败
     */
    private int patchElfInterp(File file, int[] stat) {
        try {
            // 快速预检：PT_INTERP 字符串通常在前 4KB 内，不含旧包名/旧解释器值
            // 就直接跳过，避免对上千个 .so 逐个打开可写句柄。
            boolean dirty = headContains(file, OLD_PKG_PREFIX.getBytes("UTF-8"))
                    || headContains(file, LEGACY_INTERP.getBytes("UTF-8"));
            if (!dirty) return 0;
            stat[1]++;

            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "rw")) {
                byte[] ident = new byte[16];
                raf.readFully(ident);
                if (ident[0] != 0x7f || ident[1] != 'E' || ident[2] != 'L' || ident[3] != 'F') return 0;
                if (ident[4] != 2) return 0; // 只处理 64 位

                byte[] hdr = new byte[48];
                raf.seek(16);
                raf.readFully(hdr);
                long phoff = readLong(hdr, 16);     // e_phoff   在 0x20
                int phentsize = readShort(hdr, 38); // e_phentsize 在 0x36
                int phnum = readShort(hdr, 40);     // e_phnum   在 0x38
                if (phentsize <= 0 || phnum <= 0 || phnum > 4096) return 0;

                byte[] ph = new byte[phentsize];
                for (int i = 0; i < phnum; i++) {
                    raf.seek(phoff + (long) i * phentsize);
                    raf.readFully(ph);
                    if ((int) readInt(ph, 0) != 3) continue; // PT_INTERP

                    long pOffset = readLong(ph, 8);
                    long pFilesz = readLong(ph, 32);
                    if (pFilesz <= 0 || pFilesz > 4096) return -1;

                    byte[] cur = new byte[(int) pFilesz];
                    raf.seek(pOffset);
                    raf.readFully(cur);
                    String curStr = new String(cur, 0, indexOfNul(cur), "UTF-8");
                    if (NEW_INTERP.length() + 1 > pFilesz) {
                        // 段太短，写不进新路径：保持原样，靠 /data/data/<pkg>/l 短链接兜底
                        log("解释器段太短(" + pFilesz + "B)，保留原值: " + curStr + " @ " + file.getName());
                        return 0;
                    }

                    if (curStr.equals(NEW_INTERP)) return 0;
                    boolean isOurs = curStr.startsWith(OLD_PKG_PREFIX)
                            || (curStr.startsWith("/data/") && curStr.endsWith(LEGACY_INTERP));
                    if (!isOurs) return 0;
                    if (NEW_INTERP.length() + 1 > pFilesz) {
                        log("放不下: " + file.getAbsolutePath() + " 段长=" + pFilesz);
                        return -1;
                    }

                    // 整段清零再写，必须保证最后一个字节是 NUL：
                    // 内核要求 PT_INTERP 段末尾为 0，否则 execve 直接失败。
                    byte[] out = new byte[(int) pFilesz];
                    byte[] nb = NEW_INTERP.getBytes("UTF-8");
                    System.arraycopy(nb, 0, out, 0, nb.length);
                    raf.seek(pOffset);
                    raf.write(out);
                    return 1;
                }
                return 0;
            }
        } catch (Exception e) {
            log("修补失败 " + file.getAbsolutePath() + " : " + e);
            return -1;
        }
    }

    /** 只读文件头部若干字节，判断是否包含指定字节序列 */
    private static boolean headContains(File file, byte[] needle) {
        int len = (int) Math.min(file.length(), 8192);
        if (len < needle.length) return false;
        byte[] buf = new byte[len];
        try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
            int read = 0;
            while (read < len) {
                int n = in.read(buf, read, len - read);
                if (n <= 0) break;
                read += n;
            }
            outer:
            for (int i = 0; i + needle.length <= read; i++) {
                for (int j = 0; j < needle.length; j++) {
                    if (buf[i + j] != needle[j]) continue outer;
                }
                return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    private static int indexOfNul(byte[] b) {
        for (int i = 0; i < b.length; i++) if (b[i] == 0) return i;
        return b.length;
    }

    private static long readLong(byte[] b, int off) {
        long v = 0;
        for (int i = 7; i >= 0; i--) v = (v << 8) | (b[off + i] & 0xFFL);
        return v;
    }

    private static long readInt(byte[] b, int off) {
        long v = 0;
        for (int i = 3; i >= 0; i--) v = (v << 8) | (b[off + i] & 0xFFL);
        return v;
    }

    private static int readShort(byte[] b, int off) {
        return ((b[off + 1] & 0xFF) << 8) | (b[off] & 0xFF);
    }

    /** 写一份诊断日志到应用私有目录，便于用 run-as 读取 */
    private void log(String message) {
        android.util.Log.e("PAProvisioner", message);
        try {
            File f = new File(context.getFilesDir(), "provision.log");
            String line = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(new java.util.Date()) + "  " + message + "\n";
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(f, true)) {
                out.write(line.getBytes("UTF-8"));
            }
        } catch (Exception ignored) { }
    }

    /**
     * 用 assets/pops_compat/pops_api.dll 覆盖游戏目录里那份坏的 pops_api.dll。
     *
     * 原文件的两个缺陷（都是结构性的，Wine/box64 无法绕过）：
     *   1) 导出目录整块为 0，NumberOfFunctions = 0；
     *      而 PA64.exe 按名字导入 POPS_Initialize / POPS_Shutdown / POPS_RunCallbacks 等 8 个，
     *      Wine 报 "No implementation for pops_api.dll.POPS_Initialize"，
     *      PROCESS_ATTACH 阶段直接 EXCEPTION_ACCESS_VIOLATION（c0000005）。
     *   2) .reloc 段没有任何重定位块，无法 rebase；被加载到非 ImageBase 地址后
     *      绝对地址调用全部错位，rip 跳到全零的 .rdata 尾部。
     *
     * 替换件是 tools/pops_compat 编出来的同构 64 位 PE，导出同样 9 个符号，
     * 实现为"登录失败 + 其余空操作"，游戏走离线路径。
     * 原文件另存为 pops_api.dll.orig 便于回溯。
     */
    private void replacePopsApi(File gameDir) {
        File target = new File(gameDir, "pops_api.dll");
        File backup = new File(gameDir, "pops_api.dll.orig");
        try {
            byte[] want;
            try (InputStream in = context.getAssets().open("pops_compat/pops_api.dll")) {
                want = new byte[in.available()];
                int off = 0;
                while (off < want.length) {
                    int n = in.read(want, off, want.length - off);
                    if (n < 0) break;
                    off += n;
                }
            }

            // 已经是替换件就不动（按大小 + 尾部特征判断，避免每次启动都写盘）
            if (target.isFile() && target.length() == want.length) {
                ProcessHelper.paLog("pops_api.dll 已是兼容版本，跳过");
                return;
            }

            if (target.isFile() && !backup.isFile()) {
                if (!target.renameTo(backup)) {
                    // 改名失败就退回复制，至少别丢原文件
                    com.winlator.core.FileUtils.copy(target, backup);
                }
            }

            try (java.io.FileOutputStream out = new java.io.FileOutputStream(target)) {
                out.write(want);
            }
            target.setReadable(true, false);
            ProcessHelper.paLog("pops_api.dll 已替换为兼容版本（原文件 " + backup.getName() + "，"
                    + want.length + " 字节）");
        }
        catch (Exception e) {
            ProcessHelper.paLog("替换 pops_api.dll 失败: " + e);
        }
    }

    /** 把游戏文件按原结构写入 gameDir：先取模块目录（云端下发），没有再回落到 APK assets */
    private void extractAssets(File gameDir, Listener listener) throws IOException {
        if (!gameDir.exists() && !gameDir.mkdirs()) {
            throw new IOException("无法创建目录 " + gameDir);
        }

        // 游戏本体已从 APK 移出（省 419.7 MB），改为走 game 模块下发：
        // modules/game/<同名路径>。assets 里如果还有残留就以模块为准优先用模块。
        File moduleDir = com.winlator.core.AssetSource.gameModuleRoot(context);
        String[] entries = context.getAssets().list(GAME_ASSET_DIR);
        boolean hasAsset = entries != null && entries.length > 0;
        boolean hasModule = moduleDir.isDirectory() && moduleDir.listFiles() != null
                && moduleDir.listFiles().length > 0;

        if (!hasAsset && !hasModule) {
            throw new IOException("游戏文件尚未下载（模块和 APK 里都没有）");
        }
        if (hasModule) {
            log("游戏文件来源：模块 " + moduleDir);
            copyTree(moduleDir, gameDir, listener);
            return;
        }
        log("游戏文件来源：APK assets（模块里没有，回落到内置）");
        long total = countAssetBytes(GAME_ASSET_DIR);
        long[] done = {0};
        copyAssetTree(GAME_ASSET_DIR, gameDir, total, done, listener);
    }

    /** 把模块目录里的游戏文件按原结构拷进 gameDir */
    private void copyTree(File srcDir, File dstDir, Listener listener) throws IOException {
        if (!dstDir.exists() && !dstDir.mkdirs()) throw new IOException("无法创建目录 " + dstDir);
        File[] kids = srcDir.listFiles();
        if (kids == null) return;
        long total = dirBytes(srcDir);
        long[] done = {0};
        copyTreeRec(srcDir, dstDir, total, done, listener);
    }

    private static long dirBytes(File dir) {
        long sum = 0;
        File[] kids = dir.listFiles();
        if (kids == null) return 0;
        for (File k : kids) sum += k.isDirectory() ? dirBytes(k) : k.length();
        return sum;
    }

    private void copyTreeRec(File srcDir, File dstDir, long total, long[] done, Listener listener)
            throws IOException {
        File[] kids = srcDir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            File target = new File(dstDir, k.getName());
            if (k.isDirectory()) {
                if (!target.exists() && !target.mkdirs()) throw new IOException("无法创建 " + target);
                copyTreeRec(k, target, total, done, listener);
                continue;
            }
            if (target.isFile() && target.length() == k.length()) {   // 已经拷过，跳
                done[0] += k.length();
                continue;
            }
            try (InputStream in = new java.io.FileInputStream(k);
                 java.io.OutputStream out = new java.io.FileOutputStream(target)) {
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    done[0] += n;
                    if (listener != null && total > 0) {
                        listener.onProgress((int) Math.min(54, done[0] * 54 / total),
                                "正在释放游戏文件…");
                    }
                }
            }
        }
    }

    private long countAssetBytes(String path) {
        long sum = 0;
        try {
            String[] children = context.getAssets().list(path);
            if (children == null || children.length == 0) {
                // 是文件，读一次长度（assets 无直接 size API）
                try (InputStream in = context.getAssets().open(path)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) sum += n;
                }
            } else {
                for (String child : children) sum += countAssetBytes(path + "/" + child);
            }
        } catch (IOException ignored) { }
        return sum;
    }

    private void copyAssetTree(String assetPath, File targetDir, long total, long[] done, Listener listener) throws IOException {
        String[] children = context.getAssets().list(assetPath);
        if (children == null || children.length == 0) {
            File outFile = new File(targetDir.getParentFile(), targetDir.getName());
            copyAssetFile(assetPath, outFile, total, done, listener);
            return;
        }

        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw new IOException("无法创建目录 " + targetDir);
        }

        for (String child : children) {
            String childAsset = assetPath + "/" + child;
            String[] grand = context.getAssets().list(childAsset);
            File childTarget = new File(targetDir, child);
            if (grand == null || grand.length == 0) {
                copyAssetFile(childAsset, childTarget, total, done, listener);
            } else {
                copyAssetTree(childAsset, childTarget, total, done, listener);
            }
        }
    }

    private void copyAssetFile(String assetPath, File outFile, long total, long[] done, Listener listener) throws IOException {
        File parent = outFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("无法创建目录 " + parent);
        }

        try (InputStream in = context.getAssets().open(assetPath);
             OutputStream out = new FileOutputStream(outFile)) {
            byte[] buffer = new byte[256 * 1024];
            int n;
            int lastPercent = -1;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
                done[0] += n;
                if (total > 0) {
                    int percent = (int) (done[0] * 55 / total);
                    if (percent != lastPercent) {
                        lastPercent = percent;
                        post(listener, percent, "正在释放 " + outFile.getName());
                    }
                }
            }
        }
    }

    private void post(Listener listener, int percent, String detail) {
        main.post(() -> listener.onProgress(percent, detail));
    }

    private void fail(Listener listener, String message) {
        main.post(() -> listener.onError(message));
    }
}
