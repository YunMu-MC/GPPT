package com.winlator.license;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;

/**
 * APK 差量更新（客户端）。
 *
 * 为什么：APK 六百多 MB，改一个 Kotlin 文件就要重下整包。
 * 实测两版 2608 个 zip 条目里 2606 个逐字节相同，真正变的只有 classes.dex（约 1.8 MB）。
 *
 * 流程：
 *   1. 问服务器要「从我这版到新版，哪些条目变了」；
 *   2. 只下载变化条目 + 末尾签名块（约 4 KB）+ 新包的中央目录/EOCD（约 200 KB）；
 *   3. 用本机已装 APK 里没变的条目 + 下载来的条目，按新包布局拼出新 APK；
 *   4. 校验 sha256 与官方一致 → 安装。不一致就丢掉，回退整包下载。
 *
 * 拼装规则（踩过坑才定下来的）：
 *   · 不变条目：用【旧包的本地头+名字+extra】+【旧包的压缩数据】，再补零到新包 span。
 *     个别条目两版 extra 长度不同，服务器会在 head_fixes 里给新头部，优先用它。
 *   · 变化条目：服务器已按新包口径切好整条（本地头+名字+extra+数据），原样写入。
 *   · 末尾签名块：每版都不同，整块从服务器取。
 *   · 最后写服务器给的中央目录（本地头偏移要改成新位置）+ EOCD。
 */
public final class DeltaUpdater {
    private static final String TAG = "PADelta";
    private static final int EOCD_SIG = 0x06054b50;
    private static final int CEN_SIG = 0x02014b50;
    private static final int LOC_SIG = 0x04034b50;
    private static final int CEN_HEADER = 46;
    private static final int LOC_HEADER = 30;

    private DeltaUpdater() {}

    public interface Listener {
        void onProgress(int percent, String detail);
    }

    public static final class Result {
        public final boolean ok;
        public final File apk;
        public final String reason;
        public final long downloadedBytes;

        Result(boolean ok, File apk, String reason, long bytes) {
            this.ok = ok; this.apk = apk; this.reason = reason; this.downloadedBytes = bytes;
        }
    }

    /**
     * 只问服务器"这次要下多少"，供更新弹窗显示真实体积用；不下载任何东西。
     * 失败（服务器不支持增量、网络问题）返回 -1，由调用方继续显示整包大小。
     */
    public static long peekNeedBytes(Context ctx, int toReleaseId) {
        try {
            JSONObject p = fetchPatch(ctx, AppUpdater.versionCode(ctx), toReleaseId);
            if (p == null || !"patch".equals(p.optString("result", ""))) return -1;
            return p.optLong("need_bytes", -1);
        }
        catch (Throwable t) {
            Log.w(TAG, "询问增量体积失败: " + t);
            return -1;
        }
    }

