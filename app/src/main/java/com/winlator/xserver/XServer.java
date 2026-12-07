package com.winlator.xserver;

import android.graphics.Rect;
import android.os.SystemClock;
import android.util.Log;
import android.util.SparseArray;

import com.winlator.math.Mathf;
import com.winlator.renderer.XServerRenderer;
import com.winlator.winhandler.MouseEventFlags;
import com.winlator.winhandler.WinHandler;
import com.winlator.xserver.extensions.BigReqExtension;
import com.winlator.xserver.extensions.DRI3Extension;
import com.winlator.xserver.extensions.Extension;
import com.winlator.xserver.extensions.GenericEventExtension;
import com.winlator.xserver.extensions.MITSHMExtension;
import com.winlator.xserver.extensions.PresentExtension;
import com.winlator.xserver.extensions.SyncExtension;
import com.winlator.xserver.extensions.XInput2Extension;

import java.nio.charset.Charset;
import java.util.EnumMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

public class XServer {
    public enum Lockable {WINDOW_MANAGER, PIXMAP_MANAGER, DRAWABLE_MANAGER, GRAPHIC_CONTEXT_MANAGER, INPUT_DEVICE, CURSOR_MANAGER, SHMSEGMENT_MANAGER}
    public static final short VERSION = 11;
    public static final String VENDOR_NAME = "Elbrus Technologies, LLC";
    public static final Charset LATIN1_CHARSET = Charset.forName("latin1");
    public final SparseArray<Extension> extensions = new SparseArray<>();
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
    private boolean isGrabbed = false;
    private XClient grabbingClient = null;
    private SHMSegmentManager shmSegmentManager;
    private XServerRenderer renderer;
    private WinHandler winHandler;
    private final EnumMap<Lockable, ReentrantLock> locks = new EnumMap<>(Lockable.class);
    private volatile boolean relativeMouseMovement = false;
    private final boolean mouseDragCompatibilityEnabled;
    private boolean simulateTouchScreen = false;
    private final boolean runningFromGlibc;
    private volatile boolean flatPresentationEnabled = true;

    /**
     * Hides the cursor while the player uses a gamepad (#107). WoW's gamepad mode keeps its system cursor visible and
     * warps it to the screen centre, so the app would otherwise draw it there all the time. Gamepad input hides the
     * cursor, real pointer input (touch, touchpad, mouse, a stick mapped to the mouse) shows it again. XWarpPointer
     * from the game doesn't count as pointer input.
     */
    public interface CursorAutoHideListener {
        void onCursorAutoHideChanged(boolean hidden);
    }

    /** Pointer input this recent keeps the cursor shown, so a stick mapped to the mouse doesn't make it flicker. */
    private static final long CURSOR_AUTO_HIDE_POINTER_GRACE_MS = 500;
    private final AtomicBoolean cursorAutoHidden = new AtomicBoolean(false);
    private volatile long lastPointerInputTime = 0;
    private volatile CursorAutoHideListener cursorAutoHideListener;

    public XServer(ScreenInfo screenInfo, boolean useGlibcContainer) {
        this(screenInfo, useGlibcContainer, false);
    }

    public XServer(ScreenInfo screenInfo, boolean useGlibcContainer, boolean mouseDragCompatibilityEnabled) {
        Log.d("XServer", "Creating xServer " + screenInfo);
        this.screenInfo = screenInfo;
        for (Lockable lockable : Lockable.values()) locks.put(lockable, new ReentrantLock());

        pixmapManager = new PixmapManager();
        drawableManager = new DrawableManager(this);
        cursorManager = new CursorManager(drawableManager);
        windowManager = new WindowManager(screenInfo, drawableManager);
        selectionManager = new SelectionManager(windowManager);
        inputDeviceManager = new InputDeviceManager(this);
        grabManager = new GrabManager(this);
        runningFromGlibc = useGlibcContainer;
        this.mouseDragCompatibilityEnabled = shouldAdvertiseGenericEvents(
                useGlibcContainer,
                mouseDragCompatibilityEnabled
        );

        DesktopHelper.attachTo(this);
        setupExtensions();
    }

    public boolean isRelativeMouseMovement() {
        return relativeMouseMovement;
    }

    public void setRelativeMouseMovement(boolean relativeMouseMovement) {
        this.relativeMouseMovement = relativeMouseMovement;
    }

    public boolean isMouseDragCompatibilityEnabled() {
        return mouseDragCompatibilityEnabled;
    }

