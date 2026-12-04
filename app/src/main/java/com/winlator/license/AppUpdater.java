package com.winlator.license;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.winlator.R;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/**
 * 云更新下发（按 docs/app-update-integration.md 实现）。
 * 与卡密无关：不需要登录，靠响应里的 ed25519 签名防伪。
 */
public final class AppUpdater {
    // ===== 下载状态（由 UpdateService 写，弹窗读）=====
    public static volatile boolean dlRunning = false;
    /** 更新服务里真的有下载线程在跑（和 dlRunning 区分：dlRunning 表示"下载流程进行中"）。 */
    public static volatile boolean dlWorkerActive = false;
    public static volatile boolean dlFinished = false;
    public static volatile boolean dlCancel = false;
    public static volatile int dlPct = 0;
    public static volatile long dlDone = 0;
    public static volatile long dlTotal = 0;
    public static volatile String dlError = null;
    /** apk / engine：这次更新的是哪一类 */
    public static volatile String dlKind = "apk";
    /** 当前正在下哪个文件（引擎模块用） */
    public static volatile String dlCurrent = "";

    /** 同一时刻只允许一个更新弹窗，重复唤起直接忽略（否则会叠成两层）。 */
    private static AlertDialog currentDialog = null;
    /** 同一时刻只跑一次查版本请求；期间进来的调用排队，结果一起发。 */
    private static boolean checking = false;
    private static final java.util.List<CheckCallback> waiting = new java.util.ArrayList<>();

    private static final String TAG = "PALicense";
    /** 发版时填的应用标识 */
    public static final String APP_ID = "gppt";

    /**
     * 本机该拉哪个更新通道 —— 由安装包自己的 versionName 后缀决定，不写死。
     *
     *   …rc.N-B  → preview（预览版只能拉到预览包）
     *   …-A      → stable （正式版只能拉到正式包）
     *
     * 为什么必须按后缀走：版本号是随包编译进去的，改不了；
     * 而通道若写死成 stable，预览版就会去拉正式渠道的包，两个通道就串了。
     * 认不出后缀（老包 / 版本名被改）时兜底到 preview —— stable 长期为空，
     * 兜底过去等于「永远收不到更新」，这些老客户端就再也升不上来。
     */
    private static String channelCache = null;

    public static String channel(Context ctx) {
        if (channelCache != null) return channelCache;
        String v = "";
        try {
            v = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        }
        catch (Exception ignored) { }
        if (v == null) v = "";
        if (v.endsWith("-B")) channelCache = "preview";
        else if (v.endsWith("-A")) channelCache = "stable";
        else {
            // 没有后缀的是老包（1169 / 1160 / 1159 / 1158 / …）。以前这里兜底到 stable，
            // 而 stable 通道长期为空，这些包请求后拿到 no_release，永远升不上去。
            // 兜底到 preview：预览通道一直在发版，至少能收到更新，不会卡死在老版本。
            channelCache = "preview";
            Log.w(TAG, "versionName 没有通道后缀（" + v + "），按 preview 处理");
        }
        return channelCache;
    }

    public interface CheckCallback {
        /**
         * @param payload null 表示无需更新（up_to_date / no_release / 网络失败）
         *                force=true 表示必须更新才能继续用
         */
        void done(JSONObject payload, boolean force, String error);
    }

    private AppUpdater() {}

