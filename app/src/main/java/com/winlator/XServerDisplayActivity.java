package com.winlator;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.Spinner;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.GravityCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.preference.PreferenceManager;

import com.google.android.material.navigation.NavigationView;
import com.winlator.alsaserver.ALSAClient;
import com.winlator.container.AudioDrivers;
import com.winlator.container.Container;
import com.winlator.container.ContainerManager;
import com.winlator.container.DXWrappers;
import com.winlator.container.GraphicsDrivers;
import com.winlator.container.Shortcut;
import com.winlator.contentdialog.ActiveWindowsDialog;
import com.winlator.contentdialog.AudioDriverConfigDialog;
import com.winlator.contentdialog.ContentDialog;
import com.winlator.contentdialog.DXVKConfigDialog;
import com.winlator.contentdialog.DebugDialog;
import com.winlator.contentdialog.ScreenEffectDialog;
import com.winlator.contentdialog.TurnipConfigDialog;
import com.winlator.contentdialog.VKD3DConfigDialog;
import com.winlator.contentdialog.VirGLConfigDialog;
import com.winlator.contentdialog.WineD3DConfigDialog;
import com.winlator.core.AppUtils;
import com.winlator.core.DefaultVersion;
import com.winlator.core.EnvVars;
import com.winlator.core.FileUtils;
import com.winlator.core.GeneralComponents;
import com.winlator.core.KeyValueSet;
import com.winlator.core.LocaleHelper;
import com.winlator.core.PreloaderDialog;
import com.winlator.core.ProcessHelper;
import com.winlator.core.StringUtils;
import com.winlator.core.TarCompressorUtils;
import com.winlator.core.Win32AppWorkarounds;
import com.winlator.core.WineInfo;
import com.winlator.core.WineInstaller;
import com.winlator.core.WineRegistryEditor;
import com.winlator.core.WineStartMenuCreator;
import com.winlator.core.WineThemeManager;
import com.winlator.core.WineUtils;
import com.winlator.debug.DebugLog;
import com.winlator.inputcontrols.ControlsProfile;
import com.winlator.inputcontrols.ExternalController;
import com.winlator.inputcontrols.InputControlsManager;
import com.winlator.math.Mathf;
import com.winlator.renderer.GLRenderer;
import com.winlator.services.ForegroundService;
import com.winlator.widget.FrameRating;
import com.winlator.widget.InputControlsView;
import com.winlator.widget.MagnifierView;
import com.winlator.widget.TouchpadView;
import com.winlator.widget.XServerView;
import com.winlator.winhandler.TaskManagerDialog;
import com.winlator.winhandler.WinHandler;
import com.winlator.xconnector.UnixSocketConfig;
import com.winlator.xenvironment.RootFS;
import com.winlator.xenvironment.XEnvironment;
import com.winlator.xenvironment.components.ALSAServerComponent;
import com.winlator.xenvironment.components.GuestProgramLauncherComponent;
import com.winlator.xenvironment.components.NetworkInfoUpdateComponent;
import com.winlator.xenvironment.components.PulseAudioComponent;
import com.winlator.xenvironment.components.SysVSharedMemoryComponent;
import com.winlator.xenvironment.components.VirGLRendererComponent;
import com.winlator.xenvironment.components.VortekRendererComponent;
import com.winlator.xenvironment.components.XServerComponent;
import com.winlator.xserver.Atom;
import com.winlator.xserver.Property;
import com.winlator.xserver.ScreenInfo;
import com.winlator.xserver.Window;
import com.winlator.xserver.WindowManager;
import com.winlator.xserver.XServer;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.concurrent.Executors;

public class XServerDisplayActivity extends AppCompatActivity implements NavigationView.OnNavigationItemSelectedListener {
    /**
     * Kiosk 模式：这是分发给最终用户的「只能玩游戏」形态。
     * 关掉抽屉入口（抽屉里有容器列表、设置、文件管理等出口），
     * 让用户在游戏里除了玩没有别的去处。
     */
    private static final boolean KIOSK_MODE = true;

    /**
     * 旧版叠在屏幕上的独立悬浮按钮：模式 / 旋转 / ESC / 键盘 / 悬浮方向键。
     *
     * 这些按钮不走 input controls 的 profile，是直接在 rootView 上 addView 的，
     * 所以会和 profile 里的按键同时显示 —— 屏幕上出现两套控制，左上角还会互相压住。
     * 现在统一由 profile 管理（「旋转」由 profile 里的 R 键顶替），默认关闭。
     * 需要恢复时把这里改回 true。
     */
    private static final boolean SHOW_LEGACY_BUTTONS = false;
    private android.widget.TextView modeButton;
    /** 屏幕方向键，只在视角模式下显示 */
    private android.widget.LinearLayout dPad;
    /** 旋转按钮，只在建造模式下显示（中键单击 = 旋转待放置物体） */
    private android.widget.TextView rotateButton;
    /**
     * 「旋转」按钮按下中键后，隔多久再松开。
     *
     * PA 是帧驱动游戏，press 和 release 落在同一帧里，游戏轮询时只看到「已松开」，
     * 检测不到点击边沿，物体不会旋转。60ms 在 60fps 下约 3~4 帧，足够被观察到，
     * 又短到用户感觉不到迟滞。
     */
    private static final int ROTATE_RELEASE_DELAY_MS = 60;
    /**
     * 屏幕按钮的输入诊断日志开关。
     *
     * 默认关闭。方向键是高频操作（长按连续平移镜头时每秒会触发多次），
     * 每次按下都写一条 FOCUS + 一条 DPAD 日志，会占用主线程。
     * 排查「按键注入了但游戏没反应」时临时打开。
     */
    private static final boolean DEBUG_INPUT_UI = false;
    /** ESC 键：关闭游戏内菜单 / 取消对话框，任何输入模式下都可用 */
    private android.widget.TextView escButton;
    /** 键盘键：弹出系统输入法，把输入的字注入到游戏里 */
    private android.widget.TextView keyboardButton;
    /** 承接系统输入法的隐藏输入框（不显示，只用来收字） */
    private android.widget.EditText imeSink;
    private android.widget.LinearLayout imeBar;
    /** 调试 HUD（开关在「游戏设置」页，游戏内不再放按钮） */
    private com.winlator.debug.PerfHud perfHud;
    /** 当前输入模式：0=建造(左键) 1=视角·中键 2=视角·右键 */
    private int inputMode = 0;
    private XServerView xServerView;
    private InputControlsView inputControlsView;
    private TouchpadView touchpadView;
    private XEnvironment environment;
    private DrawerLayout drawerLayout;
    private Container container;
    private XServer xServer;
    private InputControlsManager inputControlsManager;
    private RootFS rootFS;
    private FrameRating frameRating;
    private Runnable editInputControlsCallback;
    private Shortcut shortcut;
    private String[] graphicsDriver = {GraphicsDrivers.DEFAULT_VULKAN_DRIVER, GraphicsDrivers.DEFAULT_OPENGL_DRIVER};
    private String audioDriver = Container.DEFAULT_AUDIO_DRIVER;
    private String dxwrapper = Container.DEFAULT_DXWRAPPER;
    private ScreenInfo screenInfo = new ScreenInfo(Container.DEFAULT_SCREEN_SIZE);
    private KeyValueSet[] dxwrapperConfig;
    private KeyValueSet[] graphicsDriverConfig = {new KeyValueSet(), new KeyValueSet()};
    private KeyValueSet audioDriverConfig;
    private String wincomponents;
    private WineInfo wineInfo;
    private final EnvVars envVars = new EnvVars();
    private EnvVars overrideEnvVars;
    private ClipboardManager clipboardManager;
    private SharedPreferences preferences;
    private final WinHandler winHandler = new WinHandler(this);
    private float globalCursorSpeed = 1.0f;
    private boolean capturePointerOnExternalMouse = true;
    private MagnifierView magnifierView;
    private DebugDialog debugDialog;
    public int frameRatingWindowId = -1;
    private Win32AppWorkarounds win32AppWorkarounds;
    private String screenEffectProfile;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        AppUtils.setActivityTheme(this);
        super.onCreate(savedInstanceState);
        AppUtils.hideSystemUI(this);
        AppUtils.keepScreenOn(this);
        setContentView(R.layout.xserver_display_activity);
        ForegroundService.startSession(this);


        final PreloaderDialog preloaderDialog = new PreloaderDialog(this);
        preferences = PreferenceManager.getDefaultSharedPreferences(this);
        boolean useAndroidClipboardOnWine = preferences.getBoolean("use_android_clipboard_on_wine", false);
        clipboardManager = useAndroidClipboardOnWine ? (ClipboardManager)getSystemService(CLIPBOARD_SERVICE) : null;

