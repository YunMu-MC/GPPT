package com.winlator.xserver;

import com.winlator.core.Bitmask;
import com.winlator.renderer.FullscreenTransformation;
import com.winlator.winhandler.MouseEventFlags;
import com.winlator.winhandler.WinHandler;
import com.winlator.xserver.events.ButtonPress;
import com.winlator.xserver.events.ButtonRelease;
import com.winlator.xserver.events.EnterNotify;
import com.winlator.xserver.events.Event;
import com.winlator.xserver.events.KeyPress;
import com.winlator.xserver.events.KeyRelease;
import com.winlator.xserver.events.LeaveNotify;
import com.winlator.xserver.events.MappingNotify;
import com.winlator.xserver.events.MotionNotify;
import com.winlator.xserver.events.PointerWindowEvent;

public class InputDeviceManager implements Pointer.OnPointerMotionListener, Keyboard.OnKeyboardListener, WindowManager.OnWindowModificationListener, XResourceManager.OnResourceLifecycleListener {
    private static final byte MOUSE_WHEEL_DELTA = 120;
    /**
     * 键盘事件诊断日志开关。
     *
     * 默认关闭：onKeyPress 在「方向键长按」「摇杆平移」时会被连续调用，
     * 每次写日志都发生在主线程，是实打实的输入延迟来源。
     * 排查「按键注入成功但游戏没反应」这类问题时临时改成 true。
     */
    private static final boolean DEBUG_KBD = false;
    private Window pointWindow;
    /** 上次 findPointWindow 用到的指针坐标，与 pointWindowDirty 一起构成缓存有效性判断 */
    private short lastPointX = Short.MIN_VALUE;
    private short lastPointY = Short.MIN_VALUE;
    private boolean pointWindowDirty = true;
    /** createPointerEventMask 的缓存：按 buttonMask 位图缓存算好的掩码值 */
    private int cachedButtonBits = -1;
    private int cachedPointerMaskBits = 0;
    private final XServer xServer;

    public InputDeviceManager(XServer xServer) {
        this.xServer = xServer;
        pointWindow = xServer.windowManager.rootWindow;
        xServer.windowManager.addOnWindowModificationListener(this);
        xServer.windowManager.addOnResourceLifecycleListener(this);
        xServer.pointer.addOnPointerMotionListener(this);
        xServer.keyboard.addOnKeyboardListener(this);
    }

    @Override
    public void onMapWindow(Window window) {
        invalidatePointWindow();
        updatePointWindow();
    }

    @Override
    public void onUnmapWindow(Window window) {
        invalidatePointWindow();
        updatePointWindow();
    }

    @Override
    public void onChangeWindowZOrder(Window window) {
        invalidatePointWindow();
        updatePointWindow();
    }

    @Override
    public void onUpdateWindowGeometry(Window window, boolean resized) {
        invalidatePointWindow();
        updatePointWindow();
    }

    @Override
    public void onCreateResource(XResource resource) {
        invalidatePointWindow();
        updatePointWindow();
    }

    @Override
    public void onFreeResource(XResource resource) {
        invalidatePointWindow();
        updatePointWindow();
    }

    private void updatePointWindow() {
        short x = xServer.pointer.getClampedX();
        short y = xServer.pointer.getClampedY();

        // findPointWindow 会从根窗口往下逐层判断可见区域，是这条链上最贵的一步。
        // 而调用它的场景里很多根本不会改变结果：按一次键、或者同一帧里指针被
        // 挪到同一个坐标，坐标和窗口树都没变，结果必然相同。
        // 窗口树的结构变化都会走下面那 6 个回调，它们会先把缓存作废。
        if (!pointWindowDirty && x == lastPointX && y == lastPointY) return;

        Window pointWindow = xServer.windowManager.findPointWindow(x, y, true);
        this.pointWindow = pointWindow != null ? pointWindow : xServer.windowManager.rootWindow;
        lastPointX = x;
        lastPointY = y;
        pointWindowDirty = false;
    }

    /** 窗口树结构变了（映射 / 销毁 / 层叠 / 几何变化），作废指针窗口缓存。 */
    private void invalidatePointWindow() {
        pointWindowDirty = true;
        lastPointX = Short.MIN_VALUE;
        lastPointY = Short.MIN_VALUE;
    }

    public Window getPointWindow() {
        return pointWindow;
    }

    private void sendEvent(Window window, int eventId, Event event) {
        Window grabWindow = xServer.grabManager.getWindow();
        if (grabWindow != null && grabWindow.attributes.isEnabled()) {
            EventListener eventListener = xServer.grabManager.getEventListener();
            if (xServer.grabManager.isOwnerEvents() && window != null) {
                window.sendEvent(eventId, event, xServer.grabManager.getClient());
            }
            else if (eventListener.isInterestedIn(eventId)) {
                eventListener.sendEvent(event);
            }
        }
        else if (window != null && window.attributes.isEnabled()) {
            window.sendEvent(eventId, event);
        }
    }

