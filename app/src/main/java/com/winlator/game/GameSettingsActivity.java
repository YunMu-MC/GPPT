package com.winlator.game;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.winlator.R;
import com.winlator.container.Container;

/**
 * 浅色云电脑风格游戏设置页：
 * 支持最高帧率（30/60/90/120 FPS）分段调节、游戏画质快速档位切换、分辨率细调与调试仪表盘。
 */
public class GameSettingsActivity extends Activity {

    public static final String PREFS = "pa_launcher";
    public static final String KEY_RESOLUTION = "opt_res_tier";
    public static final String KEY_PRESET = "opt_preset";
    public static final String KEY_FPS = "opt_fps";
    public static final String KEY_DEBUG_HUD = "opt_debug_hud";
    public static final String KEY_MAX_FPS = "opt_max_fps";
    public static final String KEY_QUALITY = "opt_quality";

    // 七档标准分辨率（不再按屏幕比例换算，避免"1920x1080 变成 2352x1080"这种魔改）
    private static final String[] TIER_SIZES = {
            "854x480", "1280x720", "1920x1080", "2160x1440", "2560x1440", "2880x1620", "3840x2160"
    };
    private static final String[] RESOLUTION_LABELS = {"480P", "720P", "1080P", "1.5K", "2K", "2.5K", "4K"};

    /**
     * 分辨率只管画质，不再兼管界面大小。
     * （曾经在这里标注「界面最大/较小」引导玩家降分辨率，那是拿画质换字号，已撤掉。）
     */
    private static final String[] TIER_UI_HINT = {"", "", "", "", "", "", ""};

    /** 档位对应的虚拟屏幕尺寸（标准分辨率）。 */
    public static String resolveSize(android.content.Context ctx, int tierIndex) {
        int i = Math.max(0, Math.min(TIER_SIZES.length - 1, tierIndex));
        return TIER_SIZES[i];
    }

    /** 档位对应的显示文案（含实际像素）。 */
    public static String labelForTier(android.content.Context ctx, int tierIndex) {
        int i = Math.max(0, Math.min(RESOLUTION_LABELS.length - 1, tierIndex));
        String base = RESOLUTION_LABELS[i] + " · " + resolveSize(ctx, i);
        String hint = TIER_UI_HINT[Math.min(i, TIER_UI_HINT.length - 1)];
        return hint.isEmpty() ? base : base + " · " + hint;
    }
    private static final String[] PRESETS = {"STABILITY", "INTERMEDIATE", "PERFORMANCE"};
    private static final String[] PRESET_LABELS = {"省电模式", "均衡模式", "性能优先"};

    private TextView tvResolution;
    private TextView tvPreset;
    private Switch swFps;
    private Switch swDebug;
    private TextView tvFpsNotice;

    private TextView chipFps30;
    private TextView chipFps60;
    private TextView chipFps90;
    private TextView chipFps120;

    private View cardQualitySmooth;
    private View cardQualityBalanced;
    private View cardQualityHigh;
    private View cardQualityUltra;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // 浅色沉浸式状态栏与深色文字
        getWindow().setStatusBarColor(0xFFFFFFFF);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            getWindow().getDecorView().setSystemUiVisibility(
                    android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }

        setContentView(R.layout.activity_game_settings);

        tvResolution = findViewById(R.id.TVResolution);
        tvPreset = findViewById(R.id.TVPreset);
        updateUiScaleLabel();
        updateResetInputLabel();        swFps = findViewById(R.id.SWFps);
        swDebug = findViewById(R.id.SWDebug);
        tvFpsNotice = findViewById(R.id.TVFpsNotice);

        chipFps30 = findViewById(R.id.ChipFps30);
        chipFps60 = findViewById(R.id.ChipFps60);
        chipFps90 = findViewById(R.id.ChipFps90);
        chipFps120 = findViewById(R.id.ChipFps120);

        cardQualitySmooth = findViewById(R.id.CardQualitySmooth);
        cardQualityBalanced = findViewById(R.id.CardQualityBalanced);
        cardQualityHigh = findViewById(R.id.CardQualityHigh);
        cardQualityUltra = findViewById(R.id.CardQualityUltra);

