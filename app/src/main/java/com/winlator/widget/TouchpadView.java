package com.winlator.widget;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.winlator.core.AppUtils;
import com.winlator.math.Mathf;
import com.winlator.math.XForm;
import com.winlator.renderer.ViewTransformation;
import com.winlator.winhandler.MouseEventFlags;
import com.winlator.winhandler.WinHandler;
import com.winlator.xserver.Pointer;
import com.winlator.xserver.XKeycode;
import com.winlator.xserver.XServer;

public class TouchpadView extends View implements View.OnCapturedPointerListener {
    private static final byte MAX_FINGERS = 4;
    private static final short MAX_TWO_FINGERS_SCROLL_DISTANCE = 350;
    public static final byte MAX_TAP_TRAVEL_DISTANCE = 10;
    public static final short MAX_TAP_MILLISECONDS = 200;
    /**
     * 触屏点击判定阈值。桌面鼠标的 10 像素 / 200 毫秒在手指上过严，
     * 实测 14 像素的轻点就被判成拖动，点击被丢弃。这里按手指的自然抖动放宽。
     */
    private static final int TAP_MAX_TRAVEL_DISTANCE = 40;
    private static final int TAP_MAX_MILLISECONDS = 400;
    public static final float CURSOR_ACCELERATION = 1.5f;
    public static final byte CURSOR_ACCELERATION_THRESHOLD = 6;
    /** 视角模式下，单指位移超过这个像素数才认定为「拖动」，避免误触。 */
    private static final int PAN_DEAD_ZONE = 6;
    /** 摇杆死区：累计位移超过这么多像素才按住方向键 */
    private static final int PAN_STICK_DEAD_ZONE = 18;
    /**
     * 视角模式是否改用「虚拟摇杆（方向键）」平移。
     * 实测右键/中键拖动都无法让 PA 平移镜头，方向键是策略游戏通用的镜头控制，
     * 走键盘通道可以绕开「游戏认不认鼠标按键」这个问题。
     */
    private static final boolean STICKY_PAN = true;
    /**
     * 触屏诊断开关：把「触摸落点 → 实际发给 X server 的指针坐标」打成日志，
     * 用于在真机上确认触点直指到底走了哪条分支、坐标是否合理。
     *
     * 默认关闭。开启后每个触摸事件都会在主线程写一条日志，拖动时一帧能写好几条，
     * 本身就是输入延迟的来源之一 —— 排查完必须关回去。
     */
    private static final boolean DEBUG_TOUCH = false;
    private int touchLogCount = 0;
    private final Finger[] fingers = new Finger[MAX_FINGERS];
    private byte numFingers = 0;
    private float sensitivity = 1.0f;
    private Finger mouseMoveFinger = null;
    private boolean pointerButtonLeftEnabled = true;
    private boolean pointerButtonRightEnabled = true;
    private boolean moveCursorToTouchpoint = false;
    /**
     * 视角模式：为 true 时单指拖动用来平移地图视角，为 false 时单指就是鼠标（可拉墙铺地）。
     * 监狱建筑师在手机上两种需求同时存在，所以用一个屏幕上的按钮切换。
     */
    private boolean panMode = false;
    /** 右键模式：单指按下即按住右键（用于框选克隆、删除巡逻路线、取消操作） */
    private boolean rightButtonMode = false;
    /** 本次手势是否已经触发过边缘平移，用于手指抬起时把指针收回中央停止平移。 */
    private boolean panning = false;
    private Finger fingerPointerButtonLeft;
    private Finger fingerPointerButtonRight;
    private Finger fingerPanButton;
    /** 视角模式按住的那个键，默认右键；界面可切换成中键。 */
    private Pointer.Button panButton = Pointer.Button.BUTTON_RIGHT;
    /** 摇杆当前按住的方向键 */
    private final java.util.Set<XKeycode> panKeysHeld = new java.util.HashSet<>();
    /** 摇杆最近一次有效移动的时间，配合看门狗判断「手指是否已停住」 */
    private long lastStickMoveTime = 0;
    private final android.os.Handler stickHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    /** 手指停住多久后松开方向键（毫秒）。给一点点宽限，避免连续拖动被切碎。 */
    private static final int STICK_GRACE_MILLIS = 180;
    private float scrollAccumY = 0;
    private boolean scrolling = false;
    /**
     * 上一次双指手势里两指的间距，用于识别捏合缩放。
     * 取负值表示「当前没有进行中的双指手势」，手势结束时要复位，
     * 否则下一次双指接触的第一帧会被算成一个巨大的间距跳变。
     */
    private float lastPinchDistance = -1;
    private final XServer xServer;
    private Runnable fourFingersTapCallback;
    private final float[] xform = XForm.getInstance();

