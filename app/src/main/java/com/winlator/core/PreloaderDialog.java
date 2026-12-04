package com.winlator.core;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.winlator.R;

import java.util.ArrayList;
import java.util.List;

/**
 * 启动日志面板：替代原来的“转圈 + 一行字”弹窗。
 * 逐行追加、淡入、自动滚到底，带耗时计时器，整体是 GPPT 的深蓝 + 金色语言。
 */
public class PreloaderDialog {
    private static final int COLOR_INFO = 0xFFB6C2D0;
    private static final int COLOR_OK = 0xFF7FD1A0;
    private static final int COLOR_WARN = 0xFFE8C05A;
    private static final int COLOR_TIME = 0xFF5C6A7A;
    private static final int COLOR_PANIC = 0xFFE5484D;
    private static final int MAX_LINES = 200;

    /** 彩蛋触发概率。改这一个数就能调频率（0.01 = 1%）。 */
    private static final double EGG_CHANCE = 0.01d;

    /** 彩蛋：全屏刷一遍看起来很致命、实际上什么都不影响的假诊断输出。 */
    private static final String[] FAKE_PANIC = {
            "kernel: [  42.113] BUG: soft lockup - CPU#3 stuck for 22s! [box64-39bit:3141]",
            "ntdll: page fault at 0x7ff2a4c0003c (attempt 3/3, WRITE)",
            "wine: Unhandled exception 0xc0000005 at address 0x000000014002b7c4",
            "stack: PA64.exe+0x2b7c -> kernel32+0x8f31 -> ntdll+0x1c4a -> 0x0000",
            "DXVK_ERR: memory block 0x2de1f400 leaked 4096 bytes at shutdown",
            "[  43.002] CRITICAL: task hung for more than 120 seconds",
            "mmap: cannot allocate memory (ENOMEM) at 0x7f0000000000",
            "verify: Authenticode chain validation failed (0x800B0109)",
            "SIGSEGV: si_code=1 fault addr=0x00000014 in module ntdll",
            "[  44.518] watchdog: BUG: soft lockup - CPU#0 stuck for 23s!",
            "box64: dlsym(RTLD_NEXT, \"vkGetInstanceProcAddr\") returned NULL",
            "wineserver: server death detected, restarting pid 3141 (retry 2/3)",
            "[  45.907] page allocation failure: order:1, mode:0xcc0(GFP_KERNEL)",
            "heap corruption suspected at 0x2de1f3e0 (flags=0x05), aborting scan",
    };

    private final Activity activity;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<String[]> pending = new ArrayList<>();