    private void sendEvent(Window window, Bitmask eventMask, Event event) {
        Window grabWindow = xServer.grabManager.getWindow();
        if (grabWindow != null && grabWindow.attributes.isEnabled()) {
            EventListener eventListener = xServer.grabManager.getEventListener();
            if (xServer.grabManager.isOwnerEvents() && window != null) {
                window.sendEvent(eventMask, event, eventListener.client);
            }
            else if (eventListener.isInterestedIn(eventMask)) {
                eventListener.sendEvent(event);
            }
        }
        else if (window != null && window.attributes.isEnabled()) {
            window.sendEvent(eventMask, event);
        }
    }

    public void sendEnterLeaveNotify(Window windowA, Window windowB, PointerWindowEvent.Mode mode) {
        if (windowA == windowB) return;

        boolean sameScreenAndFocus = windowB.isAncestorOf(xServer.windowManager.getFocusedWindow());
        PointerWindowEvent.Detail detailA = PointerWindowEvent.Detail.NONLINEAR;
        PointerWindowEvent.Detail detailB = PointerWindowEvent.Detail.NONLINEAR;

        if (windowA.isAncestorOf(windowB)) {
            detailA = PointerWindowEvent.Detail.ANCESTOR;
            detailB = PointerWindowEvent.Detail.INFERIOR;
        }
        else if (windowB.isAncestorOf(windowA)) {
            detailB = PointerWindowEvent.Detail.ANCESTOR;
            detailA = PointerWindowEvent.Detail.INFERIOR;
        }

        Bitmask keyButMask = getKeyButMask();

        short xA = xServer.pointer.getX();
        short yA = xServer.pointer.getY();
        FullscreenTransformation fullscreenTransformationB = windowB.getFullscreenTransformation();
        if (fullscreenTransformationB != null) {
            short[] transformedPoint = fullscreenTransformationB.transformPointerCoords(xA, yA);
            xA = transformedPoint[0];
            yA = transformedPoint[1];
        }
        short[] localPointA = windowA.rootPointToLocal(xA, yA);

        short xB = xServer.pointer.getX();
        short yB = xServer.pointer.getY();
        FullscreenTransformation fullscreenTransformationA = windowA.getFullscreenTransformation();
        if (fullscreenTransformationA != null) {
            short[] transformedPoint = fullscreenTransformationA.transformPointerCoords(xB, yB);
            xB = transformedPoint[0];
            yB = transformedPoint[1];
        }
        short[] localPointB = windowB.rootPointToLocal(xB, yB);

        sendEvent(windowA, Event.LEAVE_WINDOW, new LeaveNotify(detailA, xServer.windowManager.rootWindow, windowA, null, xA, yA, localPointA[0], localPointA[1], keyButMask, mode, sameScreenAndFocus));
        sendEvent(windowB, Event.ENTER_WINDOW, new EnterNotify(detailB, xServer.windowManager.rootWindow, windowB, null, xB, yB, localPointB[0], localPointB[1], keyButMask, mode, sameScreenAndFocus));
    }

    @Override
    public void onPointerButtonPress(Pointer.Button button) {
        if (xServer.isRelativeMouseMovement()) {
            WinHandler winHandler = xServer.getWinHandler();
            int wheelDelta = button == Pointer.Button.BUTTON_SCROLL_UP ? MOUSE_WHEEL_DELTA : (button == Pointer.Button.BUTTON_SCROLL_DOWN ? -MOUSE_WHEEL_DELTA : 0);
            winHandler.mouseEvent(MouseEventFlags.getFlagFor(button, true), 0, 0, wheelDelta);
        }
        else {
            Window grabWindow = xServer.grabManager.getWindow();
            if (grabWindow == null) {
                grabWindow = pointWindow.getAncestorWithEventId(Event.BUTTON_PRESS);
                if (grabWindow != null) xServer.grabManager.activatePointerGrab(grabWindow);
            }

            if (grabWindow != null && grabWindow.attributes.isEnabled()) {
                Bitmask eventMask = createPointerEventMask();
                eventMask.unset(button.flag());

                short x = xServer.pointer.getX();
                short y = xServer.pointer.getY();

                FullscreenTransformation fullscreenTransformation = grabWindow.getFullscreenTransformation();
                if (fullscreenTransformation != null) {
                    short[] transformedPoint = fullscreenTransformation.transformPointerCoords(x, y);
                    x = transformedPoint[0];
                    y = transformedPoint[1];
                }

                short[] localPoint = grabWindow.rootPointToLocal(x, y);
                Window child = grabWindow.isAncestorOf(pointWindow) ? pointWindow : null;
                grabWindow.sendEvent(Event.BUTTON_PRESS, new ButtonPress(button.code(), xServer.windowManager.rootWindow, grabWindow, child, x, y, localPoint[0], localPoint[1], eventMask));
            }
        }
    }

