package com.winlator.game;

import android.content.Context;

import com.winlator.xenvironment.RootFS;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Prison Architect MOD 管理。
 *
 * 游戏的 MOD 机制（从 exe 字符串和运行时 debug.txt 反推出来的）：
 *   - 游戏扫 {@code %LOCALAPPDATA%\Introversion\Prison Architect\mods\} 下的**每一个子目录**，
 *     exe 里有对应的报错串 "AttractScreenThread::CheckPrisonMods(%s): Failed to parse Mods directory."
 *     以及窗口类 CodexModsWindow、界面按钮 codex_mod_openmodsfolder / codex_mod_wiki。
 *   - 每个子目录就是一个 MOD，内容由 MOD 作者按官方规范组织（data/… 之类）。
 *   - **启不启用是游戏自己记的**：preferences.txt 里有一行 {@code Mods [string]}，
 *     游戏内勾选时由游戏写。所以这里的"启用"只负责让目录出现在 mods/ 下，
 *     不碰 preferences.txt —— 改了反而会和游戏打架。
 *
 * 因此本类只做四件事：扫描、导入 zip、启用/禁用（目录在 mods/ 与 mods_disabled/ 之间搬）、删除。
 * 不解释、也不改写 MOD 内部结构。
 */
public final class ModManager {

    private static final String REL_MODS =
            "drive_c/users/xuser/AppData/Local/Introversion/Prison Architect/mods";
    private static final String REL_MODS_TAIL =
            "AppData/Local/Introversion/Prison Architect/mods";
    private static final String DISABLED_NAME = "mods_disabled";

    public static final class ModItem {
        public String name;
        public File dir;
        public boolean enabled;
        public long sizeBytes;
        /** 目录里有 data/ 子目录，说明像正常 MOD 结构 */
        public boolean looksLikeMod;
        /** 有 manifest.txt —— 游戏靠它把 MOD 列出来，没有就只数得出目录数 */
        public boolean hasManifest;

        public String sizeText() {
            if (sizeBytes < 1024) return sizeBytes + " B";
            if (sizeBytes < 1024L * 1024L) return String.format(Locale.US, "%.1f KB", sizeBytes / 1024.0);
            return String.format(Locale.US, "%.1f MB", sizeBytes / (1024.0 * 1024.0));
        }
    }

    public static final class Result {
        public boolean ok;
        public String message = "";
        public ModItem item;
    }

    private ModManager() {}

    // ---------------------------------------------------------------- 目录

    /** 游戏 MOD 目录；游戏没装好时返回 null。 */
    public static File modsDir(Context ctx) {
        File prefix = winePrefix(ctx);
        if (prefix == null) return null;
        return resolveModsDir(prefix);
    }

    /**
     * drive_c/users 下的用户名不能写死：wine 建 prefix 时用户名被占用会变成 xuser-1 之类，
     * 写死 xuser 会让整个 MOD 目录指到不存在的地方。这里按优先级探测。
     */
    private static File resolveModsDir(File prefix) {
        File users = new File(prefix, "drive_c/users");
        File[] list = users.listFiles();
        if (list != null) {
            // 1) 已经有 mods 目录的，直接用它
            for (File u : list) {
                File p = new File(u, REL_MODS_TAIL);
                if (p.isDirectory()) return p;
            }
            // 2) 有 AppData/Local/Introversion 但还没 mods/ 的，拼出来（后面会建）
            for (File u : list) {
                File pa = new File(u, "AppData/Local/Introversion/Prison Architect");
                if (pa.isDirectory()) return new File(pa, "mods");
            }
            // 3) 有 xuser 就用它
            for (File u : list) {
                if ("xuser".equals(u.getName())) {
                    return new File(u, REL_MODS_TAIL);
                }
            }
        }
        return new File(prefix, REL_MODS);
    }

    /** 停用的 MOD 存这里（与 mods/ 同级，游戏不会扫到）。 */
    public static File disabledDir(Context ctx) {
        File mods = modsDir(ctx);
        if (mods == null) return null;
        return new File(mods.getParentFile(), DISABLED_NAME);
    }

