package com.winlator.license;

import android.content.Context;
import android.util.Log;

import com.winlator.core.AssetSource;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * 引擎模块（engine）增量更新。
 *
 * 与服务端约定（docs/app-update-integration.md 第十一节）：
 *  - GET /api/v1/app/module 返回全量清单（path → size / sha256 / url），未改动的路径 sha256 不变；
 *  - GET /api/v1/app/file 按路径取文件，支持 ETag(304) 与 Range(206)；
 *  - 客户端逐条比对本地 sha256，只下载不一致的 —— “这次改 A B C 就只下 A B C”。
 */
public final class EngineModule {
    private static final String TAG = "PALicense";
    private static final String APP_ID = "gppt";
    private static final String STATE_FILE = ".state.json";

    /** 一轮更新的计划：要下哪些文件、总共多少字节 */
    public static final class Plan {
        public final int version;
        public final int count;
        public final long bytes;
        public final JSONArray files;
        public final int totalFiles;

        Plan(int version, JSONArray files, int totalFiles) {
            this.version = version;
            this.files = files;
            this.totalFiles = totalFiles;
            this.count = pendingCount(files);
            long sum = 0;
            for (int i = 0; i < files.length(); i++) {
                JSONObject f = files.optJSONObject(i);
                if (f != null && f.optBoolean("_need", false)) sum += f.optLong("size", 0);
            }
            this.bytes = sum;
        }

        private static int pendingCount(JSONArray files) {
            int n = 0;
            for (int i = 0; i < files.length(); i++) {
                JSONObject f = files.optJSONObject(i);
                if (f != null && f.optBoolean("_need", false)) n++;
            }
            return n;
        }

        public boolean isEmpty() {
            return count == 0;
        }
    }

    public interface Listener {
        void onFileStart(String path);
        void onBytes(long done, long total);
    }

    private EngineModule() {}

    // ---------------- 计划 ----------------

    /** 拉清单并与本地比对，返回需要下载的文件（不下载任何东西） */
    public static Plan plan(Context context) throws Exception {
        JSONObject manifest = fetchManifest(context);
        int serverVersion = manifest.optInt("version", 0);
        JSONArray files = manifest.optJSONArray("files");
        if (files == null) throw new IllegalStateException("清单里没有 files");

        // 清单外的旧文件（换通道时留下的整包、旧分片）直接清掉：一直占空间，
        // 还会让完整性校验天天报"清单外"。
        pruneExtras(context, files);

        // 版本没变 + 文件都在 → 直接认为已对齐，不做哈希
        if (isCacheValid(context, serverVersion, files)) {
            Log.i(TAG, "引擎模块: v" + serverVersion + " 未变化，跳过");
            saveState(context, serverVersion, files);   // 顺手把 sha256 清单补全，供完整性校验用
            return new Plan(serverVersion, new JSONArray(), files.length());
        }

        // 只比"服务器给的 sha"和"上次下发时记在本地的 sha"，不扫磁盘算哈希。
        // 逐文件哈希是「校验完整性」的活（用户手动触发），启动链路要快。
        //
        // 但模块目录为空（全新安装）时不能一律判成"要下载"：APK assets 里本来就带着
        // 一份引擎文件，AssetSource.open() 会回落过去，能直接跑。这里先看 assets 里
        // 有没有同名文件、且内容和服务器这版一致，一致就当已就位，不下载。
        java.util.Map<String, String> recorded = recordedShas(context);
        long savedBytes = 0;
        int savedCount = 0;
        for (int i = 0; i < files.length(); i++) {
            JSONObject f = files.optJSONObject(i);
            if (f == null) continue;
            String path = f.optString("path", "");
            String want = f.optString("sha256", "");
            File local = AssetSource.moduleFile(context, path);
            boolean need;
            if (local.isFile()) {
                String have = recorded.get(path);
                need = have == null || !have.equalsIgnoreCase(want);
            }
            else if (assetMatches(context, path, want, f.optLong("size", -1))) {
                need = false;                        // APK 自带这份，且一致
                savedCount++;
                savedBytes += f.optLong("size", 0);
            }
            else {
                need = true;                         // 模块里没有、APK 里也没有或不一致
            }
            f.put("_need", need);
            // 资产命中的条目也写进状态，下次比对有据可依
            if (!need && !local.isFile() && !want.isEmpty()) recorded.put(path, want);
        }
        if (savedCount > 0) {
            Log.i(TAG, "引擎模块: " + savedCount + " 个文件由 APK 自带（省下 "
                    + String.format("%.1f MB", savedBytes / 1048576f) + " 下载）");
        }
        Plan plan = new Plan(serverVersion, files, files.length());
        Log.i(TAG, "引擎模块: v" + serverVersion + " 共 " + plan.totalFiles + " 个文件，需下载 "
                + plan.count + " 个 / " + String.format("%.1f MB", plan.bytes / 1048576f));
        return plan;
    }