    @Override
    public void onPointerButtonRelease(Pointer.Button button) {
        if (xServer.isRelativeMouseMovement()) {
            WinHandler winHandler = xServer.getWinHandler();
            winHandler.mouseEvent(MouseEventFlags.getFlagFor(button, false), 0, 0, 0);
        }
        else {
            Bitmask eventMask = createPointerEventMask();
            Window grabWindow = xServer.grabManager.getWindow();
            Window window = grabWindow == null || xServer.grabManager.isOwnerEvents() ? pointWindow.getAncestorWithEventMask(eventMask) : null;

            if (grabWindow != null || window != null) {
                Window eventWindow = window != null ? window : grabWindow;

                short x = xServer.pointer.getX();
                short y = xServer.pointer.getY();

                FullscreenTransformation fullscreenTransformation = eventWindow.getFullscreenTransformation();
                if (fullscreenTransformation != null) {
                    short[] transformedPoint = fullscreenTransformation.transformPointerCoords(x, y);
                    x = transformedPoint[0];
                    y = transformedPoint[1];
                }

                short[] localPoint = eventWindow.rootPointToLocal(x, y);
                Window child = eventWindow.isAncestorOf(pointWindow) ? pointWindow : null;
                ButtonRelease buttonRelease = new ButtonRelease(button.code(), xServer.windowManager.rootWindow, eventWindow, child, x, y, localPoint[0], localPoint[1], eventMask);
                sendEvent(window, eventMask, buttonRelease);
            }

            if (xServer.pointer.getButtonMask().isEmpty() && xServer.grabManager.isReleaseWithButtons()) {
                xServer.grabManager.deactivatePointerGrab();
            }
        }
    }

    @Override
    public void onPointerMove(short x, short y) {
        updatePointWindow();
        Bitmask eventMask = createPointerEventMask();
        Window grabWindow = xServer.grabManager.getWindow();
        Window window = grabWindow == null || xServer.grabManager.isOwnerEvents() ? pointWindow.getAncestorWithEventMask(eventMask) : null;

        if (grabWindow != null || window != null) {
            Window eventWindow = window != null ? window : grabWindow;

            FullscreenTransformation fullscreenTransformation = eventWindow.getFullscreenTransformation();
            if (fullscreenTransformation != null) {
                short[] transformedPoint = fullscreenTransformation.transformPointerCoords(x, y);
                x = transformedPoint[0];
                y = transformedPoint[1];
            }

            short[] localPoint = eventWindow.rootPointToLocal(x, y);
            Window child = eventWindow.isAncestorOf(pointWindow) ? pointWindow : null;
            sendEvent(window, eventMask, new MotionNotify(false, xServer.windowManager.rootWindow, eventWindow, child, x, y, localPoint[0], localPoint[1], getKeyButMask()));
        }
    }

    @Override
    public void onKeyPress(byte keycode, int keysym) {
        Window focusedWindow = xServer.windowManager.getFocusedWindow();
        // 诊断：软键盘注入时会不会卡在焦点这一层。
        // 默认关闭 —— onKeyPress 在方向键长按、摇杆平移时是热路径，
        // 每次按键都写日志会把主线程拖住。排查键盘问题时把 DEBUG_KBD 打开。
        if (DEBUG_KBD) {
            android.util.Log.i("PA_KBD", "onKeyPress keycode=" + keycode + " keysym=" + keysym
                    + " focused=" + (focusedWindow == null ? "null" : focusedWindow.id));
        }
        if (focusedWindow == null) return;
        updatePointWindow();

        Window eventWindow = null;
        Window child = null;
        if (focusedWindow.isAncestorOf(pointWindow)) {
            eventWindow = pointWindow.getAncestorWithEventId(Event.KEY_PRESS, focusedWindow);
            child = eventWindow.isAncestorOf(pointWindow) ? pointWindow : null;
        }
        if (eventWindow == null) {
            if (!focusedWindow.hasEventListenerFor(Event.KEY_PRESS)) {
                if (DEBUG_KBD) android.util.Log.i("PA_KBD", "丢弃：焦点窗口不监听 KEY_PRESS");
                return;
            }
            eventWindow = focusedWindow;
        }

        if (!eventWindow.attributes.isEnabled()) {
            if (DEBUG_KBD) android.util.Log.i("PA_KBD", "丢弃：eventWindow 未启用");
            return;
        }

        Bitmask keyButMask = getKeyButMask();
        short x = xServer.pointer.getX();
        short y = xServer.pointer.getY();

        FullscreenTransformation fullscreenTransformation = eventWindow.getFullscreenTransformation();
        if (fullscreenTransformation != null) {
            short[] transformedPoint = fullscreenTransformation.transformPointerCoords(x, y);
            x = transformedPoint[0];
            y = transformedPoint[1];
        }

        short[] localPoint = eventWindow.rootPointToLocal(x, y);
        if (keysym != 0 && !xServer.keyboard.hasKeysym(keycode, keysym)) {
            xServer.keyboard.setKeysyms(keycode, keysym, keysym);
            eventWindow.sendEvent(new MappingNotify(MappingNotify.Request.KEYBOARD, keycode, 1));
        }

        eventWindow.sendEvent(Event.KEY_PRESS, new KeyPress(keycode, xServer.windowManager.rootWindow, eventWindow, child, x, y, localPoint[0], localPoint[1], keyButMask));
        if (DEBUG_KBD) {
            android.util.Log.i("PA_KBD", "已发 KeyPress keycode=" + keycode
                    + " keysym=" + keysym + " 到 window=" + eventWindow.id);
        }
    }