    /**
     * 指针移动的最小投递间隔。
     *
     * 触摸采样率可达 120~240Hz，而画面通常只有 60fps。以前每个 MotionEvent 都立刻
     * 走一遍「找窗口 → 组装 MotionNotify → 写 X socket」，其中大部分中间位置根本
     * 来不及渲染就被下一个覆盖，纯粹是主线程开销，还会让输入队列积压、手感发黏。
     * 这里按 8ms（≈125Hz）合并：期间只保留最新坐标，到点再投递。
     */
    private static final long MIN_POINTER_MOVE_INTERVAL_MS = 8;
    private long lastPointerMoveTime = 0;
    private int pendingMoveX = -1;
    private int pendingMoveY = -1;
    private boolean pointerMovePosted = false;

    /**
     * 合并后的指针移动投递。
     *
     * 距上次投递足够久就立即发；否则只记下最新坐标，安排一次延迟补发。
     * 这样频率被压到 125Hz 以内，同时不会因为限流把手指的最后一小段位移丢掉。
     */
    private void sendPointerMove(int x, int y) {
        long now = System.currentTimeMillis();
        long since = now - lastPointerMoveTime;
        if (since >= MIN_POINTER_MOVE_INTERVAL_MS && !pointerMovePosted) {
            lastPointerMoveTime = now;
            pendingMoveX = -1;
            pendingMoveY = -1;
            xServer.injectPointerMove(x, y);
            return;
        }
        pendingMoveX = x;
        pendingMoveY = y;
        if (!pointerMovePosted) {
            pointerMovePosted = true;
            postDelayed(flushPointerMove, Math.max(1, MIN_POINTER_MOVE_INTERVAL_MS - since));
        }
    }

    /**
     * 延迟补发的钩子。
     *
     * 这里用方法引用而不是 lambda：字段初始化器在构造器给 xServer 赋值之前执行，
     * 直接写 lambda 会捕获到尚未初始化的 xServer（编译期报「变量可能尚未初始化」）。
     * 方法引用只捕获 this，真正调用时才去读 xServer。
     */
    private final Runnable flushPointerMove = this::flushPointerMoveTask;

    private void flushPointerMoveTask() {
        pointerMovePosted = false;
        if (pendingMoveX < 0) return;
        lastPointerMoveTime = System.currentTimeMillis();
        xServer.injectPointerMove(pendingMoveX, pendingMoveY);
        pendingMoveX = -1;
        pendingMoveY = -1;
    }

    /**
     * 立刻把挂起的坐标发出去。
     *
     * 手指抬起或手势被取消时必须调用：否则最后一段位移可能还躺在延迟队列里，
     * 指针会停在上一次投递的位置，表现为「松手后光标差一截」。
     */
    private void flushPointerMoveNow() {
        removeCallbacks(flushPointerMove);
        pointerMovePosted = false;
        if (pendingMoveX < 0) return;
        lastPointerMoveTime = System.currentTimeMillis();
        xServer.injectPointerMove(pendingMoveX, pendingMoveY);
        pendingMoveX = -1;
        pendingMoveY = -1;
    }

    public TouchpadView(Context context, XServer xServer, boolean capturePointerOnExternalMouse) {
        super(context);
        this.xServer = xServer;
        setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setBackground(createTransparentBackground());
        setClickable(true);
        setFocusable(true);
        setFocusableInTouchMode(capturePointerOnExternalMouse);
        updateXform(AppUtils.getScreenWidth(), AppUtils.getScreenHeight(), xServer.screenInfo.width, xServer.screenInfo.height);

        if (capturePointerOnExternalMouse) {
            setOnCapturedPointerListener(this);
            setOnClickListener(view -> {
                if (requestFocus()) requestPointerCapture();
            });
        }
    }

    private static StateListDrawable createTransparentBackground() {
        StateListDrawable stateListDrawable = new StateListDrawable();
        ColorDrawable focusedDrawable = new ColorDrawable(Color.TRANSPARENT);
        ColorDrawable defaultDrawable = new ColorDrawable(Color.TRANSPARENT);

        stateListDrawable.addState(new int[]{android.R.attr.state_focused}, focusedDrawable);
        stateListDrawable.addState(new int[0], defaultDrawable);
        return stateListDrawable;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        updateXform(w, h, xServer.screenInfo.width, xServer.screenInfo.height);
    }

    private void updateXform(int outerWidth, int outerHeight, int innerWidth, int innerHeight) {
        ViewTransformation viewTransformation = new ViewTransformation();
        viewTransformation.update(outerWidth, outerHeight, innerWidth, innerHeight);

        float invAspect = 1.0f / viewTransformation.aspect;
        if (!xServer.getRenderer().isFullscreen()) {
            XForm.makeTranslation(xform, -viewTransformation.viewOffsetX, -viewTransformation.viewOffsetY);
            XForm.scale(xform, invAspect, invAspect);
        }
        else XForm.makeScale(xform, invAspect, invAspect);
    }

