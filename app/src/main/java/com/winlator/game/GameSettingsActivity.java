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

    /** 档位对应的虚拟屏幕尺寸（标准分辨率）。 */
    public static String resolveSize(android.content.Context ctx, int tierIndex) {
        int i = Math.max(0, Math.min(TIER_SIZES.length - 1, tierIndex));
        return TIER_SIZES[i];
    }

    /** 档位对应的显示文案（含实际像素）。 */
    public static String labelForTier(android.content.Context ctx, int tierIndex) {
        int i = Math.max(0, Math.min(RESOLUTION_LABELS.length - 1, tierIndex));
        return RESOLUTION_LABELS[i] + " · " + resolveSize(ctx, i);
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
        swFps = findViewById(R.id.SWFps);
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

    /** 上传 DEBUG 日志：结果写在这一行的副标题上，不弹 Toast 打断操作。 */
    private void uploadDebugLog() {
        final TextView state = findViewById(R.id.TVUploadLogState);
        if (state != null) state.setText("正在上传…");
        com.winlator.debug.LogUploader.uploadAsync(this, out -> {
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
        tvResolution.setText(RESOLUTION_LABELS[qualityIndex]);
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
                .apply();
        loadValues();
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

        // 帧率限制注入到 DXVK 环境变量
        String envVars = container.getEnvVars();
        if (envVars == null) envVars = "";
        // 顺手清掉静音驱动：设置页保存时不该把这个坑再写回容器
        envVars = envVars.replaceAll("\\s*SDL_AUDIODRIVER=dummy\\s*", " ").trim();
        envVars = envVars.replaceAll("DXVK_FRAME_RATE=\\d+", "").trim();
        if (maxFps > 0) {
            envVars = (envVars.isEmpty() ? "" : envVars + " ") + "DXVK_FRAME_RATE=" + maxFps;
        }
        container.setEnvVars(envVars);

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