    /** 当前安装包的 versionCode */
    public static int versionCode(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionCode;
        }
        catch (Exception e) {
            return 0;
        }
    }

    /** 查更新：GET /api/v1/app/update */
    public static void check(final Context ctx, final CheckCallback cb) {
        synchronized (waiting) {
            if (checking) {
                android.util.Log.i(TAG, "check 已在飞行中，这次调用排队等结果");
                waiting.add(cb);
                return;
            }
            checking = true;
        }
        final Handler ui = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            JSONObject payload = null;
            boolean force = false;
            String err = null;
            try {
                String dev = DeviceId.get(ctx);
                // device_id 参与灰度分桶，必须传
                String path = LicenseContract.P_APP_UPDATE
                        + "?app=" + APP_ID
                        + "&channel=" + channel(ctx)
                        + "&version_code=" + versionCode(ctx)
                        + "&device_id=" + (dev == null ? "" : dev);
                LicenseApi api = new LicenseApi(new LicenseStore(ctx));
                long tReq = System.currentTimeMillis();
                LicenseApi.Outcome out = api.getPath(path);
                Log.i(TAG, "GET " + path + " → ok=" + out.ok + " " + (System.currentTimeMillis() - tReq) + " ms");
                if (!out.ok) {
                    err = out.message == null ? out.result : out.message;
                    Log.w(TAG, "update 失败: " + out.result + " " + err);
                }
                else {
                    JSONObject json = out.json;
                    // 验签：失败就不采信这份响应的任何字段
                    if (!LicenseApi.acceptable(api.verifySignature(json, null))) {
                        err = "更新信息验签失败";
                        Log.w(TAG, "update 验签失败，忽略响应");
                    }
                    else {
                        String result = json.optString("result");
                        JSONObject rel = json.optJSONObject("release");
                        Log.i(TAG, "update 验签通过: result=" + result
                                + (rel == null ? "" : " server_ver=" + rel.optInt("version_code")));
                        if ("update_available".equals(result)) {
                            payload = json;
                            force = json.optBoolean("force", false);
                        }
                    }
                }
            }
            catch (Exception e) {
                err = String.valueOf(e.getMessage());
                Log.w(TAG, "update 异常: " + e);
            }
            final JSONObject fp = payload;
            final boolean ff = force;
            final String fe = err;
            ui.post(() -> {
                java.util.List<CheckCallback> also;
                synchronized (waiting) {
                    checking = false;
                    also = new java.util.ArrayList<>(waiting);
                    waiting.clear();
                }
                cb.done(fp, ff, fe);
                for (CheckCallback other : also) other.done(fp, ff, fe);
            });
        }, "app-update").start();
    }

    /** 已安装包的版本名（取不到时退回 versionCode 文本）。 */
    public static String currentVersionName(android.content.Context ctx) {
        try {
            android.content.pm.PackageInfo pi = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0);
            String name = pi.versionName;
            if (name != null && !name.isEmpty()) return name;
            return String.valueOf(versionCode(ctx));
        } catch (Exception e) {
            return String.valueOf(versionCode(ctx));
        }
    }

    /**
     * 弹更新提示。
     *
     * 产品约定：不给「稍后」，有新版就是必须更新；但下载安装必须是用户自己点一下确认，
     * 不能静默下载。所以窗口不可取消（返回键无效），只有一个「立即更新」。
     *
     * 原来这里还有个 force 参数，但内部从来没读过（调用点却传了不同的值），读代码的人
     * 会误以为「传 false 就能关掉弹窗」。产品上只有一种行为，所以参数已删除。
     */
    public static void prompt(final Activity activity, final JSONObject payload) {
        JSONObject release = payload.optJSONObject("release");
        JSONObject apk = payload.optJSONObject("apk");
        if (release == null || apk == null) return;

        String versionName = release.optString("version_name", "");
        int code = release.optInt("version_code", 0);
        String notes = release.optString("notes", "").trim();
        long size = apk.optLong("size", 0);

        final android.view.View view = activity.getLayoutInflater()
                .inflate(R.layout.dialog_app_update, null);

        TextView current = view.findViewById(R.id.TVUpdateCurrent);
        TextView latest = view.findViewById(R.id.TVUpdateLatest);
        TextView sizeTv = view.findViewById(R.id.TVUpdateSize);
        TextView notesTv = view.findViewById(R.id.TVUpdateNotes);
        TextView progressTv = view.findViewById(R.id.TVUpdateProgress);
        android.widget.ProgressBar bar = view.findViewById(R.id.PBUpdate);
        android.view.View progressBox = view.findViewById(R.id.LLUpdateProgress);
        TextView btn = view.findViewById(R.id.BtnUpdateNow);

        current.setText(currentVersionName(activity));
        latest.setText(versionName.isEmpty() ? String.valueOf(code)
                : versionName + "（" + code + "）");
        if (size > 0) sizeTv.setText("正在计算增量…");
        // 绝不能先亮整包体积：用户看到「618.7 MB」就以为每次都要下整包，直接放弃更新
        // （这是被反复投诉的点）。这里先占位「正在计算增量…」，等 peek 回来再填真数字；
        // peek 没结果时说清楚「按整包更新」，而不是把大数字静静留在那里。
        final long fullSize = size;
        final int relId = release.optInt("id", 0);
        if (!notes.isEmpty()) {
            notesTv.setText(notes);
            notesTv.setVisibility(android.view.View.VISIBLE);
        }

        if (currentDialog != null && isDialogAlive(currentDialog)) {
            android.util.Log.i(TAG, "更新弹窗已在显示，忽略重复弹出");
            return;
        }

        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setView(view)
                .setCancelable(false)
                .create();
        currentDialog = dialog;
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnKeyListener((d, keyCode, event) -> keyCode == android.view.KeyEvent.KEYCODE_BACK);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawableResource(R.drawable.dialog_update_bg);
        }
        dialog.setOnDismissListener(d -> currentDialog = null);
        dialog.show();
        if (dialog.getWindow() != null) {
            int w = (int) (activity.getResources().getDisplayMetrics().widthPixels * 0.88f);
            dialog.getWindow().setLayout(Math.min(w, 1100),
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        // 弹窗已经显示出来，再问服务器「这次实际要下多少」。回来时弹窗可能已经被关掉
        // （Activity 重建 / 用户退出），所以回写前必须判 isDialogAlive，别往死 View 上写。
        if (size > 0 && relId > 0) {
            new Thread(() -> {
                final long need = DeltaUpdater.peekNeedBytes(activity, relId);
                final String text;
                if (need > 0 && need < fullSize) {
                    text = String.format("本次只需 %.2f MB（整包 %.1f MB）",
                            need / 1048576f, fullSize / 1048576f);
                }
                else if (need > 0) {
                    text = String.format("整包 %.1f MB", fullSize / 1048576f);
                }
                else {
                    // peek 失败（接口不支持增量 / 网络问题）：明确告诉用户按整包走
                    text = String.format("将按整包更新（约 %.1f MB）", fullSize / 1048576f);
                }
                activity.runOnUiThread(() -> {
                    if (!isDialogAlive(dialog)) return;
                    sizeTv.setText(text);
                });
            }, "pa-size-peek").start();
        }
        else if (size > 0) {
            sizeTv.setText(String.format("整包 %.1f MB", size / 1048576f));
        }

        btn.setOnClickListener(v -> {
            btn.setEnabled(false);
            btn.setText("正在更新…");
            btn.setAlpha(0.6f);
            progressBox.setVisibility(android.view.View.VISIBLE);

            AppUpdater.dlCancel = false;
            Intent svc = new Intent(activity, UpdateService.class);
            svc.putExtra(UpdateService.EXTRA_URL, apk.optString("url", ""));
            svc.putExtra(UpdateService.EXTRA_SHA, apk.optString("sha256", ""));
            svc.putExtra(UpdateService.EXTRA_SIZE, apk.optLong("size", 0));
            svc.putExtra(UpdateService.EXTRA_RELEASE_ID, release.optInt("id", 0));
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                activity.startForegroundService(svc);
            }
            else {
                activity.startService(svc);
            }

            startProgressPolling(activity, dialog, bar, progressTv);
        });

        // 重进 app 时：下载还在跑就接着显示进度；已经下好了就直接给「安装更新」
        if (dlRunning) {
            btn.setEnabled(false);
            btn.setText("正在更新…");
            btn.setAlpha(0.6f);
            progressBox.setVisibility(android.view.View.VISIBLE);
            startProgressPolling(activity, dialog, bar, progressTv);
        }
        else if (dlFinished && dlError == null) {
            final File done = UpdatePaths.finalApk(activity);
            if (done.exists()) {
                btn.setText("安装更新");
                progressBox.setVisibility(android.view.View.VISIBLE);
                bar.setProgress(100);
                progressTv.setText("更新包已下载完成，点击安装");
                btn.setOnClickListener(v -> {
                    dialog.dismiss();
                    installApk(activity, done);
                });
            }
        }
    }

    /**
     * 引擎组件更新弹窗。
     *
     * 和 APK 更新用同一套卡片：同样只有一个「立即更新」、不可取消，
     * 下载进度同样画在弹窗里（引擎走前台服务，切后台不断）。
     */
    public static void promptEngine(final Activity activity, final EngineModule.Plan plan) {
        if (plan == null || plan.isEmpty()) return;
        if (currentDialog != null && isDialogAlive(currentDialog)) return;

        final android.view.View view = activity.getLayoutInflater()
                .inflate(R.layout.dialog_app_update, null);

        TextView current = view.findViewById(R.id.TVUpdateCurrent);
        TextView latest = view.findViewById(R.id.TVUpdateLatest);
        TextView sizeTv = view.findViewById(R.id.TVUpdateSize);
        TextView notesTv = view.findViewById(R.id.TVUpdateNotes);
        TextView progressTv = view.findViewById(R.id.TVUpdateProgress);
        android.widget.ProgressBar bar = view.findViewById(R.id.PBUpdate);
        android.view.View progressBox = view.findViewById(R.id.LLUpdateProgress);
        TextView btn = view.findViewById(R.id.BtnUpdateNow);
        TextView title = view.findViewById(R.id.TVUpdateTitle);

        title.setText("引擎组件更新");
        TextView kicker = view.findViewById(R.id.TVUpdateKicker);
        TextView curLabel = view.findViewById(R.id.TVUpdateCurrentLabel);
        TextView newLabel = view.findViewById(R.id.TVUpdateLatestLabel);
        TextView sizeLabel = view.findViewById(R.id.TVUpdateSizeLabel);
        if (kicker != null) kicker.setText("GPPT 引擎组件");
        if (curLabel != null) curLabel.setText("组件总数");
        if (newLabel != null) newLabel.setText("需要下载");
        if (sizeLabel != null) sizeLabel.setText("下载体积");
        current.setText(plan.totalFiles + " 个文件");
        latest.setText(plan.count + " 个文件");
        sizeTv.setText(String.format("%.1f MB", plan.bytes / 1048576f));
        notesTv.setText("只下载这次改动过的文件，未变化的组件不会重复下载。");
        notesTv.setVisibility(android.view.View.VISIBLE);

        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setView(view).setCancelable(false).create();
        currentDialog = dialog;
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnKeyListener((d, k, e) -> k == android.view.KeyEvent.KEYCODE_BACK);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawableResource(R.drawable.dialog_update_bg);
        }
        dialog.setOnDismissListener(d -> currentDialog = null);
        dialog.show();
        if (dialog.getWindow() != null) {
            int w = (int) (activity.getResources().getDisplayMetrics().widthPixels * 0.88f);
            dialog.getWindow().setLayout(Math.min(w, 1100),
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        btn.setOnClickListener(v -> {
            btn.setEnabled(false);
            btn.setText("正在更新…");
            btn.setAlpha(0.6f);
            progressBox.setVisibility(android.view.View.VISIBLE);

            dlKind = UpdateService.KIND_ENGINE;
            dlCancel = false;
            dlFinished = false;
            dlError = null;
            // 注意：这里绝不能把 dlRunning 置 true —— 服务正是靠它判断"要不要开线程"，
            // 提前置 true 会让服务打日志"下载已在进行，忽略重复启动"然后直接返回（进度永远 0）。
            Intent svc = new Intent(activity, UpdateService.class);
            svc.putExtra(UpdateService.EXTRA_KIND, UpdateService.KIND_ENGINE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) activity.startForegroundService(svc);
            else activity.startService(svc);

            startProgressPolling(activity, dialog, bar, progressTv);
        });
    }

    /** 旧弹窗是否还真的挂在窗口上（Activity 重建后旧引用不可信）。 */
    private static boolean isDialogAlive(AlertDialog d) {
        try {
            return d.isShowing() && d.getWindow() != null
                    && d.getWindow().getDecorView().isAttachedToWindow();
        } catch (Exception e) {
            return false;
        }
    }

    /** 轮询服务写入的下载状态，刷新弹窗里的进度。 */
    private static void startProgressPolling(final Activity activity, final AlertDialog dialog,
                                             final android.widget.ProgressBar bar,
                                             final TextView progressTv) {
        final Handler poll = new Handler(Looper.getMainLooper());
        poll.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!isDialogAlive(dialog)) return;
                int pct = dlPct;
                bar.setProgress(pct);
                long done = dlDone;
                long total = dlTotal;
                String what = "engine".equals(dlKind) ? "正在更新引擎组件" : "正在下载更新";
                if (total > 0) {
                    progressTv.setText(String.format(what + "… %d%%（%.1f / %.1f MB）",
                            pct, done / 1048576f, total / 1048576f));
                }
                else {
                    progressTv.setText(String.format("正在下载更新… %.1f MB", done / 1048576f));
                }
                if (dlFinished) {
                    dialog.dismiss();
                    if (dlError != null) {
                        new AlertDialog.Builder(activity)
                                .setTitle("更新未完成")
                                .setMessage(dlError + "\n\n请检查网络后重新打开软件。")
                                .setCancelable(false)
                                .setPositiveButton("知道了", (d, w) -> activity.finish())
                                .show();
                    }
                    return;
                }
                poll.postDelayed(this, 400);
            }
        }, 400);
    }

    /** 下载到 cache，进度画在弹窗里；校验通过后拉起系统安装器。 */
    private static void downloadToDialog(final Activity activity, final JSONObject apk,
                                         final android.widget.ProgressBar bar,
                                         final TextView progressTv,
                                         final TextView btn,
                                         final AlertDialog dialog) {
        final String url = apk.optString("url", "");
        final String wantSha = apk.optString("sha256", "");
        if (url.isEmpty()) {
            progressTv.setText("安装包地址无效");
            return;
        }
        final Handler ui = new Handler(Looper.getMainLooper());

        new Thread(() -> {
            File out = UpdatePaths.finalApk(activity);
            String error = null;
            try {
                String target = url.startsWith("http") ? url : LicenseContract.BASE_URL + url;
                HttpURLConnection conn = (HttpURLConnection) new URL(target).openConnection();
                conn.setConnectTimeout(LicenseContract.TIMEOUT_CONNECT_MS);
                conn.setReadTimeout(60000);
                conn.setRequestProperty("User-Agent", "GPPT-Android/" + Build.VERSION.RELEASE);
                int total = conn.getContentLength();
                try (InputStream in = conn.getInputStream();
                     FileOutputStream fos = new FileOutputStream(out)) {
                    byte[] buf = new byte[1 << 16];
                    long done = 0;
                    int n;
                    int lastPct = -1;
                    while ((n = in.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                        done += n;
                        int pct = total > 0 ? (int) (done * 100 / total) : 0;
                        if (pct != lastPct) {
                            lastPct = pct;
                            final int p = pct;
                            final long d = done;
                            ui.post(() -> {
                                bar.setProgress(p);
                                progressTv.setText(total > 0
                                        ? String.format("正在下载更新… %d%%（%.1f / %.1f MB）",
                                        p, d / 1048576f, total / 1048576f)
                                        : String.format("正在下载更新… %.1f MB", d / 1048576f));
                            });
                        }
                    }
                }
                if (!wantSha.isEmpty()) {
                    ui.post(() -> progressTv.setText("正在校验安装包…"));
                    String got = sha256(out);
                    if (!got.equalsIgnoreCase(wantSha)) {
                        error = "安装包校验失败（sha256 不匹配），已丢弃";
                        //noinspection ResultOfMethodCallIgnored
                        out.delete();
                    }
                }
            }
            catch (Exception e) {
                error = "下载失败：" + e.getMessage();
            }

            final String fe = error;
            ui.post(() -> {
                dialog.dismiss();
                if (fe != null) {
                    new AlertDialog.Builder(activity)
                            .setTitle("更新未完成")
                            .setMessage(fe + "\n\n请检查网络后重新打开软件。")
                            .setCancelable(false)
                            .setPositiveButton("知道了", (d, w) -> activity.finish())
                            .show();
                    return;
                }
                installApk(activity, out);
            });
        }, "app-download").start();
    }

    /** 下载 APK（带进度）→ 校验 sha256 → 交给系统覆盖安装。 */
    public static void downloadAndInstall(final Activity activity, final JSONObject apk) {
        final String url = apk.optString("url", "");
        final String wantSha = apk.optString("sha256", "");
        if (url.isEmpty()) return;

        final ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        final TextView label = new TextView(activity);
        label.setPadding(48, 32, 48, 8);
        label.setText("正在下载更新…");
        android.widget.LinearLayout box = new android.widget.LinearLayout(activity);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.addView(label);
        box.addView(bar);

        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("更新中")
                .setView(box)
                .setCancelable(false)
                .create();
        dialog.show();

        final Handler ui = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            File out = UpdatePaths.finalApk(activity);
            String error = null;
            try {
                String target = url.startsWith("http") ? url : LicenseContract.BASE_URL + url;
                HttpURLConnection conn = (HttpURLConnection) new URL(target).openConnection();
                conn.setConnectTimeout(LicenseContract.TIMEOUT_CONNECT_MS);
                conn.setReadTimeout(60000);
                conn.setRequestProperty("User-Agent", "GPPT-Android/" + Build.VERSION.RELEASE);
                int total = conn.getContentLength();
                try (InputStream in = conn.getInputStream();
                     FileOutputStream fos = new FileOutputStream(out)) {
                    byte[] buf = new byte[1 << 16];
                    long done = 0;
                    int n;
                    int lastPct = -1;
                    while ((n = in.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                        done += n;
                        int pct = total > 0 ? (int) (done * 100 / total) : 0;
                        if (pct != lastPct) {
                            lastPct = pct;
                            ui.post(() -> bar.setProgress(pct));
                        }
                    }
                }
                catch (Exception e) {
                    error = "下载失败：" + e.getMessage();
                }

                if (error == null && !wantSha.isEmpty()) {
                    String got = sha256(out);
                    if (!got.equalsIgnoreCase(wantSha)) {
                        error = "安装包校验失败（sha256 不匹配），已丢弃";
                        //noinspection ResultOfMethodCallIgnored
                        out.delete();
                    }
                }
            }
            catch (Exception e) {
                error = "下载失败：" + e.getMessage();
            }

            final String fe = error;
            ui.post(() -> {
                dialog.dismiss();
                if (fe != null) {
                    new AlertDialog.Builder(activity)
                            .setTitle("更新未完成")
                            .setMessage(fe)
                            .setPositiveButton("知道了", null)
                            .show();
                    return;
                }
                installApk(activity, out);
            });
        }, "app-download").start();
    }

    private static void installApk(Activity activity, File apkFile) {
        try {
            Uri uri = FileProvider.getUriForFile(activity,
                    activity.getPackageName() + ".FileProvider", apkFile);
            Intent it = new Intent(Intent.ACTION_VIEW);
            it.setDataAndType(uri, "application/vnd.android.package-archive");
            it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(it);
        }
        catch (Exception e) {
            Log.w(TAG, "拉起安装器失败: " + e);
            new AlertDialog.Builder(activity)
                    .setTitle("无法自动安装")
                    .setMessage("安装包已下载到：\n" + apkFile.getAbsolutePath()
                            + "\n\n请手动打开安装。\n（若无法安装，检查是否允许「安装未知应用」）")
                    .setPositiveButton("知道了", null)
                    .show();
        }
    }

    public static String sha256(File f) {
        try (InputStream in = new java.io.FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        }
        catch (Exception e) {
            return "";
        }
    }

    /** 校验用的资源清单（供后续 verify 接口使用，暂时保留入口）。 */
    public static JSONArray scanManagedDir(File root, String managedSubDir) {
        JSONArray arr = new JSONArray();
        File base = new File(root, managedSubDir);
        if (!base.isDirectory()) return arr;
        File[] files = base.listFiles();
        if (files == null) return arr;
        for (File f : files) {
            if (!f.isFile()) continue;
            try {
                JSONObject o = new JSONObject();
                o.put("path", managedSubDir + "/" + f.getName());
                o.put("size", f.length());
                o.put("sha256", sha256(f));
                arr.put(o);
            }
            catch (Exception ignored) { }
        }
        return arr;
    }
}