    private class Finger {
        private int x;
        private int y;
        private final int startX;
        private final int startY;
        private int lastX;
        private int lastY;
        private final long touchTime;

        public Finger(float x, float y) {
            float[] transformedPoint = XForm.transformPoint(xform, x, y);
            this.x = this.startX = this.lastX = (int)transformedPoint[0];
            this.y = this.startY = this.lastY = (int)transformedPoint[1];
            touchTime = System.currentTimeMillis();
        }

        public void update(float x, float y) {
            lastX = this.x;
            lastY = this.y;
            float[] transformedPoint = XForm.transformPoint(xform, x, y);
            this.x = (int)transformedPoint[0];
            this.y = (int)transformedPoint[1];
        }

        private int deltaX() {
            float dx = (x - lastX) * sensitivity;
            if (Math.abs(dx) > CURSOR_ACCELERATION_THRESHOLD) {
                dx *= CURSOR_ACCELERATION;
            }
            return Mathf.roundPoint(dx);
        }

        private int deltaY() {
            float dy = (y - lastY) * sensitivity;
            if (Math.abs(dy) > CURSOR_ACCELERATION_THRESHOLD) {
                dy *= CURSOR_ACCELERATION;
            }
            return Mathf.roundPoint(dy);
        }

        private boolean isTap() {
            return (System.currentTimeMillis() - touchTime) < MAX_TAP_MILLISECONDS && travelDistance() < MAX_TAP_TRAVEL_DISTANCE;
        }

        /**
         * 触屏用的「宽松点击」判定。
         *
         * 桌面鼠标的严格判定（10 像素 / 200 毫秒）在手机上会把绝大多数正常点击判成拖动，
         * 结果就是点了没反应 —— 实测日志里 14 像素的轻点已经被判成拖动而丢掉点击。
         * 手指按下时本身带抖动，所以这里放宽位移，并主要用时间来区分「轻点」和「拖拽」。
         */
        private boolean isLooseTap() {
            return (System.currentTimeMillis() - touchTime) < TAP_MAX_MILLISECONDS && travelDistance() < TAP_MAX_TRAVEL_DISTANCE;
        }

        private float travelDistance() {
            return (float)Math.hypot(x - startX, y - startY);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int actionIndex = event.getActionIndex();
        int pointerId = event.getPointerId(actionIndex);
        int actionMasked = event.getActionMasked();
        if (pointerId >= MAX_FINGERS) return true;

        switch (actionMasked) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                if (event.isFromSource(InputDevice.SOURCE_MOUSE)) return true;
                scrollAccumY = 0;
                scrolling = false;
                // 新手势开始，重置限流时间戳：否则上一轮的残留会让第一段位移被延迟
                lastPointerMoveTime = 0;
                // 新的手指落下，重置捏合基准，让双指手势从当前间距重新起算
                lastPinchDistance = -1;
                fingers[pointerId] = new Finger(event.getX(actionIndex), event.getY(actionIndex));
                numFingers++;
                // 单指按下：定位指针并按模式按住对应按键，与电脑版操作一致。
                //   建造模式 → 按住左键：拖动画墙铺地，轻点选择放置
                //   视角模式 → 按住右键：拖动平移地图（PA 的视角操作就是这个）
                // 注意不能加 !panMode 条件，否则视角模式永远进不来，右键按住就成了死代码。
                if (moveCursorToTouchpoint && numFingers == 1) {
                    Finger f = fingers[pointerId];
                    xServer.injectPointerMove(clampToScreenX(f.x), clampToScreenY(f.y));
                    if (panMode) {
                        // 视角模式走摇杆：不按任何鼠标键，只把指针挪到位，
                        // 后续拖动靠方向键移动镜头（见 updatePanStick）。
                        lastStickMoveTime = 0;
                        releasePanStick();
                    }
                    else if (rightButtonMode) {
                        // 右键模式：单指按住右键。
                        // 游戏原文：框选克隆区域、删除整条巡逻路线都是「hold the Right
                        // Mouse button and drag」；轻点则是取消当前操作。
                        pressPointerButtonRight(f);
                    }
                    else {
                        pressPointerButtonLeft(f);
                    }
                }
                // 第二根手指落下代表要缩放，此时必须把单指按住的键松掉，
                // 否则右键会一直挂着，PA 会以为还在平移地图。
                // 注意不能用 releasePointerButtonXxx(第二根手指)：那系列会校验手指身份，传错就不生效。
                if (numFingers == 2) releaseAllPointerButtons();
                if (DEBUG_TOUCH) {
                    Finger f = fingers[pointerId];
                    android.util.Log.i("PA_TOUCH", "DOWN fingers=" + numFingers
                            + " raw=(" + (int)event.getX(actionIndex) + "," + (int)event.getY(actionIndex) + ")"
                            + " tf=(" + f.x + "," + f.y + ")"
                            + " enabled=" + isEnabled()
                            + " moveCursor=" + moveCursorToTouchpoint
                            + " pan=" + panMode);
                }
                break;
            case MotionEvent.ACTION_MOVE:
                if (event.isFromSource(InputDevice.SOURCE_MOUSE)) {
                    float[] transformedPoint = XForm.transformPoint(xform, event.getX(), event.getY());
                    if (isEnabled()) sendPointerMove((int)transformedPoint[0], (int)transformedPoint[1]);
                }
                else {
                    for (byte i = 0; i < MAX_FINGERS; i++) {
                        if (fingers[i] != null) {
                            int pointerIndex = event.findPointerIndex(i);
                            if (pointerIndex >= 0) {
                                fingers[i].update(event.getX(pointerIndex), event.getY(pointerIndex));
                                handleFingerMove(fingers[i]);
                            }
                            else {
                                handleFingerUp(fingers[i]);
                                fingers[i] = null;
                                numFingers--;
                            }
                        }
                    }
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                if (fingers[pointerId] != null) {
                    fingers[pointerId].update(event.getX(actionIndex), event.getY(actionIndex));
                    handleFingerUp(fingers[pointerId]);
                    fingers[pointerId] = null;
                    numFingers--;
                }
                // 合并投递可能还有一格没发出去，抬起前补发，否则指针会停在上一个位置
                if (numFingers == 0) flushPointerMoveNow();
                break;
            case MotionEvent.ACTION_CANCEL:
                for (byte i = 0; i < MAX_FINGERS; i++) fingers[i] = null;
                numFingers = 0;
                lastPinchDistance = -1;
                flushPointerMoveNow();
                break;
        }

        return true;
    }