    /**
     * APK assets 里的这个文件是否就是服务器这一版（按 size + sha256 判断）。
     * 只在模块目录里没有该文件时调用，避免多做无用的哈希。
     */
    private static boolean assetMatches(Context context, String path, String wantSha, long wantSize) {
        String h = assetSha(context, path);
        return h != null && wantSha != null && h.equalsIgnoreCase(wantSha);
    }

    /**
     * 删掉模块目录里清单之外的东西（旧整包、换通道的残留、下了一半的临时文件）。
     * 只删文件，目录删空为止；.state.json 永远保留。
     * 清单条目太少时不动手 —— 避免服务端返回残缺清单时把整份引擎删了。
     */
    private static void pruneExtras(Context context, JSONArray files) {
        if (files == null || files.length() < 20) return;
        try {
            java.util.Set<String> keep = new java.util.HashSet<>();
            for (int i = 0; i < files.length(); i++) {
                JSONObject f = files.optJSONObject(i);
                if (f != null) keep.add(f.optString("path", ""));
            }
            File root = AssetSource.moduleRoot(context);
            if (!root.isDirectory()) return;
            long[] freed = {0};
            int[] removed = {0};
            pruneDir(root, "", keep, freed, removed, 0);
            if (removed[0] > 0) {
                Log.i(TAG, "引擎模块: 清理清单外残留 " + removed[0] + " 个 / "
                        + String.format("%.1f MB", freed[0] / 1048576f));
            }
        }
        catch (Exception e) {
            Log.w(TAG, "引擎模块: 清理残留失败 " + e);
        }
    }

