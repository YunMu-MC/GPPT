package com.winlator.license;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * 资源文件同步（app-update-integration.md 的第二层）：
 * 拉 manifest → 本地算 sha256 → POST /app/verify → 只下 repair 里的差异文件。
 * 只校验受管目录（游戏目录），不碰存档/日志。
 */
public final class ResourceSync {
    private static final String TAG = "PALicense";
    private static final int MAX_FILES = 4000;

    public interface Report {
        /** result: intact / incomplete / tampered / error / skipped */
        void done(String result, int missing, int modified, long needBytes, String message);
    }

    private ResourceSync() {}

    /** 调 verify，拿到需要补下的文件清单。 */
    public static void check(final Activity activity, final File managedRoot, final Report cb) {
        final Handler ui = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            String result = "skipped";
            String msg = null;
            int missing = 0;
            int modified = 0;
            long bytes = 0;
            try {
                LicenseApi api = new LicenseApi(new LicenseStore(activity));
                int vc = AppUpdater.versionCode(activity);
                String dev = DeviceId.get(activity);

                // 先确认服务端有这一版；没有就跳过（no_release 时 verify 会回 unknown_version）
                LicenseApi.Outcome upd = api.getPath(LicenseContract.P_APP_UPDATE
                        + "?app=" + AppUpdater.APP_ID + "&channel=" + AppUpdater.channel(activity)
                        + "&version_code=" + vc + "&device_id=" + (dev == null ? "" : dev));
                if (!upd.ok) {
                    msg = "查更新失败：" + upd.result;
                }
                else if (!LicenseApi.acceptable(api.verifySignature(upd.json, null))) {
                    msg = "更新信息验签失败";
                }
                else {
                    String ur = upd.json.optString("result");
                    JSONObject rel = upd.json.optJSONObject("release");
                    if (rel == null || (!"up_to_date".equals(ur) && !"update_available".equals(ur))) {
                        msg = "服务端还没有发布版本（" + ur + "）";
                    }
                    else {
                        int serverVc = rel.optInt("version_code", vc);
                        if (serverVc > vc) {
                            // 有新版：交给 APK 更新流程，资源校验先不做
                            msg = "有新版本 " + serverVc + "，先更新客户端";
                            result = "need_apk_update";
                        }
                        else {
                            JSONObject body = new JSONObject();
                            body.put("app", AppUpdater.APP_ID);
                            body.put("channel", AppUpdater.channel(activity));
                            body.put("version_code", vc);
                            body.put("device_id", dev == null ? "" : dev);
                            body.put("apk_sha256", apkSha(activity));
                            body.put("files", scan(managedRoot));

                            LicenseApi.Outcome out = api.postPath(LicenseContract.P_APP_VERIFY, body);
                            if (!out.ok) {
                                msg = "校验失败：" + out.result;
                            }
                            else if (!LicenseApi.acceptable(api.verifySignature(out.json, null))) {
                                msg = "校验响应验签失败";
                            }
                            else {
                                JSONObject j = out.json;
                                result = j.optString("result", "error");
                                JSONObject counts = j.optJSONObject("counts");
                                if (counts != null) {
                                    missing = counts.optInt("missing", 0);
                                    modified = counts.optInt("modified", 0);
                                }
                                JSONArray repair = j.optJSONArray("repair");
                                if (repair != null) {
                                    for (int i = 0; i < repair.length(); i++) {
                                        bytes += repair.optJSONObject(i).optLong("size", 0);
                                    }
                                }
                            }
                        }
                    }
                }
            }
            catch (Exception e) {
                msg = String.valueOf(e.getMessage());
                Log.w(TAG, "资源校验异常: " + e);
            }
            final String fr = result, fm = msg;
            final int fmiss = missing, fmod = modified;
            final long fb = bytes;
            ui.post(() -> cb.done(fr, fmiss, fmod, fb, fm));
        }, "resource-verify").start();
    }

    /** 需要补下时弹窗征询，用户同意才下载。 */
    public static void offer(final Activity activity, final File root, int missing, int modified, long bytes,
                             String result) {
        String what = "incomplete".equals(result)
                ? ("缺少 " + missing + " 个文件")
                : ((missing + modified) + " 个文件需要修复");
        String size = bytes > 0 ? String.format("%.1f MB", bytes / 1048576f) : "";
        new AlertDialog.Builder(activity)
                .setTitle("游戏文件需要更新")
                .setMessage(what + (size.isEmpty() ? "" : "（约 " + size + "）")
                        + "\n\n现在下载？下载完会自动校验完整性。")
                .setPositiveButton("立即下载", (d, w) -> download(activity, root))
                .setNegativeButton("稍后", null)
                .show();
    }

    /** 依次下载 repair 列表里的文件，逐个校验 sha256 后落盘。 */
    public static void download(final Activity activity, final File root) {
        final ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        final TextView label = new TextView(activity);
        label.setPadding(48, 32, 48, 8);
        label.setText("正在同步文件…");
        android.widget.LinearLayout box = new android.widget.LinearLayout(activity);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.addView(label);
        box.addView(bar);

        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("同步中")
                .setView(box)
                .setCancelable(false)
                .create();
        dialog.show();

        final Handler ui = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            String err = null;
            int ok = 0;
            try {
                LicenseApi api = new LicenseApi(new LicenseStore(activity));
                String dev = DeviceId.get(activity);
                JSONObject body = new JSONObject();
                body.put("app", AppUpdater.APP_ID);
                body.put("channel", AppUpdater.channel(activity));
                body.put("version_code", AppUpdater.versionCode(activity));
                body.put("device_id", dev == null ? "" : dev);
                body.put("apk_sha256", apkSha(activity));
                body.put("files", scan(root));

                LicenseApi.Outcome out = api.postPath(LicenseContract.P_APP_VERIFY, body);
                JSONArray repair = out.ok ? out.json.optJSONArray("repair") : null;
                if (repair == null || repair.length() == 0) {
                    err = "服务端没有返回需要下载的文件";
                }
                else {
                    int total = repair.length();
                    for (int i = 0; i < total; i++) {
                        JSONObject f = repair.getJSONObject(i);
                        String rel = f.optString("path");
                        String sha = f.optString("sha256");
                        String url = f.optString("url");
                        if (rel.isEmpty() || url.isEmpty()) continue;
                        File dst = new File(root, rel);
                        File parent = dst.getParentFile();
                        if (parent != null && !parent.exists() && !parent.mkdirs()) continue;

                        int finalI = i;
                        ui.post(() -> {
                            bar.setProgress((int) ((finalI + 1) * 100f / total));
                            label.setText("正在同步 " + (finalI + 1) + " / " + total + "\n" + rel);
                        });
                        if (fetchTo(url, dst, sha)) ok++;
                    }
                }
            }
            catch (Exception e) {
                err = String.valueOf(e.getMessage());
                Log.w(TAG, "资源同步异常: " + e);
            }
            final String fe = err;
            final int fok = ok;
            ui.post(() -> {
                dialog.dismiss();
                new AlertDialog.Builder(activity)
                        .setTitle(fe == null ? "同步完成" : "同步未完成")
                        .setMessage(fe == null ? ("已更新 " + fok + " 个文件") : fe)
                        .setPositiveButton("知道了", null)
                        .show();
            });
        }, "resource-sync").start();
    }

    private static boolean fetchTo(String url, File dst, String wantSha) {
        HttpURLConnection conn = null;
        File tmp = new File(dst.getParentFile(), dst.getName() + ".part");
        try {
            String target = url.startsWith("http") ? url : LicenseContract.BASE_URL + url;
            conn = (HttpURLConnection) new URL(target).openConnection();
            conn.setConnectTimeout(LicenseContract.TIMEOUT_CONNECT_MS);
            conn.setReadTimeout(60000);
            try (InputStream in = conn.getInputStream();
                 FileOutputStream fos = new FileOutputStream(tmp)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
            }
            if (!wantSha.isEmpty() && !AppUpdater.sha256(tmp).equalsIgnoreCase(wantSha)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                Log.w(TAG, "文件校验失败: " + dst.getName());
                return false;
            }
            //noinspection ResultOfMethodCallIgnored
            if (dst.exists()) dst.delete();
            return tmp.renameTo(dst);
        }
        catch (Exception e) {
            Log.w(TAG, "下载失败 " + dst.getName() + ": " + e);
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
        finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 扫描受管目录，生成 {path,size,sha256} 列表（跳过崩溃转储与临时文件）。 */
    public static JSONArray scan(File root) {
        JSONArray arr = new JSONArray();
        List<File> stack = new ArrayList<>();
        if (root != null && root.isDirectory()) stack.add(root);
        int count = 0;
        while (!stack.isEmpty() && count < MAX_FILES) {
            File dir = stack.remove(stack.size() - 1);
            File[] kids = dir.listFiles();
            if (kids == null) continue;
            for (File f : kids) {
                if (f.isDirectory()) {
                    stack.add(f);
                    continue;
                }
                String name = f.getName();
                if (name.endsWith(".part") || name.endsWith(".dmp") || name.startsWith("Crash_")) continue;
                if (count >= MAX_FILES) break;
                try {
                    String rel = root.toURI().relativize(f.toURI()).getPath();
                    if (rel.endsWith("/")) continue;
                    JSONObject o = new JSONObject();
                    o.put("path", rel);
                    o.put("size", f.length());
                    o.put("sha256", AppUpdater.sha256(f));
                    arr.put(o);
                    count++;
                }
                catch (Exception ignored) { }
            }
        }
        return arr;
    }

    private static String apkSha(Activity activity) {
        try {
            android.content.pm.PackageInfo pi =
                    activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
            return AppUpdater.sha256(new File(pi.applicationInfo.sourceDir));
        }
        catch (Exception e) {
            return "";
        }
    }
}