    private void handleFingerUp(Finger finger1) {
        switch (numFingers) {
            case 1:
                // 按下时已按住对应按键（左键=建造、右键=平移视角），这里只负责松开。
                // 所以「轻点」= 点击、「按住拖动」= 拉墙 或 平移地图，都由 PA 自己判定。
                if (DEBUG_TOUCH) {
                    android.util.Log.i("PA_TOUCH", "UP t=RELEASE travel=" + finger1.travelDistance()
                            + " panMode=" + panMode);
                }
                break;
            case 2:
                Finger finger2 = findSecondFinger(finger1);
                // 双指轻点 = 右键单击（取消当前操作）。
                // 视角模式下单指拖动已经被摇杆占用，右键模式本身就在按右键，
                // 这两种情况下再补发一次右键只会重复触发，所以只在建造模式提供。
                if (!panMode && !rightButtonMode && finger2 != null && finger1.isTap()) pressPointerButtonRight(finger1);
                break;
            case 4:
                if (fourFingersTapCallback != null) {
                    for (byte i = 0; i < 4; i++) {
                        if (fingers[i] != null && !fingers[i].isTap()) return;
                    }
                    fourFingersTapCallback.run();
                }
                break;
        }

        releasePointerButtonLeft(finger1);
        releasePointerButtonRight(finger1);
        releasePanButton(finger1);
        releasePanStick();
        // 双指手势结束，复位捏合基准，避免下一次双指接触时出现假跳变
        if (numFingers <= 1) lastPinchDistance = -1;
    }