    public static File installedApk(Context ctx) {
        try {
            return new File(ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0).applicationInfo.sourceDir);
        }
        catch (Throwable t) {
            Log.w(TAG, "取不到已装 APK 路径: " + t);
            return null;
        }
    }

    public static Result update(Context ctx, int targetReleaseId, String expectSha,
                                Listener listener) {
        long got = 0;
        try {
            File oldApk = installedApk(ctx);
            if (oldApk == null || !oldApk.isFile()) {
                return new Result(false, null, "取不到本机安装包", 0);
            }
            int myVersion = AppUpdater.versionCode(ctx);

            notify(listener, 2, "正在获取增量信息…");
            JSONObject patch = fetchPatch(ctx, myVersion, targetReleaseId);
            if (patch == null) return new Result(false, null, "服务器不支持增量", 0);
            String result = patch.optString("result", "");
            if (!"patch".equals(result)) {
                return new Result(false, null, "服务器建议整包下载：" + result, 0);
            }

            long needBytes = patch.optLong("need_bytes", 0);
            JSONArray changed = patch.optJSONArray("changed");
            JSONObject sig = patch.optJSONObject("apk_sig");
            // 兼容：老服务端把签名块信息放在 sig 里；但应答签名层也会用 sig 这个名字，
            // 所以只有当 sig 里确实带 url 时才认它。
            if (sig == null) {
                JSONObject alt = patch.optJSONObject("sig");
                if (alt != null && !alt.optString("url", "").isEmpty()) sig = alt;
            }
            JSONArray layout = patch.optJSONArray("layout");
            JSONObject headFixes = patch.optJSONObject("head_fixes");
            String cdUrl = patch.optString("cd_url", "");
            long cdSize = patch.optLong("cd_size", 0);
            if (changed == null || layout == null || sig == null || cdUrl.isEmpty()) {
                return new Result(false, null, "增量清单不完整", 0);
            }
            Log.i(TAG, "增量更新: 需下载 " + String.format("%.2f MB", needBytes / 1048576f)
                    + " / 变化条目 " + changed.length() + " 个");

            ZipIndex old = ZipIndex.read(oldApk);
            if (old == null) return new Result(false, null, "旧包解析失败", 0);

            File work = UpdatePaths.workDir(ctx);
            if (!work.isDirectory() && !work.mkdirs()) {
                return new Result(false, null, "无法创建临时目录", 0);
            }

            // 下载变化条目
            Map<String, File> changedFiles = new HashMap<>();
            for (int i = 0; i < changed.length(); i++) {
                JSONObject c = changed.optJSONObject(i);
                if (c == null) continue;
                String name = c.optString("name", "");
                String url = c.optString("url", "");
                String sha = c.optString("sha256", "");
                long size = c.optLong("size", 0);
                if (name.isEmpty() || url.isEmpty()) {
                    return new Result(false, null, "条目信息不完整: " + name, got);
                }
                int pct = 5 + (int) (i * 75L / Math.max(1, changed.length()));
                notify(listener, pct, "正在下载 " + name + "（" + (i + 1) + "/" + changed.length() + "）");
                File out = new File(work, "e" + i + ".bin");
                long n = download(url, out, size);
                got += n;
                if (n <= 0 || !sha.equalsIgnoreCase(sha256(out))) {
                    return new Result(false, null, "条目下载或校验失败: " + name, got);
                }
                changedFiles.put(name, out);
            }

            // 下载签名块
            notify(listener, 84, "正在下载签名块…");
            File sigFile = UpdatePaths.inWork(ctx, UpdatePaths.SIG);
            long sn = download(sig.optString("url", ""), sigFile, sig.optLong("size", 0));
            got += sn;
            if (sn <= 0 || !sig.optString("sha256", "").equalsIgnoreCase(sha256(sigFile))) {
                return new Result(false, null, "签名块校验失败", got);
            }

            // 下载中央目录 + EOCD
            notify(listener, 88, "正在下载目录信息…");
            File cdFile = UpdatePaths.inWork(ctx, UpdatePaths.CD);
            long cn = download(cdUrl, cdFile, cdSize);
            got += cn;
            if (cn <= 0) return new Result(false, null, "中央目录下载失败", got);

            // 拼装
            notify(listener, 92, "正在合并更新包…");
            // 注意：不能叫 update.apk —— UpdateService 的目标文件也叫这个名字，
            // 它会在挪动前先 delete 目标，结果把这里的成品删掉（踩过）。
            File outApk = UpdatePaths.assembled(ctx);
            if (outApk.exists() && !outApk.delete()) {
                return new Result(false, null, "旧的临时包删不掉", got);
            }
            String err = assemble(oldApk, old, layout, headFixes, changedFiles, sigFile, cdFile, outApk);
            if (err != null) return new Result(false, null, err, got);

            // 校验整包 sha256
            notify(listener, 97, "正在校验更新包…");
            String gotSha = sha256(outApk);
            if (expectSha != null && !expectSha.isEmpty() && !expectSha.equalsIgnoreCase(gotSha)) {
                outApk.delete();
                Log.w(TAG, "拼装结果 sha 不符: 期望 " + expectSha + " 实得 " + gotSha);
                return new Result(false, null, "合并结果与官方包不一致，改走整包下载", got);
            }
            Log.i(TAG, "增量拼装成功: " + outApk.getName() + " " + outApk.length() + " B，"
                    + "实际下载 " + String.format("%.2f MB", got / 1048576f));
            notify(listener, 100, "更新包已就绪");
            return new Result(true, outApk, null, got);
        }
        catch (Throwable t) {
            Log.w(TAG, "增量更新失败: " + t);
            return new Result(false, null, String.valueOf(t.getMessage()), got);
        }
    }

    private static void notify(Listener l, int pct, String detail) {
        if (l != null) {
            new android.os.Handler(android.os.Looper.getMainLooper())
                    .post(() -> l.onProgress(pct, detail));
        }
    }

    private static JSONObject fetchPatch(Context ctx, int fromVersion, int toReleaseId) {
        try {
            String api = LicenseContract.BASE_URL + "/api/v1/app/upgrade-patch"
                    + "?from=" + fromVersion + "&to=" + toReleaseId;
            HttpURLConnection conn = (HttpURLConnection) new URL(api).openConnection();
            conn.setConnectTimeout(LicenseContract.TIMEOUT_CONNECT_MS);
            conn.setReadTimeout(180000);
            conn.setRequestProperty("User-Agent", "GPPT-Android/" + android.os.Build.VERSION.RELEASE);
            int code = conn.getResponseCode();
            if (code != 200) {
                Log.w(TAG, "取增量清单 HTTP " + code);
                return null;
            }
            try (InputStream in = conn.getInputStream()) {
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[1 << 14];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                JSONObject o = new JSONObject(bos.toString("UTF-8"));
                Log.i(TAG, "增量清单: result=" + o.optString("result")
                        + " need=" + String.format("%.2f MB", o.optLong("need_bytes", 0) / 1048576f)
                        + " 服务端耗时 " + o.optLong("cost_ms", 0) + " ms");
                return o;
            }
        }
        catch (Throwable t) {
            Log.w(TAG, "取增量清单失败: " + t);
            return null;
        }
    }

    private static long download(String url, File out, long expectSize) {
        InputStream in = null;
        FileOutputStream fos = null;
        try {
            String target = url.startsWith("http") ? url : LicenseContract.BASE_URL + url;
            HttpURLConnection conn = (HttpURLConnection) new URL(target).openConnection();
            conn.setConnectTimeout(LicenseContract.TIMEOUT_CONNECT_MS);
            conn.setReadTimeout(120000);
            conn.setRequestProperty("User-Agent", "GPPT-Android/" + android.os.Build.VERSION.RELEASE);
            int code = conn.getResponseCode();
            if (code != 200) return -1;
            long total = conn.getContentLength();
            in = conn.getInputStream();
            fos = new FileOutputStream(out);
            byte[] buf = new byte[1 << 16];
            long done = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                fos.write(buf, 0, n);
                done += n;
            }
            fos.flush();
            if (total > 0 && done != total) return -1;
            if (expectSize > 0 && done != expectSize) return -1;
            return done;
        }
        catch (Throwable t) {
            Log.w(TAG, "下载失败 " + url + ": " + t);
            return -1;
        }
        finally {
            try { if (in != null) in.close(); } catch (Exception ignored) {}
            try { if (fos != null) fos.close(); } catch (Exception ignored) {}
        }
    }

    /**
     * 拼装。返回 null 表示成功，否则是错误描述。
     *
     * 全程流式：包里有 150MB 级别的条目（rootfs 之类），
     * 任何「整条读进 byte[]」的写法都会 OutOfMemoryError（已踩过），
     * 所以拷贝一律走 64KB 缓冲，内存占用与包大小无关。
     */
    private static String assemble(File oldApk, ZipIndex old, JSONArray layout, JSONObject headFixes,
                                   Map<String, File> changedFiles, File sigFile, File cdFile,
                                   File out) throws Exception {
        RandomAccessFile src = null, dst = null;
        try {
            src = new RandomAccessFile(oldApk, "r");
            dst = new RandomAccessFile(out, "rw");
            dst.setLength(0);
            Map<String, Long> newOffset = new HashMap<>();
            long written = 0;
            byte[] buf = new byte[1 << 16];
            byte[] zeros = new byte[4096];

            for (int i = 0; i < layout.length(); i++) {
                JSONObject item = layout.optJSONObject(i);
                if (item == null) continue;
                String name = item.optString("n", "");
                long span = item.optLong("span", 0);
                newOffset.put(name, written);
                long start = written;

                File cf = changedFiles.get(name);
                if (cf != null) {
                    // 变化条目：整条从下载的文件拷入
                    try (FileInputStream in = new FileInputStream(cf)) {
                        written += pipe(in, dst, Math.min(cf.length(), span), buf);
                    }
                }
                else {
                    ZipIndex.Entry e = old.entry(name);
                    if (e == null) return "本机缺少条目: " + name;
                    String fix = headFixes != null ? headFixes.optString(name, "") : "";
                    if (fix.isEmpty()) {
                        // 整段拷旧包。APK 里条目之间（以及文件开头）可能还有不属于任何
                        // 中央目录条目的字节，只拷 headLen+csize 再补零会把这些抹掉，
                        // 拼出来的包 sha 就会对不上（实测踩过 1.9MB 的未登记区）。
                        long can = Math.min(span, oldApk.length() - e.localOffset);
                        if (can < 0) can = 0;
                        src.seek(e.localOffset);
                        written += pipe(src, dst, can, buf);
                    }
                    else {
                        // 两版 extra 长度不同，头部用服务器下发的新头部
                        byte[] head = hexToBytes(fix);
                        int hl = (int) Math.min(head.length, span);
                        dst.seek(written);
                        dst.write(head, 0, hl);
                        written += hl;
                        long room = span - hl;
                        if (room > 0 && e.csize > 0) {
                            src.seek(e.dataStart);
                            written += pipe(src, dst, Math.min(e.csize, room), buf);
                        }
                    }
                }

                // 按新包 span 补齐（zipalign 的填充字节）
                long pad = span - (written - start);
                if (pad < 0) return "条目超出租约长度: " + name;
                dst.seek(written);
                while (pad > 0) {
                    int k = (int) Math.min(pad, zeros.length);
                    dst.write(zeros, 0, k);
                    written += k;
                    pad -= k;
                }
            }

            // 签名块
            byte[] sig = readAll(sigFile);
            dst.seek(written);
            dst.write(sig);
            written += sig.length;

            // 中央目录 + EOCD（服务器给的二进制：4字节CD长度 + CD + EOCD）
            byte[] cdBlob = readAll(cdFile);
            if (cdBlob.length < 4) return "中央目录数据损坏";
            int cdLen = readIntLE(cdBlob, 0);
            if (4 + cdLen > cdBlob.length) return "中央目录长度不符";
            byte[] cd = new byte[cdLen];
            System.arraycopy(cdBlob, 4, cd, 0, cdLen);
            byte[] eocd = new byte[cdBlob.length - 4 - cdLen];
            System.arraycopy(cdBlob, 4 + cdLen, eocd, 0, eocd.length);

            // 改中央目录里每个条目的本地头偏移
            int p = 0;
            int patched = 0;
            while (p + CEN_HEADER <= cd.length && readIntLE(cd, p) == CEN_SIG) {
                int nameLen = readShortLE(cd, p + 28);
                int extraLen = readShortLE(cd, p + 30);
                int commentLen = readShortLE(cd, p + 32);
                String nm = new String(cd, p + CEN_HEADER, nameLen, java.nio.charset.StandardCharsets.UTF_8);
                Long off = newOffset.get(nm);
                if (off == null) return "中央目录条目在布局里找不到: " + nm;
                writeIntLE(cd, p + 42, off.intValue());
                patched++;
                p += CEN_HEADER + nameLen + extraLen + commentLen;
            }
            if (patched != layout.length()) {
                return "中央目录条目数(" + patched + ")与布局(" + layout.length() + ")不符";
            }

            long cdStart = written;
            dst.seek(written);
            dst.write(cd);
            written += cd.length;

            // 改 EOCD 里的 CD 大小与偏移
            int eocdPos = -1;
            for (int i = eocd.length - 22; i >= 0; i--) {
                if (readIntLE(eocd, i) == EOCD_SIG) { eocdPos = i; break; }
            }
            if (eocdPos < 0) return "EOCD 损坏";
            writeIntLE(eocd, eocdPos + 12, cd.length);
            writeIntLE(eocd, eocdPos + 16, (int) cdStart);
            dst.seek(written);
            dst.write(eocd);
            written += eocd.length;

            dst.setLength(written);
            return null;
        }
        finally {
            try { if (src != null) src.close(); } catch (Exception ignored) {}
            try { if (dst != null) dst.close(); } catch (Exception ignored) {}
        }
    }

    /** 从 RandomAccessFile 拷 n 字节到 dst（dst 位置需已 seek 好），返回实拷字节数 */
    private static long pipe(RandomAccessFile in, RandomAccessFile dst, long n, byte[] buf) throws Exception {
        long done = 0;
        while (done < n) {
            int k = (int) Math.min(buf.length, n - done);
            int r = in.read(buf, 0, k);
            if (r <= 0) break;
            dst.write(buf, 0, r);
            done += r;
        }
        return done;
    }

    /** 从输入流拷 n 字节到 dst，返回实拷字节数 */
    private static long pipe(java.io.InputStream in, RandomAccessFile dst, long n, byte[] buf) throws Exception {
        long done = 0;
        while (done < n) {
            int k = (int) Math.min(buf.length, n - done);
            int r = in.read(buf, 0, k);
            if (r <= 0) break;
            dst.write(buf, 0, r);
            done += r;
        }
        return done;
    }

    /** 把 body 调整到恰好 span 字节：短了补零，长了截断 */
    private static byte[] fit(byte[] body, long span) {
        if (body.length == span) return body;
        byte[] out = new byte[(int) span];
        System.arraycopy(body, 0, out, 0, (int) Math.min(body.length, span));
        return out;
    }

    private static byte[] hexToBytes(String h) {
        int n = h.length() / 2;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
        return b;
    }

    private static byte[] readAll(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) { return readAll(in); }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    static String sha256(File f) {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        }
        catch (Throwable t) {
            return "";
        }
    }

    /** zip 中央目录解析（只读结构，不解压） */
    static final class ZipIndex {
        static final class Entry {
            String name;
            int crc;
            long csize;
            long localOffset;
            long headLen;
            long dataStart;
        }
        final Map<String, Entry> map = new HashMap<>();
        long dataEnd;

        Entry entry(String name) { return map.get(name); }

        static ZipIndex read(File apk) {
            try (RandomAccessFile raf = new RandomAccessFile(apk, "r")) {
                long size = raf.length();
                int tailLen = (int) Math.min(size, 65536 + 22);
                byte[] tail = new byte[tailLen];
                raf.seek(size - tailLen);
                raf.readFully(tail);
                int eocdPos = -1;
                for (int i = tailLen - 22; i >= 0; i--) {
                    if (readIntLE(tail, i) == EOCD_SIG) { eocdPos = i; break; }
                }
                if (eocdPos < 0) return null;
                int count = readShortLE(tail, eocdPos + 10);
                long cdSize = readIntLE(tail, eocdPos + 12) & 0xFFFFFFFFL;
                long cdOffset = readIntLE(tail, eocdPos + 16) & 0xFFFFFFFFL;

                byte[] cd = new byte[(int) cdSize];
                raf.seek(cdOffset);
                raf.readFully(cd);

                ZipIndex z = new ZipIndex();
                int p = 0;
                long maxEnd = 0;
                for (int k = 0; k < count; k++) {
                    if (readIntLE(cd, p) != CEN_SIG) return null;
                    Entry e = new Entry();
                    e.crc = readIntLE(cd, p + 16);
                    e.csize = readIntLE(cd, p + 20) & 0xFFFFFFFFL;
                    int nameLen = readShortLE(cd, p + 28);
                    int extraLen = readShortLE(cd, p + 30);
                    int commentLen = readShortLE(cd, p + 32);
                    e.localOffset = readIntLE(cd, p + 42) & 0xFFFFFFFFL;
                    e.name = new String(cd, p + CEN_HEADER, nameLen, java.nio.charset.StandardCharsets.UTF_8);

                    byte[] lh = new byte[LOC_HEADER];
                    raf.seek(e.localOffset);
                    raf.readFully(lh);
                    if (readIntLE(lh, 0) != LOC_SIG) return null;
                    int nlen = readShortLE(lh, 26);
                    int elen = readShortLE(lh, 28);
                    e.headLen = LOC_HEADER + nlen + elen;
                    e.dataStart = e.localOffset + e.headLen;
                    maxEnd = Math.max(maxEnd, e.dataStart + e.csize);

                    z.map.put(e.name, e);
                    p += CEN_HEADER + nameLen + extraLen + commentLen;
                }
                z.dataEnd = maxEnd;
                return z;
            }
            catch (Throwable t) {
                return null;
            }
        }
    }

    static int readIntLE(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    static int readShortLE(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    static void writeIntLE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
        b[off + 2] = (byte) ((v >> 16) & 0xFF);
        b[off + 3] = (byte) ((v >> 24) & 0xFF);
    }
}