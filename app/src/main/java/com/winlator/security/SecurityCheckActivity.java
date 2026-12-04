package com.winlator.security;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.winlator.R;

/**
 * 启动前的安全校验页。
 *
 * 通过 → 进主界面（有提示也照常进）；
 * 拦截 → 只有"代码/安装包被动过"才会走到这里。
 */
public class SecurityCheckActivity extends Activity {
    private LinearLayout llLog;
    private ScrollView svLog;
    private TextView tvStatus;
    private TextView tvTitle;
    private TextView btnExit;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private long startedAt;
    private int okCount;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_security_check);

        llLog = findViewById(R.id.LLLog);
        svLog = findViewById(R.id.SVLog);
        tvStatus = findViewById(R.id.TVSecurityStatus);
        tvTitle = findViewById(R.id.TVSecurityTitle);
        btnExit = findViewById(R.id.BtnSecurityExit);
        btnExit.setOnClickListener(v -> finishAffinity());

        startedAt = System.currentTimeMillis();
        line(0, "开始安全校验 · 离线+在线", "");
        line(0, "版本", versionName() + " · " + deviceSummary());

        SecurityGate.run(this, new SecurityGate.Listener() {
            @Override
            public void onStep(SecurityGate.Step step) {
                if (step.ok()) okCount++;
                line(step.level, step.name, step.detail);
            }

            @Override
            public void onFinish(boolean passed, java.util.List<String> fatal, java.util.List<String> warn) {
                long ms = System.currentTimeMillis() - startedAt;
                if (passed) {
                    tvTitle.setText(warn.isEmpty() ? "校验通过" : "校验通过（有提示）");
                    tvStatus.setText(okCount + " 项正常"
                            + (warn.isEmpty() ? "" : " · " + warn.size() + " 项提示")
                            + " · 耗时 " + ms + " ms");
                    line(0, "结论", warn.isEmpty()
                            ? "全部检查通过，进入 GPPT"
                            : "提示项不影响使用：" + String.join("、", warn));
                    long wait = Math.max(900, 2400 - ms);
                    ui.postDelayed(SecurityCheckActivity.this::goMain, wait);
                }
                else {
                    boolean licenseIssue = SecurityGate.isLicenseBlocked();
                    if (licenseIssue) {
                        // 卡密不合格**不拦软件入口**：用户要能进来才能登录/输卡密。
                        // 真正的拦截放在「开始游戏」那一刻（MainActivity.startGameNow）。
                        tvTitle.setText("需要处理卡密");
                        tvStatus.setText("卡密不可用，可先进入软件处理");
                        for (String f : fatal) line(2, "提示", f);
                        line(2, "结论", "可以进入软件，但开始游戏前需要有效卡密");
                        long wait = Math.max(900, 2400 - ms);
                        ui.postDelayed(SecurityCheckActivity.this::goMain, wait);
                        return;
                    }
                    tvTitle.setText("校验未通过");
                    tvStatus.setText("拦截原因 " + fatal.size() + " 项");
                    for (String f : fatal) line(2, "拦截", f);
                    line(2, "结论", "安装包或代码被修改，已阻止启动");
                    btnExit.setText("退出");
                    btnExit.setVisibility(TextView.VISIBLE);
                    findViewById(R.id.PBSecurity).setVisibility(TextView.GONE);
                }
            }
        });
    }

    private void goMain() {
        Intent it = new Intent(this, com.winlator.MainActivity.class);
        it.putExtra("security_passed", true);
        startActivity(it);
        finish();
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        }
        catch (Exception e) {
            return "unknown";
        }
    }

    private String deviceSummary() {
        return android.os.Build.MODEL + " / Android " + android.os.Build.VERSION.RELEASE;
    }

    /**
     * 打一条日志：标题行（时间戳 + 标记 + 名称）+ 细节行（缩进对齐）。
     * level: 0 正常(灰) / 1 提示(琥珀) / 2 拦截(红)
     */
    private void line(int level, String name, String detail) {
        int color = level == 2 ? 0xFFFF7A7A : level == 1 ? 0xFFE7C36B : 0xFFB9C4D2;
        String stamp = String.format("[%5.1fs] ", (System.currentTimeMillis() - startedAt) / 1000f);
        String mark = level == 2 ? "✗ " : level == 1 ? "! " : "✓ ";

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, 0, 0, dp(7));

        TextView head = new TextView(this);
        head.setText(stamp + mark + name);
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        head.setTypeface(Typeface.MONOSPACE);
        head.setTextColor(color);

        box.addView(head);

        if (!detail.isEmpty()) {
            TextView body = new TextView(this);
            body.setText(detail);
            body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            body.setTypeface(Typeface.MONOSPACE);
            body.setTextColor(level == 2 ? 0xFFFF9C9C : 0xFF8E9AA8);
            body.setLineSpacing(0f, 1.35f);
            body.setPadding(dp(58), dp(2), 0, 0);
            box.addView(body);
        }

        llLog.addView(box);
        svLog.post(() -> svLog.fullScroll(ScrollView.FOCUS_DOWN));
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }
}