    private void handleFingerMove(Finger finger1) {
        if (!isEnabled()) return;
        boolean skipPointerMove = false;

        Finger finger2 = numFingers == 2 ? findSecondFinger(finger1) : null;
        if (finger2 != null) {
            final float resolutionScale = 1000.0f / Math.min(xServer.screenInfo.width, xServer.screenInfo.height);
            float currDistance = (float)Math.hypot(finger1.x - finger2.x, finger1.y - finger2.y) * resolutionScale;

            // 双指缩放：既支持捏合（改变两指间距），也支持双指上下拖动（改变中点高度），
            // 两者都换算成滚轮事件投给 PA —— 它就是用滚轮缩放的。
            // 原实现里「两指离得远就按住左键」的分支已移除：那会让 PA 误判成拖拽建造，
            // 在触屏上是纯粹的误触来源。
            float pinchDelta = 0;
            if (lastPinchDistance >= 0) pinchDelta = currDistance - lastPinchDistance;
            lastPinchDistance = currDistance;

            float midDeltaY = ((finger1.y + finger2.y) * 0.5f) - ((finger1.lastY + finger2.lastY) * 0.5f);
            // 捏合的单位是缩放后的像素，纵向拖动是原始像素，分开累加后再统一判定，
            // 避免一个手势被另一路放大。
            scrollAccumY += pinchDelta * 2.0f + midDeltaY;

            if (scrollAccumY < -100) {
                xServer.injectPointerButtonPress(Pointer.Button.BUTTON_SCROLL_DOWN);
                xServer.injectPointerButtonRelease(Pointer.Button.BUTTON_SCROLL_DOWN);
                scrollAccumY = 0;
            }
            else if (scrollAccumY > 100) {
                xServer.injectPointerButtonPress(Pointer.Button.BUTTON_SCROLL_UP);
                xServer.injectPointerButtonRelease(Pointer.Button.BUTTON_SCROLL_UP);
                scrollAccumY = 0;
            }
            scrolling = true;
        }

        if (!scrolling && numFingers <= 2 && !skipPointerMove) {
            if (moveCursorToTouchpoint && numFingers == 1) {
                if (panMode && STICKY_PAN) {
                    // 视角模式用「虚拟摇杆」：位移方向决定按住哪个方向键。
                    // 走键盘而不是鼠标按键，是因为实测右键/中键拖动在 PA 里未必平移，
                    // 而方向键移动镜头是所有策略游戏都支持的，绕开这个不确定性。
                    updatePanStick(finger1);
                }
                else {
                    // 建造模式：指针跟手即可，左键已在 DOWN 时按住，PA 自己判定点击还是拉墙。
                    // 走合并投递，避免每个触摸采样都写一次 X socket。
                    sendPointerMove(clampToScreenX(finger1.x), clampToScreenY(finger1.y));
                }
                // 诊断：确认「触点直指」这条分支真的在执行，以及它算出来的坐标是否合理。
                // 世界几何每帧会刷上百万条，这里限流。诊断期放宽到前 40 次 + 每 25 次一条，
                // 这样一次拖动里必然能看到指针在动；确认无误后可以再收紧。
                if (DEBUG_TOUCH) {
                    touchLogCount++;
                    if (touchLogCount <= 40 || (touchLogCount % 25) == 0) {
                        android.util.Log.i("PA_TOUCH", "DIRECT #" + touchLogCount
                                + " -> (" + finger1.x + "," + finger1.y + ")"
                                + " pan=" + panMode
                                + " L=" + xServer.pointer.isButtonPressed(Pointer.Button.BUTTON_LEFT)
                                + " R=" + xServer.pointer.isButtonPressed(Pointer.Button.BUTTON_RIGHT));
                    }
                }
            }
            else {
                int dx = finger1.deltaX();
                int dy = finger1.deltaY();

                WinHandler winHandler = xServer.getWinHandler();
                if (xServer.isRelativeMouseMovement()) {
                    winHandler.mouseEvent(MouseEventFlags.MOVE, dx, dy, 0);
                }
                else xServer.injectPointerMoveDelta(dx, dy);
            }
        }
    }

    public void mouseMove(float x, float y, int action) {
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                mouseMoveFinger = new Finger(x, y);
                // 新一轮手势：清掉上一轮的限流时间戳，否则首帧位移可能被压掉
                lastPointerMoveTime = 0;
                break;
            case MotionEvent.ACTION_MOVE:
                if (mouseMoveFinger != null) {
                    mouseMoveFinger.update(x, y);
                    handleFingerMove(mouseMoveFinger);
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                mouseMoveFinger = null;
                flushPointerMoveNow();
                break;
        }
    }

        /**
     * 把坐标夹到虚拟屏幕范围内。
     *
     * 实测左上角触摸会被 xform 变换出负坐标（raw=(88,107) → tf=(-91,63)），
     * 直接把负坐标投给 X server 会落到屏幕外，表现为「点了没反应」。
     */
    private int clampToScreenX(int x) {
        int w = xServer.screenInfo.width;
        return x < 0 ? 0 : (x >= w ? w - 1 : x);
    }

    private int clampToScreenY(int y) {
        int h = xServer.screenInfo.height;
        return y < 0 ? 0 : (y >= h ? h - 1 : y);
    }

    private Finger findSecondFinger(Finger finger) {
        for (byte i = 0; i < MAX_FINGERS; i++) {
            if (fingers[i] != null && fingers[i] != finger) return fingers[i];
        }
        return null;
    }

    private void pressPointerButtonLeft(Finger finger) {
        if (isEnabled() && pointerButtonLeftEnabled && !xServer.pointer.isButtonPressed(Pointer.Button.BUTTON_LEFT)) {
            xServer.injectPointerButtonPress(Pointer.Button.BUTTON_LEFT);
            fingerPointerButtonLeft = finger;
            if (DEBUG_TOUCH) android.util.Log.i("PA_TOUCH", "PRESS LEFT done");
        }
        else if (DEBUG_TOUCH) {
            android.util.Log.i("PA_TOUCH", "PRESS LEFT skipped enabled=" + isEnabled()
                    + " gate=" + pointerButtonLeftEnabled
                    + " alreadyDown=" + xServer.pointer.isButtonPressed(Pointer.Button.BUTTON_LEFT));
        }
    }

