package com.winlator.license;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 更新包下载服务。
 *
 * 为什么必须单独跑服务：APK 有 160MB+，用户在下载中切走（微信、抖音）时，
 * 普通线程会跟着 Activity 一起被系统回收，下载就断在半路。
 * 这里用前台服务 + 通知，切后台也不断，下完直接拉起系统安装器。
 */
public class UpdateService extends Service {
    private static final String TAG = "PAUpdate";
    private static final String CHANNEL_ID = "gppt_update";
    private static final int NOTIF_ID = 0x9A11;

    public static final String EXTRA_KIND = "kind";
    public static final String KIND_APK = "apk";
    public static final String KIND_ENGINE = "engine";
    public static final String EXTRA_URL = "url";
    public static final String EXTRA_SHA = "sha256";
    public static final String EXTRA_SIZE = "size";
    public static final String EXTRA_RELEASE_ID = "release_id";

    private Thread worker;
    private android.os.PowerManager.WakeLock wakeLock;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        final String kind = intent.getStringExtra(EXTRA_KIND);
        final String url = intent.getStringExtra(EXTRA_URL);
        final String sha = intent.getStringExtra(EXTRA_SHA);
        final long size = intent.getLongExtra(EXTRA_SIZE, 0);
        final int releaseId = intent.getIntExtra(EXTRA_RELEASE_ID, 0);

        if (AppUpdater.dlWorkerActive) {
            // 已经在下了：重进 app / 重复点按钮都不要重新开一条线程（会写坏同一个文件）。
            // 但必须先把前台通知挂上——系统对 startForegroundService 有 5 秒内必须
            // startForeground 的硬要求，直接 return 会被判超时并杀掉整个进程。
            android.util.Log.i("PAUpdate", "下载已在进行，忽略重复启动");
            try {
                startForegroundCompat(buildNotification("正在更新…", AppUpdater.dlPct));
            }
            catch (Exception e) {
                android.util.Log.w("PAUpdate", "挂前台通知失败: " + e);
            }
            return START_NOT_STICKY;
        }

        AppUpdater.dlWorkerActive = true;
        AppUpdater.dlRunning = true;
        AppUpdater.dlFinished = false;
        AppUpdater.dlError = null;
        AppUpdater.dlDone = 0;
        AppUpdater.dlTotal = size;
        AppUpdater.dlPct = 0;

        startForegroundCompat(buildNotification("准备下载更新…", 0));

