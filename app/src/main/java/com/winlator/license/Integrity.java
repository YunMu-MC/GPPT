package com.winlator.license;

import android.content.Context;
import android.util.Log;

import com.winlator.core.AssetSource;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 关键文件完整性校验（本地自查，不联网）。
 *
 * 和「检查更新」分开：
 *  - 检查更新：查 APK / 引擎模块 / 游戏资源有没有**新版**（联网，比对版本与清单）；
 *  - 校验完整性：查已装好的关键文件**有没有损坏/丢失**（本地算 sha256，比对上次下发时记录的清单）。
 *
 * 判据来自 EngineModule 下载成功后写下的 .state.json（path → size / sha256），
 * 所以这里不需要连服务器，断网也能查。损坏/缺失的文件可以用「修复」重新下这几个。
 */
public final class Integrity {
    private static final String TAG = "PALicense";

    public static final class Result {
        public int total;          // 受管文件总数
        public int ok;
        /** 模块目录与 APK 里都没有的文件：不当篡改，只提示 */
        public final List<String> absent = new ArrayList<>();
        public final List<String> missing = new ArrayList<>();
        public final List<String> damaged = new ArrayList<>();
        public String note = "";
        /** 可上报给服务端的本地清单：path / size / sha256 */
        public final JSONArray inventory = new JSONArray();
        /** 目录里存在、但清单里没有的文件（疑似注入） */
        public final List<String> extra = new ArrayList<>();
        public int moduleVersion = 0;

        /**
         * 是否通过。只看「有没有被换掉」：
         * 内容对不上（damaged）或出现清单外的可执行文件（extra）才算不通过；
         * 文件缺失（absent）不算 —— 那是安装/更新的事，不是篡改。
         */
        public boolean intact() {
            return damaged.isEmpty() && extra.isEmpty();
        }
    }

    public interface Callback {
        void done(Result result, String error);
    }

    private Integrity() {}

    public static void check(final Context context, final Callback cb) {
        new Thread(() -> {
            Result r = new Result();
            String error = null;
            try {
                JSONObject state = readState(context);
                if (state != null) r.moduleVersion = state.optInt("version", 0);
                JSONArray files = state == null ? null : state.optJSONArray("files");
                if (files == null || files.length() == 0) {
                    r.note = "还没有下过引擎组件清单，先点「检查更新」把组件装好";
                }
                else {
                    for (int i = 0; i < files.length(); i++) {
                        JSONObject f = files.optJSONObject(i);
                        if (f == null) continue;
                        String path = f.optString("path", "");
                        String want = f.optString("sha256", "");
                        if (path.isEmpty()) continue;
                        r.total++;

                        // 校验只管「有没有被换掉」，不管「在不在」。
                        // 文件可能在模块目录，也可能随 APK 一起发；两处都没有就当它没装，
                        // 不算篡改 —— 那是安装/更新该管的事，不该把用户挡在启动校验外。
                        File local = AssetSource.moduleFile(context, path);
                        String actual;
                        long size;
                        if (local.isFile()) {
                            actual = AppUpdater.sha256(local);
                            size = local.length();
                        }
                        else {
                            actual = EngineModule.assetSha(context, path);
                            size = com.winlator.core.AssetSource.size(context, path);
                        }
                        if (actual == null) {        // 两处都没有：不报篡改，只记一笔
                            r.absent.add(path);
                            continue;
                        }
                        try {
                            JSONObject item = new JSONObject();
                            item.put("path", path);
                            item.put("size", size);
                            item.put("sha256", actual);
                            r.inventory.put(item);
                        }
                        catch (Exception ignored) { }
                        if (want.isEmpty()) { r.ok++; continue; }
                        if (want.equalsIgnoreCase(actual)) r.ok++;
                        else r.damaged.add(path);    // 内容对不上 = 被换过
                    }
                }

                // 清单外的文件：扫描整个模块目录，多出来的（注入的 DLL/SO、被换的配置）都报上去
                java.util.Set<String> known = new java.util.HashSet<>();
                for (int i = 0; files != null && i < files.length(); i++) {
                    JSONObject f = files.optJSONObject(i);
                    if (f != null) known.add(f.optString("path", ""));
                }
                File rootDir = AssetSource.moduleRoot(context);
                walk(rootDir, rootDir, known, r, 0);

                // 游戏主程序只做提示，不计入"软件关键文件"统计：
                // 它属于游戏资源（由安装/资源同步负责），缺了不该把用户挡在启动校验外。
                File exe = com.winlator.game.GameProvisioner.getGameExe(context);
                if (exe == null || !exe.isFile() || exe.length() == 0) r.note = "游戏主程序未就绪";
                else r.note = "";

                Log.i(TAG, "完整性校验: 总数=" + r.total + " 正常=" + r.ok
                        + " 缺失=" + r.absent.size() + " 损坏=" + r.damaged.size()
                        + " 清单外=" + r.extra.size() + (r.extra.isEmpty() ? "" : " " + r.extra));
                // 本次算出的 assets sha 落盘，下次启动不用重算
                EngineModule.flushAssetShaCache(context);
            }
            catch (Exception e) {
                error = String.valueOf(e.getMessage());
                Log.w(TAG, "完整性校验失败: " + e);
            }
            final Result fr = r;
            final String fe = error;
            new android.os.Handler(android.os.Looper.getMainLooper())
                    .post(() -> cb.done(fr, fe));
        }, "integrity-check").start();
    }