        findViewById(R.id.TVBack).setOnClickListener(v -> finish());
        findViewById(R.id.BtnResetDefaults).setOnClickListener(v -> resetDefaults());

        findViewById(R.id.RowResolution).setOnClickListener(v -> pickResolution());
        findViewById(R.id.RowUiScale).setOnClickListener(v -> pickUiScale());
        findViewById(R.id.RowGfxDriver).setOnClickListener(v -> pickGfxDriver());
        updateGfxDriverLabel();
        findViewById(R.id.RowResetInput).setOnClickListener(v -> resetInputLayout());
        findViewById(R.id.RowPreset).setOnClickListener(v -> pickPreset());
        findViewById(R.id.RowRepair).setOnClickListener(v -> repair());
        findViewById(R.id.RowUpdate).setOnClickListener(v -> checkUpdateNow());
        findViewById(R.id.RowIntegrity).setOnClickListener(v -> checkIntegrityNow());

        TextView tvVersion = findViewById(R.id.TVVersion);
        if (tvVersion != null) {
            try {
                tvVersion.setText("运行引擎 " + getPackageManager()
                        .getPackageInfo(getPackageName(), 0).versionName);
            } catch (Exception ignored) { }
        }

        setupFpsChips();
        setupQualityCards();

        swFps.setOnCheckedChangeListener((buttonView, isChecked) -> {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_FPS, isChecked).apply();
            applyToContainer();
        });

        swDebug.setChecked(getSharedPreferences(PREFS, MODE_PRIVATE)
                .getBoolean(KEY_DEBUG_HUD, false));
        swDebug.setOnCheckedChangeListener((buttonView, isChecked) -> {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putBoolean(KEY_DEBUG_HUD, isChecked).apply();
            android.preference.PreferenceManager.getDefaultSharedPreferences(this).edit()
                    .putBoolean("pa_debug_hud", isChecked).apply();
        });

        // 详细日志：开关即时生效，状态由 DebugLog 自己持久化
        Switch swDebugLog = findViewById(R.id.SWDebugLog);
        swDebugLog.setChecked(com.winlator.debug.DebugLog.isEnabled(this));
        swDebugLog.setOnCheckedChangeListener((buttonView, isChecked) -> {
            com.winlator.debug.DebugLog.setEnabled(this, isChecked);
            TextView hint = findViewById(R.id.TVUploadLogState);
            if (hint != null) {
                hint.setText(isChecked ? "已开启 · 运行后回来上传" : "把当前日志发给客服");
            }
        });

        findViewById(R.id.RowUploadLog).setOnClickListener(v -> uploadDebugLog());
        findViewById(R.id.RowModManager).setOnClickListener(v ->
                startActivity(new android.content.Intent(this, ModManagerActivity.class)));

        loadValues();
    }

    /**
     * 上传 DEBUG 日志：结果写在这一行的副标题上，不弹 Toast 打断操作。
     *
     * 加 uploadingLog 挡连点：一次上传要读整份日志 + gzip + 走网络，约 0.4 秒，
     * 这期间副标题虽然变成「正在上传…」，但按钮本身还能点，实测会被连点 7 次。
     */
    private boolean uploadingLog;

    private void uploadDebugLog() {
        if (uploadingLog) return;
        uploadingLog = true;

        final TextView state = findViewById(R.id.TVUploadLogState);
        if (state != null) state.setText("正在上传…");
        com.winlator.debug.LogUploader.uploadAsync(this, out -> {
            uploadingLog = false;
            if (isFinishing()) return;
            TextView s = findViewById(R.id.TVUploadLogState);
            if (s == null) return;
            if (out.ok) {
                s.setText("已上传 #" + out.id + " · " + out.lines + " 行");
            }
            else {
                s.setText(out.message);
            }
        });
    }

    /** 校验完整性：本地比对关键文件 sha256，坏了/丢了才提示修复 */
    private void checkIntegrityNow() {
        android.widget.TextView state = findViewById(R.id.TVIntegrityState);
        if (state != null) state.setText("检查中…");
        com.winlator.license.Integrity.check(this, (r, err) -> {
            if (state != null) state.setText("›");
            if (err != null) {
                android.widget.Toast.makeText(this, "检查失败：" + err,
                        android.widget.Toast.LENGTH_LONG).show();
                return;
            }
            if (r.intact() && r.total > 0) {
                new android.app.AlertDialog.Builder(this)
                        .setTitle("文件完好")
                        .setMessage("已检查 " + r.total + " 个关键文件，全部正常。")
                        .setPositiveButton("知道了", null)
                        .show();
                return;
            }
            StringBuilder sb = new StringBuilder();
            sb.append("共 ").append(r.total).append(" 个关键文件，未被替换 ").append(r.ok).append(" 个");
            if (!r.absent.isEmpty()) sb.append("\n未安装 ").append(r.absent.size()).append(" 个（不算篡改）");
            if (!r.damaged.isEmpty()) sb.append("\n被替换 ").append(r.damaged.size()).append(" 个");
            if (!r.note.isEmpty()) sb.append("\n\n").append(r.note);
            int show = Math.min(6, r.damaged.size());
            if (show > 0) {
                sb.append("\n\n");
                java.util.List<String> bad = new java.util.ArrayList<>(r.damaged);
                for (int i = 0; i < show; i++) sb.append("· ").append(bad.get(i)).append("\n");
                if (bad.size() > show) sb.append("…还有 ").append(bad.size() - show).append(" 个");
            }
            new android.app.AlertDialog.Builder(this)
                    .setTitle("发现异常")
                    .setMessage(sb.toString())
                    .setPositiveButton("修复", (d, w) -> repairIntegrity(r))
                    .setNegativeButton("取消", null)
                    .show();
        });
    }

    private void repairIntegrity(com.winlator.license.Integrity.Result r) {
        android.widget.Toast.makeText(this, "正在修复…", android.widget.Toast.LENGTH_SHORT).show();
        com.winlator.license.Integrity.repair(this, r, () -> {
            android.widget.Toast.makeText(this, "修复完成", android.widget.Toast.LENGTH_SHORT).show();
            checkIntegrityNow();
        });
    }

    /** 手动检查更新：查到新版就弹窗，由用户点「立即更新」 */
    private void checkUpdateNow() {
        android.widget.TextView state = findViewById(R.id.TVUpdateState);
        if (state != null) state.setText("检查中…");
        com.winlator.license.AppUpdater.check(this, (payload, force, error) -> {
            if (state != null) state.setText("›");
            if (error != null) {
                android.widget.Toast.makeText(this, "检查失败：" + error,
                        android.widget.Toast.LENGTH_LONG).show();
                return;
            }
            if (payload == null) {
                android.widget.Toast.makeText(this, "已是最新版本", android.widget.Toast.LENGTH_SHORT).show();
                return;
            }
            com.winlator.license.AppUpdater.prompt(this, payload);
        });
    }

    private void setupFpsChips() {
        chipFps30.setOnClickListener(v -> selectFps(30));
        chipFps60.setOnClickListener(v -> selectFps(60));
        chipFps90.setOnClickListener(v -> selectFps(90));
        chipFps120.setOnClickListener(v -> selectFps(120));
    }

    private void selectFps(int fps) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt(KEY_MAX_FPS, fps).apply();
        updateFpsChipsUi(fps);
        applyToContainer();
    }

    private void updateFpsChipsUi(int fps) {
        resetChip(chipFps30, "30 FPS\n省电");
        resetChip(chipFps60, "60 FPS\n推荐");
        resetChip(chipFps90, "90 FPS\n流畅");
        resetChip(chipFps120, "120 FPS\n极限");

        if (fps == 30) {
            highlightChip(chipFps30, "30 FPS\n省电");
            if (tvFpsNotice != null) tvFpsNotice.setText("当前设置：30 FPS · 极致省电，适合续航优先与中低端芯片");
        } else if (fps == 90) {
            highlightChip(chipFps90, "90 FPS\n流畅");
            if (tvFpsNotice != null) tvFpsNotice.setText("当前设置：90 FPS · 高刷流畅，适合 90Hz+ 屏幕设备");
        } else if (fps == 120) {
            highlightChip(chipFps120, "120 FPS\n极限");
            if (tvFpsNotice != null) tvFpsNotice.setText("当前设置：120 FPS · 旗舰电竞级极致渲染，发热功耗增加");
        } else {
            highlightChip(chipFps60, "60 FPS\n推荐");
            if (tvFpsNotice != null) tvFpsNotice.setText("当前设置：60 FPS · 黄金标准帧率，流畅度与发热最佳平衡");
        }
    }

    private void resetChip(TextView chip, String text) {
        chip.setBackground(null);
        chip.setTextColor(0xFF4B5563);
        chip.setText(text);
    }

    private void highlightChip(TextView chip, String text) {
        chip.setBackgroundResource(R.drawable.cloud_segment_item);
        chip.setTextColor(0xFF2563EB);
        chip.setText(text);
    }

    private void setupQualityCards() {
        cardQualitySmooth.setOnClickListener(v -> selectQuality(0));
        cardQualityBalanced.setOnClickListener(v -> selectQuality(1));
        cardQualityHigh.setOnClickListener(v -> selectQuality(2));
        cardQualityUltra.setOnClickListener(v -> selectQuality(6));
    }

    private void selectQuality(int qualityIndex) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putInt(KEY_QUALITY, qualityIndex)
                .putInt(KEY_RESOLUTION, qualityIndex)
                .apply();
        updateQualityCardsUi(qualityIndex);
        tvResolution.setText(labelForTier(this, qualityIndex));
        applyToContainer();
    }

    private void updateQualityCardsUi(int qualityIndex) {
        cardQualitySmooth.setBackgroundResource(R.drawable.cloud_card_bg);
        cardQualityBalanced.setBackgroundResource(R.drawable.cloud_card_bg);
        cardQualityHigh.setBackgroundResource(R.drawable.cloud_card_bg);
        cardQualityUltra.setBackgroundResource(R.drawable.cloud_card_bg);

        if (qualityIndex == 0) cardQualitySmooth.setBackgroundResource(R.drawable.cloud_card_selected_bg);
        else if (qualityIndex == 2) cardQualityHigh.setBackgroundResource(R.drawable.cloud_card_selected_bg);
        else if (qualityIndex >= 3) cardQualityUltra.setBackgroundResource(R.drawable.cloud_card_selected_bg);
        else cardQualityBalanced.setBackgroundResource(R.drawable.cloud_card_selected_bg);
    }

    private void resetDefaults() {
        selectFps(60);
        selectQuality(1);
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putInt(KEY_PRESET, 2)
                .putBoolean(KEY_FPS, true)
                .putBoolean(KEY_DEBUG_HUD, false)
                .putInt(KEY_UI_SCALE, 0)
                .apply();
        loadValues();
        updateUiScaleLabel();
        Toast.makeText(this, "已恢复推荐预设 (60 FPS / 720P 均衡模式)", Toast.LENGTH_SHORT).show();
    }

    private void loadValues() {
        int ri = getSharedPreferences(PREFS, MODE_PRIVATE).getInt(KEY_RESOLUTION, 1);
        int pi = getSharedPreferences(PREFS, MODE_PRIVATE).getInt(KEY_PRESET, 2);
        boolean fps = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_FPS, true);
        int maxFps = getSharedPreferences(PREFS, MODE_PRIVATE).getInt(KEY_MAX_FPS, 60);
        int quality = getSharedPreferences(PREFS, MODE_PRIVATE).getInt(KEY_QUALITY, ri);

        tvResolution.setText(labelForTier(this, Math.max(0, Math.min(TIER_SIZES.length - 1, ri))));
        tvPreset.setText(PRESET_LABELS[Math.max(0, Math.min(2, pi))]);
        swFps.setChecked(fps);

        updateFpsChipsUi(maxFps);
        updateQualityCardsUi(quality);
    }

    private void pickResolution() {
        new android.app.AlertDialog.Builder(this)
                .setTitle("选择屏幕分辨率")
                .setSingleChoiceItems(RESOLUTION_LABELS,
                        getSharedPreferences(PREFS, MODE_PRIVATE).getInt(KEY_RESOLUTION, 1),
                        (dialog, which) -> {
                            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt(KEY_RESOLUTION, which).apply();
                            tvResolution.setText(labelForTier(this, which));
                            updateQualityCardsUi(which);
                            applyToContainer();
                            dialog.dismiss();
                        })
                .show();
    }

    // ─────────────────────────────────────────────────────────────────────
    // 游戏内界面大小（纯 DPI，不动分辨率）
    //
    // 玩家反馈「文字 UI 太小」。Prison Architect 的 exe 自带 manifest
    // dpiAware>true，并导入 GetDeviceCaps / GetDpiForMonitor —— 它是 DPI-aware 的，
    // 会按系统 DPI 自己放大界面元素，而不是让系统位图拉伸。
    //
    // 所以正确做法是只调 DPI，渲染分辨率保持不动。
    // 早先的版本把「界面变大」实现成「把分辨率降到 720P/480P」，那是拿画质换字号，
    // 已经撤掉：分辨率归分辨率，界面大小归 DPI，两件事分开。
    // ─────────────────────────────────────────────────────────────────────

    /** LogPixels 取值：96=100%，120=125%，144=150%，168=175%，192=200% */
    private static final int[] UI_SCALE_DPI = {96, 120, 144, 168, 192};
    private static final String[] UI_SCALE_LABELS = {
            "标准（100%）",
            "大（125%）",
            "很大（150%）",
            "特大（175%）",
            "最大（200%）",
    };
    private static final String KEY_UI_SCALE = "opt_ui_scale";

    /**
     * 渲染驱动覆盖。
     *
     * gladio 把桌面 GL 1.x 固定管线翻译成 GLES shader，纹理坐标会错位 ——
     * 原始 RTS 画面的表现就是墙面贴图全错、铺满拉伸的字样。二进制里只有
     * GLADIO_NO_ERROR 一个开关，没有能纠正纹理的选项，所以只能换驱动对比。
     *
     * 华为 Kirin 上 zink 要 Vortek 的 ICD（那是 Adreno 专用）多半起不来，
     * 但 Mirage/新麒麟上未必，留给用户自己试。选自动就按机型走默认。
     */
    private static final String KEY_GFX_DRIVER = "pa_gfx_override";

    private static final String[] GFX_LABELS = {
            "自动（按机型选）",
            "Gladio · OpenGL ES（能开但贴图可能错）",
            "Zink · Vulkan 转译（贴图正确，可能起不来）",
            "VirGL · 虚拟 GL（备选）",
    };

    private static final String[] GFX_VALUES = {
            "",
            "vortek,gladio",
            "vortek,zink",
            "vortek,virgl",
    };

    private void updateGfxDriverLabel() {
        String cur = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_GFX_DRIVER, "");
        if (cur == null) cur = "";
        int idx = 0;
        for (int i = 0; i < GFX_VALUES.length; i++) {
            if (GFX_VALUES[i].equalsIgnoreCase(cur)) { idx = i; break; }
        }
        TextView tv = findViewById(R.id.TVGfxDriver);
        if (tv != null) tv.setText(GFX_LABELS[idx]);
    }

    private void pickGfxDriver() {
        String cur = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_GFX_DRIVER, "");
        if (cur == null) cur = "";
        int idx = 0;
        for (int i = 0; i < GFX_VALUES.length; i++) {
            if (GFX_VALUES[i].equalsIgnoreCase(cur)) { idx = i; break; }
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("渲染驱动")
                .setSingleChoiceItems(GFX_LABELS, idx, (dialog, which) -> {
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                            .putString(KEY_GFX_DRIVER, GFX_VALUES[which]).apply();
                    updateGfxDriverLabel();
                    dialog.dismiss();
                    String msg = which == 0 ? "已恢复自动选择，下次进游戏生效"
                            : "已设为 " + GFX_LABELS[which].split(" · ")[0] + "，下次进游戏生效";
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void updateUiScaleLabel() {
        int idx = Math.max(0, Math.min(UI_SCALE_LABELS.length - 1,
                getSharedPreferences(PREFS, MODE_PRIVATE).getInt(KEY_UI_SCALE, 0)));
        TextView tv = findViewById(R.id.TVUiScale);
        if (tv != null) tv.setText(UI_SCALE_LABELS[idx]);
    }

    private void pickUiScale() {
        int cur = Math.max(0, Math.min(UI_SCALE_LABELS.length - 1,
                getSharedPreferences(PREFS, MODE_PRIVATE).getInt(KEY_UI_SCALE, 0)));
        // 只放选项，不塞说明文字：setMessage 会和 setSingleChoiceItems 抢内容区，
        // 列表被挤到看不见，点开等于只有一段提示。
        new android.app.AlertDialog.Builder(this)
                .setTitle("游戏内界面大小")
                .setSingleChoiceItems(UI_SCALE_LABELS, cur, (dialog, which) -> {
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt(KEY_UI_SCALE, which).apply();
                    updateUiScaleLabel();
                    applyToContainer();
                    dialog.dismiss();
                })
                .show();
    }

    /** 把 LogPixels 写进 prefix 的 user.reg；具体实现见 GameProvisioner.applyUiScaleDpi */
    private void applyUiScaleDpiNow() {
        GameProvisioner.applyUiScaleDpi(this);
    }

    // ─────────────────────────────────────────────────────────────────────
    // 虚拟按键布局：手动重置 + 状态显示
    //
    // assets 里的布局是靠版本号推送到 files/profiles/controls-1.icp 的，而
    // FileUtils.copy 内部 catch(IOException) 是空的 —— 复制失败没有任何提示，
    // 从外面完全看不出到底写没写进去。这里给一个手动入口，
    // 点一下立刻复制，并用 Toast 报出实际字节数，能当场确认结果。
    // ─────────────────────────────────────────────────────────────────────

    private java.io.File builtinLayoutFile() {
        return new java.io.File(com.winlator.inputcontrols.InputControlsManager.getProfilesDir(this),
                "controls-1.icp");
    }

    private void updateResetInputLabel() {
        TextView tv = findViewById(R.id.TVResetInput);
        if (tv == null) return;
        java.io.File f = builtinLayoutFile();
        String ver;
        try {
            ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        }
        catch (Throwable t) {
            ver = "未知版本";
        }
        if (!f.isFile()) {
            tv.setText(ver + " · 布局文件不存在，点一下写入");
            return;
        }
        boolean hasMouseButtons = false;
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(new java.io.FileInputStream(f)))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            hasMouseButtons = sb.indexOf("MOUSE_LEFT_BUTTON") >= 0;
        }
        catch (Throwable ignored) { }

        // 游戏内实际加载到多少个按键（由 ControlsProfile.loadElements 落盘）。
        // 「文件是新的」和「游戏内真拿到了新的」是两件事，这行用来区分。
        String loaded = "";
        java.io.File diag = new java.io.File(getFilesDir(), "last-layout-load.txt");
        if (diag.isFile()) {
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(diag)))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.startsWith("elements=")) {
                        loaded = " · 上次进游戏加载 " + line.substring("elements=".length()) + " 键";
                    }
                }
            }
            catch (Throwable ignored) { }
        }

        tv.setText(ver + " · " + f.length() + " 字节 · "
                + (hasMouseButtons ? "已含独立左右键" : "仍是旧版布局") + loaded);
    }

    private void resetInputLayout() {
        try {
            java.io.File target = builtinLayoutFile();
            long before = target.isFile() ? target.length() : -1;
            com.winlator.core.FileUtils.copy(this,
                    "inputcontrols/profiles/controls-1.icp", target);
            long after = target.isFile() ? target.length() : -1;
            updateResetInputLabel();

            String msg;
            if (after <= 0) msg = "写入失败，目标文件不存在";
            else if (after == before) msg = "已写入 " + after + " 字节（内容没有变化）";
            else msg = "已重置为 " + after + " 字节";

            android.widget.Toast.makeText(this, msg + "，重新进游戏生效",
                    android.widget.Toast.LENGTH_LONG).show();
            android.util.Log.e("PAInput", "手动重置布局: " + msg + " -> " + target.getAbsolutePath());
        }
        catch (Throwable t) {
            android.widget.Toast.makeText(this, "重置失败: " + t,
                    android.widget.Toast.LENGTH_LONG).show();
            android.util.Log.e("PAInput", "手动重置布局失败: " + t);
        }
    }

    private void pickPreset() {
        new android.app.AlertDialog.Builder(this)
                .setTitle("调度策略与模式")
                .setSingleChoiceItems(PRESET_LABELS,
                        getSharedPreferences(PREFS, MODE_PRIVATE).getInt(KEY_PRESET, 2),
                        (dialog, which) -> {
                            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt(KEY_PRESET, which).apply();
                            tvPreset.setText(PRESET_LABELS[which]);
                            applyToContainer();
                            dialog.dismiss();
                        })
                .show();
    }

    /** 把选择写进容器配置与环境变量，下次启动生效 */
    private void applyToContainer() {
        Container container = GameProvisioner.getContainer(this);
        if (container == null) return;

        int ri = getSharedPreferences(PREFS, MODE_PRIVATE).getInt(KEY_RESOLUTION, 1);
        int pi = getSharedPreferences(PREFS, MODE_PRIVATE).getInt(KEY_PRESET, 2);
        boolean fps = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_FPS, true);
        int maxFps = getSharedPreferences(PREFS, MODE_PRIVATE).getInt(KEY_MAX_FPS, 60);

        container.setScreenSize(resolveSize(this, Math.max(0, Math.min(TIER_SIZES.length - 1, ri))));
        container.setBox64Preset(PRESETS[Math.max(0, Math.min(2, pi))]);
        container.setHUDMode((byte) (fps ? 1 : 0));

        // 帧率限制注入到 DXVK 环境变量。
        //
        // 这里必须先折叠空白再处理：旧版本用 replaceAll("DXVK_FRAME_RATE=\\d+", "")
        // 只删值不删两侧空格，一旦 DXVK_FRAME_RATE 不在串尾（比如用户后来又加了
        // 别的变量），就会留下中间双空格。EnvVars 解析双空格会切出空片段，
        // 旧版解析器对它 substring(0, -1) 直接抛异常 —— 启动链断在
        // setupXEnvironment，表现是进游戏黑屏、guest 从未启动。
        //
        // SDL_AUDIODRIVER=dummy 不能加：它会让 SDL 走丢弃型驱动，
        // 音频链路（android_aserver → ALSAServer → AudioTrack）完全不被调用。
        String envVars = container.getEnvVars();
        if (envVars == null) envVars = "";
        envVars = envVars.replaceAll("\\s+", " ").trim();
        envVars = envVars.replaceAll("\\s*DXVK_FRAME_RATE=\\d+\\s*", " ").trim();
        if (maxFps > 0) {
            envVars = (envVars.isEmpty() ? "" : envVars + " ") + "DXVK_FRAME_RATE=" + maxFps;
        }
        // 替换成单个空格后可能又拼出双空格，最后统一收一次
        envVars = envVars.replaceAll("\\s+", " ").trim();
        container.setEnvVars(envVars);

        // 游戏内界面大小：LogPixels 写进 prefix 的 user.reg，
        // 下次启动 wine 会把它作为系统 DPI 交给游戏。分辨率不动。
        applyUiScaleDpiNow();

        container.saveData();
    }

    private void openInputControls() {
        int profileId = 0;
        try {
            com.winlator.inputcontrols.InputControlsManager manager =
                    new com.winlator.inputcontrols.InputControlsManager(this);
            java.util.ArrayList<com.winlator.inputcontrols.ControlsProfile> profiles =
                    manager.getProfiles(true);
            if (profiles != null && !profiles.isEmpty()) profileId = profiles.get(0).id;
        } catch (Exception ignored) { }

        android.content.Intent intent =
                new android.content.Intent(this, com.winlator.MainActivity.class);
        intent.putExtra("edit_input_controls", true);
        intent.putExtra("selected_profile_id", profileId);
        startActivity(intent);
    }

    private void repair() {
        new android.app.AlertDialog.Builder(this)
                .setTitle("修复运行环境")
                .setMessage("将重新验证运行容器环境，游戏进度与存档均会完好保留。是否继续？")
                .setPositiveButton("开始修复", (d, w) -> {
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                            .putBoolean(GameProvisioner.KEY_PROVISIONED, false).apply();
                    Toast.makeText(this, "环境已重置，返回主页将自动执行自检与部署", Toast.LENGTH_LONG).show();
                    finish();
                })
                .setNegativeButton("取消", null)
                .show();
    }
}
