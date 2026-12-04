package com.winlator;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Bundle;
import android.view.MenuItem;
import android.view.View;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.IntRange;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.GravityCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.preference.PreferenceManager;

import com.google.android.material.navigation.NavigationView;
import com.winlator.contentdialog.AboutDialog;
import com.winlator.core.AppUtils;
import com.winlator.core.Callback;
import com.winlator.core.LocaleHelper;
import com.winlator.core.PreloaderDialog;
import com.winlator.debug.DebugLog;
import com.winlator.container.Container;
import com.winlator.game.GameProvisioner;
import com.winlator.xenvironment.RootFS;
import com.winlator.xenvironment.RootFSInstaller;

public class MainActivity extends AppCompatActivity implements NavigationView.OnNavigationItemSelectedListener {
    public static final boolean DEBUG_MODE = false; // FIXME change to false
    public static final @IntRange(from = 1, to = 19) byte CONTAINER_PATTERN_COMPRESSION_LEVEL = 9;
    public static final byte PERMISSION_WRITE_EXTERNAL_STORAGE_REQUEST_CODE = 1;
    public static final byte OPEN_FILE_REQUEST_CODE = 2;
    public static final byte EDIT_INPUT_CONTROLS_REQUEST_CODE = 3;
    public static final byte OPEN_DIRECTORY_REQUEST_CODE = 4;
    private DrawerLayout drawerLayout;
    public final PreloaderDialog preloaderDialog = new PreloaderDialog(this);
    private boolean editInputControls = false;
    private int selectedProfileId;
    private Callback<Uri> openFileCallback;
    private SharedPreferences preferences;
    private Fragment currentFragment;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        AppUtils.setActivityTheme(this);
        super.onCreate(savedInstanceState);

        preferences = PreferenceManager.getDefaultSharedPreferences(this);
        Intent intent = getIntent();

        // DEBUG 模式：开关是持久化的，这里只负责在启动时把采集拉起来。
        // 关着时 DebugLog 的所有方法立即返回，不产生任何 IO。
        DebugLog.init(this);
        if (DebugLog.isEnabled(this)) {
            DebugLog.i("Main", "启动 · intent=" + intent.getComponent()
                    + " extras=" + intent.getExtras());
        }

        final boolean advancedMode = preferences.getBoolean("advanced_mode", false) || intent.getBooleanExtra("advanced", false);
        final boolean editControls = intent.getBooleanExtra("edit_input_controls", false);

        if (!advancedMode && !editControls) {
            setContentView(R.layout.activity_game_launcher);
            setupLauncherUi();
            if (!requestAppPermissions()) {
                RootFSInstaller.installIfNeeded(this);
                startLauncherFlow();
            }
            // 自动化自测入口：仅当显式传入 auto_launch 时才自动开游戏
            if (intent.getBooleanExtra("auto_launch", false)) {
                btPlay.postDelayed(this::launchGame, 1500);
            }
            return;
        }

        setContentView(R.layout.main_activity);

        drawerLayout = findViewById(R.id.DrawerLayout);
        NavigationView navigationView = findViewById(R.id.NavigationView);
        navigationView.setNavigationItemSelectedListener(this);

        setSupportActionBar(findViewById(R.id.Toolbar));
        ActionBar actionBar = getSupportActionBar();
        actionBar.setDisplayHomeAsUpEnabled(true);