    /**
     * 在线核验修复成功后，把服务端给的 size/sha256 写回本地状态文件。
     * 不写回的话，本地自检仍拿旧的基准比对，会持续误报"损坏"。
     */
    public static void adoptServerShas(Context context, JSONArray serverFiles) {
        if (serverFiles == null || serverFiles.length() == 0) return;
        try {
            JSONObject state = readState(context);
            if (state == null) return;
            JSONArray files = state.optJSONArray("files");
            if (files == null) return;
            int updated = 0;
            for (int i = 0; i < files.length(); i++) {
                JSONObject e = files.optJSONObject(i);
                if (e == null) continue;
                String path = e.optString("path", "");
                for (int j = 0; j < serverFiles.length(); j++) {
                    JSONObject f = serverFiles.optJSONObject(j);
                    if (f == null) continue;
                    if (!path.equals(f.optString("path", ""))) continue;
                    e.put("sha256", f.optString("sha256", e.optString("sha256", "")));
                    if (f.has("size")) e.put("size", f.optLong("size", e.optLong("size", 0)));
                    updated++;
                    break;
                }
            }
            if (updated == 0) return;
            File sf = new File(AssetSource.moduleRoot(context), ".state.json");
            File tmp = new File(sf.getAbsolutePath() + ".tmp");
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) {
                fos.write(state.toString().getBytes("UTF-8"));
                fos.flush();
                fos.getFD().sync();
            }
            if (!tmp.renameTo(sf)) {
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(sf)) {
                    fos.write(state.toString().getBytes("UTF-8"));
                }
            }
            Log.i("PALicense", "状态基准已同步: " + updated + " 条");
        }
        catch (Exception e) {
            Log.w("PALicense", "同步状态基准失败: " + e);
        }
    }

    /** 递归扫目录：清单外的文件记进 extra，算好 sha 一起上报（在线核验据此判 extra） */
    private static void walk(File root, File dir, java.util.Set<String> known,
                             Result r, int depth) {
        if (depth > 12 || dir == null || !dir.isDirectory()) return;
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            String name = f.getName();
            if (name.equals(".state.json") || name.endsWith(".part") || name.endsWith(".tmp")) continue;
            if (f.isDirectory()) {
                walk(root, f, known, r, depth + 1);
                continue;
            }
            String rel = f.getAbsolutePath().substring(root.getAbsolutePath().length() + 1);
            if (known.contains(rel)) continue;
            r.extra.add(rel);
            try {
                JSONObject item = new JSONObject();
                item.put("path", rel);
                item.put("size", f.length());
                item.put("sha256", AppUpdater.sha256(f));
                r.inventory.put(item);
            }
            catch (Exception ignored) { }
        }
    }

    public static void repair(final Context context, final Result result, final Runnable done) {
        new Thread(() -> {
            try {
                // 只修「被换掉」的文件；缺失不管，交给安装/更新流程
                if (result.damaged.isEmpty()) return;
                EngineModule.Plan plan = EngineModule.plan(context);
                JSONArray files = plan.files;
                List<String> bad = new ArrayList<>(result.damaged);
                for (int i = 0; i < files.length(); i++) {
                    JSONObject f = files.optJSONObject(i);
                    if (f == null) continue;
                    boolean need = bad.contains(f.optString("path", ""));
                    f.put("_need", need);
                }
                EngineModule.download(context, plan, null);
            }
            catch (Exception e) {
                Log.w(TAG, "修复失败: " + e);
            }
            finally {
                if (done != null) {
                    new android.os.Handler(android.os.Looper.getMainLooper()).post(done);
                }
            }
        }, "integrity-repair").start();
    }

    private static JSONObject readState(Context context) {
        File sf = AssetSource.moduleFile(context, ".state.json");
        if (!sf.isFile()) return null;
        try (FileInputStream in = new FileInputStream(sf)) {
            byte[] buf = new byte[Math.max(64, (int) sf.length())];
            int n = in.read(buf);
            return new JSONObject(new String(buf, 0, Math.max(0, n), "UTF-8"));
        }
        catch (Exception e) {
            return null;
        }
    }
}