    private Dialog dialog;
    private LinearLayout logLayout;
    private ScrollView scrollLog;
    private TextView tvElapsed;
    private TextView tvStatus;
    private TextView tvCursor;
    private long startedAt;
    private boolean cursorOn = true;
    /** 彩蛋每个面板只掷一次骰子 */
    private boolean eggRolled = false;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (dialog == null || !dialog.isShowing()) return;
            long ms = System.currentTimeMillis() - startedAt;
            if (tvElapsed != null) tvElapsed.setText(formatElapsed(ms));
            cursorOn = !cursorOn;
            if (tvCursor != null) tvCursor.setAlpha(cursorOn ? 1f : 0.15f);
            handler.postDelayed(this, 220);
        }
    };

    public PreloaderDialog(Activity activity) {
        this.activity = activity;
        // 从对象创建就开始计时：show() 之前缓冲的日志也能拿到真实相对时间
        this.startedAt = System.currentTimeMillis();
    }

    private static String formatElapsed(long ms) {
        long totalSec = ms / 1000;
        long min = totalSec / 60;
        long sec = totalSec % 60;
        long tenth = (ms % 1000) / 100;
        return String.format("%02d:%02d.%d", min, sec, tenth);
    }

    private void create() {
        if (dialog != null) return;
        dialog = new Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCancelable(false);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setContentView(R.layout.preloader_dialog);

        logLayout = dialog.findViewById(R.id.LLLog);
        scrollLog = dialog.findViewById(R.id.ScrollLog);
        tvElapsed = dialog.findViewById(R.id.TVElapsed);
        tvStatus = dialog.findViewById(R.id.TVStatus);
        tvCursor = dialog.findViewById(R.id.TVCursor);

        Window window = dialog.getWindow();
        if (window != null) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
            window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        }
    }

    /** 追加一条普通日志。 */
    public void log(String message) {
        append(message, COLOR_INFO);
    }

    /** 成功/就绪类日志。 */
    public void logOk(String message) {
        append(message, COLOR_OK);
    }

    /** 关键步骤（金色）。 */
    public void logStep(String message) {
        append(message, COLOR_WARN);
    }

    private void append(final String message, final int color) {
        activity.runOnUiThread(() -> {
            if (dialog == null) {
                pending.add(new String[]{message, String.valueOf(color)});
                return;
            }
            addLine(message, color);
        });
    }

    /**
     * 彩蛋：以 1% 的概率在检测面板上刷一段全红的假崩溃日志。
     *
     * 纯视觉效果 —— 不改任何状态、不抛异常、不打断启动流程，
     * 后面真实的 step 日志照常往下走，游戏该起还是起。
     * 每个面板只掷一次骰子，连点重试不会越叠越多。
     */
    private void maybeRollEasterEgg() {
        if (eggRolled) return;
        eggRolled = true;
        if (Math.random() >= EGG_CHANCE) return;

        for (int i = 0; i < FAKE_PANIC.length; i++) {
            final String line = FAKE_PANIC[i];
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (dialog == null || !dialog.isShowing()) return;
                    addLine(line, COLOR_PANIC);
                }
            }, 320L + 115L * i);
        }
    }

    /** 展示面板并把给定文案作为一条日志追加。 */
    public synchronized void show(int textResId) {
        showText(activity.getString(textResId));
    }

    public synchronized void showText(String text) {
        if (isShowing()) {
            addLine(text, COLOR_INFO);
            return;
        }
        close();
        if (dialog == null) create();
        dialog.show();
        handler.post(ticker);
        for (String[] item : pending) addLine(item[0], Integer.parseInt(item[1]));
        pending.clear();
        addLine(text, COLOR_INFO);
        maybeRollEasterEgg();
    }

    public void showOnUiThread(final int textResId) {
        activity.runOnUiThread(() -> show(textResId));
    }

    private void addLine(String message, int color) {
        if (logLayout == null) return;

        if (tvStatus != null) tvStatus.setText(message);
        while (logLayout.getChildCount() >= MAX_LINES) logLayout.removeViewAt(0);

        long ms = System.currentTimeMillis() - startedAt;
        String stamp = "[" + formatElapsed(Math.max(0, ms)) + "]  ";

        SpannableStringBuilder sb = new SpannableStringBuilder();
        sb.append(stamp);
        sb.setSpan(new ForegroundColorSpan(COLOR_TIME), 0, stamp.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        int start = sb.length();
        sb.append(message);
        sb.setSpan(new ForegroundColorSpan(color), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

        TextView line = new TextView(activity);
        line.setText(sb);
        line.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        line.setTypeface(Typeface.MONOSPACE);
        line.setLineSpacing(dp(3), 1f);
        line.setAlpha(0f);
        line.setTranslationY(dp(6));
        logLayout.addView(line);

        line.animate().alpha(1f).translationY(0f).setDuration(180).start();

        if (scrollLog != null) {
            scrollLog.post(() -> scrollLog.fullScroll(ScrollView.FOCUS_DOWN));
        }
    }

    private float dp(float value) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                activity.getResources().getDisplayMetrics());
    }

    public synchronized void close() {
        handler.removeCallbacks(ticker);
        try {
            if (dialog != null) dialog.dismiss();
        }
        catch (Exception e) {}
    }

    public void closeOnUiThread() {
        activity.runOnUiThread(this::close);
    }

    public boolean isShowing() {
        return dialog != null && dialog.isShowing();
    }
}