    public boolean isSimulateTouchScreen() { return simulateTouchScreen; }

    public void setSimulateTouchScreen(boolean simulateTouchScreen) {
        this.simulateTouchScreen = simulateTouchScreen;
    }

    public XServerRenderer getRenderer() {
        return renderer;
    }

    public void setRenderer(XServerRenderer renderer) {
        this.renderer = renderer;
    }

    public void setRenderingEnabled(boolean enabled) {
        // intentionally empty
    }

    public void setFlatPresentationEnabled(boolean enabled) {
        flatPresentationEnabled = enabled;
    }

    public boolean isFlatPresentationEnabled() {
        return flatPresentationEnabled;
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
        for (int i = 0; i < extensions.size(); i++) {
            Extension extension = extensions.valueAt(i);
            if (extension.getName().equals(name)) return extension;
        }
        return null;
    }

    public void setCursorAutoHideListener(CursorAutoHideListener listener) {
        cursorAutoHideListener = listener;
        if (listener == null) cursorAutoHidden.set(false);
    }

    public boolean isCursorAutoHidden() {
        return cursorAutoHidden.get();
    }

    /** Called for every gamepad button or axis event that goes to the game. */
    public void noteGamepadInput() {
        CursorAutoHideListener listener = cursorAutoHideListener;
        if (listener == null || cursorAutoHidden.get()) return;
        if (SystemClock.uptimeMillis() - lastPointerInputTime < CURSOR_AUTO_HIDE_POINTER_GRACE_MS) return;
        if (cursorAutoHidden.compareAndSet(false, true)) listener.onCursorAutoHideChanged(true);
    }

    private void notePointerInput() {
        lastPointerInputTime = SystemClock.uptimeMillis();
        if (!cursorAutoHidden.get()) return;
        CursorAutoHideListener listener = cursorAutoHideListener;
        if (cursorAutoHidden.compareAndSet(true, false) && listener != null) listener.onCursorAutoHideChanged(false);
    }

