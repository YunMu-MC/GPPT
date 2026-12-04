package com.winlator.xserver;

import com.winlator.XServerDisplayActivity;
import com.winlator.contentdialog.DebugDialog;
import com.winlator.core.CursorLocker;
import com.winlator.renderer.GLRenderer;
import com.winlator.winhandler.WinHandler;
import com.winlator.xserver.events.MappingNotify;
import com.winlator.xserver.extensions.BigReqExtension;
import com.winlator.xserver.extensions.DRI3Extension;
import com.winlator.xserver.extensions.Extension;
import com.winlator.xserver.extensions.GLXExtension;
import com.winlator.xserver.extensions.GenericEventExtension;
import com.winlator.xserver.extensions.MITSHMExtension;
import com.winlator.xserver.extensions.PresentExtension;
import com.winlator.xserver.extensions.SyncExtension;
import com.winlator.xserver.extensions.XComposite;
import com.winlator.xserver.extensions.XInputExtension;

import java.nio.charset.Charset;
import java.util.EnumMap;
import java.util.concurrent.locks.ReentrantLock;

public class XServer {
    public enum Lockable {WINDOW_MANAGER, PIXMAP_MANAGER, DRAWABLE_MANAGER, GRAPHIC_CONTEXT_MANAGER, INPUT_DEVICE, CURSOR_MANAGER, SHMSEGMENT_MANAGER}
    private static final boolean ENABLE_CURSOR_LOCKER = false;
    public static final short VERSION = 11;
    public static final String VENDOR_NAME = "Elbrus Technologies, LLC";
    public static final Charset LATIN1_CHARSET = Charset.forName("latin1");
    public final XServerDisplayActivity activity;
    private final Extension[] extensions;
    public final ScreenInfo screenInfo;
    public final PixmapManager pixmapManager;
    public final ResourceIDs resourceIDs = new ResourceIDs(128);
    public final GraphicsContextManager graphicsContextManager = new GraphicsContextManager();
    public final SelectionManager selectionManager;
    public final DrawableManager drawableManager;
    public final WindowManager windowManager;
    public final CursorManager cursorManager;
    public final Keyboard keyboard = Keyboard.createKeyboard(this);
    public final Pointer pointer = new Pointer(this);
    public final InputDeviceManager inputDeviceManager;
    public final GrabManager grabManager;
    public final CursorLocker cursorLocker;
    private SHMSegmentManager shmSegmentManager;
    private GLRenderer renderer;
    private WinHandler winHandler;
    private final EnumMap<Lockable, ReentrantLock> locks = new EnumMap<>(Lockable.class);
    private boolean relativeMouseMovement = false;

    public XServer(XServerDisplayActivity activity, ScreenInfo screenInfo) {
        this.activity = activity;
        this.screenInfo = screenInfo;
        cursorLocker = ENABLE_CURSOR_LOCKER ? new CursorLocker(this) : null;
        for (Lockable lockable : Lockable.values()) locks.put(lockable, new ReentrantLock());

        pixmapManager = new PixmapManager();
        drawableManager = new DrawableManager(this);
        cursorManager = new CursorManager(drawableManager);
        windowManager = new WindowManager(screenInfo, drawableManager);
        selectionManager = new SelectionManager(windowManager);
        inputDeviceManager = new InputDeviceManager(this);
        grabManager = new GrabManager(this);

        DesktopHelper.attachTo(this);
        extensions = setupExtensions();
    }

    public boolean isRelativeMouseMovement() {
        return relativeMouseMovement;
    }

    public void setRelativeMouseMovement(boolean relativeMouseMovement) {
        if (cursorLocker != null) cursorLocker.setEnabled(!relativeMouseMovement);
        this.relativeMouseMovement = relativeMouseMovement;
    }

    public GLRenderer getRenderer() {
        return renderer;
    }

    public void setRenderer(GLRenderer renderer) {
        this.renderer = renderer;
    }

    public WinHandler getWinHandler() {
        return winHandler;
    }

    public void setWinHandler(WinHandler winHandler) {
        this.winHandler = winHandler;
    }

    public SHMSegmentManager getSHMSegmentManager() {
        return shmSegmentManager;
    }