        drawerLayout = findViewById(R.id.DrawerLayout);
        drawerLayout.setOnApplyWindowInsetsListener((view, windowInsets) -> windowInsets.replaceSystemWindowInsets(0, 0, 0, 0));
        drawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED);

        NavigationView navigationView = findViewById(R.id.NavigationView);
        ProcessHelper.removeAllDebugCallbacks();
        boolean enableLogs = preferences.getBoolean("enable_wine_debug", false) || preferences.getInt("box64_logs", 0) >= 1;
        if (enableLogs) ProcessHelper.addDebugCallback(debugDialog = new DebugDialog(this));

        // DEBUG 模式：把 box64/wine 的每一行输出同时写进日志文件，供上传排查。
        // 与上面的 Wine Debug 窗口互不影响，两者可以同时开。
        if (DebugLog.isEnabled(this)) {
            DebugLog.i("XServer", "游戏会话开始 · container="
                    + getIntent().getIntExtra("container_id", 0));
            ProcessHelper.addDebugCallback((line) -> DebugLog.raw("game", line));
        }
        Menu menu = navigationView.getMenu();
        menu.findItem(R.id.menu_item_logs).setVisible(enableLogs);
        navigationView.setNavigationItemSelectedListener(this);

        rootFS = RootFS.find(this);

        if (!isGenerateWineprefix()) {
            ContainerManager containerManager = new ContainerManager(this);
            container = containerManager.getContainerById(getIntent().getIntExtra("container_id", 0));
            containerManager.activateContainer(container);

            boolean wineprefixNeedsUpdate = container.getExtra("wineprefixNeedsUpdate").equals("t");
            if (wineprefixNeedsUpdate) {
                preloaderDialog.show(R.string.updating_system_files);
                WineUtils.updateWineprefix(this, (status) -> {
                    if (status == 0) {
                        container.putExtra("wineprefixNeedsUpdate", null);
                        container.putExtra("wincomponents", null);
                        container.saveData();
                        AppUtils.restartActivity(this);
                    }
                    else finish();
                });
                return;
            }

            win32AppWorkarounds = new Win32AppWorkarounds(this);

            String wineVersion = container.getWineVersion();
            wineInfo = WineInfo.fromIdentifier(this, wineVersion);

            if (wineInfo != WineInfo.MAIN_WINE_INFO) rootFS.setWinePath(wineInfo.path);

            String shortcutPath = getIntent().getStringExtra("shortcut_path");
            if (shortcutPath != null && !shortcutPath.isEmpty()) shortcut = new Shortcut(container, new File(shortcutPath));

            String graphicsDriver = container.getGraphicsDriver();
            audioDriver = container.getAudioDriver();
            String dxwrapper = container.getDXWrapper();
            wincomponents = container.getWinComponents();
            String dxwrapperConfig = container.getDXWrapperConfig();
            String graphicsDriverConfig = container.getGraphicsDriverConfig();
            audioDriverConfig = new KeyValueSet(container.getAudioDriverConfig());
            screenInfo = resolveScreenInfo(container.getScreenSize());

            if (shortcut != null) {
                graphicsDriver = shortcut.getExtra("graphicsDriver", container.getGraphicsDriver());
                audioDriver = shortcut.getExtra("audioDriver", container.getAudioDriver());
                dxwrapper = shortcut.getExtra("dxwrapper", container.getDXWrapper());
                wincomponents = shortcut.getExtra("wincomponents", container.getWinComponents());
                dxwrapperConfig = shortcut.getExtra("dxwrapperConfig", container.getDXWrapperConfig());
                graphicsDriverConfig = shortcut.getExtra("graphicsDriverConfig", container.getGraphicsDriverConfig());
                audioDriverConfig = new KeyValueSet(shortcut.getExtra("audioDriverConfig", container.getAudioDriverConfig()));
                screenInfo = resolveScreenInfo(shortcut.getExtra("screenSize", container.getScreenSize()));

                String dinputMapperType = shortcut.getExtra("dinputMapperType");
                if (!dinputMapperType.isEmpty()) winHandler.gamepadHandler.setDInputMapperType(Byte.parseByte(dinputMapperType));

                win32AppWorkarounds.applyStartupWorkarounds(!shortcut.wmClass.isEmpty() ? shortcut.wmClass : shortcut.path);
            }
            else {
                Intent intent = getIntent();
                if (intent.hasExtra("exec_path")) win32AppWorkarounds.applyStartupWorkarounds(FileUtils.getName(intent.getStringExtra("exec_path")));
            }

            // 华为麒麟（Maleoon / Mali）：容器里很可能存着早期的 vortek+zink 配置，
            // 那套 Vulkan 驱动是 Adreno 专用的，zink 建 device 时
            // VK_ERROR_EXTENSION_NOT_PRESENT，游戏停在 "X connection broken / status=137"。
            // 启动前统一降级成 gladio + wined3d，不动其他机型。
            // 选 gladio 不选 virgl：只有 gladio 包里带 libEGL.so.1，virgl 会停在
            // "BOX64 Error initializing native libEGL.so.1"。
            // 玩家在「游戏设置 → 渲染驱动」里显式选过就不再降级。
            // 否则选什么都白选：healContainerStatic 把 zink 写进容器，
            // 走到这里又被强制改回 gladio，贴图问题永远没法对比。
            String gfxOverride = getSharedPreferences(
                    com.winlator.game.GameSettingsActivity.PREFS, MODE_PRIVATE)
                    .getString("pa_gfx_override", "");
            boolean gfxPinned = gfxOverride != null && !gfxOverride.trim().isEmpty();

            if (!gfxPinned) {
                // 按 GPU 直接定路线，不再「只在华为时修修补补」：
                // A（Adreno/骁龙）→ vortek + zink + dxvk
                // B（Kirin/Mali，或任何非 Adreno）→ vortek + gladio + wined3d
                // 容器里存的历史配置一律覆盖，否则从旧版本升上来的机器会带着
                // 上一条路线的残留设置跑，表现就是「换机型/换版本后画面坏掉」。
                com.winlator.core.DeviceSupport.Route route =
                        com.winlator.core.DeviceSupport.route(this);
                String wantDriver = com.winlator.core.DeviceSupport.driverFor(route);
                String wantWrapper = com.winlator.core.DeviceSupport.dxwrapperFor(route);

                if (!wantDriver.equals(graphicsDriver) || !wantWrapper.equals(dxwrapper)) {
                    paLog("图形路线: " + com.winlator.core.DeviceSupport.describe(route)
                            + " | " + graphicsDriver + " / " + dxwrapper
                            + " -> " + wantDriver + " / " + wantWrapper);
                    graphicsDriver = wantDriver;
                    dxwrapper = wantWrapper;
                }
                else {
                    paLog("图形路线: " + com.winlator.core.DeviceSupport.describe(route)
                            + " | " + graphicsDriver + " / " + dxwrapper + "（已是该路线）");
                }
            }

            // virgl 这条 GL 路径在本机是彻底不通的：12-05 的日志里它对 552 次
            // PA_PERF 采样贡献了 0 帧，全程 (waiting frames)，表现就是进游戏黑屏。
            // 原因在 GraphicsDrivers 里也写着：virgl 包里没有 libEGL.so.1，
            // box64 桥接 opengl32 时报 "Error initializing native libEGL.so.1"，
            // 随后 DX 渲染器起不来、没有任何 MESA 初始化。换成 zink 后同一台设备
            // 能跑（turnip,zink 实测最大 62fps，vortek,zink 最大 214fps）。
            //
            // 这里放在 parseIdentifiers 之前，是因为 graphicsDriver 可能来自
            // 容器，也可能来自快捷方式（上一段的 shortcut.getExtra 优先级更高），
            // 只改容器压不住快捷方式里存的旧值。
            if (graphicsDriver != null && graphicsDriver.toLowerCase(java.util.Locale.US).contains(GraphicsDrivers.VIRGL)) {
                String fixed = graphicsDriver.replaceAll("(?i)" + GraphicsDrivers.VIRGL, GraphicsDrivers.ZINK);
                paLog("纠正图形驱动: " + graphicsDriver + " -> " + fixed
                        + "（virgl 无 libEGL.so.1，实测 552 次采样 0 帧）");
                graphicsDriver = fixed;
                // 快捷方式里的副本也要写回去，否则下次启动又被它盖掉。
                if (shortcut != null) {
                    shortcut.putExtra("graphicsDriver", fixed);
                    shortcut.saveData();
                }
            }

            this.graphicsDriver = GraphicsDrivers.parseIdentifiers(graphicsDriver);
            this.graphicsDriverConfig = GraphicsDrivers.parseConfigs(graphicsDriver, graphicsDriverConfig);
            this.dxwrapper = DXWrappers.parseIdentifier(dxwrapper);
            this.dxwrapperConfig = DXWrappers.parseConfigs(dxwrapper, dxwrapperConfig);
        }

        // 启动日志：写实际生效的驱动，不是容器里存的原值
        if (container != null) {
            preloaderDialog.logStep("容器 · " + container.getName());
            preloaderDialog.log("Wine · " + container.getWineVersion());
            preloaderDialog.log("图形驱动 · " + String.join(",", this.graphicsDriver));
            preloaderDialog.log("DX 包装 · " + this.dxwrapper);
            preloaderDialog.log("输出分辨率 · " + screenInfo.width + "×" + screenInfo.height);
        }
        if (DebugLog.isEnabled(this) && container != null) {
            // 记实际生效的值，不是容器里存的原值 —— 华为设备的降级结果要能在这里看到
            DebugLog.i("XServer", "容器=" + container.getName()
                    + " · Wine=" + container.getWineVersion()
                    + " · 驱动=" + String.join(",", this.graphicsDriver)
                    + " · DX包装=" + this.dxwrapper
                    + " · 分辨率=" + screenInfo.width + "x" + screenInfo.height
                    + " · 音频=" + audioDriver);

            // 音频单独一条：无声问题基本都在这一行里能看出端倪
            java.io.File prefixDir = new java.io.File(rootFS.getRootDir(), RootFS.WINEPREFIX);
            java.io.File prefixReg = new java.io.File(prefixDir, "system.reg");
            String audioCfg = (audioDriverConfig == null || audioDriverConfig.isEmpty()) ? "(默认)" : audioDriverConfig.toString();
            DebugLog.i("Audio", "驱动=" + audioDriver
                    + " · 配置=" + audioCfg
                    + " · 容器记录=" + container.getExtra("audioDriver")
                    + " | prefix=" + prefixDir.getAbsolutePath()
                    + " · 已初始化=" + prefixReg.isFile()
                    + " | rootfs=" + rootFS.getVersion());
        }
        preloaderDialog.log("分配 XServer 显示服务");
        preloaderDialog.show(R.string.starting_up);

        inputControlsManager = new InputControlsManager(this);
        xServer = new XServer(this, screenInfo);
        xServer.setWinHandler(winHandler);
        final boolean[] flags = {false, shortcut != null || getIntent().hasExtra("exec_path")};
        xServer.windowManager.addOnWindowModificationListener(new WindowManager.OnWindowModificationListener() {
            @Override
            public void onUpdateWindowContent(Window window) {
                if (window.id == frameRatingWindowId) frameRating.update();
            }

            @Override
            public void onMapWindow(Window window) {
                if (!flags[0] && window.isRenderable() && !window.getClassName().isEmpty()) {
                    // 光标恢复显示。以前这里是 if (!KIOSK_MODE) ...，
                    // 而 KIOSK_MODE 硬编码为 true，导致光标从头到尾都是隐藏的，
                    // 玩家在游戏里看不到鼠标指针。
                    xServerView.getRenderer().setCursorVisible(true);
                    preloaderDialog.closeOnUiThread();
                    flags[0] = true;
                }

                if (flags[1] && window.attributes.isViewable() && window.isDesktopWindow()) {
                    window.attributes.setViewable(false);
                    if (window.attributes.isEnabled()) window.disableAllDescendants();
                }

                if (win32AppWorkarounds != null) win32AppWorkarounds.applyWindowWorkarounds(window);
                changeFrameRatingVisibility(window, true);
            }

            @Override
            public void onUnmapWindow(Window window) {
                changeFrameRatingVisibility(window, false);
            }
        });

        setupUI();

        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                // 启动前必须保证解释器路径正确：组件可能刚重新解包过 box64，
                // 把修补过的 PT_INTERP 覆盖回旧包名，游戏就会起不来。
                // 必须在任何修补动作之前清掉残留的 wine/box64 进程：
                // 它们本身就是 box64 进程，会锁住 box64 文件导致 ETXTBSY，修补失败并中断启动。
                int staleKilled = com.winlator.xenvironment.components.GuestProgramLauncherComponent
                        .killStaleWineProcesses(rootFS.getRootDir().getAbsolutePath());
                paLog("清理残留进程: " + staleKilled + " 个");

                paLog("step: 解释器校验 开始");
                com.winlator.game.GameProvisioner provisioner = new com.winlator.game.GameProvisioner(this);
                provisioner.patchCriticalBinaries();
                provisioner.patchHardcodedPaths();
                // system32 的 DLL 链接必须每次启动都确认一遍：
                // 只在 provisioning 里做的话，全新安装时 .wine 还没建出来，那一步会跳过，
                // 之后 setupWineSystemFiles 又不管 system32，设备就永久起不来。
                // 这里是幂等的：已经链好的直接跳过。
                provisioner.linkSystemDlls();
                paLog("step: 解释器校验 完成");

                if (!isGenerateWineprefix()) {
                    paLog("step: setupWineSystemFiles 开始");
                    setupWineSystemFiles();
                    paLog("step: setupWineSystemFiles 完成");

                    paLog("step: extractGraphicsDriverFiles 开始");
                    extractGraphicsDriverFiles();
                    paLog("step: extractGraphicsDriverFiles 完成");

                    paLog("step: changeWineAudioDriver 开始");
                    changeWineAudioDriver();
                    paLog("step: changeWineAudioDriver 完成");
                }
                paLog("step: setupXEnvironment 开始");
                setupXEnvironment();
                paLog("step: setupXEnvironment 完成");
            } catch (Throwable t) {
                paLog("启动失败: " + t);
                java.io.StringWriter sw = new java.io.StringWriter();
                t.printStackTrace(new java.io.PrintWriter(sw));
                paLog(sw.toString());
            }
        });
    }

    /** 启动诊断日志，写到 files/provision.log，可用 run-as 读取 */
    private void paLog(String message) {
        android.util.Log.e("PAStartup", message);
        try {
            java.io.File f = new java.io.File(getFilesDir(), "provision.log");
            String line = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(new java.util.Date()) + "  " + message + "\n";
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(f, true)) {
                out.write(line.getBytes("UTF-8"));
            }
        } catch (Exception ignored) { }
    }

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.setSystemLocale(newBase));
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == MainActivity.EDIT_INPUT_CONTROLS_REQUEST_CODE && resultCode == Activity.RESULT_OK) {
            if (editInputControlsCallback != null) {
                editInputControlsCallback.run();
                editInputControlsCallback = null;
            }
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);

        if (hasFocus) {
            if (capturePointerOnExternalMouse) {
                // Captured events are delivered to the focused view.
                View captureView = inputControlsView.getVisibility() == View.VISIBLE ? inputControlsView : touchpadView;
                if (captureView.requestFocus()) captureView.requestPointerCapture();
            }

            if (winHandler != null && clipboardManager != null && clipboardManager.hasPrimaryClip()) {
                ClipData primaryClip = clipboardManager.getPrimaryClip();
                if (primaryClip != null && primaryClip.getItemCount() > 0) {
                    winHandler.setClipboardData(primaryClip.getItemAt(0).getText().toString());
                }
            }
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (environment != null) {
            xServerView.onResume();
            environment.onResume();
        }
        ForegroundService.onResumeSession(this);
    }

    @Override
    public void onPause() {
        ForegroundService.onPauseSession(this);
        super.onPause();
        if (environment != null && !isInPictureInPictureMode()) {
            environment.onPause();
            xServerView.onPause();
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPictureInPictureMode, Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig);
        ForegroundService.setPipMode(isInPictureInPictureMode);
    }

    @Override
    protected void onDestroy() {
        winHandler.stop();
        if (environment != null) environment.stopEnvironmentComponents();
        ForegroundService.stopSession(this);
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        // 游戏内锁定：返回键不打开抽屉、不进入其他界面，只询问是否退出
        new android.app.AlertDialog.Builder(this)
                .setTitle("退出游戏")
                .setMessage("确定要退出到游戏库吗？未保存的进度会丢失。")
                .setPositiveButton("退出", (d, w) -> finish())
                .setNegativeButton("继续游戏", null)
                .show();
    }

    @Override
    public boolean onNavigationItemSelected(@NonNull MenuItem item) {
        final GLRenderer renderer = xServerView.getRenderer();
        switch (item.getItemId()) {
            case R.id.menu_item_keyboard:
                AppUtils.showKeyboard(this);
                drawerLayout.closeDrawers();
                break;
            case R.id.menu_item_input_controls:
                showInputControlsDialog();
                drawerLayout.closeDrawers();
                break;
            case R.id.menu_item_toggle_fullscreen:
                renderer.toggleFullscreen();
                drawerLayout.closeDrawers();
                break;
            case R.id.menu_item_task_manager:
                (new TaskManagerDialog(this)).show();
                drawerLayout.closeDrawers();
                break;
            case R.id.menu_item_active_windows:
                (new ActiveWindowsDialog(this)).show();
                drawerLayout.closeDrawers();
                break;
            case R.id.menu_item_magnifier:
                if (magnifierView == null) {
                    final FrameLayout container = findViewById(R.id.FLXServerDisplay);
                    magnifierView = new MagnifierView(this);
                    magnifierView.setZoomButtonCallback((value) -> {
                        renderer.setMagnifierZoom(Mathf.clamp(renderer.getMagnifierZoom() + value, 1.0f, 3.0f));
                        magnifierView.setZoomValue(renderer.getMagnifierZoom());
                    });
                    magnifierView.setZoomValue(renderer.getMagnifierZoom());
                    magnifierView.setHideButtonCallback(() -> {
                        container.removeView(magnifierView);
                        magnifierView = null;
                    });
                    container.addView(magnifierView);
                }
                drawerLayout.closeDrawers();
                break;
            case R.id.menu_item_screen_effect:
                (new ScreenEffectDialog(this)).show();
                drawerLayout.closeDrawers();
                break;
            case R.id.menu_item_pip_mode:
                PictureInPictureParams pipParams = (new PictureInPictureParams.Builder())
                    .setAspectRatio(screenInfo.aspectRatio())
                    .build();
                enterPictureInPictureMode(pipParams);
                drawerLayout.closeDrawers();
                break;
            case R.id.menu_item_logs:
                debugDialog.show();
                drawerLayout.closeDrawers();
                break;
            case R.id.menu_item_touchpad_help:
                showTouchpadHelpDialog();
                break;
            case R.id.menu_item_exit:
                exit();
                break;
        }
        return true;
    }

    public SharedPreferences getPreferences() {
        return preferences;
    }

    private void exit() {
        winHandler.stop();
        if (environment != null) environment.stopEnvironmentComponents();
        ForegroundService.stopSession(this);

        // 停组件不一定能收掉 wine 的子进程（PA64.exe 常被留成孤儿），
        // 试玩到点要的是"真的关掉游戏"，所以这里再按 rootfs 路径扫一遍杀干净。
        try {
            com.winlator.xenvironment.components.GuestProgramLauncherComponent
                    .killStaleWineProcesses(rootFS.getRootDir().getAbsolutePath());
        } catch (Throwable ignored) { }

        // Kiosk 模式：游戏退出（手动退出或进程崩溃）后只回到自家的启动器，
        // 不再走 AppUtils.restartApplication —— 那条路径会带 containerId/startPath
        // 重新拉起应用，最终落到 Winlator 原生的容器列表/文件管理器，用户就能改配置、
        // 浏览文件系统、启动别的 exe，等于绕过「只能玩游戏」的限制。
        try {
            android.content.Intent launcher = new android.content.Intent(this, com.winlator.MainActivity.class);
            launcher.addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP | android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(launcher);
        } catch (Exception e) {
            // 极端情况下（如 Activity 已被销毁）退化为直接结束，避免卡在空界面
        }
        finish();
    }

    private void setupWineSystemFiles() {
        String appVersion = String.valueOf(AppUtils.getVersionCode(this));
        String rfsVersion = String.valueOf(rootFS.getVersion());
        boolean containerDataChanged = false;

        boolean wineprefixWasUpdated = WineUtils.isWineprefixWasUpdated(container);
        if (!container.getExtra("appVersion").equals(appVersion) || !container.getExtra("rfsVersion").equals(rfsVersion) || wineprefixWasUpdated) {
            applyGeneralPatches(container);
            container.putExtra("appVersion", appVersion);
            container.putExtra("rfsVersion", rfsVersion);
            containerDataChanged = true;
        }

        if (verifyUserRegistry()) containerDataChanged = true;
        if (extractDXWrapperFiles()) containerDataChanged = true;

        if (!wincomponents.equals(container.getExtra("wincomponents"))) {
            extractWinComponentFiles();
            container.putExtra("wincomponents", wincomponents);
            containerDataChanged = true;
        }

        String desktopTheme = container.getDesktopTheme();
        if (!(desktopTheme+","+xServer.screenInfo).equals(container.getExtra("desktopTheme"))) {
            WineThemeManager.apply(this, new WineThemeManager.ThemeInfo(desktopTheme), xServer.screenInfo);
            container.putExtra("desktopTheme", desktopTheme+","+xServer.screenInfo);
            containerDataChanged = true;
        }

        WineStartMenuCreator.create(this, container);
        WineUtils.createDosdevicesSymlinks(container, true);

        String startupSelection = String.valueOf(container.getStartupSelection());
        if (!startupSelection.equals(container.getExtra("startupSelection")) || wineprefixWasUpdated) {
            WineUtils.changeServicesStatus(container, container.getStartupSelection());
            container.putExtra("startupSelection", startupSelection);
            containerDataChanged = true;
        }

        boolean openAndroidBrowserFromWine = preferences.getBoolean("open_android_browser_from_wine", true);
        String openAndroidBrowserFromWineStr = openAndroidBrowserFromWine ? "t" : "f";
        if (!openAndroidBrowserFromWineStr.equals(container.getExtra("openAndroidBrowserFromWine")) || wineprefixWasUpdated) {
            WineUtils.changeBrowsersRegistryKey(container, openAndroidBrowserFromWine);
            container.putExtra("openAndroidBrowserFromWine", openAndroidBrowserFromWineStr);
            containerDataChanged = true;
        }

        if (containerDataChanged) container.saveData();
    }

    private void setupXEnvironment() {
        String rootPath = rootFS.getRootDir().getPath();
        envVars.put("MESA_DEBUG", "silent");
        envVars.put("MESA_NO_ERROR", "1");
        envVars.put("WINEPREFIX", rootPath+RootFS.WINEPREFIX);
        // wine 没有把内建 DLL 目录编译进二进制，必须显式告诉它
        envVars.put("WINEDLLPATH", rootPath+"/opt/wine/lib/wine/x86_64-windows");
        // guest 没有 chroot，字体配置的绝对路径 /etc/fonts 会指向安卓系统目录，必须显式指定
        envVars.put("FONTCONFIG_PATH", rootPath+"/etc/fonts");
        envVars.put("FONTCONFIG_FILE", rootPath+"/etc/fonts/fonts.conf");
        envVars.put("WINE_DO_NOT_CREATE_DXGI_DEVICE_MANAGER", "1");

        boolean enableWineDebug = preferences.getBoolean("enable_wine_debug", false);
        String wineDebugChannels = preferences.getString("wine_debug_channels", SettingsFragment.DEFAULT_WINE_DEBUG_CHANNELS);
        // 没开调试通道时也要留 err+warn：之前用 "-all" 把所有输出关掉，
        // 结果启动失败时 provision.log 里只剩 "status=0"，根本查不出原因。
        // "-all,err+warn" 平时安静，真出错时能把原因留下来。
        envVars.put("WINEDEBUG", enableWineDebug && !wineDebugChannels.isEmpty()
                ? "+"+wineDebugChannels.replace(",", ",+")
                : "-all,err+warn");

        FileUtils.clear(rootFS.getTmpDir());

        GuestProgramLauncherComponent guestProgramLauncherComponent = new GuestProgramLauncherComponent();

        if (container != null) {
            if (container.getHUDMode() == FrameRating.Mode.FULL.ordinal()) envVars.put("X11_WND_GPU_INFO", "1");

            String desktopName = shortcut != null || getIntent().hasExtra("exec_path") ? "nogui" : "shell";
            // explorer 必须给出完整 Windows 路径。写成裸名 explorer 时，
        // wine 会先拼当前目录（Z:\ 即 rootfs 根）得到 Z:\explorer，
        // 后续进程的 DLL 搜索路径初始化不完整，kernel32 就会以 (null) 路径查找而失败。
            String guestExecutable = "wine C:\\windows\\explorer.exe /desktop="+desktopName+","+xServer.screenInfo+" "+getWineStartCommand();
            // Diagnostic switch: with direct_exec=true the target exe runs directly as
            // the main wine process, skipping the explorer/winhandler wrapper.
            if (getIntent().getBooleanExtra("direct_exec", false)) {
                String directPath = getIntent().getStringExtra("exec_path");
                if (directPath != null) {
                    String dosPath = WineUtils.unixToDOSPath(directPath, container);
                    guestExecutable = "wine "+dosPath;
                }
            }
            guestProgramLauncherComponent.setGuestExecutable(guestExecutable);
            // 工作目录交回 rootDir：winhandler 的 /dir 参数已负责切换游戏目录，
            // 若在此处再设 cwd，wine 自身的相对路径解析会被带偏（出现 D:\explorer 这种查找）。

            envVars.putAll(container.getEnvVars());
            if (shortcut != null) envVars.putAll(shortcut.getExtra("envVars"));
            envVars.put("WINEESYNC", "0");

            guestProgramLauncherComponent.setBox64Preset(shortcut != null ? shortcut.getExtra("box64Preset", container.getBox64Preset()) : container.getBox64Preset());
        }

        environment = new XEnvironment(this, rootFS);
        environment.addComponent(new SysVSharedMemoryComponent(xServer, UnixSocketConfig.create(rootPath, UnixSocketConfig.SYSVSHM_SERVER_PATH)));
        environment.addComponent(new XServerComponent(xServer, UnixSocketConfig.create(rootPath, UnixSocketConfig.XSERVER_PATH)));
        environment.addComponent(new NetworkInfoUpdateComponent());

        if (audioDriver.equals(AudioDrivers.ALSA)) {
            envVars.put("ANDROID_ALSA_SERVER", rootPath+UnixSocketConfig.ALSA_SERVER_PATH);
            envVars.put("ANDROID_ASERVER_USE_SHM", ALSAClient.USE_SHARED_MEMORY ? "true" : "false");

            ALSAClient.Options options = ALSAClient.Options.fromKeyValueSet(audioDriverConfig);
            environment.addComponent(new ALSAServerComponent(UnixSocketConfig.create(rootPath, UnixSocketConfig.ALSA_SERVER_PATH), options));
            paLog("音频: ALSA · socket=" + rootPath + UnixSocketConfig.ALSA_SERVER_PATH
                    + " · shm=" + ALSAClient.USE_SHARED_MEMORY
                    + " · latency=" + options.latencyMillis + "ms"
                    + " · volume=" + options.volume);
        }
        else if (audioDriver.equals(AudioDrivers.PULSEAUDIO)) {
            PulseAudioComponent pulseAudioComponent = new PulseAudioComponent(UnixSocketConfig.create(rootPath, UnixSocketConfig.PULSE_SERVER_PATH));
            envVars.put("PULSE_SERVER", rootPath+UnixSocketConfig.PULSE_SERVER_PATH);

            int latency = AudioDriverConfigDialog.DEFAULT_LATENCY_MILLIS;
            float volume = AudioDriverConfigDialog.DEFAULT_VOLUME;
            int perf = AudioDriverConfigDialog.DEFAULT_PERFORMANCE_MODE;
            if (!audioDriverConfig.isEmpty()) {
                latency = audioDriverConfig.getInt("latencyMillis", latency);
                volume = audioDriverConfig.getFloat("volume", volume);
                perf = audioDriverConfig.getInt("performanceMode", perf);
                envVars.put("PULSE_LATENCY_MSEC", latency);
                pulseAudioComponent.setVolume(volume);
                pulseAudioComponent.setPerformanceMode(perf);
            }
            else envVars.put("PULSE_LATENCY_MSEC", latency);
            environment.addComponent(pulseAudioComponent);
            paLog("音频: PulseAudio · server=" + rootPath + UnixSocketConfig.PULSE_SERVER_PATH
                    + " · latency=" + latency + "ms · volume=" + volume + " · perfMode=" + perf);
        }
        else {
            paLog("音频: 未启用（audioDriver=\"" + audioDriver + "\"）—— 游戏不会有声音");
        }

        if (graphicsDriver[0].equals(GraphicsDrivers.VORTEK)) {
            VortekRendererComponent.Options options = VortekRendererComponent.Options.fromKeyValueSet(this, graphicsDriverConfig[0]);
            VortekRendererComponent vortekRendererComponent = new VortekRendererComponent(xServer, UnixSocketConfig.create(rootPath, UnixSocketConfig.VORTEK_SERVER_PATH), options);
            environment.addComponent(vortekRendererComponent);
        }
        if (graphicsDriver[1].equals(GraphicsDrivers.VIRGL)) {
            environment.addComponent(new VirGLRendererComponent(xServer, UnixSocketConfig.create(rootPath, UnixSocketConfig.VIRGL_SERVER_PATH)));
        }

        guestProgramLauncherComponent.setEnvVars(envVars);
        guestProgramLauncherComponent.setTerminationCallback((status) -> exit());
        environment.addComponent(guestProgramLauncherComponent);

        if (isGenerateWineprefix()) {
            wineInfo = getIntent().getParcelableExtra("wine_info");
            if (wineInfo != null) WineInstaller.generateWineprefix(wineInfo, environment);
        }
        if (overrideEnvVars != null) {
            envVars.putAll(overrideEnvVars);
            overrideEnvVars = null;
        }
        paLog("step: 组件启动 开始");
        environment.startEnvironmentComponents();
        paLog("step: 组件启动 完成");
        // 组件起来之后 socket 才存在。音频无声的排查就靠这一行：
        //   socket 不存在  -> ALSAServer 没起来，wine 连不上
        //   socket 存在但无声 -> 问题在 libasound 的路径（已由 pathfix 处理）或 AudioTrack
        try {
            java.io.File alsaSocket = new java.io.File(rootPath + UnixSocketConfig.ALSA_SERVER_PATH);
            paLog("音频自检: ALSAServer socket 存在=" + alsaSocket.exists()
                    + " · alsa.conf=" + new java.io.File(rootPath + "/usr/share/alsa/alsa.conf").isFile()
                    + " · libasound=" + new java.io.File(rootPath + "/usr/lib/libasound.so.2").isFile()
                    + " · ANDROID_ALSA_SERVER=" + envVars.get("ANDROID_ALSA_SERVER"));
        } catch (Throwable ignored) { }
        winHandler.start();
        paLog("step: winHandler 启动");
        envVars.clear();
        graphicsDriver = null;
        dxwrapperConfig = null;
        graphicsDriverConfig = null;
        audioDriver = null;
        audioDriverConfig = null;
        wincomponents = null;
    }

    private void setupUI() {
        FrameLayout rootView = findViewById(R.id.FLXServerDisplay);
        xServerView = new XServerView(this, xServer);
        final GLRenderer renderer = xServerView.getRenderer();
        renderer.setCursorVisible(false);
        renderer.setCursorColor(preferences.getInt("cursor_color", 0xffffff));
        renderer.setCursorScale(preferences.getFloat("cursor_scale", 1.0f));
        renderer.setForceWindowsFullscreen(shortcut != null && shortcut.getExtra("forceFullscreen", "0").equals("1"));

        xServer.setRenderer(renderer);
        rootView.addView(xServerView);

        globalCursorSpeed = preferences.getFloat("cursor_speed", 1.0f);
        capturePointerOnExternalMouse = preferences.getBoolean("capture_pointer_on_external_mouse", true);
        touchpadView = new TouchpadView(this, xServer, capturePointerOnExternalMouse);
        touchpadView.setSensitivity(globalCursorSpeed);
        // 「触点直指」默认关闭：手指按到哪里光标就跳到哪里，那是绝对定位，
        // 手指一动光标整屏飞。玩家要的是笔记本触控板那种相对滑动 ——
        // 手指滑一段距离，光标按位移移动，松手后光标留在原地。
        // 注意这个默认值必须和 SettingsFragment 里同一个键的默认值保持一致，
        // 之前这里是 true、设置页是 false，界面上显示「未勾选」但实际是跟手的。
        touchpadView.setMoveCursorToTouchpoint(preferences.getBoolean("move_cursor_to_touchpoint", false));
        // Kiosk 模式不提供抽屉（抽屉里有容器列表/设置的入口），四指轻点改成无操作。
        if (!KIOSK_MODE) {
            touchpadView.setFourFingersTapCallback(() -> {
                if (!drawerLayout.isDrawerOpen(GravityCompat.START)) drawerLayout.openDrawer(GravityCompat.START);
            });
        }
        rootView.addView(touchpadView);

        inputControlsView = new InputControlsView(this);
        inputControlsView.setOverlayOpacity(preferences.getFloat("overlay_opacity", InputControlsView.DEFAULT_OVERLAY_OPACITY));
        inputControlsView.setTouchpadView(touchpadView);
        if (capturePointerOnExternalMouse) {
            inputControlsView.setOnCapturedPointerListener((view, event) ->
                touchpadView.isEnabled() && touchpadView.onCapturedPointer(view, event));
        }
        inputControlsView.setXServer(xServer);
        inputControlsView.setVisibility(View.GONE);
        rootView.addView(inputControlsView);

        // 视角/建造切换按钮：手机上这两个需求同时存在 —— 平时单指拖动要移动地图视角，
        // 建造时单指拖动要能拉墙铺地。用一个小按钮显式切换，比猜用户意图可靠。
        // 整段用 try 包住：这个按钮只是操作便利性，绝不能因为它抛异常导致整个游戏起不来。
        //
        // 默认关闭：这些独立悬浮按钮（模式/旋转/ESC/键盘 + 悬浮方向键）会叠在
        // input controls 的虚拟按键上面，屏幕上同时出现两套控制。现在统一由
        // profile 管理（R 键顶替了「旋转」），需要时把开关改回 true 即可恢复。
        if (KIOSK_MODE && SHOW_LEGACY_BUTTONS) {
            try {
                modeButton = new android.widget.TextView(this);
                modeButton.setTextSize(14);
                modeButton.setGravity(android.view.Gravity.CENTER);
                // 触屏要能稳稳按中：留足热区（手机上 48dp 才算达标，这里按像素放大）
                modeButton.setPadding(34, 18, 34, 18);
                modeButton.setTextColor(0xFFFFFFFF);
                modeButton.setBackgroundColor(0x88000000);
                android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                        android.widget.FrameLayout.LayoutParams.WRAP_CONTENT);
                // 放在左上角但下移一点，避开帧率数字（它也画在左上角）
                lp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
                lp.leftMargin = 24;
                lp.topMargin = 72;
                rootView.addView(modeButton, lp);
                applyInputMode(0);
                modeButton.setOnClickListener(v -> applyInputMode((inputMode + 1) % 3));
                buildDPad(rootView);
                buildRotateButton(rootView);
            } catch (Exception e) {
                modeButton = null;
                android.util.Log.e("PA_TOUCH", "模式按钮创建失败，已跳过（不影响游戏运行）", e);
            }
        }

        // 键盘按钮单独保留：存档命名、玩家名、自定义监狱名这些地方必须能打字。
        // 它原本跟着「模式/旋转/ESC」那组悬浮按钮一起被 SHOW_LEGACY_BUTTONS 关掉了，
        // 但那组是布局控制，这个是输入能力，两者不该绑在一起。
        if (KIOSK_MODE) buildKeyboardButton(rootView);

        if (container != null && container.getHUDMode() != FrameRating.Mode.DISABLED.ordinal()) {
            frameRating = new FrameRating(this);
            frameRating.setMode(FrameRating.Mode.values()[container.getHUDMode()]);
            frameRating.setVisibility(View.GONE);
            rootView.addView(frameRating);
        }

        // 性能调试：每 2 秒把每核 CPU、内存、游戏进程占用、GPU、帧率写进
        // logcat(tag=PA_PERF) 和 files/perf/perf-*.csv。正式发布把开关关掉即可。
        if (KIOSK_MODE && com.winlator.debug.PerfSampler.PERF_SAMPLING_ENABLED) {
            com.winlator.debug.PerfSampler.start(this);
        }

        // 调试 HUD：屏幕上看 FPS 明细 + CPU/GPU/内存/线程。
        // 开关状态存本地，下次进游戏保持；按钮在左上角「调试」。
        if (KIOSK_MODE) {
            buildPerfHud(rootView);
        }

        // 虚拟按键：统一加载 RTS（id=1）。
        //
        // 关键：这段**不能**放在 if (shortcut != null) 里。
        // XServerDisplayActivity:244 只在传了 shortcutPath 时才创建 shortcut，
        // 玩家从主界面直接点容器启动时 shortcut 是 null —— 那样整段被跳过，
        // 虚拟按键压根不加载，布局改多少次屏幕上都看不到变化。
        if (shortcut != null) {
            String previous = shortcut.getExtra("controlsProfile");
            if (!"1".equals(previous)) {
                shortcut.putExtra("controlsProfile", "1");
                shortcut.saveData();
            }
        }

        String verName;
        try {
            verName = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        }
        catch (Throwable t) {
            verName = "?";
        }

        ControlsProfile profile = null;
        try {
            profile = inputControlsManager.getProfile(1);
        }
        catch (Throwable t) {
            android.util.Log.e("PAInput", "加载 RTS 方案失败: " + t);
        }
        if (profile != null) {
            showInputControls(profile);
            android.util.Log.e("PAInput", "虚拟按键方案: id=" + profile.id
                    + " name=" + profile.getName()
                    + " shortcut=" + (shortcut == null ? "null(直接启动容器)" : "有")
                    + " 触屏按键开关=" + inputControlsView.isShowTouchscreenControls()
                    + " 版本=" + verName);
            try {
                com.winlator.debug.DebugLog.e("Graphics", "虚拟按键方案: "
                        + profile.getName() + " (id=" + profile.id + ")");
            }
            catch (Throwable ignored) { }
        }
        else {
            android.util.Log.w("PAInput", "RTS 方案加载失败（id=1 找不到） 版本=" + verName);
        }

        if (MainActivity.DEBUG_MODE) rootView.addView(AppUtils.createDebugMsgTextView(this));
        AppUtils.observeSoftKeyboardVisibility(drawerLayout, renderer::setScreenOffsetYRelativeToCursor);
    }

    /**
     * 游戏内布局编辑：打开后可以直接在画面上拖动按键，松手即保存。
     *
     * 复用的是 InputControlsView 里已有的 editMode 拖动逻辑：
     * ACTION_MOVE 时按 snappingSize 网格移动元素，ACTION_UP 时 profile.save()。
     * 那个分支只在 editMode 为 true 时生效，正常游玩时走的是按键触发分支，
     * 两者互斥，所以不会出现「拖一下就误触按键」。
     *
     * 编辑期间在顶部放一个「完成」按钮，点了退出编辑并把位置写回
     * files/profiles/controls-1.icp。
     */
    private void enterLayoutEditor() {
        final android.widget.FrameLayout root = findViewById(R.id.FLXServerDisplay);
        if (root == null) return;

        inputControlsView.setEditMode(true);
        inputControlsView.setOverlayOpacity(0.5f);
        inputControlsView.invalidate();

        final float density = getResources().getDisplayMetrics().density;
        final int pad = (int)(12 * density);

        final android.widget.TextView done = new android.widget.TextView(this);
        done.setText("完成");
        done.setTextSize(16);
        done.setTextColor(0xFFFFFFFF);
        done.setBackgroundColor(0xFF1565C0);
        done.setPadding(pad * 2, pad, pad * 2, pad);
        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL;
        lp.topMargin = pad * 3;
        done.setLayoutParams(lp);
        done.setOnClickListener(v -> {
            inputControlsView.setEditMode(false);
            inputControlsView.setOverlayOpacity(
                    com.winlator.widget.InputControlsView.DEFAULT_OVERLAY_OPACITY);
            ControlsProfile p = inputControlsView.getProfile();
            if (p != null) p.save();
            inputControlsView.invalidate();
            root.removeView(done);
            android.widget.Toast.makeText(this, "按键位置已保存",
                    android.widget.Toast.LENGTH_SHORT).show();
            android.util.Log.e("PAInput", "布局编辑: 已保存按键位置");
        });
        root.addView(done);

        android.widget.Toast.makeText(this,
                "拖动按键调整位置，完成后点上方「完成」",
                android.widget.Toast.LENGTH_LONG).show();
        android.util.Log.e("PAInput", "布局编辑: 进入编辑模式");
    }

    private void showInputControlsDialog() {
        final ContentDialog dialog = new ContentDialog(this, R.layout.input_controls_dialog);
        dialog.setTitle(R.string.input_controls);
        dialog.setIcon(R.drawable.icon_input_controls);

        final Spinner sProfile = dialog.findViewById(R.id.SProfile);
        Runnable loadProfileSpinner = () -> {
            ArrayList<ControlsProfile> profiles = inputControlsManager.getProfiles(true);
            ArrayList<String> profileItems = new ArrayList<>();
            int selectedPosition = 0;
            profileItems.add("-- "+getString(R.string.disabled)+" --");
            for (int i = 0; i < profiles.size(); i++) {
                ControlsProfile profile = profiles.get(i);
                if (profile == inputControlsView.getProfile()) selectedPosition = i + 1;
                profileItems.add(profile.getName());
            }

            sProfile.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, profileItems));
            sProfile.setSelection(selectedPosition);
        };
        loadProfileSpinner.run();

        final CheckBox cbRelativeMouseMovement = dialog.findViewById(R.id.CBRelativeMouseMovement);
        cbRelativeMouseMovement.setChecked(xServer.isRelativeMouseMovement());

        final CheckBox cbShowTouchscreenControls = dialog.findViewById(R.id.CBShowTouchscreenControls);
        cbShowTouchscreenControls.setChecked(inputControlsView.isShowTouchscreenControls());

        // 游戏内直接拖动按键调整位置，不用退出到主界面的编辑器。
        dialog.findViewById(R.id.BTAdjustLayout).setOnClickListener((v) -> {
            if (inputControlsView.getProfile() == null) {
                android.widget.Toast.makeText(this, "虚拟按键未启用", android.widget.Toast.LENGTH_SHORT).show();
                return;
            }
            dialog.dismiss();
            enterLayoutEditor();
        });

        dialog.findViewById(R.id.BTSettings).setOnClickListener((v) -> {
            int position = sProfile.getSelectedItemPosition();
            Intent intent = new Intent(this, MainActivity.class);
            intent.putExtra("edit_input_controls", true);
            intent.putExtra("selected_profile_id", position > 0 ? inputControlsManager.getProfiles().get(position - 1).id : 0);
            editInputControlsCallback = () -> {
                hideInputControls();
                inputControlsManager.loadProfiles(true);
                loadProfileSpinner.run();
            };
            startActivityForResult(intent, MainActivity.EDIT_INPUT_CONTROLS_REQUEST_CODE);
        });

        dialog.setOnConfirmCallback(() -> {
            xServer.setRelativeMouseMovement(cbRelativeMouseMovement.isChecked());
            inputControlsView.setShowTouchscreenControls(cbShowTouchscreenControls.isChecked());
            int position = sProfile.getSelectedItemPosition();
            if (position > 0) {
                showInputControls(inputControlsManager.getProfiles().get(position - 1));
            }
            else hideInputControls();
        });

        dialog.show();
    }

    private void showInputControls(ControlsProfile profile) {
        inputControlsView.setVisibility(View.VISIBLE);
        inputControlsView.requestFocus();
        inputControlsView.setProfile(profile);

        touchpadView.setSensitivity(profile.getCursorSpeed() * globalCursorSpeed);
        // Kiosk 下视角模式靠右键拖动平移地图，右键一旦被禁用就没法移动视角了。
        if (!KIOSK_MODE) touchpadView.setPointerButtonRightEnabled(false);

        GLRenderer renderer = xServerView.getRenderer();
        if (profile.isDisableMouseInput()) {
            renderer.setCursorVisible(false);
            touchpadView.setEnabled(false);
        }
        else {
            // 同样去掉 KIOSK_MODE 判断：否则启用了虚拟按键也仍然看不到光标。
            renderer.setCursorVisible(true);
            touchpadView.setEnabled(true);
        }

        inputControlsView.invalidate();
    }

    /**
     * 屏幕方向键（D-Pad）。
     *
     * 视角平移这一步反复验证后发现：鼠标左键是确定能用的（建造、点击都对），
     * 而右键/中键拖动在 PA 里不动。方向键移动镜头是策略游戏的通用操作，
     * 这里把它做成按得住的屏幕按钮 —— 按下注方向键、抬起松开，
     * 由游戏自己按「镜头持续移动」来响应，完全不依赖鼠标按键语义。
     * 只在视角模式下显示，建造模式下不占地方。
     */
    private void buildDPad(android.widget.FrameLayout rootView) {
        dPad = new android.widget.LinearLayout(this);
        dPad.setOrientation(android.widget.LinearLayout.VERTICAL);
        dPad.setVisibility(android.view.View.GONE);

        android.widget.LinearLayout rowUp = new android.widget.LinearLayout(this);
        rowUp.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        rowUp.setGravity(android.view.Gravity.CENTER);
        rowUp.addView(makeDPadKey("▲", com.winlator.xserver.XKeycode.KEY_UP));

        android.widget.LinearLayout rowMid = new android.widget.LinearLayout(this);
        rowMid.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        rowMid.setGravity(android.view.Gravity.CENTER);
        rowMid.addView(makeDPadKey("◀", com.winlator.xserver.XKeycode.KEY_LEFT));
        android.widget.TextView gap = new android.widget.TextView(this);
        gap.setWidth(104);
        gap.setHeight(104);
        rowMid.addView(gap);
        rowMid.addView(makeDPadKey("▶", com.winlator.xserver.XKeycode.KEY_RIGHT));

        android.widget.LinearLayout rowDown = new android.widget.LinearLayout(this);
        rowDown.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        rowDown.setGravity(android.view.Gravity.CENTER);
        rowDown.addView(makeDPadKey("▼", com.winlator.xserver.XKeycode.KEY_DOWN));

        dPad.addView(rowUp);
        dPad.addView(rowMid);
        dPad.addView(rowDown);

        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT);
        // 右下角：拇指够得着，又不挡地图中央。尺寸按「刚好够拇指按中」来定，
        // 太大了会压住地图右下角的游戏 UI（小地图、速度控制）。
        lp.gravity = android.view.Gravity.BOTTOM | android.view.Gravity.END;
        lp.rightMargin = 24;
        lp.bottomMargin = 28;
        rootView.addView(dPad, lp);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /**
     * 诊断：方向键按下后，把 X 服务器此刻的焦点/指针状态打出来。
     *
     * 按键是按「指针下那个窗口」派发的，若焦点为空或落在不接收键盘事件的窗口，
     * 按键会被静默丢弃 —— 日志里看到 KEY 注入成功、游戏却没反应，就是这种情况。
     * 这条日志能把「到底投给谁了」讲清楚，省掉一轮盲试。
     */
    private void logKeyFocus() {
        try {
            android.util.Log.i("PA_TOUCH", "FOCUS " + describeFocusedWindow()
                    + " ptr=(" + xServer.pointer.getX() + "," + xServer.pointer.getY() + ")"
                    + " screen=" + xServer.screenInfo.width + "x" + xServer.screenInfo.height);
        } catch (Exception e) {
            android.util.Log.i("PA_TOUCH", "FOCUS log failed: " + e);
        }
    }

    /** 当前 X 焦点的可读描述，用于把「事件投给谁了」写进日志。 */
    private String describeFocusedWindow() {
        try {
            com.winlator.xserver.Window fw = xServer.windowManager.getFocusedWindow();
            if (fw == null) return "null";
            return "[" + fw.getName() + "|" + fw.getClassName() + "]";
        } catch (Exception e) {
            return "读取失败:" + e;
        }
    }

    /**
     * 「旋转」按钮（建造模式专用）。
     *
     * 游戏原文："You can rotate an object before placement by clicking the middle
     * mouse button (or press R)." —— 中键单击 = 旋转待放置的物体（门、墙、家具）。
     * 触屏上没有中键，所以给一个按钮直接注入中键单击。
     *
     * 布局：以前用固定 topMargin=116 把「旋转」硬贴在「模式」按钮下面 44px 处，
     * 而「模式」按钮的实际高度 = 字号(随密度放大) + 上下内边距 36px，
     * 在 2.6K / 520dpi 屏上远超 44px，于是两个按钮叠在一起、点「模式」下半截会误触「旋转」。
     * 现在改成把两个按钮放进同一个纵向 LinearLayout，由系统按实测高度依次排布，
     * 任何字号/密度下都不会再压住。
     */
    private void buildRotateButton(android.widget.FrameLayout rootView) {
        rotateButton = new android.widget.TextView(this);
        rotateButton.setText("旋转");
        rotateButton.setTextSize(14);
        rotateButton.setGravity(android.view.Gravity.CENTER);
        rotateButton.setPadding(34, 18, 34, 18);
        rotateButton.setTextColor(0xFFFFFFFF);
        rotateButton.setBackgroundColor(0x885A3E8C);
        rotateButton.setOnClickListener(v -> {
            if (xServer == null) return;
            // 坑一：按键事件是按「指针下那个窗口」派发的（见 InputDeviceManager
            // .onPointerButtonPress）。pointWindow 只在指针移动时更新，点这个按钮
            // 并不会移动指针，所以它可能是上一次触摸留下的旧值，甚至从未更新过 ——
            // 中键就会被派发给错误的窗口，游戏收不到，表现为「点了按钮，物体不转」。
            // 这里用当前坐标回填一次：坐标不变，只刷新窗口归属，待放置物体不会跳位。
            xServer.injectPointerMove(xServer.pointer.getX(), xServer.pointer.getY());
            // 上一次点击的松开回调可能还没执行（间隔小于 ROTATE_RELEASE_DELAY_MS 时
            // 连点）。若不先松开，Pointer.setButton 判定「已经是按下状态」就跳过 press，
            // 这一次点击会被吞掉。先做一次幂等松开：没按下时它什么也不做。
            if (xServer.pointer.isButtonPressed(com.winlator.xserver.Pointer.Button.BUTTON_MIDDLE)) {
                xServer.injectPointerButtonRelease(com.winlator.xserver.Pointer.Button.BUTTON_MIDDLE);
            }
            xServer.injectPointerButtonPress(com.winlator.xserver.Pointer.Button.BUTTON_MIDDLE);

            // 坑二：press 和 release 紧挨着执行会落在同一帧里。PA 是帧驱动的，
            // 轮询时只看到「中键已松开」，检测不到按下的边沿，物体不会旋转。
            // 隔几帧再松开，让它有机会观察到这次点击。
            rotateButton.postDelayed(() -> {
                if (xServer == null) return;
                xServer.injectPointerButtonRelease(com.winlator.xserver.Pointer.Button.BUTTON_MIDDLE);
                android.util.Log.i("PA_TOUCH", "ROTATE 中键点击 · ptr=("
                        + xServer.pointer.getX() + "," + xServer.pointer.getY() + ")"
                        + " 已松开");
            }, ROTATE_RELEASE_DELAY_MS);
            android.util.Log.i("PA_TOUCH", "ROTATE 中键按下 · ptr=("
                    + xServer.pointer.getX() + "," + xServer.pointer.getY() + ")"
                    + " 焦点=" + describeFocusedWindow());
        });

        // 把「模式」按钮从 rootView 挪进纵向容器，各按钮之间留 12dp 间距。
        // 容器只包住这几个按钮，宽高都是 WRAP_CONTENT，不会挡住游戏画面其他区域。
        android.widget.LinearLayout stack = new android.widget.LinearLayout(this);
        stack.setOrientation(android.widget.LinearLayout.VERTICAL);
        int gap = (int)(12 * getResources().getDisplayMetrics().density);
        stack.setPadding(0, 0, 0, 0);

        // ESC 键：游戏内关闭菜单 / 取消对话框 / 退回上一层，PC 上就是 Esc。
        escButton = makeTextKeyButton("ESC", 0x889B2C2E);
        escButton.setOnClickListener(v -> {
            if (xServer == null) return;
            // 与方向键同样的坑：按键按「指针下那个窗口」派发，
            // 指针若停在不收键盘的面板上会被静默丢弃，所以先挪到画面中央。
            xServer.injectPointerMove(xServer.screenInfo.width / 2, xServer.screenInfo.height / 2);
            xServer.injectKeyPress(com.winlator.xserver.XKeycode.KEY_ESC);
            xServer.injectKeyRelease(com.winlator.xserver.XKeycode.KEY_ESC);
            android.util.Log.i("PA_TOUCH", "ESC key");
        });

        // 键盘键：弹出系统输入法，把打出来的字逐个注入到游戏里
        // （存档命名、玩家名、自定义监狱名这类地方必须能打字）
        keyboardButton = makeTextKeyButton("键盘", 0x88374E6B);
        keyboardButton.setOnClickListener(v -> showGameKeyboard(rootView));

        android.util.Log.i("PA_TOUCH", "rotate/esc 按钮与模式按钮同容器纵向排布");

        if (modeButton != null && modeButton.getParent() == rootView) {
            rootView.removeView(modeButton);
            android.widget.LinearLayout.LayoutParams mlp = new android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
            stack.addView(modeButton, mlp);

            android.widget.LinearLayout.LayoutParams rlp = new android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = gap;
            stack.addView(rotateButton, rlp);

            android.widget.LinearLayout.LayoutParams elp = new android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
            elp.topMargin = gap;
            stack.addView(escButton, elp);

            android.widget.LinearLayout.LayoutParams klp = new android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
            klp.topMargin = gap;
            stack.addView(keyboardButton, klp);

            android.widget.FrameLayout.LayoutParams slp = new android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT);
            slp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
            slp.leftMargin = 24;
            slp.topMargin = 72;
            rootView.addView(stack, slp);
        }
        else {
            // 兜底：模式按钮异常时仍然单独放，不至于少功能
            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT);
            lp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
            lp.leftMargin = 24;
            lp.topMargin = 72;
            rootView.addView(rotateButton, lp);

            android.widget.FrameLayout.LayoutParams elp2 = new android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT);
            elp2.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
            elp2.leftMargin = 24;
            elp2.topMargin = 72 + (int)(64 * getResources().getDisplayMetrics().density);
            rootView.addView(escButton, elp2);

            android.widget.FrameLayout.LayoutParams klp2 = new android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT);
            klp2.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
            klp2.leftMargin = 24;
            klp2.topMargin = 72 + (int)(128 * getResources().getDisplayMetrics().density);
            rootView.addView(keyboardButton, klp2);
        }
    }

    /**
     * 游戏内软键盘：弹系统输入法，把打出来的字逐个注入进游戏。
     *
     * 为什么不能直接让 IME 对着游戏画面输入：游戏画面是 SurfaceView 里的
     * X server 像素，本身没有文本输入目标。所以要有一个隐藏的 EditText 承接
     * 输入法的合成文本，再逐字符转成 X11 按键注入。
     *
     * 用 setText 之外的方式监听输入（TextWatcher）：中文输入法在组词过程中会反复
     * 触发 onTextChanged，这里只注入「已确定」的字符 —— 组词阶段的 composing
     * 区域不注入，否则游戏里会收到一串拼音。
     */
    private void showGameKeyboard(android.widget.FrameLayout rootView) {
        if (xServer == null) return;

        // 已经开着就收起来（同一个按钮当开关用）
        if (imeSink != null && imeSink.getVisibility() == android.view.View.VISIBLE) {
            hideGameKeyboard();
            return;
        }

        if (imeSink == null) {
            // 可见输入栏：贴在画面底部。
            // 之前是 1×1 全透明的 EditText，两个坑 —— 部分 ROM 不给这种目标输入法焦点；
            // 中文输入法组词时整体替换 text，增量判断拿不到「新增的字符」。
            // 现在改成：输入栏自己收字，点「发送」那一刻再逐字符注入游戏，行为确定。
            imeSink = new android.widget.EditText(this);
            imeSink.setSingleLine(true);
            imeSink.setTextSize(16);
            imeSink.setTextColor(0xFFFFFFFF);
            imeSink.setHintTextColor(0xFFAAAAAA);
            imeSink.setHint("输入文字，点「发送」注入游戏");
            imeSink.setBackgroundColor(0xE6101010);
            imeSink.setPadding(24, 16, 24, 16);
            imeSink.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    | android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN
                    | android.view.inputmethod.EditorInfo.IME_ACTION_SEND);
            imeSink.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                    | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            imeSink.setOnEditorActionListener((v, actionId, ev) -> {
                injectImeText();
                return true;
            });

            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT);
            lp.gravity = android.view.Gravity.BOTTOM;
            lp.bottomMargin = 200;
            lp.leftMargin = 24;
            lp.rightMargin = 24;
            rootView.addView(imeSink, lp);

            // 按钮行：退格 / 发送 / 收起。放在输入栏正上方，避免和屏幕底部的输入法打架
            imeBar = new android.widget.LinearLayout(this);
            imeBar.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            imeBar.setGravity(android.view.Gravity.END);
            imeBar.setBackgroundColor(0xE6101010);
            imeBar.setPadding(12, 6, 12, 6);

            android.widget.TextView bksp = makeTextKeyButton("退格", 0x885A4A2E);
            bksp.setOnClickListener(v -> {
                if (xServer != null) {
                    xServer.injectKeyPress(com.winlator.xserver.XKeycode.KEY_BKSP);
                    xServer.injectKeyRelease(com.winlator.xserver.XKeycode.KEY_BKSP);
                }
                android.util.Log.i("PA_TOUCH", "IME bksp");
            });

            android.widget.TextView send = makeTextKeyButton("发送", 0x882E6B3A);
            send.setOnClickListener(v -> injectImeText());

            android.widget.TextView close = makeTextKeyButton("收起", 0x88444444);
            close.setOnClickListener(v -> hideGameKeyboard());

            imeBar.addView(bksp);
            imeBar.addView(send);
            imeBar.addView(close);

            android.widget.FrameLayout.LayoutParams blp = new android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT);
            blp.gravity = android.view.Gravity.BOTTOM;
            blp.bottomMargin = 268;
            blp.rightMargin = 24;
            rootView.addView(imeBar, blp);
        }

        imeSink.setVisibility(android.view.View.VISIBLE);
        if (imeBar != null) imeBar.setVisibility(android.view.View.VISIBLE);
        imeSink.requestFocus();
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(imeSink, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        android.util.Log.i("PA_TOUCH", "IME show visible");
    }

    /** 收起输入栏并清空，免得下一次打开残留上次的字 */
    private void hideGameKeyboard() {
        if (imeSink == null) return;
        imeSink.setVisibility(android.view.View.GONE);
        if (imeBar != null) imeBar.setVisibility(android.view.View.GONE);
        imeSink.setText("");
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(imeSink.getWindowToken(), 0);
        android.util.Log.i("PA_TOUCH", "IME hide");
    }

    /** 把输入栏里的整段文字逐字符注入游戏，然后清空输入栏 */
    private void injectImeText() {
        if (imeSink == null || xServer == null) return;
        String text = imeSink.getText().toString();
        if (text.isEmpty()) return;
        int n = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (xServer.injectChar(cp)) n++;
            i += Character.charCount(cp);
        }
        android.util.Log.i("PA_TOUCH", "IME send len=" + text.length() + " injected=" + n);
        imeSink.setText("");
    }

    /** 统一的文字按钮外观（模式 / 旋转 / ESC / 键盘共用，保证在屏幕上看起来是一套） */
    /**
     * 键盘按钮：弹出系统输入法，把打出来的字逐个注入游戏。
     *
     * 放在右上角。左上角已经被性能 HUD 和移动圆盘占住，
     * 之前它挤在「模式/旋转/ESC」那一列里，四个按钮互相压着。
     */
    private void buildKeyboardButton(android.widget.FrameLayout rootView) {
        try {
            keyboardButton = makeTextKeyButton("键盘", 0x88374E6B);
            keyboardButton.setOnClickListener(v -> showGameKeyboard(rootView));
            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT);
            lp.gravity = android.view.Gravity.TOP | android.view.Gravity.END;
            lp.rightMargin = 24;
            lp.topMargin = 72;
            rootView.addView(keyboardButton, lp);
            android.util.Log.i("PA_TOUCH", "键盘按钮已恢复（右上角）");
        }
        catch (Exception e) {
            keyboardButton = null;
            android.util.Log.e("PA_TOUCH", "键盘按钮创建失败", e);
        }
    }

    private android.widget.TextView makeTextKeyButton(String label, int color) {
        android.widget.TextView b = new android.widget.TextView(this);
        b.setText(label);
        b.setTextSize(14);
        b.setGravity(android.view.Gravity.CENTER);
        b.setPadding(34, 18, 34, 18);
        b.setTextColor(0xFFFFFFFF);
        b.setBackgroundColor(color);
        return b;
    }

    /**
     * 调试 HUD 的显示。
     *
     * 开关放在「游戏设置」页里（开始前设置），游戏内不再放按钮 —— 免得挡住画面、误触。
     * 这里只按设置决定是否显示。
     */
    private void buildPerfHud(android.widget.FrameLayout rootView) {
        try {
            perfHud = new com.winlator.debug.PerfHud(this);
            perfHud.setVisibility(android.view.View.GONE);
            android.widget.FrameLayout.LayoutParams hudLp = new android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT);
            rootView.addView(perfHud, hudLp);

            final android.content.SharedPreferences prefs =
                    android.preference.PreferenceManager.getDefaultSharedPreferences(this);
            applyPerfHud(prefs.getBoolean("pa_debug_hud", false));
        }
        catch (Exception e) {
            perfHud = null;
            android.util.Log.e("PA_PERF", "调试 HUD 创建失败，已跳过", e);
        }
    }

    private void applyPerfHud(boolean on) {
        if (perfHud == null) return;
        if (on) {
            perfHud.setVisibility(android.view.View.VISIBLE);
            perfHud.start();
        }
        else {
            perfHud.stop();
            perfHud.setVisibility(android.view.View.GONE);
        }
    }

    /** 一个方向键按钮：按下注入 KeyPress，抬起/取消注入 KeyRelease */
    private android.view.View makeDPadKey(String label, final com.winlator.xserver.XKeycode keycode) {
        android.widget.TextView key = new android.widget.TextView(this);
        key.setText(label);
        key.setTextSize(16);
        key.setTextColor(0xFFFFFFFF);
        key.setGravity(android.view.Gravity.CENTER);
        key.setBackgroundColor(0x77000000);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(104, 104);
        lp.setMargins(3, 3, 3, 3);
        key.setLayoutParams(lp);
        key.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    v.setBackgroundColor(0xCC2F80ED);
                    if (xServer != null) {
                        // 关键：按键是按「指针下那个窗口」派发的（InputDeviceManager.onKeyPress）。
                        // 指针若停在某个不接收键盘事件的面板上，方向键会被静默丢弃。
                        // 按下前把指针挪到屏幕中央，确保它落在游戏主画面上。
                        xServer.injectPointerMove(xServer.screenInfo.width / 2,
                                                  xServer.screenInfo.height / 2);
                        xServer.injectKeyPress(keycode);
                        if (DEBUG_INPUT_UI) logKeyFocus();
                    }
                    if (DEBUG_INPUT_UI) android.util.Log.i("PA_TOUCH", "DPAD down " + keycode);
                    return true;
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL:
                    v.setBackgroundColor(0x77000000);
                    if (xServer != null) xServer.injectKeyRelease(keycode);
                    if (DEBUG_INPUT_UI) android.util.Log.i("PA_TOUCH", "DPAD up " + keycode);
                    return true;
            }
            return false;
        });
        return key;
    }

    /**
     * 三种输入模式循环切换，全部对应游戏内官方说明：
     *   0 建造 —— 单指按住左键：放置、拉墙、铺地、画巡逻路线
     *   1 视角 —— 单指拖动当摇杆，按住方向键移动镜头（游戏原文：WASD 或方向键）
     *   2 右键 —— 单指按住右键：框选克隆区域、删除整条巡逻路线、右键取消
     */
    private void applyInputMode(int mode) {
        if (touchpadView == null) return;
        inputMode = mode;
        touchpadView.setPanMode(mode == 1);
        touchpadView.setRightButtonMode(mode == 2);
        if (modeButton != null) {
            switch (mode) {
                case 0:
                    modeButton.setText("模式：建造");
                    modeButton.setBackgroundColor(0x882E7D32);
                    break;
                case 1:
                    modeButton.setText("视角：拖动");
                    modeButton.setBackgroundColor(0x882F80ED);
                    break;
                default:
                    modeButton.setText("右键：拖动");
                    modeButton.setBackgroundColor(0x88B45309);
                    break;
            }
        }
        if (dPad != null) {
            dPad.setVisibility(mode == 1 ? android.view.View.VISIBLE : android.view.View.GONE);
        }
        if (rotateButton != null) {
            rotateButton.setVisibility(mode == 0 ? android.view.View.VISIBLE : android.view.View.GONE);
        }
    }

    private void hideInputControls() {
        inputControlsView.setShowTouchscreenControls(true);
        inputControlsView.setVisibility(View.GONE);
        inputControlsView.setProfile(null);

        touchpadView.setSensitivity(globalCursorSpeed);
        touchpadView.setPointerButtonLeftEnabled(true);
        touchpadView.setPointerButtonRightEnabled(true);

        if (!touchpadView.isEnabled()) {
            touchpadView.setEnabled(true);
            xServerView.getRenderer().setCursorVisible(true);
        }

        inputControlsView.invalidate();
    }


    /** Critical graphics libraries that must exist on disk for the selected driver. */
    private boolean graphicsDriverFilesMissing(File libDir, String[] graphicsDriver) {
        java.util.ArrayList<String> needed = new java.util.ArrayList<>();

        if (graphicsDriver.length > 0 && graphicsDriver[0].equals(GraphicsDrivers.VORTEK)) {
            needed.add("libvulkan_vortek.so");
        }
        if (graphicsDriver.length > 0 && graphicsDriver[0].equals(GraphicsDrivers.TURNIP)) {
            needed.add("libvulkan_freedreno.so");
        }
        if (graphicsDriver.length > 1) {
            String gl = graphicsDriver[1];
            if (gl.equals(GraphicsDrivers.GLADIO) || gl.equals(GraphicsDrivers.VIRGL)
                    || gl.equals(GraphicsDrivers.ZINK)) {
                needed.add("libGL.so.1.7.0");
            }
            if (gl.equals(GraphicsDrivers.GLADIO)) {
                // our hand-written EGL->GLX shim ships inside the gladio package
                needed.add("libEGL.so.1");
            }
        }

        for (String name : needed) {
            File f = new File(libDir, name);
            if (!f.isFile() || f.length() == 0) return true;
        }
        return false;
    }

    private void extractGraphicsDriverFiles() {
        envVars.put("vblank_mode", "0");

        String cacheId = "";
        if (graphicsDriver[0].equals(GraphicsDrivers.TURNIP)) {
            cacheId += graphicsDriver[0]+"-"+graphicsDriverConfig[0].get("version", DefaultVersion.TURNIP);
        }
        else cacheId += graphicsDriver[0]+"-"+DefaultVersion.valueOf(graphicsDriver[0]);
        cacheId += "-"+graphicsDriver[1]+"-"+DefaultVersion.valueOf(graphicsDriver[1]);

        String currentGraphicsDriver = preferences.getString("current_graphics_driver", "");
        boolean changed = !cacheId.equals(currentGraphicsDriver);
        File rootDir = rootFS.getRootDir();
        File libDir = rootFS.getLibDir();

        // Self-heal: cache marker may match while the actual libs are gone
        // (cleared data, failed extract, manual delete). Force re-extract then,
        // otherwise the app would be bricked for this container permanently.
        if (!changed && graphicsDriverFilesMissing(libDir, graphicsDriver)) {
            android.util.Log.w("Winlator", "graphics driver files missing, forcing re-extract");
            changed = true;
        }

        if (changed) {
            FileUtils.delete(new File(libDir, "libvulkan_freedreno.so"));
            FileUtils.delete(new File(libDir, "libvulkan_vortek.so"));
            FileUtils.delete(new File(libDir, "libGL.so.1.7.0"));

            File vulkanICDDir = new File(rootDir, "/usr/share/vulkan/icd.d");
            FileUtils.delete(vulkanICDDir);
            vulkanICDDir.mkdirs();

            preferences.edit().putString("current_graphics_driver", cacheId).apply();
        }

        if (graphicsDriver[0].equals(GraphicsDrivers.TURNIP)) {
            TurnipConfigDialog.setEnvVars(this, graphicsDriverConfig[0], envVars);

            if (changed) {
                String version = graphicsDriverConfig[0].get("version", DefaultVersion.TURNIP);
                GeneralComponents.extractFile(GeneralComponents.Type.TURNIP, this, version, DefaultVersion.TURNIP);
            }
        }
        else if (graphicsDriver[0].equals(GraphicsDrivers.VORTEK) && (changed || MainActivity.DEBUG_MODE)) {
            TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, this, "graphics_driver/vortek-" + DefaultVersion.VORTEK + ".tzst", rootDir);
        }

        switch (graphicsDriver[1]) {
            case GraphicsDrivers.ZINK:
                envVars.put("GALLIUM_DRIVER", "zink");
                envVars.put("ZINK_CONTEXT_THREADED", "1");
                if (graphicsDriver[0].equals(GraphicsDrivers.VORTEK)) envVars.put("MESA_GL_VERSION_OVERRIDE", "3.3");

                if (changed) TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, this, "graphics_driver/zink-"+DefaultVersion.ZINK+".tzst", rootDir);
                break;
            case GraphicsDrivers.VIRGL:
                envVars.put("GALLIUM_DRIVER", "virpipe");
                envVars.put("VIRGL_NO_READBACK", "true");
                envVars.put("VIRGL_SERVER_PATH", rootDir+UnixSocketConfig.VIRGL_SERVER_PATH);
                VirGLConfigDialog.setEnvVars(graphicsDriverConfig[1], envVars);

                if (changed) TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, this, "graphics_driver/virgl-"+DefaultVersion.VIRGL+".tzst", rootDir);
                break;
            case GraphicsDrivers.GLADIO:
                envVars.put("GLADIO_NO_ERROR", "1");

                if (changed || MainActivity.DEBUG_MODE) TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, this, "graphics_driver/gladio-"+DefaultVersion.GLADIO+".tzst", rootDir);
                break;
        }

        // zink / virgl / turnip / vortek 四个包里都没有 libEGL.so.1，只有 gladio 有。
        // 缺了它，box64 桥接 wine 的 opengl32 时直接失败：
        //   [guest] [BOX64] Error initializing native libEGL.so.1
        //           (libEGL.so.1: cannot open shared object file)
        // 随后 GL 起不来，explorer/PA64 空转十几秒就 status=0 退出，表现为「不能玩」。
        // 骁龙 12-06 那份日志走的就是 A 路线（zink），正是死在这一步。
        if (!graphicsDriver[1].equals(GraphicsDrivers.GLADIO)) ensureLibEgl(rootDir);
    }

    /**
     * 保证 rootfs 里有 libEGL.so.1。
     *
     * 只从 gladio 包里取这一个文件：整包解开会把 libGL.so.1.7.0 一起覆盖掉，
     * 那正好是 zink 的 GL 实现，等于把 A 路线换成 B 路线。
     * 先解到临时目录，再单独拷过来，避免误伤。
     */
    private void ensureLibEgl(File rootDir) {
        try {
            File target = new File(rootDir, "usr/lib/libEGL.so.1");
            if (target.isFile() && target.length() > 0) return;

            File tmp = new File(getCacheDir(), "egl-bridge");
            com.winlator.core.FileUtils.delete(tmp);
            boolean ok = TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, this,
                    "graphics_driver/gladio-" + DefaultVersion.GLADIO + ".tzst", tmp);
            File src = new File(tmp, "usr/lib/libEGL.so.1");
            if (ok && src.isFile() && src.length() > 0) {
                target.getParentFile().mkdirs();
                com.winlator.core.FileUtils.copy(src, target);
                paLog("EGL 桥接: 已从 gladio 包补入 libEGL.so.1 (" + target.length() + " 字节)");
            }
            else {
                paLog("EGL 桥接: gladio 包里没找到 libEGL.so.1，GL 可能起不来");
            }
            com.winlator.core.FileUtils.delete(tmp);
        }
        catch (Throwable th) {
            paLog("EGL 桥接失败: " + th);
        }
    }

    private void showTouchpadHelpDialog() {
        ContentDialog dialog = new ContentDialog(this, R.layout.touchpad_help_dialog);
        dialog.setTitle(R.string.touchpad_help);
        dialog.setIcon(R.drawable.icon_help);
        dialog.findViewById(R.id.BTCancel).setVisibility(View.GONE);
        dialog.show();
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        return !winHandler.onGenericMotionEvent(event) && !touchpadView.onExternalMouseEvent(event) && super.dispatchGenericMotionEvent(event);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        return (!inputControlsView.onKeyEvent(event) && !winHandler.onKeyEvent(event) && xServer.keyboard.onKeyEvent(event)) ||
               (!ExternalController.isGameController(event.getDevice()) && super.dispatchKeyEvent(event));
    }

    public InputControlsView getInputControlsView() {
        return inputControlsView;
    }

    private boolean extractDXWrapperFiles() {
        String cacheId = "";
        if (dxwrapper.equals(DXWrappers.DXVK)) {
            DXVKConfigDialog.setEnvVars(this, dxwrapperConfig[0], envVars);
            cacheId += dxwrapper+"-"+dxwrapperConfig[0].get("version", DefaultVersion.DXVK(graphicsDriver[0]));
        }
        else if (dxwrapper.equals(DXWrappers.WINED3D)) {
            WineD3DConfigDialog.setEnvVars(dxwrapperConfig[0], envVars);
            cacheId += dxwrapper+"-"+dxwrapperConfig[0].get("version", DefaultVersion.WINED3D);
        }

        String ddrawWrapper = dxwrapperConfig[0].get("ddrawWrapper", DXWrappers.WINED3D);
        cacheId += "-"+DXWrappers.VKD3D+"-"+dxwrapperConfig[1].get("version", DefaultVersion.VKD3D)+"-"+ddrawWrapper;
        boolean changed = !cacheId.equals(container.getExtra("dxwrapper"));
        VKD3DConfigDialog.setEnvVars(dxwrapperConfig[1], envVars);

        if (ddrawWrapper.equals(DXWrappers.CNC_DDRAW)) envVars.put("CNC_DDRAW_CONFIG_FILE", "C:\\ProgramData\\cnc-ddraw\\ddraw.ini");

        if (!changed) return false;
        container.putExtra("dxwrapper", cacheId);

        File rootDir = rootFS.getRootDir();
        File windowsDir = new File(rootDir, RootFS.WINEPREFIX+"/drive_c/windows");

        if (dxwrapper.equals(DXWrappers.WINED3D)) {
            String version = dxwrapperConfig[0].get("version", DefaultVersion.WINED3D);
            if (version.equals(WineInfo.MAIN_WINE_VERSION)) {
                final String[] dlls = {"d3d8.dll", "d3d9.dll", "d3d10.dll", "d3d10_1.dll", "d3d10core.dll", "d3d11.dll", "d3d12.dll", "d3d12core.dll", "dxgi.dll", "ddraw.dll", "wined3d.dll"};
                restoreBuiltinDllFiles(dlls);
            }
            else GeneralComponents.extractFile(GeneralComponents.Type.WINED3D, this, version, DefaultVersion.WINED3D);
        }
        else if (dxwrapper.equals(DXWrappers.DXVK)) {
            final boolean[] hasD3D8DllFile = {false};
            final boolean[] hasD3D10DllFile = {false};

            GeneralComponents.extractFile(GeneralComponents.Type.DXVK, this, dxwrapperConfig[0].get("version"), DefaultVersion.DXVK(graphicsDriver[0]), (destination, size) -> {
                String name = destination.getName();
                if (name.equals("d3d10.dll")) {
                    hasD3D10DllFile[0] = true;
                }
                else if (name.equals("d3d8.dll")) {
                    hasD3D8DllFile[0] = true;
                }
                return destination;
            });

            if (!hasD3D8DllFile[0]) {
                TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, this, "dxwrapper/d8vk-"+DefaultVersion.D8VK+".tzst", windowsDir);
            }
            if (!hasD3D10DllFile[0]) restoreBuiltinDllFiles("d3d10.dll", "d3d10_1.dll");
        }

        GeneralComponents.extractFile(GeneralComponents.Type.VKD3D, this, dxwrapperConfig[1].get("version"), DefaultVersion.VKD3D);

        File containerSysWoW64Dir = new File(rootDir, RootFS.WINEPREFIX+"/drive_c/windows/syswow64");
        FileUtils.delete(new File(containerSysWoW64Dir, "ddraw_.dll"));

        switch (ddrawWrapper) {
            case DXWrappers.CNC_DDRAW:
                final String assetDir = "dxwrapper/cnc-ddraw-"+DefaultVersion.CNC_DDRAW;
                File configFile = new File(rootDir, RootFS.WINEPREFIX+"/drive_c/ProgramData/cnc-ddraw/ddraw.ini");
                if (!configFile.isFile()) FileUtils.copy(this, assetDir+"/ddraw.ini", configFile);
                File shadersDir = new File(rootDir, RootFS.WINEPREFIX+"/drive_c/ProgramData/cnc-ddraw/Shaders");
                FileUtils.delete(shadersDir);
                FileUtils.copy(this, assetDir+"/Shaders", shadersDir);
                TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, this, assetDir+"/ddraw.tzst", windowsDir);
                break;
            case DXWrappers.D7VK:
                restoreBuiltinDllFiles("ddraw.dll");
                (new File(containerSysWoW64Dir, "ddraw.dll")).renameTo(new File(containerSysWoW64Dir, "ddraw_.dll"));
                TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, this, "dxwrapper/d7vk-"+DefaultVersion.D7VK+".tzst", windowsDir);
                break;
            default:
                restoreBuiltinDllFiles("ddraw.dll");
                break;
        }
        return true;
    }

    private void extractWinComponentFiles() {
        File rootDir = rootFS.getRootDir();
        File windowsDir = new File(rootDir, RootFS.WINEPREFIX+"/drive_c/windows");
        File systemRegFile = new File(rootDir, RootFS.WINEPREFIX+"/system.reg");

        try {
            JSONObject wincomponentsJSONObject = new JSONObject(FileUtils.readString(this, "wincomponents/wincomponents.json"));
            Iterator<String[]> oldWinComponentsIter = new KeyValueSet(container.getExtra("wincomponents", Container.FALLBACK_WINCOMPONENTS)).iterator();
            ArrayList<String> builtinDlls = new ArrayList<>();

            for (String[] wincomponent : new KeyValueSet(wincomponents)) {
                if (wincomponent[1].equals(oldWinComponentsIter.next()[1])) continue;
                String identifier = wincomponent[0];
                boolean useNative = wincomponent[1].equals("1");

                if (useNative) {
                    TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, this, "wincomponents/"+identifier+".tzst", windowsDir);
                }
                else {
                    JSONObject wincomponentJSONObject = wincomponentsJSONObject.getJSONObject(identifier);
                    if (wincomponentJSONObject.getBoolean("restoreBuiltinDlls")) {
                        JSONArray dlnames = wincomponentJSONObject.getJSONArray("dlnames");
                        for (int i = 0; i < dlnames.length(); i++) {
                            String dlname = dlnames.getString(i);
                            builtinDlls.add(!dlname.endsWith(".exe") ? dlname+".dll" : dlname);
                        }
                    }
                    else {
                        TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, this, "wincomponents/"+identifier+".tzst", windowsDir, (destination, size) -> {
                            String name = destination.getName();
                            if (name.endsWith(".dll") || name.endsWith(".manifest") || name.endsWith("_deadbeef")) FileUtils.delete(destination);
                            return null;
                        });
                    }
                }

                WineUtils.setWinComponentRegistryKeys(systemRegFile, identifier, useNative);
            }

            if (!builtinDlls.isEmpty()) restoreBuiltinDllFiles(builtinDlls.toArray(new String[0]));
            WineUtils.overrideWinComponentDlls(this, container, wincomponents);
        }
        catch (JSONException e) {}
    }

    private void restoreBuiltinDllFiles(final String... dlls) {
        File rootDir = rootFS.getRootDir();
        File wineDir = new File(rootDir, rootFS.getWinePath());
        File wineSystem32Dir = new File(wineDir, "/lib/wine/x86_64-windows");
        File wineSysWoW64Dir = new File(wineDir, "/lib/wine/i386-windows");
        File containerSystem32Dir = new File(rootDir, RootFS.WINEPREFIX+"/drive_c/windows/system32");
        File containerSysWoW64Dir = new File(rootDir, RootFS.WINEPREFIX+"/drive_c/windows/syswow64");;

        for (String dll : dlls) {
            FileUtils.copy(new File(wineSysWoW64Dir, dll), new File(containerSysWoW64Dir, dll));
            FileUtils.copy(new File(wineSystem32Dir, dll), new File(containerSystem32Dir, dll));
        }
    }

    private boolean isGenerateWineprefix() {
        return getIntent().getBooleanExtra("generate_wineprefix", false);
    }

    private String getWineStartCommand() {
        String cmdArgs = "";
        String execPath = null;
        String execArgs = "";

        if (shortcut != null) {
            execArgs = shortcut.getExtra("execArgs");
            execArgs = !execArgs.isEmpty() ? " "+execArgs : "";

            if (shortcut.isLinkPath()) {
                cmdArgs = "\""+shortcut.path+"\""+execArgs;
            }
            else execPath = shortcut.path;
        }
        else {
            Intent intent = getIntent();
            if (intent.hasExtra("exec_path")) {
                execPath = WineUtils.unixToDOSPath(intent.getStringExtra("exec_path"), container);

                if (execPath.endsWith(".lnk")) {
                    cmdArgs = "\""+execPath+"\"";
                    execPath = null;
                }
            }
        }

        if (execPath != null) {
            String execDir = FileUtils.getDirname(execPath);
            String filename = FileUtils.getName(execPath);
            int dotIndex, spaceIndex;
            if ((dotIndex = filename.lastIndexOf(".")) != -1 && (spaceIndex = filename.indexOf(" ", dotIndex)) != -1) {
                execArgs = filename.substring(spaceIndex+1)+execArgs;
                filename = filename.substring(0, spaceIndex);
            }
            cmdArgs = "/dir "+StringUtils.escapeDOSPath(execDir)+" \""+filename+"\""+execArgs;
        }

        if (cmdArgs.isEmpty()) cmdArgs = "/dir C:\\windows \"wfm.exe\"";

        if (overrideEnvVars != null && overrideEnvVars.has("EXTRA_EXEC_ARGS")) {
            cmdArgs += " "+overrideEnvVars.get("EXTRA_EXEC_ARGS");
            overrideEnvVars.remove("EXTRA_EXEC_ARGS");
        }
        return "C:\\windows\\winhandler.exe "+cmdArgs;
    }

    public XServer getXServer() {
        return xServer;
    }

    public WinHandler getWinHandler() {
        return winHandler;
    }

    public XServerView getXServerView() {
        return xServerView;
    }

    public Container getContainer() {
        return container;
    }

    public RootFS getRootFs() {
        return rootFS;
    }

    public EnvVars getOverrideEnvVars() {
        if (overrideEnvVars == null) overrideEnvVars = new EnvVars();
        return overrideEnvVars;
    }

    public String getDXWrapper() {
        return dxwrapper;
    }

    public void setDXWrapper(String dxwrapper) {
        this.dxwrapper = dxwrapper;
    }

    public ScreenInfo getScreenInfo() {
        return screenInfo;
    }

    public void setScreenInfo(ScreenInfo screenInfo) {
        this.screenInfo = screenInfo;
    }

    private ScreenInfo resolveScreenInfo(String value) {
        if (!value.equals("native")) return new ScreenInfo(value);

        int width = AppUtils.getScreenWidth();
        int height = AppUtils.getScreenHeight();
        return new ScreenInfo(width - (width % 2), height - (height % 2));
    }

    public String getWinComponents() {
        return wincomponents;
    }

    public void setWinComponents(String wincomponents) {
        this.wincomponents = wincomponents;
    }

    public DebugDialog getDebugDialog() {
        return debugDialog;
    }

    public String getScreenEffectProfile() {
        return screenEffectProfile;
    }

    public void setScreenEffectProfile(String screenEffectProfile) {
        this.screenEffectProfile = screenEffectProfile;
    }

    private void changeWineAudioDriver() {
        // 以前这里用 container.getExtra("audioDriver") 做「值没变就跳过」的短路。
        // 那个标记只在容器配置里，wineprefix 被重建（清数据、自愈删 prefix、
        // 首次安装）时 user.reg 是全新的，Software\\Wine\\Drivers\\Audio 直接不存在，
        // 而 extra 还记着上次的值 → 永远跳过 → wine 回落到自带的默认驱动，
        // 跟实际在跑的 ALSAServer / PulseAudio 对不上，游戏就完全没声音。
        // 改成看注册表真实值：不一致就补写，幂等，每次启动都校验一遍。
        if (audioDriver == null || audioDriver.isEmpty()) return;

        String wanted = null;
        if (audioDriver.equals(AudioDrivers.ALSA)) wanted = "alsa";
        else if (audioDriver.equals(AudioDrivers.PULSEAUDIO)) wanted = "pulse";
        if (wanted == null) {
            paLog("音频驱动: 未知标识 " + audioDriver + "，保持注册表原值");
            return;
        }

        File userRegFile = new File(rootFS.getRootDir(), RootFS.WINEPREFIX + "/user.reg");
        if (!userRegFile.isFile()) {
            paLog("音频驱动: user.reg 还不存在（prefix 未建），本轮跳过，下次启动补写 " + wanted);
            return;
        }

        try (WineRegistryEditor registryEditor = new WineRegistryEditor(userRegFile)) {
            String current = registryEditor.getStringValue("Software\\Wine\\Drivers", "Audio", "");
            if (!wanted.equals(current)) {
                registryEditor.setStringValue("Software\\Wine\\Drivers", "Audio", wanted);
                paLog("音频驱动写入注册表: \"" + current + "\" -> \"" + wanted + "\"");
            }
            else {
                paLog("音频驱动: 注册表已是 " + wanted + "，无需改动");
            }
        }
        catch (Throwable t) {
            paLog("音频驱动: 写注册表失败 " + t);
        }

        if (!audioDriver.equals(container.getExtra("audioDriver"))) {
            container.putExtra("audioDriver", audioDriver);
            container.saveData();
        }
    }

    private void applyGeneralPatches(Container container) {
        File rootDir = rootFS.getRootDir();
        FileUtils.delete(new File(rootDir, "/opt/apps"));
        TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, this, "rootfs_patches.tzst", rootDir);
        TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, this, "pulseaudio.tzst", new File(getFilesDir(), "pulseaudio"));
        WineUtils.applySystemTweaks(this, wineInfo);
        container.putExtra("dxwrapper", null);
        container.putExtra("desktopTheme", null);
        SettingsFragment.resetPreferenceVersions(this);
    }

    public void changeFrameRatingVisibility(Window window, boolean visible) {
        if (frameRating == null) return;
        if (visible) {
            if (window.id == frameRatingWindowId) return;
            Window child = window.getChildAt(0);
            boolean viewable = window.attributes.isMapped() && window.getWidth() >= ScreenInfo.MIN_WIDTH && window.getHeight() >= ScreenInfo.MIN_HEIGHT;
            Window frameRatingWindow = null;
            if (viewable && (window.isSurface() || (child != null && child.isSurface()))) {
                frameRatingWindow = window.isSurface() ? window : child;
            }
            else if (window.isSurface() && !window.isApplicationWindow()) {
                Window parent = window.getParent();
                if (parent != null && parent.isApplicationWindow() && !parent.isSurface()) frameRatingWindow = window;
            }

            if (frameRatingWindow != null) {
                if (frameRating.getMode() == FrameRating.Mode.FULL) {
                    Property gpuInfo = frameRatingWindow.getProperty(Atom._NET_WM_GPU_INFO);
                    frameRating.setGPUInfo(gpuInfo != null ? new String(gpuInfo.data.array()) : "N/A");
                }
                frameRatingWindowId = frameRatingWindow.id;
                frameRating.reset();
            }
        }
        else if (window.id == frameRatingWindowId) {
            frameRatingWindowId = -1;
            runOnUiThread(() -> frameRating.setVisibility(View.GONE));
        }
    }

    public boolean verifyUserRegistry() {
        File userRegFile = new File(rootFS.getRootDir(), RootFS.WINEPREFIX+"/user.reg");
        String lastModified = String.valueOf(userRegFile.lastModified());

        if (!lastModified.equals(container.getExtra("userRegLastModified"))) {
            try (WineRegistryEditor registryEditor = new WineRegistryEditor(userRegFile)) {
                registryEditor.removeKey("Software\\Wow6432Node\\Wine", true);
            }

            container.putExtra("userRegLastModified", lastModified);
            return true;
        }
        else return false;
    }
}