    private static void pruneDir(File dir, String prefix, java.util.Set<String> keep,
                                 long[] freed, int[] removed, int depth) {
        if (depth > 6) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            String rel = prefix.isEmpty() ? k.getName() : prefix + "/" + k.getName();
            if (k.isDirectory()) {
                pruneDir(k, rel, keep, freed, removed, depth + 1);
                File[] left = k.listFiles();
                if (left != null && left.length == 0) k.delete();   // 清空的目录顺手删
                continue;
            }
            if (STATE_FILE.equals(k.getName())) continue;
            if (keep.contains(rel)) continue;
            long len = k.length();
            if (k.delete()) { removed[0]++; freed[0] += len; }
        }
    }

    /**
     * 算 APK assets 里某个文件的 sha256；不存在或读不出来返回 null。
     * 供完整性校验复用：模块目录没有、但 APK 自带同一份时，不该判成"缺失"。
     */
    public static String assetSha(Context context, String path) {
        java.util.Map<String, String> cache = assetShaCache(context);
        String hit = cache.get(path);
        if (hit != null) return hit.isEmpty() ? null : hit;
        String sha = assetShaUncached(context, path);
        cache.put(path, sha == null ? "" : sha);
        assetShaCacheDirty = true;
        return sha;
    }

    private static volatile boolean assetShaCacheDirty = false;
    private static java.util.Map<String, String> assetShaCacheMem;

    /**
     * assets 随 APK 固定，算过一次就存盘。1536 个文件逐个算要几十秒，
     * 启动校验的等待上限只有 60 秒，不缓存就来不及。
     * 缓存按 APK 版本名区分，换版本自动重算。
     */
    private static java.util.Map<String, String> assetShaCache(Context context) {
        if (assetShaCacheMem != null) return assetShaCacheMem;
        java.util.Map<String, String> m = new java.util.HashMap<>();
        try {
            File f = new File(context.getCacheDir(), "asset_sha_" + apkTag(context) + ".json");
            if (f.isFile()) {
                JSONObject o = new JSONObject(readAll(new java.io.FileInputStream(f)));
                java.util.Iterator<String> keys = o.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    m.put(k, o.optString(k, ""));
                }
            }
        }
        catch (Exception ignored) { }
        assetShaCacheMem = m;
        return m;
    }

    /** 把已算出的 assets sha 落盘，下次启动直接用 */
    public static void flushAssetShaCache(Context context) {
        if (!assetShaCacheDirty || assetShaCacheMem == null) return;
        try {
            JSONObject o = new JSONObject();
            for (java.util.Map.Entry<String, String> e : assetShaCacheMem.entrySet()) {
                o.put(e.getKey(), e.getValue());
            }
            File f = new File(context.getCacheDir(), "asset_sha_" + apkTag(context) + ".json");
            File tmp = new File(f.getAbsolutePath() + ".tmp");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
                out.write(o.toString().getBytes("UTF-8"));
            }
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f); }
            assetShaCacheDirty = false;
        }
        catch (Exception ignored) { }
    }

    private static String apkTag(Context context) {
        try {
            android.content.pm.PackageInfo pi = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            return String.valueOf(pi.versionCode) + "_" + pi.lastUpdateTime;
        }
        catch (Exception e) {
            return "0";
        }
    }

    private static String assetShaUncached(Context context, String path) {
        try {
            java.io.InputStream in = context.getAssets().open(path);
            try {
                java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
                StringBuilder sb = new StringBuilder();
                for (byte b : md.digest()) sb.append(String.format("%02x", b));
                return sb.toString();
            } finally {
                in.close();
            }
        }
        catch (Exception e) {
            return null;                             // assets 里没有这个文件
        }
    }

    /** 按计划下载（供前台服务调用） */
    public static void download(Context context, Plan plan, Listener listener) throws Exception {
        long total = plan.bytes;
        long done = 0;
        for (int i = 0; i < plan.files.length(); i++) {
            JSONObject f = plan.files.optJSONObject(i);
            if (f == null || !f.optBoolean("_need", false)) continue;
            String path = f.optString("path", "");
            if (listener != null) listener.onFileStart(path);
            done = downloadOne(context, f, done, total, listener);
        }
        saveState(context, plan.version, plan.files);
        Log.i(TAG, "引擎模块: 下载完成，共 " + String.format("%.1f MB", done / 1048576f));
    }

    /** 一次性同步（无 UI 场景） */
    public static void sync(final Context context, final Callback cb) {
        new Thread(() -> {
            int count = 0;
            long bytes = 0;
            String error = null;
            try {
                Plan plan = plan(context);
                count = plan.count;
                bytes = plan.bytes;
                if (count > 0) download(context, plan, null);
            }
            catch (Exception e) {
                error = String.valueOf(e.getMessage());
                Log.w(TAG, "引擎模块同步失败: " + e);
            }
            final int fc = count;
            final long fb = bytes;
            final String fe = error;
            if (cb != null) {
                new android.os.Handler(android.os.Looper.getMainLooper())
                        .post(() -> cb.done(fc, fb, fe));
            }
        }, "engine-sync").start();
    }

    public interface Callback {
        void done(int changed, long bytes, String error);
    }

    // ---------------- 清单/状态 ----------------

    private static JSONObject fetchManifest(Context context) throws Exception {
        // channel 必须显式带上：服务端不传就默认 stable，
        // 预览版客户端会拿到 stable 的整包清单（36 个文件 / 171MB），
        // 每次都以为要重下整个引擎 —— 这就是"引擎组件 171MB 重装"的来源。
        String ch = AppUpdater.channel(context);
        String url = LicenseContract.BASE_URL + LicenseContract.P_APP_MODULE
                + "?app=" + APP_ID + "&module=" + AssetSource.MODULE_ENGINE
                + "&channel=" + ch
                + "&version_code=" + AppUpdater.versionCode(context);
        Log.i(TAG, "引擎模块: 取清单 channel=" + ch + " version_code=" + AppUpdater.versionCode(context));
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(LicenseContract.TIMEOUT_CONNECT_MS);
        conn.setReadTimeout(30000);
        conn.setRequestProperty("User-Agent", "GPPT-Android/" + android.os.Build.VERSION.RELEASE);
        int code = conn.getResponseCode();
        if (code != 200) throw new IllegalStateException("HTTP " + code);
        try (InputStream in = conn.getInputStream()) {
            return new JSONObject(readAll(in));
        }
    }

    private static String readAll(InputStream in) throws Exception {
        byte[] buf = new byte[1 << 14];
        StringBuilder sb = new StringBuilder();
        int n;
        while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, "UTF-8"));
        return sb.toString();
    }

    private static File stateFile(Context context) {
        return AssetSource.moduleFile(context, STATE_FILE);
    }

    /** 上次下发时记录的 path → sha256（用来判断"服务端这版有没有改这个文件"） */
    private static java.util.Map<String, String> recordedShas(Context context) {
        java.util.Map<String, String> out = new java.util.HashMap<>();
        File sf = stateFile(context);
        if (!sf.isFile()) return out;
        try {
            JSONObject state = new JSONObject(readAll(new FileInputStream(sf)));
            JSONArray arr = state.optJSONArray("files");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject e = arr.optJSONObject(i);
                if (e == null) continue;
                out.put(e.optString("path", ""), e.optString("sha256", ""));
            }
        }
        catch (Exception ignored) { }
        return out;
    }

    private static boolean isCacheValid(Context context, int serverVersion, JSONArray files) {
        if (serverVersion <= 0) return false;
        File sf = stateFile(context);
        if (!sf.isFile()) return false;
        try {
            JSONObject state = new JSONObject(readAll(new FileInputStream(sf)));
            if (state.optInt("version", -1) != serverVersion) return false;
            for (int i = 0; i < files.length(); i++) {
                JSONObject f = files.optJSONObject(i);
                if (f == null) continue;
                File local = AssetSource.moduleFile(context, f.optString("path", ""));
                // 模块目录里有就算就位；没有的看 APK assets 是否带着同一份
                if (!local.isFile()) {
                    if (!assetMatches(context, f.optString("path", ""),
                            f.optString("sha256", ""), f.optLong("size", -1))) return false;
                }
            }
            return true;
        }
        catch (Exception e) {
            return false;
        }
    }

    private static void saveState(Context context, int version, JSONArray files) {
        try {
            JSONObject state = new JSONObject();
            state.put("version", version);
            JSONArray entries = new JSONArray();
            for (int i = 0; i < files.length(); i++) {
                JSONObject f = files.optJSONObject(i);
                if (f == null) continue;
                JSONObject e = new JSONObject();
                e.put("path", f.optString("path", ""));
                e.put("size", f.optLong("size", 0));
                e.put("sha256", f.optString("sha256", ""));
                entries.put(e);
            }
            state.put("files", entries);
            File sf = stateFile(context);
            File dir = sf.getParentFile();
            if (dir != null && !dir.isDirectory()) dir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(sf)) {
                out.write(state.toString().getBytes("UTF-8"));
            }
        }
        catch (Exception e) {
            Log.w(TAG, "写模块状态失败: " + e);
        }
    }

    // ---------------- 单文件下载（Range 续传 / ETag） ----------------

    private static long downloadOne(Context context, JSONObject f, long doneBefore, long total,
                                    Listener listener) throws Exception {
        String path = f.optString("path", "");
        String want = f.optString("sha256", "");
        String url = f.optString("url", "");
        if (url.isEmpty()) return doneBefore;

        File dst = AssetSource.moduleFile(context, path);
        File dir = dst.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs())
            throw new IllegalStateException("无法创建目录 " + dir);

        File part = new File(dst.getPath() + ".part");
        long have = part.isFile() ? part.length() : 0;
        String target = url.startsWith("http") ? url : LicenseContract.BASE_URL + url;
        // 网关会按 URL 缓存旧文件：把内容 sha 拼进查询串，版本一变 URL 就变，必然绕过缓存
        if (!want.isEmpty() && !target.contains("v=")) {
            target += (target.contains("?") ? "&" : "?") + "v=" + want.substring(0, Math.min(16, want.length()));
        }

        Log.i(TAG, "下载开始: " + path + " (" + f.optLong("size", 0) / 1048576f + " MB) → " + target);
        long t0 = System.currentTimeMillis();
        HttpURLConnection conn = (HttpURLConnection) new URL(target).openConnection();
        conn.setConnectTimeout(LicenseContract.TIMEOUT_CONNECT_MS);
        conn.setReadTimeout(60000);
        conn.setRequestProperty("User-Agent", "GPPT-Android/" + android.os.Build.VERSION.RELEASE);
        // 注意：本地没有完整文件时**绝不能**发 If-None-Match —— 服务端会按 ETag 命中回 304，
        // 客户端会误以为"本地已是最新"从而跳过下载（表现为进度永远是 0）。
        if (have > 0) conn.setRequestProperty("Range", "bytes=" + have + "-");

        int code = conn.getResponseCode();
        if (code == 304) {
            // 防御：真收到 304 就换成普通请求再取一次
            conn = (HttpURLConnection) new URL(target).openConnection();
            conn.setConnectTimeout(LicenseContract.TIMEOUT_CONNECT_MS);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("User-Agent", "GPPT-Android/" + android.os.Build.VERSION.RELEASE);
            code = conn.getResponseCode();
        }
        Log.i(TAG, "响应: HTTP " + code + " · 用时 " + (System.currentTimeMillis() - t0) + " ms"
                + " · Content-Length=" + conn.getContentLengthLong() + " · " + path);
        if (code != 200 && code != 206) throw new IllegalStateException("HTTP " + code + " @ " + path);

        boolean append = code == 206 && have > 0;
        try (InputStream in = conn.getInputStream();
             FileOutputStream out = new FileOutputStream(part, append)) {
            byte[] buf = new byte[1 << 16];
            long done = doneBefore;
            int n;
            int lastPct = -1;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                if (total > 0) {
                    int pct = (int) (done * 100 / total);
                    if (pct != lastPct) {
                        lastPct = pct;
                        if (listener != null) listener.onBytes(done, total);
                    }
                }
            }
            doneBefore = done;
        }

        Log.i(TAG, "首包: " + (System.currentTimeMillis() - t0) + " ms · 共收到 " + (doneBefore / 1024) + " KB · " + path);
        if (!want.isEmpty() && !want.equalsIgnoreCase(AppUpdater.sha256(part))) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            throw new IllegalStateException("校验失败: " + path);
        }
        if (dst.exists() && !dst.delete()) throw new IllegalStateException("无法替换 " + path);
        if (!part.renameTo(dst)) throw new IllegalStateException("无法落盘 " + path);
        Log.i(TAG, "引擎文件已更新: " + path);
        return doneBefore;
    }
}