    public void injectPointerMove(int x, int y) {
        notePointerInput();
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            pointer.setPosition(x, y);
        }
    }

    public void injectPointerMoveDelta(int dx, int dy) {
        if (dx == 0 && dy == 0) return;
        notePointerInput();

        WinHandler handler = winHandler;
        if (relativeMouseMovement && handler != null) {
            handler.mouseEvent(MouseEventFlags.MOVE, dx, dy, 0);
            return;
        }

        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            int minX = 0, minY = 0;
            int maxX = screenInfo.width - 1, maxY = screenInfo.height - 1;
            short clampedX = 0, clampedY = 0;

            // ClipCursor
            Rect confinement = grabManager.getConfinementBounds();
            if (confinement != null) {
                minX = Math.max(minX, confinement.left);
                minY = Math.max(minY, confinement.top);
                maxX = Math.min(maxX, confinement.right - 1);
                maxY = Math.min(maxY, confinement.bottom - 1);

                clampedX = (short) Mathf.clamp(pointer.getX() + dx, minX, maxX);
                clampedY = (short) Mathf.clamp(pointer.getY() + dy, minY, maxY);

                pointer.setPosition(clampedX, clampedY);
            } else {
                // Legacy path for old Proton builds with broken ClipCursor
                // Do NOT remove without confirming no regressions with:
                // - Games that rely on XWarpPointer (see WindowRequests.java:warpPointer)
                // - Games that call ClipCursor and happen to work well with this workaround
                short softMarginX = (short)(screenInfo.width * 0.05f);
                short softMarginY = (short)(screenInfo.height * 0.05f);
                short x = (short)Mathf.clamp(pointer.getX() + dx, -softMarginX, screenInfo.width - 1 + softMarginX);
                short y = (short)Mathf.clamp(pointer.getY() + dy, -softMarginY, screenInfo.height - 1 + softMarginY);

                pointer.setPosition(x, y);

                clampedX = x;
                clampedY = y;

                if (x < 0) {
                    clampedX = 0;
                }
                else if (x > screenInfo.width - 1) {
                    clampedX = (short) (screenInfo.width - 1);
                }
                if (y < 0) {
                    clampedY = 0;
                }
                else if (y > screenInfo.height - 1) {
                    clampedY = (short) (screenInfo.height - 1);
                }

                pointer.setX(clampedX);
                pointer.setY(clampedY);
            }

            XInput2Extension xi = getExtension(XInput2Extension.MAJOR_OPCODE);
            if (xi != null)
                xi.emitRawMotion(2, dx, dy);
        }
    }

    public void injectPointerButtonPress(Pointer.Button buttonCode) {
        notePointerInput();
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            pointer.setButton(buttonCode, true);

            XInput2Extension xi = getExtension(XInput2Extension.MAJOR_OPCODE);
            if (xi != null)
                xi.emitRawButton(2, buttonCode.code(), true);
        }
    }

    public void injectPointerButtonRelease(Pointer.Button buttonCode) {
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            pointer.setButton(buttonCode, false);

            XInput2Extension xi = getExtension(XInput2Extension.MAJOR_OPCODE);
            if (xi != null)
                xi.emitRawButton(2, buttonCode.code(), false);
        }
    }

    public void injectKeyPress(XKeycode xKeycode) {
        injectKeyPress(xKeycode, 0);
    }

    public void injectKeyPress(XKeycode xKeycode, int keysym) {
        injectKeyPress(xKeycode, keysym, true);
    }

    public void injectKeyPress(XKeycode xKeycode, int keysym, boolean autoRepeat) {
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            keyboard.setKeyPress(xKeycode.getId(), keysym, autoRepeat);
        }
    }

    /** As injectKeyPress, telling X what the key types without (keysym) and with Shift (shiftedKeysym). */
    public void injectKeyPress(XKeycode xKeycode, int keysym, int shiftedKeysym, boolean autoRepeat) {
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            keyboard.setKeyPress(xKeycode.getId(), keysym, shiftedKeysym, autoRepeat);
        }
    }

    /**
     * Types one character that no key on the US layout produces, such as Cyrillic from the on-screen keyboard (#43). It
     * goes through a keycode that no physical key uses, so the real keys keep their keysyms and Wine keeps their virtual
     * keys (WASD and keybinds don't change).
     */
    public static final byte TEXT_KEYCODE = 93;

    public void injectTextCharacter(int codePoint) {
        int keysym = Keyboard.unicodeKeysym(codePoint);
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            keyboard.setKeyPress(TEXT_KEYCODE, keysym, false);
            keyboard.setKeyRelease(TEXT_KEYCODE);
        }
    }

    public void injectKeyRelease(XKeycode xKeycode) {
        try (XLock lock = lock(Lockable.WINDOW_MANAGER, Lockable.INPUT_DEVICE)) {
            keyboard.setKeyRelease(xKeycode.getId());
        }
    }

    private void registerExtension(Extension ext, int[] nextEventId, int[] nextErrorId) {
        if (ext.getNumEvents() > 0) {
            ext.setFirstEventId((byte) nextEventId[0]);
            nextEventId[0] += ext.getNumEvents();
        }
        if (ext.getNumErrors() > 0) {
            ext.setFirstErrorId((byte) nextErrorId[0]);
            nextErrorId[0] += ext.getNumErrors();
        }
        extensions.put(ext.getMajorOpcode(), ext);
    }

    private void setupExtensions() {
        int[] nextEventId = {64};
        int[] nextErrorId = {128};

        registerExtension(new BigReqExtension(),    nextEventId, nextErrorId);
        registerExtension(new MITSHMExtension(),    nextEventId, nextErrorId);
        registerExtension(new DRI3Extension(),      nextEventId, nextErrorId);
        registerExtension(new PresentExtension(),   nextEventId, nextErrorId);
        registerExtension(new SyncExtension(),      nextEventId, nextErrorId);
        if (supportsXInput2(runningFromGlibc)) {
            if (mouseDragCompatibilityEnabled) {
                registerExtension(new GenericEventExtension(), nextEventId, nextErrorId);
            }
            registerExtension(new XInput2Extension(),   nextEventId, nextErrorId);
        }
    }

    static boolean supportsXInput2(boolean useGlibcContainer) {
        return !useGlibcContainer;
    }

    static boolean shouldAdvertiseGenericEvents(boolean useGlibcContainer, boolean mouseDragCompatibilityEnabled) {
        return supportsXInput2(useGlibcContainer) && mouseDragCompatibilityEnabled;
    }

    public <T extends Extension> T getExtension(int opcode) {
        return (T)extensions.get(opcode);
    }

    public synchronized void setGrabbed(boolean grabbed, XClient client) {
        this.isGrabbed = grabbed;
        this.grabbingClient = client;
    }

    public synchronized boolean isGrabbedBy(XClient client) {
        if (this.isGrabbed) {
            return this.grabbingClient == client;
        }
        return false;
    }

}
