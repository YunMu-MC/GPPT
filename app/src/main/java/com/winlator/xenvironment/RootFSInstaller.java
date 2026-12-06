package com.winlator.xenvironment;

import android.content.Context;
import android.util.Log;

import androidx.appcompat.app.AppCompatActivity;

import com.winlator.MainActivity;
import com.winlator.R;
import com.winlator.SettingsFragment;
import com.winlator.container.Container;
import com.winlator.container.ContainerManager;
import com.winlator.core.AppUtils;
import com.winlator.core.DownloadProgressDialog;
import com.winlator.core.FileUtils;
import com.winlator.core.PreloaderDialog;
import com.winlator.core.TarCompressorUtils;
import com.winlator.core.WineInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

public abstract class RootFSInstaller {
    public static final byte LATEST_VERSION = 23; // TODO increment it on rootfs update
    public static final byte UPDATE_WINEPREFIX_VERSION = 16; // set it if main wine version change
    public static final String FILENAME = "rootfs.tzst";
    /** 分片清单：存在它就走分片安装（每片不超过 8MB，以后改 ntdll 只重下那一片）。 */
    public static final String PARTS_MANIFEST = "rootfs-parts.json";

    private static void resetContainerRFSVersions(Context context) {
        ContainerManager manager = new ContainerManager(context);
        for (Container container : manager.getContainers()) {
            String rfsVersion = container.getExtra("rfsVersion");
            String wineVersion = container.getWineVersion();
            if (!rfsVersion.isEmpty() && WineInfo.isMainWineVersion(wineVersion) && Short.parseShort(rfsVersion) <= UPDATE_WINEPREFIX_VERSION) {
                container.putExtra("wineprefixNeedsUpdate", "t");
            }

            container.putExtra("rfsVersion", null);
            container.saveData();
        }
    }