    private void pressPointerButtonRight(Finger finger) {
        if (isEnabled() && pointerButtonRightEnabled && !xServer.pointer.isButtonPressed(Pointer.Button.BUTTON_RIGHT)) {
            xServer.injectPointerButtonPress(Pointer.Button.BUTTON_RIGHT);
            fingerPointerButtonRight = finger;
            if (DEBUG_TOUCH) android.util.Log.i("PA_TOUCH", "PRESS RIGHT done");
        }
        else if (DEBUG_TOUCH) {
            android.util.Log.i("PA_TOUCH", "PRESS RIGHT skipped enabled=" + isEnabled()
                    + " gate=" + pointerButtonRightEnabled
                    + " alreadyDown=" + xServer.pointer.isButtonPressed(Pointer.Button.BUTTON_RIGHT));
        }
    }

    /**
     * 视角模式的平移键。
     *
     * PC 版监狱建筑师的平移键到底是右键还是中键，从日志上无法区分 ——
     * 右键按下、指针在动、右键保持按住，三件事都成立了，地图却不动。
     * 所以这里做成可配置，由界面上的按钮在中键/右键之间切换，实测哪个有效。
     */
    private void pressPanButton(Finger finger) {
        if (!isEnabled()) return;
        Pointer.Button button = panButton;
        if (xServer.pointer.isButtonPressed(button)) {
            if (DEBUG_TOUCH) android.util.Log.i("PA_TOUCH", "PRESS PAN skipped alreadyDown=" + button);
            return;
        }
        xServer.injectPointerButtonPress(button);
        fingerPanButton = finger;
        if (DEBUG_TOUCH) android.util.Log.i("PA_TOUCH", "PRESS PAN done button=" + button);
    }

    private void releasePanButton(final Finger finger) {
        if (!isEnabled()) return;
        if (finger == fingerPanButton && xServer.pointer.isButtonPressed(panButton)) {
            xServer.injectPointerButtonRelease(panButton);
            fingerPanButton = null;
        }
    }

    public void setPanButton(Pointer.Button button) {
        this.panButton = button;
    }

    public void setRightButtonMode(boolean rightButtonMode) {
        this.rightButtonMode = rightButtonMode;
    }

    public boolean isRightButtonMode() {
        return rightButtonMode;
    }

    public Pointer.Button getPanButton() {
        return panButton;
    }

    /**
     * 虚拟摇杆移动视角。
     *
     * 手指相对按下点的位移超过死区后，按其方向按住对应的方向键；方向翻转就换键。
     * 这样「往右拖」= 镜头右移，和手机上任何游戏的手感一致，且不依赖游戏认不认鼠标中/右键。
     */
    private void updatePanStick(Finger finger) {
        int dx = finger.deltaX();
        int dy = finger.deltaY();

        // 方向键按「指针下那个窗口」派发（见 InputDeviceManager.onKeyPress）。
        // 视角模式下我们不移动指针，它可能停在不接收键盘事件的面板里，
        // 那样方向键会被静默丢弃。这里把指针压到屏幕中央的游戏画面区域。
        //
        // 只在指针确实不在中央时才投递：目标坐标是常量，而这段代码在手指拖动时
        // 每个触摸采样都会执行，无条件投递等于每次都给 X server 发一个坐标不变的
        // MotionNotify，还要走一遍找窗口和写 socket。窗口重新映射时
        // InputDeviceManager.onMapWindow 会自己刷新归属，不需要靠这里兜底。
        if (dx != 0 || dy != 0) {
            int centerX = xServer.screenInfo.width / 2;
            int centerY = xServer.screenInfo.height / 2;
            if (xServer.pointer.getX() != centerX || xServer.pointer.getY() != centerY) {
                xServer.injectPointerMove(centerX, centerY);
            }
        }

        // 用「本次事件的位移」而不是「累计位移」决定是否按住方向键。
        // 累计位移会在手指停住后仍然大于死区，导致镜头一直漂；
        // 游戏又没有相机速度选项，速度是固定的，漂起来会不受控。
        // 配合下面的看门狗，效果是「拖动就移动，停手就停」。
        boolean wantLeft  = dx < -PAN_STICK_DEAD_ZONE;
        boolean wantRight = dx >  PAN_STICK_DEAD_ZONE;
        boolean wantUp    = dy < -PAN_STICK_DEAD_ZONE;
        boolean wantDown  = dy >  PAN_STICK_DEAD_ZONE;

        setPanKey(XKeycode.KEY_LEFT,  wantLeft);
        setPanKey(XKeycode.KEY_RIGHT, wantRight);
        setPanKey(XKeycode.KEY_UP,    wantUp);
        setPanKey(XKeycode.KEY_DOWN,  wantDown);

        if (!panKeysHeld.isEmpty()) {
            lastStickMoveTime = System.currentTimeMillis();
            stickHandler.removeCallbacks(stickWatchdog);
            stickHandler.postDelayed(stickWatchdog, STICK_GRACE_MILLIS);
        }

        if (DEBUG_TOUCH) {
            touchLogCount++;
            if (touchLogCount <= 40 || (touchLogCount % 25) == 0) {
                android.util.Log.i("PA_TOUCH", "STICK #" + touchLogCount
                        + " d=(" + dx + "," + dy + ")"
                        + " L=" + wantLeft + " R=" + wantRight
                        + " U=" + wantUp + " D=" + wantDown);
            }
        }
    }