    private static File winePrefix(Context ctx) {
        try {
            RootFS rootFS = RootFS.find(ctx);
            if (rootFS == null || !rootFS.isValid()) return null;
            return GameProvisioner.findWinePrefix(rootFS.getRootDir());
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean ready(Context ctx) {
        File d = modsDir(ctx);
        return d != null && d.getParentFile() != null;
    }

    // ---------------------------------------------------------------- 扫描

    public static List<ModItem> list(Context ctx) {
        List<ModItem> out = new ArrayList<>();
        File mods = modsDir(ctx);
        File dis = disabledDir(ctx);
        if (mods != null) scanInto(out, mods, true);
        if (dis != null) scanInto(out, dis, false);

        Collections.sort(out, new Comparator<ModItem>() {
            @Override
            public int compare(ModItem a, ModItem b) {
                if (a.enabled != b.enabled) return a.enabled ? -1 : 1;
                return a.name.compareToIgnoreCase(b.name);
            }
        });
        return out;
    }

    private static void scanInto(List<ModItem> out, File root, boolean enabled) {
        File[] kids = root.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (!f.isDirectory()) continue;
            if (enabled && DISABLED_NAME.equals(f.getName())) continue;
            ModItem it = new ModItem();
            it.name = f.getName();
            it.dir = f;
            it.enabled = enabled;
            it.sizeBytes = dirSize(f, 0);
            it.looksLikeMod = new File(f, "data").isDirectory() || new File(f, "manifest.txt").isFile();
            it.hasManifest = new File(f, "manifest.txt").isFile();
            out.add(it);
        }
    }

    private static long dirSize(File f, int depth) {
        if (depth > 8) return 0;
        if (f.isFile()) return f.length();
        File[] kids = f.listFiles();
        if (kids == null) return 0;
        long n = 0;
        for (File k : kids) n += dirSize(k, depth + 1);
        return n;
    }

    // ---------------------------------------------------------------- 启停

    /**
     * 启用/停用：在 mods/ 与 mods_disabled/ 之间搬目录。
     * 搬完不碰 preferences.txt —— 游戏内的勾选状态由游戏自己维护。
     */
    public static Result setEnabled(Context ctx, ModItem item, boolean enable) {
        Result r = new Result();
        File mods = modsDir(ctx);
        File dis = disabledDir(ctx);
        if (mods == null || dis == null) {
            r.message = "游戏还没装好，找不到 MOD 目录";
            return r;
        }
        File target = enable ? mods : dis;
        String expected = enable ? DISABLED_NAME : mods.getName();

        if (!target.isDirectory() && !target.mkdirs()) {
            r.message = "无法创建目录：" + target.getName();
            return r;
        }
        if (!item.dir.isDirectory()) {
            r.message = "MOD 目录已不存在";
            return r;
        }
        if (new File(target, item.name).exists()) {
            r.message = (enable ? "mods/" : "mods_disabled/") + " 下已有同名目录：" + item.name;
            return r;
        }
        // 启用时顺手补齐 manifest.txt：缺了它游戏只数得出目录、列不出名字
        boolean addedManifest = enable && ensureManifest(item.dir, item.name);

        File dest = new File(target, item.name);
        if (!item.dir.renameTo(dest)) {
            // 跨分区或被占用时退回"复制 + 删源"
            try {
                copyDir(item.dir, dest);
                deleteDir(item.dir);
            }
            catch (Throwable th) {
                r.message = "移动失败：" + th.getClass().getSimpleName();
                return r;
            }
        }
        ModItem fresh = new ModItem();
        fresh.name = item.name;
        fresh.dir = dest;
        fresh.enabled = enable;
        fresh.sizeBytes = dirSize(dest, 0);
        fresh.looksLikeMod = item.looksLikeMod || new File(dest, "manifest.txt").isFile();
        fresh.hasManifest = new File(dest, "manifest.txt").isFile();

        r.ok = true;
        r.item = fresh;
        if (enable) {
            r.message = addedManifest
                    ? "已启用，并补了 manifest.txt（进游戏在 MOD 界面勾选）"
                    : "已启用（进游戏在 MOD 界面勾选）";
        }
        else {
            r.message = "已停用";
        }
        return r;
    }

    public static Result delete(Context ctx, ModItem item) {
        Result r = new Result();
        if (!item.dir.isDirectory()) {
            r.message = "目录已不存在";
            return r;
        }
        deleteDir(item.dir);
        if (item.dir.exists()) {
            r.message = "删除失败，目录还在";
            return r;
        }
        r.ok = true;
        r.message = "已删除";
        return r;
    }

    // ---------------------------------------------------------------- 导入

    /**
     * 导入一个 MOD zip。
     *
     * 包的层级不统一，这里按三种情况处理：
     *   1) zip 里只有一个顶层目录        → 用这个目录当 MOD（最常见，作者打包时带了一层）
     *   2) zip 顶层就是 data/ 等散文件   → 用 zip 文件名当 MOD 名
     *   3) 带 mods/ 软包装              → 剥掉这一层
     */
    public static Result importZip(Context ctx, InputStream in, String suggestedName) {
        Result r = new Result();
        File mods = modsDir(ctx);
        if (mods == null) {
            r.message = "游戏还没装好，找不到 MOD 目录";
            return r;
        }
        if (!mods.isDirectory() && !mods.mkdirs()) {
            r.message = "无法创建 MOD 目录";
            return r;
        }

        File tmp = new File(ctx.getCacheDir(), "mod_import_" + System.currentTimeMillis());
        if (!tmp.mkdirs()) {
            r.message = "无法创建临时目录";
            return r;
        }
        try {
            unzip(in, tmp);

            File root = resolveModRoot(tmp, suggestedName);
            if (root == null) {
                r.message = "压缩包里没有可用的 MOD 内容";
                return r;
            }
            String name = sanitizeName(root.getName());
            if (name.isEmpty()) name = "mod_" + System.currentTimeMillis();

            // 游戏靠 manifest.txt 把 MOD 列出来；缺了就只数得出「有几个子目录」而列不出名字。
            // 这里补一份最小的，让它在游戏里能出现（内容作者没给字段就保持默认）。
            boolean addedManifest = ensureManifest(root, name);

            File dest = new File(mods, name);
            if (dest.exists()) {
                int n = 2;
                while (new File(mods, name + "_" + n).exists() && n < 100) n++;
                name = name + "_" + n;
                dest = new File(mods, name);
                r.message = "同名 MOD 已存在，已改名为 " + name;
            }
            if (!root.renameTo(dest)) {
                copyDir(root, dest);
                deleteDir(root);
            }

            ModItem it = new ModItem();
            it.name = name;
            it.dir = dest;
            it.enabled = true;
            it.sizeBytes = dirSize(dest, 0);
            it.looksLikeMod = new File(dest, "data").isDirectory()
                    || new File(dest, "manifest.txt").isFile();
            it.hasManifest = new File(dest, "manifest.txt").isFile();

            r.ok = true;
            r.item = it;
            if (!r.message.isEmpty()) {
                // 已经带了改名提示
            }
            else if (addedManifest) {
                r.message = "已导入并启用（包内没有 manifest.txt，已自动补一份，游戏才能列出它）";
            }
            else if (it.looksLikeMod) {
                r.message = "已导入并启用";
            }
            else {
                r.message = "已导入，但没看到 data/ 目录，游戏可能不认";
            }
            return r;
        }
        catch (Throwable th) {
            r.message = "解压失败：" + th.getClass().getSimpleName()
                    + (th.getMessage() == null ? "" : " " + th.getMessage());
            return r;
        }
        finally {
            deleteDir(tmp);
        }
    }

    /** 决定哪一层当 MOD 根 */
    private static File resolveModRoot(File tmp, String suggestedName) {
        File[] kids = tmp.listFiles();
        if (kids == null || kids.length == 0) return null;

        // 剥掉 mods/ 这一层软包装
        if (kids.length == 1 && kids[0].isDirectory() && "mods".equalsIgnoreCase(kids[0].getName())) {
            File[] inner = kids[0].listFiles();
            if (inner != null && inner.length == 1 && inner[0].isDirectory()) return inner[0];
            // mods/ 下直接是多个 MOD：只取第一个，并提示
            if (inner != null && inner.length > 0) return inner[0];
        }
        // 单个顶层目录 → 它就是这个 MOD。
        // 但 data/ 和 mods/ 是内容目录名，不是 MOD 名：裸 data 包要走下面的改名分支，
        // 否则会解出一个叫 data 的 MOD，游戏里看到的名字就是 "data"。
        if (kids.length == 1 && kids[0].isDirectory()) {
            String only = kids[0].getName();
            if (!"data".equalsIgnoreCase(only) && !"mods".equalsIgnoreCase(only)) return kids[0];
        }

        // 散文件：临时目录本身当 MOD，名字用调用方建议值
        String name = sanitizeName(suggestedName == null ? "" : suggestedName);
        if (!name.isEmpty()) {
            File renamed = new File(tmp.getParentFile(), name);
            if (tmp.renameTo(renamed)) return renamed;
        }
        File holder = new File(tmp.getParentFile(), "mod_" + System.currentTimeMillis());
        if (tmp.renameTo(holder)) return holder;
        return tmp;
    }

    /**
     * 补一份 manifest.txt（已有就一个字都不动）。
     *
     * 格式照游戏自带语言包的写法抄的，取自 main.dat 里的
     * data\language\bulgarian\manifest.txt：
     * <pre>
     * Name        "Bulgarian"
     * Author      "Introversion Software"
     * Date        06/10/2015
     * Description "Official Bulgarian translation of Prison Architect"
     * ThumbnailSprite bulgarian
     * ContinueSupported false
     * </pre>
     * 游戏 MOD 界面（data/dialogs/codex-mods.txt）显示 Name / Author / Date / Version /
     * Type / Description 这几项，所以至少 Name 必须有，否则列不出来。
     *
     * @return 是否新建了文件
     */
    private static boolean ensureManifest(File modDir, String name) {
        File m = new File(modDir, "manifest.txt");
        if (m.isFile()) return false;
        String text = "Name        " + quote(name) + "\n"
                + "Author      \"GPPT\"\n"
                + "Date        " + new java.text.SimpleDateFormat("dd/MM/yyyy", Locale.US)
                        .format(new java.util.Date()) + "\n"
                + "Description \"Imported by GPPT MOD manager\"\n"
                + "ContinueSupported false\n";
        java.io.FileOutputStream out = null;
        try {
            out = new java.io.FileOutputStream(m);
            out.write(text.getBytes("UTF-8"));
            return true;
        }
        catch (Throwable t) {
            return false;
        }
        finally {
            if (out != null) try { out.close(); } catch (Throwable ignored) {}
        }
    }

    private static String quote(String s) {
        return "\"" + (s == null ? "" : s.replace("\"", "'")) + "\"";
    }

    private static String sanitizeName(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int dot = s.lastIndexOf('.');
        if (dot > 0) s = s.substring(0, dot);           // 去掉 .zip
        s = s.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");   // 去掉文件名非法字符
        while (s.startsWith(".")) s = s.substring(1);
        if (s.length() > 64) s = s.substring(0, 64);
        return s;
    }

    // ---------------------------------------------------------------- 文件

    /** 流式解压，顺手挡掉 zip slip（../ 跳出目标目录）。 */
    public static void unzip(InputStream in, File destRoot) throws IOException {
        String rootPath = destRoot.getCanonicalPath() + File.separator;
        ZipInputStream zis = new ZipInputStream(in);
        try {
            ZipEntry e;
            byte[] buf = new byte[64 * 1024];
            while ((e = zis.getNextEntry()) != null) {
                String name = e.getName();
                File out = new File(destRoot, name);
                String canon = out.getCanonicalPath();
                if (!canon.startsWith(rootPath) && !canon.equals(destRoot.getCanonicalPath())) {
                    continue;   // 跳出目标目录的条目直接丢弃
                }
                if (e.isDirectory()) {
                    out.mkdirs();
                    continue;
                }
                File parent = out.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                    throw new IOException("无法创建目录: " + parent);
                }
                FileOutputStream fos = new FileOutputStream(out);
                try {
                    int n;
                    while ((n = zis.read(buf)) > 0) fos.write(buf, 0, n);
                }
                finally {
                    fos.close();
                }
            }
        }
        finally {
            zis.close();
        }
    }

    private static void copyDir(File src, File dst) throws IOException {
        if (src.isFile()) {
            File parent = dst.getParentFile();
            if (parent != null && !parent.isDirectory()) parent.mkdirs();
            InputStream in = new java.io.FileInputStream(src);
            FileOutputStream out = new FileOutputStream(dst);
            try {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            finally {
                in.close();
                out.close();
            }
            return;
        }
        if (!dst.isDirectory() && !dst.mkdirs()) throw new IOException("无法创建目录: " + dst);
        File[] kids = src.listFiles();
        if (kids == null) return;
        for (File k : kids) copyDir(k, new File(dst, k.getName()));
    }

    public static void deleteDir(File f) {
        if (f == null) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteDir(k);
        }
        f.delete();
    }

    /** 给界面用的提示：游戏内的开关在哪 */
    public static String howToActivate() {
        return "MOD 放进目录后，进游戏 → 主菜单 → Mods 里勾选即可生效。";
    }
}