    public void setSHMSegmentManager(SHMSegmentManager shmSegmentManager) {
        this.shmSegmentManager = shmSegmentManager;
    }

    private class SingleXLock implements XLock {
        private final ReentrantLock lock;

        private SingleXLock(Lockable lockable) {
            this.lock = locks.get(lockable);
            lock.lock();
        }

        @Override
        public void close() {
            lock.unlock();
        }
    }

    private class MultiXLock implements XLock {
        private final Lockable[] lockables;

        private MultiXLock(Lockable[] lockables) {
            this.lockables = lockables;
            for (Lockable lockable : lockables) locks.get(lockable).lock();
        }

        @Override
        public void close() {
            for (int i = lockables.length - 1; i >= 0; i--) {
                locks.get(lockables[i]).unlock();
            }
        }
    }

    public XLock lock(Lockable lockable) {
        return new SingleXLock(lockable);
    }

    public XLock lock(Lockable... lockables) {
        return new MultiXLock(lockables);
    }

    public XLock lockAll() {
        return new MultiXLock(Lockable.values());
    }

    public Extension getExtensionByName(String name) {
        for (Extension extension : extensions) if (extension.getName().equals(name)) return extension;
        return null;
    }

    public void injectPointerMove(int x, int y) {
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            pointer.setPosition(x, y);
        }
    }

    public void injectPointerMoveDelta(int dx, int dy) {
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            pointer.setPosition(pointer.getX() + dx, pointer.getY() + dy);
            if (cursorLocker == null) pointer.clampPosition();

            XInputExtension xInputExtension = getExtension(XInputExtension.class);
            if (xInputExtension != null) xInputExtension.sendRawMotion(dx, dy);
        }
    }

    public void injectPointerButtonPress(Pointer.Button buttonCode) {
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            pointer.setButton(buttonCode, true);

            XInputExtension xInputExtension = getExtension(XInputExtension.class);
            if (xInputExtension != null) xInputExtension.sendRawButtonState(buttonCode.code(), true);
        }
    }

    public void injectPointerButtonRelease(Pointer.Button buttonCode) {
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            pointer.setButton(buttonCode, false);

            XInputExtension xInputExtension = getExtension(XInputExtension.class);
            if (xInputExtension != null) xInputExtension.sendRawButtonState(buttonCode.code(), false);
        }
    }

    public void injectKeyPress(XKeycode xKeycode) {
        injectKeyPress(xKeycode, 0);
    }

    public void injectKeyPress(XKeycode xKeycode, int keysym) {
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            keyboard.setKeyPress(xKeycode.id, keysym);
        }
    }

    public void injectKeyRelease(XKeycode xKeycode) {
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            keyboard.setKeyRelease(xKeycode.id);
        }
    }

    /**
     * 把一个 Unicode 码点当作一次按键打进游戏。
     *
     * 用于游戏内软键盘：手机上要输入存档名、玩家名这类文字，而触屏没有物理键盘。
     * 走的是和硬件键盘相同的路径 —— Keyboard.onKeyEvent 在 ACTION_MULTIPLE 分支里
     * 已经用同样的方式处理任意字符（分配一个 KEY_CUSTOM_N 键码，把 keysym 填进去再注入）。
     *
     * @return 是否成功注入（码点不合法时返回 false）
     */
    public boolean injectChar(int codePoint) {
        if (codePoint <= 0) return false;
        // 回车 / 退格这类控制字符交给对应键码，比塞进 custom keysym 更可靠
        if (codePoint == '\n' || codePoint == '\r') {
            injectKeyPress(XKeycode.KEY_ENTER);
            injectKeyRelease(XKeycode.KEY_ENTER);
            return true;
        }
        if (codePoint == 8) {
            injectKeyPress(XKeycode.KEY_BKSP);
            injectKeyRelease(XKeycode.KEY_BKSP);
            return true;
        }
        if (codePoint == 9) {
            injectKeyPress(XKeycode.KEY_TAB);
            injectKeyRelease(XKeycode.KEY_TAB);
            return true;
        }
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            // 优先走标准键码：字母数字/常见符号在标准表的键码上本来就有正确映射，
            // Wine（以及所有按标准 X11 键码解释 keycode 的客户端）认这个。
            // 之前一律走 custom 键码（93..）—— X 服务端这边全部成功，
            // 但 Wine 把 93/94 当成 KP_Add/KP_Enter，游戏里就是打不出字。
            XKeycode std = keyboard.standardKeycodeForChar(codePoint);
            if (std != null) {
                boolean shift = keyboard.needsShift(std.id, codePoint);
                // 传 0 当 keysym：InputDeviceManager.onKeyPress 只在 keysym != 0 时改表，
                // 这里就是要它保持标准表里的原样映射，不覆盖
                if (shift) keyboard.setKeyPress(XKeycode.KEY_SHIFT_L.id, 0);
                keyboard.setKeyPress(std.id, 0);
                keyboard.setKeyRelease(std.id);
                if (shift) keyboard.setKeyRelease(XKeycode.KEY_SHIFT_L.id);
                android.util.Log.i("PA_TOUCH", "injectChar 标准键码 cp=" + codePoint
                        + " keycode=" + std.id + " shift=" + shift);
                return true;
            }
            // 退回 custom 键码（特殊字符）：标准表里没有这个字符，只能动态登记
            XKeycode kc = keyboard.getXKeycodeForKeysym(codePoint);
            if (kc == null) return false;
            // 必须和 InputDeviceManager.onKeyPress 走同一条路：
            //   1. keyboard.setKeysyms 把 keysym 真正写进映射表
            //   2. 给客户端发 MappingNotify —— 否则客户端还在用旧的映射缓存，
            //      收到一个它不认识的 custom 键码就丢掉，游戏里什么都不显示
            //   3. 再按键
            // 之前只做了登记 + 按键，漏了 MappingNotify，表现就是「注入返回 true
            // 但游戏没反应」，这也是软键盘一直不生效的根因。
            if (!keyboard.hasKeysym(kc.id, codePoint)) {
                keyboard.setKeysyms(kc.id, codePoint, codePoint);
                Window eventWindow = windowManager.getFocusedWindow();
                if (eventWindow == null) eventWindow = windowManager.rootWindow;
                if (eventWindow != null) {
                    eventWindow.sendEvent(new MappingNotify(MappingNotify.Request.KEYBOARD, kc.id, 1));
                }
                android.util.Log.i("PA_TOUCH", "injectChar 登记 keysym " + codePoint
                        + " keycode=" + kc.id + " 已发 MappingNotify");
            }
            keyboard.setKeyPress(kc.id, codePoint);
            keyboard.setKeyRelease(kc.id);
            return true;
        }
    }

    private Extension[] setupExtensions() {
        byte opcode = Extension.START_MAJOR_OPCODE;
        Extension[] extensions = new Extension[]{
            new BigReqExtension(this, opcode--),
            new MITSHMExtension(this, opcode--),
            new DRI3Extension(this, opcode--),
            new PresentExtension(this, opcode--),
            new SyncExtension(this, opcode--),
            new XComposite(this, opcode--),
            new GLXExtension(this, opcode--),
            new GenericEventExtension(this, opcode--),
            new XInputExtension(this, opcode--)
        };

        short nextEventId = 64;
        short nextErrorId = 128;
        for (Extension extension : extensions) {
            byte eventCount = extension.getEventCount();
            byte errorCount = extension.getErrorCount();
            if (eventCount > 0) {
                extension.setFirstEventId((byte)nextEventId);
                nextEventId += eventCount;
            }
            if (errorCount > 0) {
                extension.setFirstErrorId((byte)nextErrorId);
                nextErrorId += errorCount;
            }
        }
        return extensions;
    }

    public <T extends Extension> T getExtension(byte opcode) {
        int index = Extension.START_MAJOR_OPCODE - opcode;
        return (T)extensions[index];
    }

    public <T extends Extension> T getExtension(Class<T> extensionClass) {
        for (Extension extension : extensions) {
            if (extension.getClass() == extensionClass) return (T)extension;
        }
        return null;
    }

    public void debugPrint(String line) {
        DebugDialog debugDialog = activity.getDebugDialog();
        if (debugDialog != null) debugDialog.call("xserver:"+line);
    }
}