        editInputControls = editControls;
        if (editInputControls) {
            selectedProfileId = intent.getIntExtra("selected_profile_id", 0);
            actionBar.setHomeAsUpIndicator(R.drawable.icon_action_bar_back);
            onNavigationItemSelected(navigationView.getMenu().findItem(R.id.menu_item_input_controls));
            navigationView.setCheckedItem(R.id.menu_item_input_controls);
        }
        else {
            // 高级模式下提供返回游戏库的入口
            MenuItem back = navigationView.getMenu().add(0, 99991, 0, "返回游戏库");
            back.setIcon(R.drawable.icon_action_bar_back);
            back.setOnMenuItemClickListener(item -> {
                preferences.edit().putBoolean("advanced_mode", false).apply();
                recreate();
                return true;
            });

            boolean showShortcutsFirst = preferences.getBoolean("show_shortcuts_first", false);
            int selectedMenuItemId = intent.getIntExtra("selected_menu_item_id", 0);
            int menuItemId = selectedMenuItemId > 0 ? selectedMenuItemId : (showShortcutsFirst ? R.id.menu_item_shortcuts : R.id.menu_item_containers);

            actionBar.setHomeAsUpIndicator(R.drawable.icon_action_bar_menu);
            onNavigationItemSelected(navigationView.getMenu().findItem(menuItemId));
            navigationView.setCheckedItem(menuItemId);
            if (!requestAppPermissions()) RootFSInstaller.installIfNeeded(this);

            int containerId = intent.getIntExtra("container_id", 0);
            String startPath = intent.getStringExtra("start_path");
            if (containerId > 0 && startPath != null) {
                showFragment(new ContainerFileManagerFragment(containerId, startPath));
            }
        }
    }

    // ==================== 游戏库（傻瓜式）界面 ====================

    private Button btPlay;
    private TextView tvStatus;
    private TextView tvDetail;
    private TextView tvBadge;
    private ProgressBar pbProvision;
    private boolean launcherBusy = false;
    /**
     * 点了「开始游戏」但环境还没准备好时置位，准备完成后自动继续启动，
     * 不再要求用户再点一次。只自动续跑一次，避免准备失败时死循环。
     */
    private boolean autoStartAfterProvision = false;
    /** 已经自动续跑过的次数 */
    private int autoStartTries = 0;
    /** 预览版提示本次运行内只弹一次（每次冷启动会重置，用户不会被反复打扰） */
    private boolean previewNoticeAccepted = false;
    /**
     * 上一次按返回键的时间。Kiosk 模式下单击返回不退出，只有 2 秒内连按两次才退出，
     * 防止用户随手按一下返回就退到桌面去开别的 App。
     */
    private long lastBackPressTime = 0;

    private void setupLauncherUi() {
        // 确保内部存储目录存在（容器 D:/E: 盘映射依赖它）
        new java.io.File(AppUtils.INTERNAL_STORAGE).mkdirs();

        // 浅色云电脑风格：浅灰白沉浸式状态栏与深色图标
        getWindow().setStatusBarColor(0xFFF4F6FA);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            getWindow().getDecorView().setSystemUiVisibility(
                    android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }

        btPlay = findViewById(R.id.BTPlay);
        tvStatus = findViewById(R.id.TVGameStatus);
        tvDetail = findViewById(R.id.TVProvisionDetail);
        tvBadge = findViewById(R.id.TVBadge);
        pbProvision = findViewById(R.id.PBProvision);

        TextView tvVersion = findViewById(R.id.TVVersion);
        if (tvVersion != null) {
            try {
                String vn = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
                // 版本名自带前缀（Alpha-…）时不再重复加 v
                String pv = (vn != null && !vn.isEmpty() && !Character.isDigit(vn.charAt(0))) ? "" : "v";
                tvVersion.setText(pv + vn);
                tvVersion.setSingleLine(true);
                tvVersion.setEllipsize(android.text.TextUtils.TruncateAt.END);
            } catch (Exception ignored) { }
        }

        btPlay.setOnClickListener(v -> launchGame());

        View tvAdvanced = findViewById(R.id.TVAdvanced);
        if (tvAdvanced != null) {
            tvAdvanced.setOnClickListener(v -> {
                startActivity(new Intent(MainActivity.this, com.winlator.game.GameSettingsActivity.class));
            });
        }

        View btnBottomSettings = findViewById(R.id.BtnBottomSettings);
        if (btnBottomSettings != null) {
            btnBottomSettings.setOnClickListener(v -> {
                startActivity(new Intent(MainActivity.this, com.winlator.game.GameSettingsActivity.class));
            });
        }

        // 账号入口：登录、看授权状态、换卡密
        View tvAccount = findViewById(R.id.TVAccount);
        if (tvAccount != null) {
            tvAccount.setOnClickListener(v -> startActivity(
                    new Intent(MainActivity.this, com.winlator.license.LicenseActivity.class)));
        }

        View btnTopQuickKey = findViewById(R.id.BtnTopQuickKey);
        if (btnTopQuickKey != null) {
            btnTopQuickKey.setOnClickListener(v -> startActivity(
                    new Intent(MainActivity.this, com.winlator.license.LicenseActivity.class)));
        }

        // 自动侦测游戏安装接口绑定
        setupGameDetectionUi();

        refreshAccountStatus();

        // 首次进入软件时的说明弹窗（看过一次就不再弹，换版本会重新弹一次）
        maybeShowIntroNotice();
    }

    /**
     * 开发说明弹窗。按版本号记忆，同一版本只弹一次；
     * 用户明确要求「进入软件」就看得到，所以放在游戏库界面准备好之后。
     */
    private void maybeShowIntroNotice() {
        final String KEY = "intro_notice_seen_version";
        String seen;
        try {
            seen = preferences.getString(KEY, "");
        }
        catch (Exception e) {
            seen = "";
        }
        if (versionNameOf(this).equals(seen)) return;

        String text =
                "1. 软件仅向服务器回传日志、设备码、IP 地址，不会回传其他任何信息。\n\n" +
                "2. 主力写代码的目前只有 1 个人，我精力的确有限，但仍会坚持更新新的游戏移植、优化当前游戏。\n\n" +
                "3. 卡密完全免费。卡密系统只是防止软件被胡乱传播；卡密限定时间是因为服务器储存有限，要定期清理老数据，二次申请仍然免费。\n" +
                "   另一个原因是给群聊引流——看见有人玩我做的东西，我是真的有成就感。\n\n" +
                "4. 加密是为了防有人拿去做二次微改就发到网上宣传成自己的作品，只防这种人。\n\n" +
                "5. 校验中的反虚拟机检测针对一些恶意行为，正常游玩根本不需要虚拟机。\n\n" +
                "6. 如果你有能力，请帮忙宣传我！";

        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this)
                .setTitle("请耐心看完这些话")
                .setMessage(text)
                .setPositiveButton("我知道了", (d, w) -> {
                    preferences.edit().putString(KEY, versionNameOf(this)).apply();
                })
                .setCancelable(false)
                .create();
        dialog.show();
        if (dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE) != null) {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
                    .setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15);
        }
        android.widget.TextView msg = dialog.findViewById(android.R.id.message);
        if (msg != null) {
            msg.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14);
            msg.setLineSpacing(0, 1.15f);
        }
    }

    private static String versionNameOf(android.content.Context context) {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        }
        catch (Exception e) {
            return "";
        }
    }

    private void setupGameDetectionUi() {
        View btnDetect = findViewById(R.id.BtnDetectGames);
        TextView tvDetectText = findViewById(R.id.TVDetectText);
        if (btnDetect != null) {
            btnDetect.setOnClickListener(v -> {
                if (tvDetectText != null) tvDetectText.setText("正在扫描中…");
                btnDetect.setEnabled(false);
                btnDetect.setAlpha(0.6f);

                com.winlator.game.GameDetector.scanInstalledGames(this, new com.winlator.game.GameDetector.DetectionListener() {
                    @Override
                    public void onScanStarted() { }

                    @Override
                    public void onGameFound(com.winlator.game.GameInfo game) { }

                    @Override
                    public void onScanFinished(java.util.List<com.winlator.game.GameInfo> games) {
                        btnDetect.setEnabled(true);
                        btnDetect.setAlpha(1.0f);
                        if (tvDetectText != null) tvDetectText.setText("自动侦测安装");
                        android.widget.Toast.makeText(MainActivity.this,
                                "扫描完成：已检测到 " + games.size() + " 款游戏配置",
                                android.widget.Toast.LENGTH_SHORT).show();
                    }

                    @Override
                    public void onError(String message) {
                        btnDetect.setEnabled(true);
                        btnDetect.setAlpha(1.0f);
                        if (tvDetectText != null) tvDetectText.setText("自动侦测安装");
                        android.widget.Toast.makeText(MainActivity.this,
                                "扫描失败: " + message, android.widget.Toast.LENGTH_SHORT).show();
                    }
                });
            });
        }

        // 游戏货架卡片切换绑定
        View cardPrison = findViewById(R.id.CardGamePrison);
        if (cardPrison != null) {
            cardPrison.setOnClickListener(v -> {
                TextView title = findViewById(R.id.TVLauncherTitle);
                if (title != null) title.setText("监狱建筑师");
                TextView subtitle = findViewById(R.id.TVHeroSubtitle);
                if (subtitle != null) subtitle.setText("独立经典 · 深度模拟经营 · 官方中文");
                cardPrison.setBackgroundResource(R.drawable.cloud_card_selected_bg);
                View cardRim = findViewById(R.id.CardGameRimworld);
                if (cardRim != null) cardRim.setBackgroundResource(R.drawable.cloud_card_bg);
                View cardHollow = findViewById(R.id.CardGameHollow);
                if (cardHollow != null) cardHollow.setBackgroundResource(R.drawable.cloud_card_bg);
            });
        }

        View cardRim = findViewById(R.id.CardGameRimworld);
        if (cardRim != null) {
            cardRim.setOnClickListener(v -> {
                android.widget.Toast.makeText(this,
                        "未在存储目录中检测到 RimWorld 安装包，放入后点击「自动侦测安装」",
                        android.widget.Toast.LENGTH_LONG).show();
            });
        }

        View cardHollow = findViewById(R.id.CardGameHollow);
        if (cardHollow != null) {
            cardHollow.setOnClickListener(v -> {
                android.widget.Toast.makeText(this,
                        "未在存储目录中检测到 空洞骑士 安装包，放入后点击「自动侦测安装」",
                        android.widget.Toast.LENGTH_LONG).show();
            });
        }

        View cardImport = findViewById(R.id.CardGameImport);
        if (cardImport != null) {
            cardImport.setOnClickListener(v -> {
                android.widget.Toast.makeText(this,
                        "请将游戏解压至 Android/data/com.ugcc.gpt/files/imagefs/ 目录下，再点击「自动侦测」",
                        android.widget.Toast.LENGTH_LONG).show();
            });
        }
    }

    private void setBadge(String text, boolean ready) {
        if (tvBadge == null) return;
        tvBadge.setText(text);
        tvBadge.setTextColor(getResources().getColor(
                ready ? R.color.launcher_ok : R.color.launcher_accent));
    }

    private void startLauncherFlow() {
        // 版本检查必须跑在“游戏已就绪”的提前返回之前。
        // 否则老用户（游戏早装好了）每次启动都从这里 return，永远看不到更新提示——
        // 云下发对“已经能玩”的人完全不生效，只有全新安装的机器才查版本。
        DebugLog.i("Launcher", "startLauncherFlow · startupChecked=" + startupChecked);
        if (!startupChecked) {
            startupChecked = true;
            runStartupChecks();
        }

        if (GameProvisioner.isReady(this)) {
            DebugLog.i("Launcher", "游戏已就绪，直接显示开始按钮");
            showReady();
            return;
        }

        // 先等系统文件就绪，再解包游戏
        setLauncherStatus("正在检查运行环境…", 2);
        final long deadline = System.currentTimeMillis() + 30 * 60 * 1000L;
        final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());

        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                RootFS rootFS = RootFS.find(MainActivity.this);
                if (rootFS.isValid() && rootFS.getVersion() >= RootFSInstaller.LATEST_VERSION) {
                    provisionGame();
                }
                else {
                    if (!isFinishing() && System.currentTimeMillis() < deadline) {
                        setLauncherStatus("正在安装系统文件…", 2);
                        handler.postDelayed(this, 800);
                    }
                    else if (!isFinishing()) {
                        setLauncherStatus("系统文件安装超时，请重试", 0);
                    }
                }
            }
        }, 600);
    }

    private void provisionGame() {
        if (launcherBusy) return;
        launcherBusy = true;

        // 谁触发的准备流程，必须留证据：之前是点一次「开始游戏」就整段重跑一遍，
        // 但从日志只能看到 provision 内部的行，看不出调用方。
        DebugLog.i("Provision", "provisionGame 开始 · autoStart=" + autoStartAfterProvision
                + "\n" + android.util.Log.getStackTraceString(new Throwable("provisionGame 调用来源")));

        new GameProvisioner(this).provision(new GameProvisioner.Listener() {
            @Override
            public void onProgress(int percent, String detail) {
                setLauncherStatus(detail, percent);
            }

            @Override
            public void onReady(Container container, java.io.File exeFile) {
                DebugLog.i("Provision", "游戏解包完成 · container="
                        + (container == null ? "null" : container.getName())
                        + " exe=" + (exeFile == null ? "null" : exeFile.getAbsolutePath()));
                launcherBusy = false;
                showReady();
                // 用户点「开始游戏」时如果还没准备好，会先走准备流程。
                // 准备完成后必须接着把游戏拉起来，否则就表现为「点了没反应」，
                // 只能靠用户再点一次 —— 而再点一次又是一轮准备流程。
                if (autoStartAfterProvision) {
                    autoStartAfterProvision = false;
                    DebugLog.i("Provision", "准备完成，继续启动游戏");
                    startGameNow(0);
                }
            }

            @Override
            public void onError(String message) {
                DebugLog.e("Provision", "游戏解包失败: " + message);
                launcherBusy = false;
                setLauncherStatus(message, 0);
                btPlay.setEnabled(false);
                btPlay.setAlpha(0.45f);
                setBadge("出错", false);
            }
        });
    }

    private void showReady() {
        if (tvStatus == null) return;
        setLauncherStatus("已就绪 · 点击开始游戏", 100);
        btPlay.setEnabled(true);
        btPlay.setAlpha(1f);
        setBadge("已安装", true);
    }

    private void setLauncherStatus(String text, int percent) {
        if (tvStatus != null) tvStatus.setText(text);
        if (pbProvision != null) pbProvision.setProgress(Math.max(0, Math.min(100, percent)));
        if (tvDetail != null) {
            tvDetail.setText(percent > 0 && percent < 100 ? percent + "%" : "");
        }
        if (percent > 0 && percent < 100) setBadge("准备中", false);
    }

    /** 授权界面的请求码 */
    private static final int REQUEST_LICENSE = 9001;

    private com.winlator.license.LicenseStore licenseStore;
    private com.winlator.license.LicenseApi licenseApi;
    private android.app.AlertDialog keyDialog;

    /**
     * 点「开始游戏」的入口。
     *
     * 顺序：没登录 → 先去登录页
     *       登录了 → 弹「验证卡密」窗口
     *                验证通过 → 进游戏
     *                验证失败 → 留在窗口重输（没有试玩）
     */
    private void launchGame() {
        // 强制更新时不允许进游戏（min_version_code 低于服务端要求）
        DebugLog.i("Game", "launchGame · updateRequired=" + updateRequired);
        if (updateRequired) {
            DebugLog.w("Game", "被强制更新拦截，先查更新");
            android.widget.Toast.makeText(this, "请先更新到最新版本", android.widget.Toast.LENGTH_SHORT).show();
            checkAppUpdate();
            return;
        }
        if (!com.winlator.license.LicenseGuard.isEnforced(this)) {
            DebugLog.i("Game", "授权未启用，直接 startGameNow");
            startGameNow(0);
            return;
        }
        store();

        // 卡密拦截放在「开始游戏」这一刻。软件入口不拦 —— 用户要先能进来，
        // 才谈得上登录和输卡密。
        if (!licenseStore.hasValidToken()) {
            startActivityForResult(new Intent(this, com.winlator.license.LicenseActivity.class)
                    .putExtra("login_only", true), REQUEST_LICENSE);
            return;
        }

        // 已激活但本地缓存显示已到期：不让玩家反复试同一张过期卡，直接说清楚
        if (isCachedLicenseExpired()) {
            showLicenseExpiredDialog();
            return;
        }

        showKeyDialog();
    }

    /** 本地缓存的卡密是否已经过期（到期时间早于当前时间） */
    private boolean isCachedLicenseExpired() {
        String json = licenseStore.licenseJson();
        if (json == null || json.isEmpty()) return false;
        try {
            org.json.JSONObject lic = new org.json.JSONObject(json);
            String iso = lic.optString("expires_at", "");
            if (iso.isEmpty()) return false;
            String[] patterns = {"yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd'T'HH:mm:ssXXX"};
            for (String p : patterns) {
                try {
                    java.text.SimpleDateFormat f = new java.text.SimpleDateFormat(p, java.util.Locale.US);
                    f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
                    java.util.Date d = f.parse(iso);
                    if (d != null) return d.getTime() < System.currentTimeMillis();
                }
                catch (Exception ignored) { }
            }
        }
        catch (Exception ignored) { }
        return false;
    }

    /** 卡密到期的提示：给出去续费 / 换卡的入口，不再重复弹输入框 */
    private void showLicenseExpiredDialog() {
        if (isFinishing()) return;
        new android.app.AlertDialog.Builder(this)
                .setTitle("卡密已到期")
                .setMessage("你的卡密已经过期，续费或换一张新卡密后才能开始游戏。")
                .setPositiveButton("续费 / 换卡密", (d, w) ->
                        startActivityForResult(new Intent(this, com.winlator.license.LicenseActivity.class),
                                REQUEST_LICENSE))
                .setNegativeButton("取消", null)
                .setCancelable(true)
                .show();
    }

    private void store() {
        if (licenseStore == null) {
            licenseStore = new com.winlator.license.LicenseStore(this);
            licenseApi = new com.winlator.license.LicenseApi(licenseStore);
        }
    }

    /**
     * 刷新启动器底部的授权状态行。
     *
     * 这一行是给普通玩家看的：他现在到底能不能玩、还能玩几天、是不是在试玩。
     * 不联网，只用本地已有的信息，所以打开秒出。
     */
    /** 云更新检查：不阻塞进大厅，发现新版才弹窗；force 时挡住「进入游戏」。 */
    private boolean updateRequired = false;
    /** 启动检查（查版本 / 查引擎模块）每次进入 App 只跑一轮，避免弹两个窗 */
    private boolean startupChecked = false;
    /** 启动意图里的调试开关（auto_engine / check_integrity）只处理一次 */
    private boolean intentsHandled = false;
    /** 引擎模块更新完再补一次游戏资源校验 */
    private boolean postEngineCheckDone = false;

    /** 连续这么多次连不上更新服务器后给出口，别把强更用户锁死在「点一下又弹回来」的循环里 */
    private static final int UPDATE_FAIL_LIMIT = 3;
    /** 本轮强制更新已经连续失败了几次（成功拿到 payload 就清零） */
    private int updateCheckFails = 0;

    private void checkAppUpdate() {
        com.winlator.license.AppUpdater.check(this, (payload, force, error) -> {
            if (payload == null) {
                // 已经确认要更新、却连不上服务器：光提示不给出路，用户会被锁死
                // （弹窗 setCancelable(false)，返回键也吃掉，没有任何出口）。
                if (updateRequired) {
                    if (error == null) error = "服务器没有返回可用的更新信息";
                    updateCheckFails++;
                    android.util.Log.w("PALicense", "强制更新检查失败第 " + updateCheckFails
                            + " 次: " + error);
                    if (updateCheckFails >= UPDATE_FAIL_LIMIT) {
                        showUpdateStuckDialog(error);
                        return;
                    }
                    android.widget.Toast.makeText(this, "连不上更新服务器（" + error + "），正在重试…",
                            android.widget.Toast.LENGTH_LONG).show();
                    return;
                }
                // 客户端已是最新，接着校验游戏文件（有差异才弹窗让用户点同意）
                checkGameFiles();
                return;
            }
            updateCheckFails = 0;
            updateRequired = true;
            com.winlator.license.AppUpdater.prompt(MainActivity.this, payload);
        });
    }

    /** 强更但一直连不上：给「再试一次 / 退出应用」，不要把人困在无路可退的弹窗里。 */
    private void showUpdateStuckDialog(String error) {
        if (isFinishing()) return;
        new android.app.AlertDialog.Builder(this)
                .setTitle("更新还没完成")
                .setMessage("这个版本要先更新才能进游戏，但连续 " + UPDATE_FAIL_LIMIT
                        + " 次没能连上更新服务器。\n\n"
                        + "原因：" + error + "\n\n"
                        + "可以再试一次；如果网络一直不行，先退出，等网络恢复后再打开。")
                .setCancelable(false)
                .setPositiveButton("再试一次", (d, w) -> {
                    updateCheckFails = 0;
                    checkAppUpdate();
                })
                .setNegativeButton("退出应用", (d, w) -> finish())
                .show();
    }

    /** 资源层：manifest/verify，只下差异文件；24 小时内不重复扫 */
    private void checkGameFiles() {
        android.content.SharedPreferences sp =
                getSharedPreferences(com.winlator.game.GameSettingsActivity.PREFS, MODE_PRIVATE);
        long now = System.currentTimeMillis();
        sp.edit().putLong("last_file_check", now).apply();

        java.io.File root = com.winlator.game.GameProvisioner.getGameDir(this);
        if (root == null || !root.isDirectory()) return;

        com.winlator.license.ResourceSync.check(this, root, (result, missing, modified, bytes, message) -> {
            android.util.Log.i("PALicense", "资源校验: " + result
                    + " missing=" + missing + " modified=" + modified
                    + (message == null ? "" : " " + message));
            if (missing + modified <= 0) return;
            // 篡改：不修复、不下载，直接提示并禁止进入。悄悄复原等于替改文件的人擦痕迹。
            if ("tampered".equals(result)) {
                new android.app.AlertDialog.Builder(MainActivity.this)
                        .setTitle("检测到文件被篡改")
                        .setMessage("有 " + modified + " 个游戏文件的内容与官方不一致。\n\n"
                                + "为安全起见已禁止进入，不会自动修复。\n"
                                + "如果这不是你本人改的，请卸载后重新安装。")
                        .setCancelable(false)
                        .setPositiveButton("退出", (d, w) -> finish())
                        .show();
                return;
            }
            // 缺文件（incomplete）：允许下载补齐，这是安装/更新没下全，不是篡改。
            if ("incomplete".equals(result)) {
                com.winlator.license.ResourceSync.offer(MainActivity.this, root, missing, modified, bytes, result);
            }
        });
    }

    private void refreshAccountStatus() {
        android.widget.TextView tvStatusLine = findViewById(R.id.TVAccountStatus);
        android.widget.TextView tvUserAccount = findViewById(R.id.TVUserAccountText);
        android.widget.TextView tvProfile = findViewById(R.id.TVCurrentProfile);
        if (tvStatusLine == null) return;

        store();
        String user = licenseStore.username();

        if (tvProfile != null) {
            SharedPreferences sp = getSharedPreferences(com.winlator.game.GameSettingsActivity.PREFS, MODE_PRIVATE);
            int fpsVal = sp.getInt("opt_max_fps", 60);
            int tier = sp.getInt(com.winlator.game.GameSettingsActivity.KEY_RESOLUTION, 2);
            String res = com.winlator.game.GameSettingsActivity.labelForTier(this, tier);
            tvProfile.setText("当前预设：" + (fpsVal > 0 ? fpsVal + " FPS" : "极速") + " · " + res);
        }

        if (!licenseStore.hasValidToken()) {
            tvStatusLine.setText("未激活授权 · 请输入卡密激活");
            if (tvUserAccount != null) tvUserAccount.setText("登录 / 卡密");
            return;
        }

        int remaining = -1;
        String licenseJson = licenseStore.licenseJson();
        if (licenseJson != null && !licenseJson.isEmpty()) {
            try {
                remaining = new org.json.JSONObject(licenseJson).optInt("remaining_days", -1);
            } catch (Exception ignored) { }
        }

        String displayName = (user != null && !user.isEmpty()) ? user : "已登录玩家";

        if (remaining > 0) {
            tvStatusLine.setText(displayName + " · 授权生效中，剩余 " + remaining + " 天");
            if (tvUserAccount != null) tvUserAccount.setText(displayName);
        }
        else if (remaining == 0) {
            tvStatusLine.setText(displayName + " · 卡密授权已到期，请续费");
            if (tvUserAccount != null) tvUserAccount.setText("已到期");
        }
        else {
            tvStatusLine.setText(displayName + " · 已登录，请输入卡密激活永久游玩");
            if (tvUserAccount != null) tvUserAccount.setText(displayName);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从登录页 / 卡密流程回来时刷新状态行
        refreshAccountStatus();
        // 测试钩子：--ez auto_update true 只检查并弹窗；再加 --ez auto_install true 才不问直装。
        if (getIntent() != null && getIntent().getBooleanExtra("auto_update", false)) {
            final boolean autoInstall = getIntent().getBooleanExtra("auto_install", false);
            com.winlator.license.AppUpdater.check(this, (payload, force, error) -> {
                android.util.Log.i("PALicense", "auto_update 回调 payload=" + (payload != null)
                        + " force=" + force + " err=" + error);
                if (payload == null) {
                    if (error != null) android.widget.Toast.makeText(this, "检查失败：" + error,
                            android.widget.Toast.LENGTH_LONG).show();
                    else android.widget.Toast.makeText(this, "已是最新版本",
                            android.widget.Toast.LENGTH_SHORT).show();
                    return;
                }
                if (autoInstall) {
                    org.json.JSONObject apk = payload.optJSONObject("apk");
                    if (apk != null) {
                        android.content.Intent svc = new android.content.Intent(this,
                                com.winlator.license.UpdateService.class);
                        svc.putExtra("url", apk.optString("url", ""));
                        svc.putExtra("sha256", apk.optString("sha256", ""));
                        svc.putExtra("size", apk.optLong("size", 0));
                        org.json.JSONObject rel = payload.optJSONObject("release");
                        svc.putExtra(com.winlator.license.UpdateService.EXTRA_RELEASE_ID,
                                rel != null ? rel.optInt("id", 0) : 0);
                        if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
                        else startService(svc);
                    }
                } else {
                    com.winlator.license.AppUpdater.prompt(this, payload);
                }
            });
        }
        // 调试：--ez demo_update true 用假数据预览更新弹窗长什么样
        if (getIntent() != null && getIntent().getBooleanExtra("demo_update", false)) {
            try {
                org.json.JSONObject payload = new org.json.JSONObject();
                payload.put("release", new org.json.JSONObject()
                        .put("version_code", 6).put("version_name", "0.6")
                        .put("notes", "标准分辨率（1080P=1920x1080）\n启动即联网校验版本与游戏文件\n更新弹窗重做，只保留「立即更新」"));
                payload.put("apk", new org.json.JSONObject()
                        .put("url", "https://ugcc.top:8443/api/v1/app/download?release=6")
                        .put("size", 169184391).put("sha256", ""));
                com.winlator.license.AppUpdater.prompt(this, payload);
                return;
            } catch (Exception e) {
                android.util.Log.w("PALicense", "demo_update 失败: " + e);
            }
        }

        // 进软件第一件事：联网查版本 → 有新版强制更新；没新版再校验游戏文件
        if (!intentsHandled) {
            intentsHandled = true;
            if (getIntent() != null && getIntent().getBooleanExtra("auto_engine", false)) {
                android.content.Intent svc = new android.content.Intent(this,
                        com.winlator.license.UpdateService.class);
                svc.putExtra(com.winlator.license.UpdateService.EXTRA_KIND,
                        com.winlator.license.UpdateService.KIND_ENGINE);
                if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
                else startService(svc);
            }
            if (getIntent() != null && getIntent().getBooleanExtra("check_integrity", false)) {
                com.winlator.license.Integrity.check(this, (r, err) -> {
                    StringBuilder sb = new StringBuilder();
                    sb.append("总数=").append(r.total).append(" 正常=").append(r.ok)
                      .append(" 未安装=").append(r.absent.size())
                      .append(" 被替换=").append(r.damaged.size());
                    if (!r.note.isEmpty()) sb.append("\n").append(r.note);
                    java.util.List<String> bad = new java.util.ArrayList<>(r.damaged);
                    for (int i = 0; i < Math.min(8, bad.size()); i++) sb.append("\n· ").append(bad.get(i));
                    if (getIntent().getBooleanExtra("repair_integrity", false)
                            && !r.intact()) {
                        com.winlator.license.Integrity.repair(this, r, () -> {
                            android.util.Log.i("PALicense", "修复完成，重新校验");
                            com.winlator.license.Integrity.check(this, (r2, e2) ->
                                    android.util.Log.i("PALicense", "修复后: 正常=" + r2.ok
                                            + " 未安装=" + r2.absent.size()
                                            + " 被替换=" + r2.damaged.size()));
                        });
                        return;
                    }
                    new android.app.AlertDialog.Builder(this)
                            .setTitle(err == null ? "完整性校验结果" : "校验失败")
                            .setMessage(err == null ? sb.toString() : err)
                            .setPositiveButton("知道了", null)
                            .show();
                });
            }
        }
        // 引擎组件刚更新完：接着把游戏资源也校验一遍
        if (!postEngineCheckDone
                && "engine".equals(com.winlator.license.AppUpdater.dlKind)
                && com.winlator.license.AppUpdater.dlFinished
                && com.winlator.license.AppUpdater.dlError == null) {
            postEngineCheckDone = true;
            checkGameFiles();
        }
    }

    /** 启动检查：版本 → 资源校验，每次进软件都走，不做时间节流。 */
    private void runStartupChecks() {
        DebugLog.i("Update", "runStartupChecks 开始");
        com.winlator.license.AppUpdater.check(this, (payload, force, error) -> {
            // 以前这里只有一行 Log.w：用户侧零反馈，排查「别人收不到更新」只能翻 nginx 日志。
            // 至少给一条能复述的提示，文案里带上原因。
            if (error != null) {
                DebugLog.w("Update", "查版本失败: " + error);
                android.util.Log.w("PALicense", "启动查版本失败: " + error);
                android.widget.Toast.makeText(this, "检查更新失败：" + error,
                        android.widget.Toast.LENGTH_LONG).show();
            }
            if (payload != null) {
                // 有新版：一律强制更新（弹窗只有一个「立即更新」，点了才下载）
                DebugLog.i("Update", "有新版 payload 非空 force=" + force);
                updateRequired = true;
                updateCheckFails = 0;
                com.winlator.license.AppUpdater.prompt(MainActivity.this, payload);
                return;
            }
            DebugLog.i("Update", "无新版，继续引擎模块清单");
            // 引擎模块（Wine/Box64/DXVK/驱动）：查清单 → 有差异就弹窗让用户确认，再下载
            new Thread(() -> {
                com.winlator.license.EngineModule.Plan plan = null;
                String err = null;
                try {
                    plan = com.winlator.license.EngineModule.plan(this);
                }
                catch (Exception e) {
                    err = String.valueOf(e.getMessage());
                }
                final com.winlator.license.EngineModule.Plan p = plan;
                final String e2 = err;
                runOnUiThread(() -> {
                    android.util.Log.i("PALicense", "引擎模块: need="
                            + (p == null ? -1 : p.count) + " err=" + e2);
                    if (p != null && !p.isEmpty()) {
                        com.winlator.license.AppUpdater.promptEngine(this, p);
                    }
                    else {
                        checkGameFiles();
                    }
                });
            }, "engine-plan").start();
        });
    }

    // ==================== 卡密弹窗 ====================

    private void showKeyDialog() {
        if (isFinishing()) return;
        store();
        if (keyDialog != null && keyDialog.isShowing()) return;

        final android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (getResources().getDisplayMetrics().density * 18);
        box.setPadding(pad, pad / 2, pad, pad);

        final android.widget.TextView tvMsg = new android.widget.TextView(this);
        tvMsg.setText("输入卡密即可永久游玩。");
        tvMsg.setTextColor(0xFF4B5563);
        tvMsg.setTextSize(13f);
        box.addView(tvMsg);

        final android.widget.EditText etKey = new android.widget.EditText(this);
        etKey.setHint("XXXX-XXXX-XXXX-XXXX-XXXX");
        etKey.setSingleLine(true);
        etKey.setTextSize(15f);
        etKey.setTextColor(0xFF111827);
        etKey.setHintTextColor(0xFF9CA3AF);
        etKey.setBackgroundResource(R.drawable.cloud_input_bg);
        etKey.setPadding(pad, pad / 2, pad, pad / 2);
        etKey.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = pad / 2;
        box.addView(etKey, lp);

        // 上次用过的卡密直接回填，省得重复输入
        if (licenseStore.key() != null) etKey.setText(licenseStore.key());

        keyDialog = new android.app.AlertDialog.Builder(this)
                .setTitle("验证卡密")
                .setView(box)
                .setPositiveButton("验证", null)
                .setNegativeButton("取消", null)
                .create();
        keyDialog.setCanceledOnTouchOutside(false);
        keyDialog.show();

        // 自己接管点击，避免"点一下没验证成功窗口就关了"
        keyDialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(
                v -> validateKey(etKey, tvMsg));
    }

    private void validateKey(final android.widget.EditText etKey, final android.widget.TextView tvMsg) {
        store();
        final String key = etKey.getText().toString().trim();
        String raw = key.toUpperCase(java.util.Locale.US).replaceAll("[^A-Z0-9]", "");
        if (raw.length() < 16) {
            tvMsg.setText("卡密不完整，检查一下是不是漏了几位");
            return;
        }
        tvMsg.setText("正在验证…");

        new Thread(() -> {
            final String deviceId = com.winlator.license.DeviceId.get(this);
            final String token = licenseStore.token();
            com.winlator.license.LicenseApi.Outcome out =
                    licenseApi.check(token, raw, deviceId);

            // 这台设备没绑过 → 走激活（首次验证）
            if (!out.ok && "not_bound".equals(out.result)) {
                out = licenseApi.activate(token, raw, deviceId,
                        com.winlator.license.DeviceId.describe(this));
            }

            final com.winlator.license.LicenseApi.Outcome result = out;
            runOnUiThread(() -> {
                if (result.ok && "valid".equals(result.result)) {
                    org.json.JSONObject lic = result.json == null ? null : result.json.optJSONObject("license");
                    licenseStore.saveLicense(raw, lic == null ? "{}" : lic.toString());
                    licenseStore.markOk();
                    if (keyDialog != null && keyDialog.isShowing()) keyDialog.dismiss();
                    startGameNow(0);
                } else {
                    tvMsg.setText("验证失败：" + result.userMessage() + "\n换个卡密再试。");
                }
            });
        }, "license-verify").start();
    }

    private void startGameNow(long ignoredTrialDeadline) {
        Container container = GameProvisioner.getContainer(this);
        java.io.File exe = GameProvisioner.getGameExe(this);
        if (container == null || !exe.isFile()) {
            // 这里每次都会退回重新 provision，等于「点开始游戏没反应」。
            // 把每个判定项都写进日志，才能看出到底是容器丢了还是 exe 路径不对。
            android.content.SharedPreferences gp = GameProvisioner.prefs(this);
            DebugLog.w("Game", "startGameNow 前置检查失败"
                    + " · container=" + (container == null ? "null" : String.valueOf(container.id))
                    + " · exe=" + exe.getAbsolutePath()
                    + " · exe存在=" + exe.isFile()
                    + " · 游戏目录存在=" + exe.getParentFile().isDirectory()
                    + " · provisioned=" + gp.getBoolean(GameProvisioner.KEY_PROVISIONED, false)
                    + " · gameVersion=" + gp.getInt(GameProvisioner.KEY_VERSION, 0)
                    + " · 期望版本=" + GameProvisioner.GAME_VERSION
                    + " · containerId=" + gp.getInt(GameProvisioner.KEY_CONTAINER_ID, -1)
                    + " · isReady=" + GameProvisioner.isReady(this)
                    + " · 现有容器=" + describeContainers());
            setLauncherStatus("游戏未准备好，正在重新准备…", 0);
            // 准备完成后自动接着启动，用户不需要再点一次。只允许自动续跑一次。
            if (autoStartTries < 1) {
                autoStartTries++;
                autoStartAfterProvision = true;
            }
            provisionGame();
            return;
        }
        autoStartAfterProvision = false;
        DebugLog.i("Game", "startGameNow 通过 · container=" + container.id + " exe=" + exe.getAbsolutePath());

        // 预览版（版本号以 -B 结尾）进游戏前先提醒一次。
        // 判定依据是安装包自己的 versionName 后缀，和更新通道用的是同一个规则，
        // 正式版（-A）不会弹这个窗。
        if (isPreviewBuild() && !previewNoticeAccepted) {
            previewNoticeAccepted = true;
            new androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("你当前正在使用预览版")
                    .setMessage("你当前正在使用预览版！这可能会不稳定！\n\n"
                            + "预览版用于验证新修复，可能出现闪退、黑屏、存档异常等问题。\n"
                            + "遇到问题请保留日志并反馈，不要用预览版覆盖正式版的存档。")
                    .setPositiveButton("我知道了，继续", (d, w) -> launchGame(container))
                    .setNegativeButton("先不玩了", (d, w) -> { })
                    .setCancelable(false)
                    .show();
            return;
        }
        launchGame(container);
    }

    /** 当前磁盘上实际能读到的容器，用于诊断「容器明明建好了却读不到」 */
    private String describeContainers() {
        try {
            StringBuilder sb = new StringBuilder();
            for (Container c : new com.winlator.container.ContainerManager(this).getContainers()) {
                sb.append("[").append(c.id).append(":").append(c.getName()).append("]");
            }
            return sb.length() == 0 ? "(空)" : sb.toString();
        }
        catch (Throwable t) {
            return "读取失败:" + t;
        }
    }

    /** 当前安装的是不是预览版：版本号以 -B 结尾 */
    private boolean isPreviewBuild() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return v != null && v.trim().endsWith("-B");
        }
        catch (Exception e) {
            return false;
        }
    }

    private void launchGame(Container container) {
        Intent intent = new Intent(this, XServerDisplayActivity.class);
        intent.putExtra("container_id", container.id);
        // 用无空格别名启动：wine 的拆分器处理不了含空格的路径
        intent.putExtra("exec_path", GameProvisioner.getLaunchExe(this).getAbsolutePath());
        // 诊断参数需要转发到 XServerDisplayActivity，否则它读不到
        if (getIntent().getBooleanExtra("direct_exec", false)) intent.putExtra("direct_exec", true);
        startActivity(intent);
    }

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.setSystemLocale(newBase));
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERMISSION_WRITE_EXTERNAL_STORAGE_REQUEST_CODE) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                RootFSInstaller.installIfNeeded(this);
                if (btPlay != null) startLauncherFlow();
            }
            else if (btPlay == null) {
                finish();
            }
        }
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == MainActivity.OPEN_FILE_REQUEST_CODE && resultCode == Activity.RESULT_OK) {
            if (openFileCallback != null) {
                openFileCallback.call(data.getData());
                openFileCallback = null;
            }
        }
        else if (requestCode == REQUEST_LICENSE) {
            if (resultCode == com.winlator.license.LicenseActivity.RESULT_LICENSED) {
                startGameNow(0);
            }
            else if (resultCode == com.winlator.license.LicenseActivity.RESULT_LOGGED_IN) {
                // 登录完成，接着弹卡密窗口
                showKeyDialog();
            }
            else {
                setLauncherStatus("需要登录才能开始游戏", 0);
            }
        }
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if ((newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE ||
            newConfig.orientation == Configuration.ORIENTATION_PORTRAIT) && currentFragment instanceof BaseFileManagerFragment) {
            ((BaseFileManagerFragment)currentFragment).onOrientationChanged();
        }
    }

    @Override
    public void onBackPressed() {
        if (btPlay != null) {
            // 启动器（Kiosk）界面：单按返回键不退出，避免用户随手退到桌面去开别的 App。
            // 保留一个安全出口：2 秒内连按两次才真正退出，防止出错时无法离开应用。
            long now = System.currentTimeMillis();
            if (now - lastBackPressTime < 2000) {
                finish();
            }
            else {
                lastBackPressTime = now;
                setLauncherStatus("再按一次返回键退出", 0);
                // 1.5 秒后把提示恢复成正常状态
                if (tvStatus != null) {
                    tvStatus.postDelayed(() -> showReady(), 1600);
                }
            }
            return;
        }

        if (currentFragment != null && currentFragment.isVisible()) {
            if (currentFragment instanceof BaseFileManagerFragment) {
                BaseFileManagerFragment fileManagerFragment = (BaseFileManagerFragment)currentFragment;
                if (fileManagerFragment.onBackPressed()) return;
            }
            else if (currentFragment instanceof ContainersFragment) {
                finish();
            }
        }

        showFragment(new ContainersFragment());
    }

    public void setOpenFileCallback(Callback<Uri> openFileCallback) {
        this.openFileCallback = openFileCallback;
    }

    private boolean requestAppPermissions() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) return false;

        String[] permissions = new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE};
        ActivityCompat.requestPermissions(this, permissions, PERMISSION_WRITE_EXTERNAL_STORAGE_REQUEST_CODE);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem menuItem) {
        int itemId = menuItem.getItemId();
        if (itemId == R.id.menu_item_add ||
            itemId == R.id.menu_item_home ||
            itemId == R.id.menu_item_view_style ||
            itemId == R.id.menu_item_new_folder) {
            return super.onOptionsItemSelected(menuItem);
        }
        else {
            if (editInputControls) {
                setResult(RESULT_OK);
                finish();
            }
            else {
                if (currentFragment instanceof BaseFileManagerFragment) {
                    BaseFileManagerFragment fileManagerFragment = (BaseFileManagerFragment)currentFragment;
                    if (fileManagerFragment.onOptionsMenuClicked()) return true;
                }
                drawerLayout.openDrawer(GravityCompat.START);
            }
            return true;
        }
    }

    @Override
    public boolean onNavigationItemSelected(@NonNull MenuItem item) {
        FragmentManager fragmentManager = getSupportFragmentManager();
        if (fragmentManager.getBackStackEntryCount() > 0) {
            fragmentManager.popBackStack(null, FragmentManager.POP_BACK_STACK_INCLUSIVE);
        }

        switch (item.getItemId()) {
            case R.id.menu_item_shortcuts:
                preferences.edit().putBoolean("show_shortcuts_first", true).apply();
                showFragment(new ShortcutsFragment());
                break;
            case R.id.menu_item_containers:
                preferences.edit().putBoolean("show_shortcuts_first", false).apply();
                showFragment(new ContainersFragment());
                break;
            case R.id.menu_item_input_controls:
                showFragment(new InputControlsFragment(selectedProfileId));
                break;
            case R.id.menu_item_settings:
                showFragment(new SettingsFragment());
                break;
            case R.id.menu_item_about:
                (new AboutDialog(this)).show();
                break;
        }
        return true;
    }

    public void showFragment(Fragment fragment) {
        FragmentManager fragmentManager = getSupportFragmentManager();
        fragmentManager.beginTransaction()
            .replace(R.id.FLFragmentContainer, fragment)
            .commit();

        drawerLayout.closeDrawer(GravityCompat.START);
        currentFragment = fragment;
    }
}