    public static void install(final MainActivity activity) {
        AppUtils.keepScreenOn(activity);
        RootFS rootFS = RootFS.find(activity);
        final File rootDir = rootFS.getRootDir();

        SettingsFragment.resetPreferenceVersions(activity);

        final DownloadProgressDialog dialog = new DownloadProgressDialog(activity);
        dialog.show(R.string.installing_system_files);
        Executors.newSingleThreadExecutor().execute(() -> {
            // 必须先确认"确有东西可装"再清空 rootfs。
            // 反过来做（先 clearRootDir 再取清单）踩过致命的坑：模块目录里没有分片清单、
            // assets 里也没有整包 rootfs.tzst 时，清空后装不回来，一个能跑的 rootfs 就被毁了，
            // 表现就是游戏永远卡在启动、报 box64-39bit ENOENT（缺 ld-linux）。
            java.util.List<String> parts = readParts(activity);
            final boolean hasFull = com.winlator.core.AssetSource.size(activity, FILENAME) > 0;
            if (parts.isEmpty() && !hasFull) {
                Log.e("RootFSInstaller", "分片清单与整包都不可用，取消安装并保留现有 rootfs");
                activity.runOnUiThread(() -> {
                    AppUtils.showToast(activity, R.string.unable_to_install_system_files);
                    dialog.closeOnUiThread();
                });
                return;
            }

            clearRootDir(rootDir);

            // rootfs 的 tar 里带 home/xuser 模板，而 TarCompressorUtils.extract 是
            // 无条件 FileOutputStream 覆盖写。prefix（含玩家存档）就住在
            // home/xuser/.wine 下，一旦重装 rootfs 就会被模板盖掉。
            //
            // clearRootDir 只是「不主动删除 home」，挡不住解压时的覆盖，所以这里在
            // listener 里把 home 下的条目直接跳过。只有 prefix 本身已经存在时才跳过：
            // 全新安装需要模板来铺出 xuser 目录结构。
            final java.io.File existingPrefix =
                    com.winlator.game.GameProvisioner.findWinePrefix(rootDir);
            final boolean keepHome = existingPrefix != null
                    && new java.io.File(existingPrefix, "system.reg").isFile();
            if (keepHome) {
                Log.w("RootFSInstaller", "检测到已有 prefix，重装时保留 home 下的用户数据");
                com.winlator.game.GameProvisioner.backupSaves(activity, existingPrefix);
            }
            final String keepHomePrefix = rootDir.getAbsolutePath() + "/home/";

            boolean success;
            if (!parts.isEmpty()) {
                // 总量用压缩后大小换算的粗估，进度只求平滑，不求精确
                long approx = 0;
                for (String part : parts) approx += com.winlator.core.AssetSource.size(activity, part);
                final long total = Math.max(1, approx);
                AtomicLong doneBytes = new AtomicLong();
                AtomicLong lastPct = new AtomicLong(-1);
                success = true;
                for (String part : parts) {
                    final String current = part;
                    boolean ok = TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, activity, part, rootDir, (file, size) -> {
                        if (keepHome && file.getAbsolutePath().startsWith(keepHomePrefix)) return null;
                        if (size > 0) {
                            long done = doneBytes.addAndGet(size);
                            final int pct = (int)Math.min(99, (done * 100) / total);
                            if (pct != lastPct.get()) {
                                lastPct.set(pct);
                                activity.runOnUiThread(() -> dialog.setProgress(pct));
                            }
                        }
                        return file;
                    });
                    if (!ok) {
                        Log.e("RootFSInstaller", "分片解压失败: " + current);
                        success = false;
                        break;
                    }
                }
            }
            else {
                final long contentLength = TarCompressorUtils.getContentLength(TarCompressorUtils.Type.ZSTD, activity, FILENAME, rootDir);
                AtomicLong totalSizeRef = new AtomicLong();
                success = TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, activity, FILENAME, rootDir, (file, size) -> {
                    if (keepHome && file.getAbsolutePath().startsWith(keepHomePrefix)) return null;
                    if (size > 0) {
                        long totalSize = totalSizeRef.addAndGet(size);
                        final int progress = (int)(((float)totalSize / contentLength) * 100);
                        activity.runOnUiThread(() -> dialog.setProgress(progress));
                    }
                    return file;
                });
            }

            if (success) {
                rootFS.createRFSVersionFile(LATEST_VERSION);
                resetContainerRFSVersions(activity);
                // 解压时被跳过的 home 内容不会自己回来，这里从备份补齐存档。
                if (keepHome) {
                    com.winlator.game.GameProvisioner.restoreSaves(activity, existingPrefix);
                }
            }
            else AppUtils.showToast(activity, R.string.unable_to_install_system_files);

            dialog.closeOnUiThread();
        });
    }

    /** 读取分片清单，返回按序的分片文件名；清单不存在或无法解析时返回空列表。 */
    private static java.util.List<String> readParts(Context context) {
        java.util.List<String> out = new ArrayList<>();
        try {
            // 必须走 AssetSource.open：模块目录没清单时要回落到 APK 内置的
            // assets/rootfs-parts.json（1535 个分片）。以前只查模块目录，
            // 模块里没清单就直接当"没有分片"，然后去解一个不存在的 rootfs.tzst。
            byte[] raw;
            try (java.io.InputStream in = com.winlator.core.AssetSource.open(context, PARTS_MANIFEST)) {
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                raw = bos.toByteArray();
            }
            JSONObject root = new JSONObject(new String(raw, java.nio.charset.StandardCharsets.UTF_8));
            org.json.JSONArray arr = root.optJSONArray("parts");
            if (arr == null) arr = root.optJSONArray("files");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String name = o.optString("path", o.optString("name", ""));
                if (!name.isEmpty()) out.add(name);
            }
        }
        catch (Throwable t) {
            android.util.Log.w("RootFSInstaller", "分片清单解析失败，回落整包: " + t);
            out.clear();
        }
        return out;
    }

    /**
     * rootfs 是否真的完整（不只是 .rfs_version 文件在）。
     * 光看版本文件会把"装到一半"的 rootfs 永远当成好的 —— 那正是游戏卡启动的原因：
     * 缺 ld-linux-aarch64.so.1，box64 一 exec 就 ENOENT，谁也发现不了。
     */
    public static boolean isComplete(File rootDir) {
        if (!new File(rootDir, "usr/local/bin/box64").exists()) return false;
        for (String p : new String[]{"lib/ld-linux-aarch64.so.1", "usr/lib/ld-linux-aarch64.so.1",
                "lib64/ld-linux-aarch64.so.1", "usr/lib64/ld-linux-aarch64.so.1"}) {
            if (new File(rootDir, p).exists()) return true;
        }
        return false;
    }

    public static void installIfNeeded(final MainActivity activity) {
        RootFS rootFS = RootFS.find(activity);
        // isValid() 现在本身已含完整性判定（见 RootFS.isValid），这里不用再判一次
        if (!rootFS.isValid() || rootFS.getVersion() < LATEST_VERSION) {
            File dir = rootFS.getRootDir();
            if (dir.isDirectory() && !isComplete(dir)) {
                Log.w("RootFSInstaller", "rootfs 不完整（缺 ld-linux 或 box64），重新安装");
            }
            install(activity);
        }
    }

    private static void clearOptDir(File optDir) {
        File[] files = optDir.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.getName().equals("installed-wine")) continue;
                FileUtils.delete(file);
            }
        }
    }

    private static void clearRootDir(File rootDir) {
        if (rootDir.isDirectory()) {
            File[] files = rootDir.listFiles();
            if (files != null) {
                for (File file : files) {
                    if (file.isDirectory()) {
                        String name = file.getName();
                        if (name.equals("home") || name.equals("opt")) {
                            if (name.equals("opt")) clearOptDir(file);
                            continue;
                        }
                    }
                    FileUtils.delete(file);
                }
            }
        }
        else rootDir.mkdirs();
    }

    public static void generateCompactContainerPattern(final AppCompatActivity activity) {
        AppUtils.keepScreenOn(activity);
        PreloaderDialog preloaderDialog = new PreloaderDialog(activity);
        preloaderDialog.show(R.string.loading);
        Executors.newSingleThreadExecutor().execute(() -> {
            File[] srcFiles, dstFiles;
            File rootDir = RootFS.find(activity).getRootDir();
            File wineSystem32Dir = new File(rootDir, "/opt/wine/lib/wine/x86_64-windows");
            File wineSysWoW64Dir = new File(rootDir, "/opt/wine/lib/wine/i386-windows");

            File containerPatternDir = new File(activity.getCacheDir(), "container_pattern");
            FileUtils.delete(containerPatternDir);
            TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, activity, "container_pattern.tzst", containerPatternDir);

            File containerSystem32Dir = new File(containerPatternDir, ".wine/drive_c/windows/system32");
            File containerSysWoW64Dir = new File(containerPatternDir, ".wine/drive_c/windows/syswow64");

            dstFiles = containerSystem32Dir.listFiles();
            srcFiles = wineSystem32Dir.listFiles();

            ArrayList<String> system32Files = new ArrayList<>();
            ArrayList<String> syswow64Files = new ArrayList<>();

            for (File dstFile : dstFiles) {
                for (File srcFile : srcFiles) {
                    if (dstFile.getName().equals(srcFile.getName())) {
                        if (FileUtils.contentEquals(srcFile, dstFile)) system32Files.add(srcFile.getName());
                        break;
                    }
                }
            }

            dstFiles = containerSysWoW64Dir.listFiles();
            srcFiles = wineSysWoW64Dir.listFiles();

            for (File dstFile : dstFiles) {
                for (File srcFile : srcFiles) {
                    if (dstFile.getName().equals(srcFile.getName())) {
                        if (FileUtils.contentEquals(srcFile, dstFile)) syswow64Files.add(srcFile.getName());
                        break;
                    }
                }
            }

            try {
                JSONObject data = new JSONObject();

                JSONArray system32JSONArray = new JSONArray();
                for (String name : system32Files) {
                    FileUtils.delete(new File(containerSystem32Dir, name));
                    system32JSONArray.put(name);
                }
                data.put("system32", system32JSONArray);

                JSONArray syswow64JSONArray = new JSONArray();
                for (String name : syswow64Files) {
                    FileUtils.delete(new File(containerSysWoW64Dir, name));
                    syswow64JSONArray.put(name);
                }
                data.put("syswow64", syswow64JSONArray);

                FileUtils.writeString(new File(activity.getCacheDir(), "common_dlls.json"), data.toString());

                File outputFile = new File(activity.getCacheDir(), "container_pattern.tzst");
                FileUtils.delete(outputFile);
                TarCompressorUtils.compress(TarCompressorUtils.Type.ZSTD, new File(containerPatternDir, ".wine"), outputFile, 22);

                FileUtils.delete(containerPatternDir);
                preloaderDialog.closeOnUiThread();
            }
            catch (JSONException e) {}
        });
    }
}