    @Override
    public void onKeyRelease(byte keycode) {
        Window focusedWindow = xServer.windowManager.getFocusedWindow();
        if (focusedWindow == null) return;
        updatePointWindow();

        Window eventWindow = null;
        Window child = null;
        if (focusedWindow.isAncestorOf(pointWindow)) {
            eventWindow = pointWindow.getAncestorWithEventId(Event.KEY_RELEASE, focusedWindow);
            child = eventWindow.isAncestorOf(pointWindow) ? pointWindow : null;
        }
        if (eventWindow == null) {
            if (!focusedWindow.hasEventListenerFor(Event.KEY_RELEASE)) return;
            eventWindow = focusedWindow;
        }

        if (!eventWindow.attributes.isEnabled()) return;

        Bitmask keyButMask = getKeyButMask();
        short x = xServer.pointer.getX();
        short y = xServer.pointer.getY();

        FullscreenTransformation fullscreenTransformation = eventWindow.getFullscreenTransformation();
        if (fullscreenTransformation != null) {
            short[] transformedPoint = fullscreenTransformation.transformPointerCoords(x, y);
            x = transformedPoint[0];
            y = transformedPoint[1];
        }

        short[] localPoint = eventWindow.rootPointToLocal(x, y);
        eventWindow.sendEvent(Event.KEY_RELEASE, new KeyRelease(keycode, xServer.windowManager.rootWindow, eventWindow, child, x, y, localPoint[0], localPoint[1], keyButMask));
    }

    /**
     * 指针事件的掩码。
     *
     * 结果只由「当前按着哪些键」决定，所以按 buttonMask 的位图缓存算好的掩码值。
     * 注意不能把缓存的 Bitmask 对象直接返回 —— 调用方（onPointerButtonPress）
     * 会 unset 掉当前按钮那一位，对象一旦被改就会污染后续所有事件。
     * 因此缓存的是 int，每次返回一个新对象。
     */
    private Bitmask createPointerEventMask() {
        int buttonBits = xServer.pointer.getButtonMask().getBits();
        if (buttonBits != cachedButtonBits) {
            cachedButtonBits = buttonBits;
            cachedPointerMaskBits = buildPointerMaskBits(buttonBits);
        }
        return new Bitmask(cachedPointerMaskBits);
    }

    private static int buildPointerMaskBits(int buttonBits) {
        int mask = Event.POINTER_MOTION;
        if (buttonBits == 0) return mask;

        mask |= Event.BUTTON_MOTION;
        if ((buttonBits & Pointer.Button.BUTTON_LEFT.flag()) != 0) mask |= Event.BUTTON1_MOTION;
        if ((buttonBits & Pointer.Button.BUTTON_MIDDLE.flag()) != 0) mask |= Event.BUTTON2_MOTION;
        if ((buttonBits & Pointer.Button.BUTTON_RIGHT.flag()) != 0) mask |= Event.BUTTON3_MOTION;
        if ((buttonBits & Pointer.Button.BUTTON_SCROLL_UP.flag()) != 0) mask |= Event.BUTTON4_MOTION;
        if ((buttonBits & Pointer.Button.BUTTON_SCROLL_DOWN.flag()) != 0) mask |= Event.BUTTON5_MOTION;
        return mask;
    }

    public Bitmask getKeyButMask() {
        Bitmask keyButMask = new Bitmask();
        keyButMask.join(xServer.pointer.getButtonMask());
        keyButMask.join(xServer.keyboard.getModifiersMask());
        return keyButMask;
    }
}
