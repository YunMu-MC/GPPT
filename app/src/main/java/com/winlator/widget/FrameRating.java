package com.winlator.widget;

import android.app.ActivityManager;
import android.content.Context;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.winlator.R;
import com.winlator.box64.Box64Utils;
import com.winlator.core.CPUStatus;
import com.winlator.core.StringUtils;

import java.util.Locale;

public class FrameRating extends FrameLayout implements Runnable {
    public enum Mode {DISABLED, SIMPLE, FULL}
    private long lastTime = 0;
    private short frameCount = 0;
    private float lastFPS = 0;
    private final LinearLayout fpsPanel;
    private final LinearLayout gpuPanel;
    private final LinearLayout ramPanel;
    private final LinearLayout cpuPanel;
    private Mode mode = Mode.SIMPLE;
    private ActivityManager activityManager;
    private ActivityManager.MemoryInfo memoryInfo;
    private String cpuInfo = null;
    private byte tick = 0;

    public FrameRating(Context context) {
        this(context, null);
    }

    public FrameRating(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public FrameRating(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);

        View view = LayoutInflater.from(context).inflate(R.layout.frame_rating, this, false);
        fpsPanel = view.findViewById(R.id.LLFPSPanel);
        gpuPanel = view.findViewById(R.id.LLGPUPanel);
        ramPanel = view.findViewById(R.id.LLRAMPanel);
        cpuPanel = view.findViewById(R.id.LLCPUPanel);
        addView(view);
        setupPanels();
    }

    private void setupPanels() {
        switch (mode) {
            case DISABLED:
                fpsPanel.setVisibility(GONE);
                gpuPanel.setVisibility(GONE);
                ramPanel.setVisibility(GONE);
                cpuPanel.setVisibility(GONE);
                
                activityManager = null;
                memoryInfo = null;
                break;
            case SIMPLE:
                fpsPanel.setVisibility(VISIBLE);
                gpuPanel.setVisibility(GONE);
                ramPanel.setVisibility(GONE);
                cpuPanel.setVisibility(GONE);

                activityManager = null;
                memoryInfo = null;
                break;
            case FULL:
                fpsPanel.setVisibility(VISIBLE);
                gpuPanel.setVisibility(VISIBLE);
                ramPanel.setVisibility(VISIBLE);
                cpuPanel.setVisibility(VISIBLE);

                Context context = getContext();
                activityManager = (ActivityManager)context.getSystemService(Context.ACTIVITY_SERVICE);
                memoryInfo = new ActivityManager.MemoryInfo();
                break;
        }
    }

    public Mode getMode() {
        return mode;
    }

    public void setMode(Mode mode) {
        this.mode = mode;
        setupPanels();
    }

    public void setGPUInfo(String gpuInfo) {
        post(() -> ((TextView)gpuPanel.getChildAt(1)).setText(gpuInfo));
    }

    public void reset() {
        frameCount = 0;
        lastTime = SystemClock.elapsedRealtime();
        lastFPS = 0;
        tick = 2;
    }

    public void update() {
        long time = SystemClock.elapsedRealtime();
        if (time >= lastTime + 500) {
            lastFPS = ((float)(frameCount * 1000) / (time - lastTime));
            post(this);
            lastTime = time;
            frameCount = 0;
            logFpsSample(lastFPS);
        }

        frameCount++;
    }

    /**
     * 性能测量：把每 500ms 的瞬时帧率做 20 次滑动平均，每 10 秒打一条日志。
     *
     * 单帧瞬时值抖动很大（切场景、加载资源都会掉），只有稳定窗口内的平均值
     * 才能用来比较「换了 box64 之后到底快了多少」。
     */
    private void logFpsSample(float fps) {
        if (fps <= 0.1f || fps > 240f) return;   // 排除暂停/瞬断造成的异常值
        latestAvg = fps;                          // 供 PerfSampler 采集
        latestAvgTime = System.currentTimeMillis();
        pushWindowSample(fps);
        fpsAccum += fps;
        fpsSamples++;
        if (fpsSamples >= 20) {
            android.util.Log.i("PA_FPS", String.format(Locale.ENGLISH,
                    "avg=%.1f samples=%d", fpsAccum / fpsSamples, fpsSamples));
            fpsAccum = 0;
            fpsSamples = 0;
        }
    }

    /* ---- 调试 HUD 用的 10 秒滑动窗口（20 个 500ms 样本）---- */
    private static final int WINDOW = 20;
    private static final float[] window = new float[WINDOW];
    private static int windowPos = 0;
    private static int windowCount = 0;

    public static volatile float statInstant = 0;   // 最近 500ms 瞬时帧率
    public static volatile float statAvg = 0;       // 窗口平均
    public static volatile float statMin = 0;       // 窗口最低
    public static volatile float statMax = 0;       // 窗口最高
    public static volatile int statJank = 0;        // 窗口内低于 30fps 的样本数

    private static void pushWindowSample(float fps) {
        window[windowPos] = fps;
        windowPos = (windowPos + 1) % WINDOW;
        if (windowCount < WINDOW) windowCount++;

        float sum = 0, min = Float.MAX_VALUE, max = 0;
        int jank = 0;
        for (int i = 0; i < windowCount; i++) {
            float v = window[i];
            sum += v;
            if (v < min) min = v;
            if (v > max) max = v;
            if (v < 30f) jank++;
        }
        statInstant = fps;
        statAvg = sum / windowCount;
        statMin = min;
        statMax = max;
        statJank = jank;
    }

    private float fpsAccum = 0;
    private int fpsSamples = 0;
    /** 最近一次 500ms 瞬时帧率，供性能采样器读取（0 表示还没出帧） */
    public static volatile float latestAvg = 0;
    /** 最近一次更新的时刻；采样器据此判断帧率是否已失效（游戏被挂起时不该继续报旧值） */
    public static volatile long latestAvgTime = 0;

    @Override
    public void run() {
        if (getVisibility() == GONE) setVisibility(View.VISIBLE);
        ((TextView)fpsPanel.getChildAt(1)).setText(String.format(Locale.ENGLISH, "%.1f", lastFPS));

        if (mode == Mode.FULL && ++tick >= 2) {
            tick = 0;
            activityManager.getMemoryInfo(memoryInfo);
            long usedMem = memoryInfo.totalMem - memoryInfo.availMem;
            String ramText = StringUtils.formatBytes(usedMem, false)+"/"+StringUtils.formatBytes(memoryInfo.totalMem);
            ((TextView)ramPanel.getChildAt(1)).setText(ramText);

            if (cpuInfo == null) {
                cpuInfo = "Box64 v"+ Box64Utils.extractBinVersion(cpuPanel.getContext());
            }

            short[] clockSpeeds = CPUStatus.getCurrentClockSpeeds();
            int maxClockSpeed = 0;
            for (short clockSpeed : clockSpeeds) maxClockSpeed = Math.max(maxClockSpeed, clockSpeed);
            ((TextView)cpuPanel.getChildAt(1)).setText(CPUStatus.formatClockSpeed(maxClockSpeed)+" | "+cpuInfo);
        }
    }
}