        // 锁屏/切后台时 CPU 会被挂起，下载线程就停了：下载期间拿一个 partial wakelock
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "gppt:update");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(30 * 60 * 1000L);
                Log.i(TAG, "已持有 partial wakelock（30 分钟），后台/锁屏继续下载");
            }
        }
        catch (Exception e) {
            Log.w(TAG, "拿 wakelock 失败: " + e);
        }

        if (KIND_ENGINE.equals(kind)) {
            AppUpdater.dlKind = KIND_ENGINE;
            worker = new Thread(this::runEngineModule, "engine-worker");
        }
        else {
            AppUpdater.dlKind = KIND_APK;
            worker = new Thread(() -> download(url, sha, size, releaseId), "update-worker");
        }
        worker.start();
        return START_NOT_STICKY;
    }

    /** 引擎模块：拉清单 → 只下改动文件，进度写进 AppUpdater 的静态状态 */
    private void runEngineModule() {
        try {
            Log.i(TAG, "引擎更新线程启动");
            EngineModule.Plan plan = EngineModule.plan(this);
            Log.i(TAG, "计划: 需下载 " + plan.count + " 个 / " + String.format("%.1f MB", plan.bytes / 1048576f));
            AppUpdater.dlTotal = plan.bytes;
            AppUpdater.dlDone = 0;
            AppUpdater.dlPct = 0;
            if (plan.isEmpty()) {
                AppUpdater.dlFinished = true;
                AppUpdater.dlRunning = false;
                stopForeground(false);
                stopSelf();
                return;
            }
            EngineModule.download(this, plan, new EngineModule.Listener() {
                @Override
                public void onFileStart(String path) {
                    AppUpdater.dlCurrent = path;
                    updateNotification("正在更新引擎组件…", AppUpdater.dlPct);
                }

                @Override
                public void onBytes(long done, long total) {
                    AppUpdater.dlDone = done;
                    AppUpdater.dlTotal = total;
                    AppUpdater.dlPct = total > 0 ? (int) (done * 100 / total) : 0;
                    updateNotification("正在更新引擎组件… " + AppUpdater.dlPct + "%",
                            AppUpdater.dlPct);
                }
            });
            AppUpdater.dlError = null;
        }
        catch (Exception e) {
            AppUpdater.dlError = "引擎组件更新失败：" + e.getMessage();
            Log.w(TAG, "引擎模块更新异常: " + e);
            java.io.StringWriter sw = new java.io.StringWriter();
            e.printStackTrace(new java.io.PrintWriter(sw));
            for (String line : sw.toString().split("\n")) Log.w(TAG, "  " + line);
        }
        releaseWakeLock();
        AppUpdater.dlWorkerActive = false;
        AppUpdater.dlRunning = false;
        AppUpdater.dlFinished = true;
        if (AppUpdater.dlError == null) {
            updateNotification("引擎组件已更新", 100);
        }
        else {
            updateNotification(AppUpdater.dlError, 0);
        }
        stopForeground(false);
        stopSelf();
    }

    private void download(String url, String sha, long size, int releaseId) {
        File out = UpdatePaths.finalApk(this);
        String error = null;

        // 先试差量更新：只下变化的 zip 条目（通常 1~2 MB），拼装出完整 APK。
        // 任何一步不对（服务器没留旧包、拼装 sha 不符、条目缺失）都静默回退整包下载。
        if (releaseId > 0) {
            try {
                updateNotification("正在准备增量更新…", 0);
                DeltaUpdater.Result r = DeltaUpdater.update(this, releaseId, sha,
                        (pct, detail) -> {
                            AppUpdater.dlPct = pct;
                            updateNotification(detail, pct);
                        });
                if (r.ok && r.apk != null && r.apk.isFile()) {
                    Log.i(TAG, "增量更新成功，下载 " + String.format("%.2f MB", r.downloadedBytes / 1048576f));
                    // 拼装好的包在 cache/delta 目录，挪到标准位置
                    if (out.exists()) out.delete();
                    if (!r.apk.renameTo(out)) {
                        // 跨分区 rename 可能失败，退回复制
                        try (InputStream in = new java.io.FileInputStream(r.apk);
                             FileOutputStream fos = new FileOutputStream(out)) {
                            byte[] buf = new byte[1 << 16];
                            int n;
                            while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
                        }
                        r.apk.delete();
                    }
                    releaseWakeLock();
                    AppUpdater.dlError = null;
                    AppUpdater.dlWorkerActive = false;
                    AppUpdater.dlRunning = false;
                    AppUpdater.dlFinished = true;
                    updateNotification("更新已就绪，点此安装", 100);
                    install(out);
                    stopForeground(false);
                    stopSelf();
                    return;
                }
                Log.i(TAG, "增量未成，回退整包下载：" + r.reason);
            }
            catch (Throwable t) {
                Log.w(TAG, "增量更新异常，回退整包：" + t);
            }
        }

        // 整包下载（兜底）
        try {
            String target = url.startsWith("http") ? url : LicenseContract.BASE_URL + url;
            HttpURLConnection conn = (HttpURLConnection) new URL(target).openConnection();
            conn.setConnectTimeout(LicenseContract.TIMEOUT_CONNECT_MS);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("User-Agent", "GPPT-Android/" + Build.VERSION.RELEASE);
            int total = conn.getContentLength();
            if (total <= 0) total = (int) size;

            try (InputStream in = conn.getInputStream();
                 FileOutputStream fos = new FileOutputStream(out)) {
                byte[] buf = new byte[1 << 16];
                long done = 0;
                int n;
                int lastPct = -1;
                while ((n = in.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    done += n;
                    AppUpdater.dlDone = done;
                    AppUpdater.dlTotal = total;
                    int pct = total > 0 ? (int) (done * 100 / total) : 0;
                    if (pct != lastPct) {
                        lastPct = pct;
                        AppUpdater.dlPct = pct;
                        updateNotification("正在下载更新… " + pct + "%", pct);
                    }
                    if (AppUpdater.dlCancel) {
                        error = "已取消";
                        break;
                    }
                }
            }

            if (error == null && sha != null && !sha.isEmpty()) {
                updateNotification("正在校验安装包…", 100);
                String got = AppUpdater.sha256(out);
                if (!got.equalsIgnoreCase(sha)) {
                    error = "安装包校验失败（sha256 不匹配），已丢弃";
                    //noinspection ResultOfMethodCallIgnored
                    out.delete();
                }
            }
        }
        catch (Exception e) {
            error = "下载失败：" + e.getMessage();
            Log.w(TAG, "下载异常: " + e);
        }

        releaseWakeLock();
        AppUpdater.dlError = error;
        AppUpdater.dlWorkerActive = false;
        AppUpdater.dlRunning = false;
        AppUpdater.dlFinished = true;

        if (error == null) {
            updateNotification("更新已就绪，点此安装", 100);
            install(out);
        }
        else {
            updateNotification("更新失败：" + error, 0);
        }
        stopForeground(false);
        stopSelf();
    }

    private void install(File apkFile) {
        try {
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".FileProvider", apkFile);
            Intent it = new Intent(Intent.ACTION_VIEW);
            it.setDataAndType(uri, "application/vnd.android.package-archive");
            it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(it);
        }
        catch (Exception e) {
            Log.w(TAG, "拉起安装器失败: " + e);
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        }
        catch (Exception ignored) { }
        wakeLock = null;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "软件更新",
                NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(String text, int pct) {
        Intent open = new Intent(this, com.winlator.MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setContentTitle("GPPT 更新")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .setContentIntent(pi);
        if (pct > 0) b.setProgress(100, pct, false);
        return b.build();
    }

    private void updateNotification(String text, int pct) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(text, pct));
    }

    private void startForegroundCompat(Notification n) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        }
        else {
            startForeground(NOTIF_ID, n);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}