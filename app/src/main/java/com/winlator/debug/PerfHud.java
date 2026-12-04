package com.winlator.debug;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.winlator.widget.FrameRating;

import java.util.Locale;

/**
 * 屏幕调试 HUD（调试模式开启后显示）。
 *
 * 内容：
 *   - 帧率：瞬时 / 10 秒窗口平均 / 最低 / 最高 / 卡顿次数
 *   - 每核占用百分比与当前频率
 *   - 内存：系统已用 / 可用、本应用 PSS、游戏进程 RSS
 *   - 游戏进程 CPU 与最吃 CPU 的三个线程
 *   - GPU 型号（占用率在无 root 时被 SELinux 挡住，如实显示 n/a）
 *
 * 数据来自 PerfSampler（每 2 秒）和 FrameRating（每 500ms），本类只负责画。
 * 不可点击、不抢触摸事件，避免影响游戏操作。
 */
public class PerfHud extends FrameLayout implements Runnable {

    private static final int REFRESH_MS = 500;

    private final TextView text;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean running = false;

    public PerfHud(Context context) {
        super(context);

        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(0xCC000000);
        int pad = dp(10);
        box.setPadding(pad, dp(7), pad, dp(7));

        text = new TextView(context);
        text.setTextColor(Color.WHITE);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        text.setTypeface(Typeface.MONOSPACE);
        text.setLineSpacing(dp(2), 1f);
        text.setIncludeFontPadding(false);
        box.addView(text);

        LayoutParams lp = new LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.topMargin = dp(6);
        addView(box, lp);

        setClickable(false);
        setFocusable(false);
        setWillNotDraw(true);
    }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    public void start() {
        if (running) return;
        running = true;
        PerfSampler.ensureRunning(getContext());
        handler.post(this);
    }

    public void stop() {
        running = false;
        handler.removeCallbacks(this);
    }

    @Override
    public void run() {
        if (!running) return;
        text.setText(buildText());
        handler.postDelayed(this, REFRESH_MS);
    }

    private String buildText() {
        StringBuilder sb = new StringBuilder();

        // ---- 帧率 ----
        float instant = FrameRating.statInstant;
        boolean stale = System.currentTimeMillis() - FrameRating.latestAvgTime > 2000;
        if (stale) {
            sb.append("FPS    --  (没有出帧)\n");
        }
        else {
            sb.append(String.format(Locale.US,
                    "FPS    %.1f   平均 %.1f   最低 %.1f   最高 %.1f   卡顿 %d/20\n",
                    instant, FrameRating.statAvg, FrameRating.statMin,
                    FrameRating.statMax, FrameRating.statJank));
        }

        // ---- 每核 CPU ----
        sb.append(String.format(Locale.US, "CPU    %s %%\n", PerfSampler.hudCores));
        sb.append(String.format(Locale.US, "频率   %s MHz\n", PerfSampler.hudFreq));

        // ---- 内存 ----
        sb.append(String.format(Locale.US,
                "内存   已用 %s / 可用 %s   本应用 %s\n",
                fmt(PerfSampler.hudMemUsedMb), fmt(PerfSampler.hudMemFreeMb),
                fmt(PerfSampler.hudAppPssMb)));

        // ---- 游戏进程 ----
        if (PerfSampler.hudGamePid > 0) {
            sb.append(String.format(Locale.US,
                    "游戏   CPU %.0f%%   RSS %s   pid %d\n",
                    PerfSampler.hudGameCpu, fmt(PerfSampler.hudGameRssMb),
                    PerfSampler.hudGamePid));
            sb.append(String.format(Locale.US, "线程   %s\n",
                    PerfSampler.hudThreads.replace("|", "  ")));
        }
        else {
            sb.append("游戏   未运行\n");
        }

        // ---- GPU ----
        sb.append(String.format(Locale.US, "GPU    %s   占用 %s\n",
                PerfSampler.hudGpuModel,
                "na".equals(PerfSampler.hudGpuBusy) ? "n/a (需 root)" : PerfSampler.hudGpuBusy));

        long age = System.currentTimeMillis() - PerfSampler.hudUpdatedAt;
        if (PerfSampler.hudUpdatedAt > 0 && age > 6000) {
            sb.append("警告   采样已停 ").append(age / 1000).append(" 秒\n");
        }
        return sb.toString();
    }

    private String fmt(long mb) {
        if (mb < 0) return "--";
        if (mb >= 1024) return String.format(Locale.US, "%.1fG", mb / 1024f);
        return mb + "M";
    }
}