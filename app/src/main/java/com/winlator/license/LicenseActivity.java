package com.winlator.license;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import com.winlator.R;

/**
 * 授权界面：登录 → 输入卡密 → 放行。
 *
 * 三种形态共用一屏，按状态显示对应面板，避免用户在不同页面之间来回跳。
 * 所有网络调用都扔到单线程池，主线程只做 UI。
 */
public class LicenseActivity extends Activity {
    /** 结果码：授权通过，调用方可以继续启动游戏 */
    public static final int RESULT_LICENSED = 1;
    /** 结果码：只用登录这一步完成了（登录成功，但还没验卡密） */
    public static final int RESULT_LOGGED_IN = 2;

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private LicenseStore store;
    private LicenseApi api;

    private TextView tvStateLine, tvDeviceId, tvAccountLine, tvLicenseLine, tvLicenseDetail, tvError, tvServer, tvLogout;
    private EditText etUsername, etPassword, etKey;
    private Button btPrimary;
    private ProgressBar pbBusy;
    private View panelLogin, panelKey, panelStatus;

    private LicenseGuard.State state = LicenseGuard.State.NEED_LOGIN;
    private boolean busy = false;
    /** 只做登录：登录成功就返回，卡密由调用方弹窗验证 */
    private boolean loginOnly = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = new LicenseStore(this);
        api = new LicenseApi(store);

        // 浅色沉浸式状态栏与深色文字
        getWindow().setStatusBarColor(0xFFFFFFFF);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            getWindow().getDecorView().setSystemUiVisibility(
                    android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }

        setContentView(R.layout.activity_license);
        loginOnly = getIntent().getBooleanExtra("login_only", false);
        bindViews();
        tvServer.setText(store.baseUrl());
        tvDeviceId.setText("ID " + shortId(DeviceId.get(this)));

        panelLogin.setVisibility(View.GONE);
        panelKey.setVisibility(View.GONE);
        panelStatus.setVisibility(View.GONE);