    /**
     * 摇杆看门狗：手指停住后没有新的 MOVE 事件，方向键会一直挂着，
     * 镜头就会自己漂。这里在宽限期过后把按键松开，做到「停手就停」。
     */
    private final Runnable stickWatchdog = new Runnable() {
        @Override
        public void run() {
            if (!panMode || panKeysHeld.isEmpty()) return;
            if (System.currentTimeMillis() - lastStickMoveTime >= STICK_GRACE_MILLIS) {
                releasePanStick();
            }
            else {
                stickHandler.postDelayed(this, 60);
            }
        }
    };

    /** 按住/松开一个方向键，状态变化才真正注入，避免刷屏式重复按键 */
    private void setPanKey(XKeycode keycode, boolean pressed) {
        boolean was = panKeysHeld.contains(keycode);
        if (pressed == was) return;
        if (pressed) {
            xServer.injectKeyPress(keycode);
            panKeysHeld.add(keycode);
        }
        else {
            xServer.injectKeyRelease(keycode);
            panKeysHeld.remove(keycode);
        }
    }

    /** 松开所有摇杆方向键，并清零累计位移 */
    private void releasePanStick() {
        for (XKeycode k : new java.util.ArrayList<>(panKeysHeld)) {
            xServer.injectKeyRelease(k);
        }
        panKeysHeld.clear();
        stickHandler.removeCallbacks(stickWatchdog);
    }

    /**
     * 无条件松开左右键。
     *
     * releasePointerButtonXxx 会检查「是不是当初按下它的那根手指」，
     * 双指缩放时按下键的是第一根手指，若拿第二根手指去调释放就不会生效，
     * 结果右键一直挂着、PA 以为还在拖地图。这里直接按状态释放。
     */
    private void releaseAllPointerButtons() {
        if (!isEnabled()) return;
        if (xServer.pointer.isButtonPressed(Pointer.Button.BUTTON_LEFT)) {
            xServer.injectPointerButtonRelease(Pointer.Button.BUTTON_LEFT);
            fingerPointerButtonLeft = null;
        }
        if (xServer.pointer.isButtonPressed(Pointer.Button.BUTTON_RIGHT)) {
            xServer.injectPointerButtonRelease(Pointer.Button.BUTTON_RIGHT);
            fingerPointerButtonRight = null;
        }
        if (xServer.pointer.isButtonPressed(panButton)) {
            xServer.injectPointerButtonRelease(panButton);
            fingerPanButton = null;
        }
    }

    /**
     * 抬手立即松开左键。
     *
     * 原版这里 postDelayed 30ms 才发释放并清空归属手指，那 30ms 里
     * pressPointerButtonLeft 会因为「左键仍处于按下状态」而拒绝新的按下，
     * 于是「抬手后 30ms 内的下一次点击」会被整个吞掉 —— 快速铺墙时表现为
     * 点两下只生效一下。现在按下绑 DOWN、抬起绑 UP，中间隔着手指按住的时间，
     * 不需要再人为拖延，立即释放即可。
     */
    private void releasePointerButtonLeft(final Finger finger) {
        if (isEnabled() && pointerButtonLeftEnabled && finger == fingerPointerButtonLeft && xServer.pointer.isButtonPressed(Pointer.Button.BUTTON_LEFT)) {
            xServer.injectPointerButtonRelease(Pointer.Button.BUTTON_LEFT);
            fingerPointerButtonLeft = null;
        }
    }

    private void releasePointerButtonRight(final Finger finger) {
        if (isEnabled() && pointerButtonRightEnabled && finger == fingerPointerButtonRight && xServer.pointer.isButtonPressed(Pointer.Button.BUTTON_RIGHT)) {
            xServer.injectPointerButtonRelease(Pointer.Button.BUTTON_RIGHT);
            fingerPointerButtonRight = null;
        }
    }

    public void setSensitivity(float sensitivity) {
        this.sensitivity = sensitivity;
    }

    public boolean isPointerButtonLeftEnabled() {
        return pointerButtonLeftEnabled;
    }

    public void setPointerButtonLeftEnabled(boolean pointerButtonLeftEnabled) {
        this.pointerButtonLeftEnabled = pointerButtonLeftEnabled;
    }

    public boolean isPointerButtonRightEnabled() {
        return pointerButtonRightEnabled;
    }

    public void setPointerButtonRightEnabled(boolean pointerButtonRightEnabled) {
        this.pointerButtonRightEnabled = pointerButtonRightEnabled;
    }

    public void setFourFingersTapCallback(Runnable fourFingersTapCallback) {
        this.fourFingersTapCallback = fourFingersTapCallback;
    }

    public boolean isMoveCursorToTouchpoint() {
        return moveCursorToTouchpoint;
    }

    public void setPanMode(boolean panMode) {
        this.panMode = panMode;
        if (!panMode) panning = false;
    }

    public boolean isPanMode() {
        return panMode;
    }

    public void setMoveCursorToTouchpoint(boolean moveCursorToTouchpoint) {
        this.moveCursorToTouchpoint = moveCursorToTouchpoint;
    }

    public boolean onExternalMouseEvent(MotionEvent event) {
        boolean handled = false;
        if (isEnabled() && event.isFromSource(InputDevice.SOURCE_MOUSE)) {
            int actionButton = event.getActionButton();
            switch (event.getAction()) {
                case MotionEvent.ACTION_BUTTON_PRESS:
                    if (actionButton == MotionEvent.BUTTON_PRIMARY) {
                        xServer.injectPointerButtonPress(Pointer.Button.BUTTON_LEFT);
                    }
                    else if (actionButton == MotionEvent.BUTTON_SECONDARY) {
                        xServer.injectPointerButtonPress(Pointer.Button.BUTTON_RIGHT);
                    }
                    handled = true;
                    break;
                case MotionEvent.ACTION_BUTTON_RELEASE:
                    if (actionButton == MotionEvent.BUTTON_PRIMARY) {
                        xServer.injectPointerButtonRelease(Pointer.Button.BUTTON_LEFT);
                    }
                    else if (actionButton == MotionEvent.BUTTON_SECONDARY) {
                        xServer.injectPointerButtonRelease(Pointer.Button.BUTTON_RIGHT);
                    }
                    handled = true;
                    break;
                case MotionEvent.ACTION_HOVER_MOVE:
                    float[] transformedPoint = XForm.transformPoint(xform, event.getX(), event.getY());
                    xServer.injectPointerMove((int)transformedPoint[0], (int)transformedPoint[1]);
                    handled = true;
                    break;
                case MotionEvent.ACTION_SCROLL:
                    float scrollY = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
                    if (scrollY <= -1.0f) {
                        xServer.injectPointerButtonPress(Pointer.Button.BUTTON_SCROLL_DOWN);
                        xServer.injectPointerButtonRelease(Pointer.Button.BUTTON_SCROLL_DOWN);
                    }
                    else if (scrollY >= 1.0f) {
                        xServer.injectPointerButtonPress(Pointer.Button.BUTTON_SCROLL_UP);
                        xServer.injectPointerButtonRelease(Pointer.Button.BUTTON_SCROLL_UP);
                    }
                    handled = true;
                    break;
            }
        }
        return handled;
    }

    public float[] computeDeltaPoint(float lastX, float lastY, float x, float y) {
        final float[] result = {0, 0};

        XForm.transformPoint(xform, lastX, lastY, result);
        lastX = result[0];
        lastY = result[1];

        XForm.transformPoint(xform, x, y, result);
        x = result[0];
        y = result[1];

        result[0] = x - lastX;
        result[1] = y - lastY;
        return result;
    }

    @Override
    public boolean onCapturedPointer(View view, MotionEvent event) {
        if (event.getAction() == MotionEvent.ACTION_MOVE) {
            float dx = event.getX() * sensitivity;
            if (Math.abs(dx) > CURSOR_ACCELERATION_THRESHOLD) dx *= CURSOR_ACCELERATION;

            float dy = event.getY() * sensitivity;
            if (Math.abs(dy) > CURSOR_ACCELERATION_THRESHOLD) dy *= CURSOR_ACCELERATION;

            xServer.injectPointerMoveDelta(Mathf.roundPoint(dx), Mathf.roundPoint(dy));
            return true;
        }
        else {
            event.setSource(event.getSource() | InputDevice.SOURCE_MOUSE);
            return onExternalMouseEvent(event);
        }
    }
}