        refresh();
    }

    @Override
    protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }

    private void bindViews() {
        View tvBack = findViewById(R.id.TVBack);
        if (tvBack != null) tvBack.setOnClickListener(v -> finish());

        View btnPaste = findViewById(R.id.BtnPasteKey);
        if (btnPaste != null) {
            btnPaste.setOnClickListener(v -> {
                android.content.ClipboardManager cb = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cb != null && cb.hasPrimaryClip() && cb.getPrimaryClip().getItemCount() > 0) {
                    CharSequence text = cb.getPrimaryClip().getItemAt(0).getText();
                    if (text != null) etKey.setText(text.toString());
                }
            });
        }

        tvStateLine = findViewById(R.id.TVStateLine);
        tvDeviceId = findViewById(R.id.TVDeviceId);
        tvAccountLine = findViewById(R.id.TVAccountLine);
        tvLicenseLine = findViewById(R.id.TVLicenseLine);
        tvLicenseDetail = findViewById(R.id.TVLicenseDetail);
        tvError = findViewById(R.id.TVError);
        tvServer = findViewById(R.id.TVServer);
        tvLogout = findViewById(R.id.TVLogout);
        etUsername = findViewById(R.id.ETUsername);
        etPassword = findViewById(R.id.ETPassword);
        etKey = findViewById(R.id.ETKey);
        btPrimary = findViewById(R.id.BTPrimary);
        pbBusy = findViewById(R.id.PBBusy);
        panelLogin = findViewById(R.id.PanelLogin);
        panelKey = findViewById(R.id.PanelKey);
        panelStatus = findViewById(R.id.PanelStatus);

        btPrimary.setOnClickListener(v -> onPrimary());
        // 长按底部地址栏 = 开发者入口：改服务端地址、开关强制拦截
        tvServer.setOnLongClickListener(v -> { showDevDialog(); return true; });
        tvLogout.setOnClickListener(v -> {
            store.clearToken();
            store.clearLicense();
            refresh();
        });
        // 卡密自动按 5 组 4 位格式化，减少输错
        etKey.addTextChangedListener(new TextWatcher() {
            private boolean editing = false;
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                if (editing) return;
                String raw = s.toString().toUpperCase(Locale.US).replaceAll("[^A-Z0-9]", "");
                if (raw.length() > 20) raw = raw.substring(0, 20);
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < raw.length(); i++) {
                    if (i > 0 && i % 4 == 0) sb.append('-');
                    sb.append(raw.charAt(i));
                }
                String out = sb.toString();
                if (!out.equals(s.toString())) {
                    editing = true;
                    s.replace(0, s.length(), out);
                    editing = false;
                }
                etKey.setSelection(out.length());
            }
        });
    }

    private static String shortId(String id) {
        return id == null ? "-" : (id.length() > 8 ? id.substring(0, 8) : id);
    }

    /**
     * 从启动流程进来时（auto_continue），已授权就直接放行，不打断玩家：
     * 界面只闪一下"正在检查授权"，然后自动进游戏。
     * 从设置里手动进来时不自动跳走，否则看不到状态。
     */
    private void autoContinueIfAllowed(LicenseGuard.Result r) {
        if (!r.allowed()) return;
        if (!getIntent().getBooleanExtra("auto_continue", false)) return;
        ui.postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            setResult(RESULT_LICENSED);
            finish();
        }, 650);
    }

    // ==================== 状态 → 界面 ====================

    private void refresh() {
        if (busy) return;
        setBusy(true);
        tvStateLine.setText("正在检查授权…");
        io.execute(() -> {
            LicenseGuard.Result r = LicenseGuard.evaluate(this);
            ui.post(() -> render(r));
        });
    }

    private void render(LicenseGuard.Result r) {
        setBusy(false);
        state = r.state;
        if (loginOnly && (r.state == LicenseGuard.State.ALLOW
                || r.state == LicenseGuard.State.OFFLINE_ALLOW
                || r.state == LicenseGuard.State.NEED_ACTIVATE)) {
            // 只要求登录：已经能确定账号身份了，交回调用方去弹卡密框
            setResult(RESULT_LOGGED_IN);
            finish();
            return;
        }
        autoContinueIfAllowed(r);
        hideError();
        tvStateLine.setText(r.message == null ? "" : r.message);
        tvLogout.setVisibility(TextUtils.isEmpty(store.token()) ? View.GONE : View.VISIBLE);

        panelLogin.setVisibility(View.GONE);
        panelKey.setVisibility(View.GONE);
        panelStatus.setVisibility(View.GONE);
        btPrimary.setVisibility(View.VISIBLE);

        switch (r.state) {
            case NEED_LOGIN:
                panelLogin.setVisibility(View.VISIBLE);
                if (!TextUtils.isEmpty(store.username())) etUsername.setText(store.username());
                btPrimary.setText("登录");
                break;

            case NEED_ACTIVATE:
                panelKey.setVisibility(View.VISIBLE);
                tvAccountLine.setText("已登录：" + (store.username() == null ? "" : store.username()));
                if (!TextUtils.isEmpty(store.key())) etKey.setText(store.key());
                btPrimary.setText("激活卡密");
                break;

            case ALLOW:
            case OFFLINE_ALLOW: {
                panelStatus.setVisibility(View.VISIBLE);
                JSONObject lic = r.license;
                String plan = lic == null ? "" : lic.optString("plan", "");
                int remaining = lic == null ? 0 : lic.optInt("remaining_days", 0);
                String expires = lic == null ? "" : lic.optString("expires_at", "");
                tvLicenseLine.setText(r.state == LicenseGuard.State.OFFLINE_ALLOW
                        ? "离线模式 · 已授权"
                        : "已授权 · " + (plan.isEmpty() ? "标准版" : plan));
                String detail = "剩余 " + remaining + " 天";
                if (!expires.isEmpty()) detail += "  ·  到期 " + expires.substring(0, Math.min(10, expires.length()));
                detail += "\n设备 " + shortId(DeviceId.get(this)) + "  ·  " + store.username();
                tvLicenseDetail.setText(detail);
                btPrimary.setText("开始游戏");
                break;
            }

            case DENIED:
            default:
                tvStateLine.setText(r.message == null ? "" : r.message);
                // 过期/封停/换卡这类问题，允许直接换一张卡密重新激活
                if (!TextUtils.isEmpty(store.token())) {
                    panelKey.setVisibility(View.VISIBLE);
                    tvAccountLine.setText("可以换一张卡密重新激活");
                    btPrimary.setText("激活这张卡密");
                } else {
                    btPrimary.setText("重新检查");
                }
                break;
        }
    }

    // ==================== 操作 ====================

    private void onPrimary() {
        if (busy) return;
        switch (state) {
            case NEED_LOGIN:    doLogin(); break;
            case NEED_ACTIVATE: doActivate(); break;
            case ALLOW:
            case OFFLINE_ALLOW:
                setResult(RESULT_LICENSED);
                finish();
                break;
            default:
                // 拒绝状态：卡密框有内容就尝试重新激活，否则重新检查
                if (etKey.getVisibility() == View.VISIBLE
                        && !TextUtils.isEmpty(etKey.getText().toString().trim())) {
                    doActivate();
                } else {
                    refresh();
                }
                break;
        }
    }

    private void doLogin() {
        String u = etUsername.getText().toString().trim();
        String p = etPassword.getText().toString();
        if (u.isEmpty() || p.isEmpty()) { showError("用户名和密码都要填"); return; }
        setBusy(true);
        hideError();
        tvStateLine.setText("正在登录…");
        io.execute(() -> {
            LicenseApi.Outcome out = api.login(u, p, DeviceId.get(this), DeviceId.describe(this));
            ui.post(() -> {
                setBusy(false);
                etPassword.setText("");   // 密码用完即弃，绝不落到存储里
                if (out.ok) {
                    long exp = System.currentTimeMillis() + LicenseContract.TOKEN_TTL_MS;
                    String e = out.json == null ? null : out.json.optString("expires_at", "");
                    if (e != null && !e.isEmpty()) {
                        try {
                            // 服务端给的是 ISO 8601 UTC（2026-12-23T04:48:35.067Z）
                            exp = java.time.Instant.parse(e).toEpochMilli();
                        } catch (Exception ignored) { }
                    }
                    store.saveToken(out.json == null ? "" : out.json.optString("token", ""), exp);
                    store.saveUsername(u);
                    refresh();
                } else {
                    showError(out.userMessage());
                    tvStateLine.setText("登录失败");
                }
            });
        });
    }

    private void doActivate() {
        String key = etKey.getText().toString().trim();
        if (key.replaceAll("[^A-Za-z0-9]", "").length() < 16) {
            showError("卡密看起来不完整，检查一下");
            return;
        }
        setBusy(true);
        hideError();
        tvStateLine.setText("正在激活…");
        io.execute(() -> {
            LicenseApi.Outcome out = api.activate(store.token(), key, DeviceId.get(this), DeviceId.describe(this));
            ui.post(() -> {
                setBusy(false);
                if (out.ok && "valid".equals(out.result)) {
                    JSONObject lic = out.json == null ? null : out.json.optJSONObject("license");
                    store.saveLicense(key, lic == null ? "{}" : lic.toString());
                    store.markOk();
                    refresh();
                } else {
                    showError(out.userMessage());
                    tvStateLine.setText("激活失败");
                }
            });
        });
    }

    // ==================== 小工具 ====================

    private void setBusy(boolean on) {
        busy = on;
        pbBusy.setVisibility(on ? View.VISIBLE : View.GONE);
        btPrimary.setEnabled(!on);
        btPrimary.setAlpha(on ? 0.6f : 1f);
    }

    private void showError(String msg) {
        tvError.setText(msg);
        tvError.setVisibility(View.VISIBLE);
    }

    private void hideError() {
        tvError.setVisibility(View.GONE);
    }

    /**
     * 开发者选项。
     *
     * 之所以留在界面上而不是藏进代码：现在生产 API 被 WAF 挡着（468），
     * 强制拦截会让游戏直接打不开，所以默认关；服务端放行后在这里打开即可，
     * 不需要重新打包发版。
     */
    private void showDevDialog() {
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (getResources().getDisplayMetrics().density * 18);
        box.setPadding(pad, pad, pad, pad);

        TextView label = new TextView(this);
        label.setText("服务器地址（留空用默认 " + LicenseContract.BASE_URL + "）");
        label.setTextSize(12f);
        box.addView(label);

        EditText input = new EditText(this);
        input.setText(store.baseUrl());
        input.setSingleLine(true);
        input.setTextSize(13f);
        box.addView(input);

        android.widget.CheckBox cb = new android.widget.CheckBox(this);
        cb.setText("强制拦截（开启后没授权就进不了游戏）");
        cb.setChecked(store.enforced());
        cb.setTextSize(13f);
        box.addView(cb);

        TextView hint = new TextView(this);
        hint.setText("设备码：" + DeviceId.get(this));
        hint.setTextSize(10f);
        hint.setTextIsSelectable(true);
        box.addView(hint);

        new android.app.AlertDialog.Builder(this)
                .setTitle("授权调试")
                .setView(box)
                .setPositiveButton("保存", (d, w) -> {
                    store.setBaseUrl(input.getText().toString().trim());
                    store.setEnforced(cb.isChecked());
                    tvServer.setText(store.baseUrl());
                    refresh();
                })
                .setNegativeButton("取消", null)
                .show();
    }
}