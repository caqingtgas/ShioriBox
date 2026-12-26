package com.winlator.cmod.xserver;

import android.util.SparseArray;

import com.winlator.cmod.core.XServerTelemetry;
import com.winlator.cmod.xconnector.XInputStream;
import com.winlator.cmod.xserver.errors.BadIdChoice;
import com.winlator.cmod.xserver.errors.BadMatch;
import com.winlator.cmod.xserver.errors.XRequestError;
import com.winlator.cmod.xserver.events.ConfigureNotify;
import com.winlator.cmod.xserver.events.ConfigureRequest;
import com.winlator.cmod.xserver.events.DestroyNotify;
import com.winlator.cmod.xserver.events.Event;
import com.winlator.cmod.xserver.events.Expose;
import com.winlator.cmod.xserver.events.FocusEvent;
import com.winlator.cmod.xserver.events.FocusEvent.Detail;
import com.winlator.cmod.xserver.events.FocusIn;
import com.winlator.cmod.xserver.events.FocusOut;
import com.winlator.cmod.xserver.events.MapNotify;
import com.winlator.cmod.xserver.events.MapRequest;
import com.winlator.cmod.xserver.events.ResizeRequest;
import com.winlator.cmod.xserver.events.UnmapNotify;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public class WindowManager extends XResourceManager {
    public enum FocusRevertTo {NONE, POINTER_ROOT, PARENT}
    public final Window rootWindow;
    public final int defaultColormap;
    private final SparseArray<Window> windows = new SparseArray<>();
    public final DrawableManager drawableManager;
    private Window focusedWindow;
    private boolean focusIsPointerRoot;
    private FocusRevertTo focusRevertTo = FocusRevertTo.NONE;
    private Pointer focusPointer;
    private long lastFocusChangeTime;
    private long focusRequestCount;
    private long focusChangeCount;
    private final CopyOnWriteArrayList<OnWindowModificationListener> onWindowModificationListeners = new CopyOnWriteArrayList<>();

    public interface OnWindowModificationListener {
        default void onMapWindow(Window window) {}

        default void onUnmapWindow(Window window) {}

        default void onUnmapWindow(Window window, boolean focusReverted) {
            onUnmapWindow(window);
        }
        
        default void onDestroyWindow(Window window) {}

        default void onChangeWindowZOrder(Window window) {}

        default void onUpdateWindowContent(Window window) {}

        default void onUpdateWindowGeometry(Window window, boolean resized) {}

        default void onUpdateWindowAttributes(Window window, Bitmask mask) {}

        default void onModifyWindowProperty(Window window, Property property) {}
    }

    public WindowManager(ScreenInfo screenInfo, DrawableManager drawableManager) {
        this.drawableManager = drawableManager;
        int id = IDGenerator.generate();
        defaultColormap = IDGenerator.generate();
        Drawable drawable = drawableManager.createDrawable(id, screenInfo.width, screenInfo.height, drawableManager.getVisual());
        rootWindow = new Window(id, drawable, 0, 0, screenInfo.width, screenInfo.height, null);
        rootWindow.attributes.setColormap(defaultColormap);
        rootWindow.attributes.setMapped(true);
        windows.put(id, rootWindow);
    }

    public Window getWindow(int id) {
        return windows.get(id);
    }

    public Window findWindowWithProcessId(int processId) {
        for (int i = 0; i < windows.size(); i++) {
            Window window = windows.valueAt(i);
            if (window != null && window.getProcessId() == processId) return window;
        }
        return null;
    }

    public void destroyWindow(int id) {
        Window window = getWindow(id);
        if (window != null && rootWindow.id != id) {
            // Revert focus before any descendant is detached or its listeners are freed.
            unmapWindow(window);
            if (!focusIsPointerRoot && focusedWindow != null &&
                (window == focusedWindow || window.isAncestorOf(focusedWindow))) {
                revertFocus(findFocusPointerWindow());
            }
            removeAllSubwindowsAndWindow(window);
            triggerOnDestroyWindow(window);
        }
    }

    private void removeAllSubwindowsAndWindow(Window window) {
        List<Window> children = new ArrayList<>(window.getChildren());
        for (Window child : children) removeAllSubwindowsAndWindow(child);

        Window parent = window.getParent();
        window.sendEvent(Event.STRUCTURE_NOTIFY, new DestroyNotify(window, window));
        parent.sendEvent(Event.SUBSTRUCTURE_NOTIFY, new DestroyNotify(parent, window));
        windows.remove(window.id);
        if (window.isInputOutput()) drawableManager.removeDrawable(window.getContent().id);
        triggerOnFreeResourceListener(window);
        parent.removeChild(window);
    }

    public void mapWindow(Window window) {
        if (!window.attributes.isMapped()) {
            Window parent = window.getParent();
            if (!parent.hasEventListenerFor(Event.SUBSTRUCTURE_REDIRECT) || window.attributes.isOverrideRedirect()) {
                window.attributes.setMapped(true);
                window.sendEvent(Event.STRUCTURE_NOTIFY, new MapNotify(window, window));
                parent.sendEvent(Event.SUBSTRUCTURE_NOTIFY, new MapNotify(parent, window));
                window.sendEvent(Event.EXPOSURE, new Expose(window));
                triggerOnMapWindow(window);
            }
            else {
                XServerTelemetry.log("X11-WM", "mapWindow -> MapRequest winId=" + window.id + " parentId=" + parent.id +
                    " geom=(" + window.getX() + "," + window.getY() + "," + window.getWidth() + "x" + window.getHeight() + ")");
                parent.sendEvent(Event.SUBSTRUCTURE_REDIRECT, new MapRequest(parent, window));
            }
        }
    }

    public void unmapWindow(Window window) {
        if (rootWindow.id != window.id && window.attributes.isMapped()) {
            boolean focusReverted = window == focusedWindow || window.isAncestorOf(focusedWindow);
            Window previousPointerWindow = focusReverted ? findFocusPointerWindow() : null;
            window.attributes.setMapped(false);
            Window parent = window.getParent();
            window.sendEvent(Event.STRUCTURE_NOTIFY, new UnmapNotify(window, window));
            parent.sendEvent(Event.SUBSTRUCTURE_NOTIFY, new UnmapNotify(parent, window));
            if (focusReverted) revertFocus(previousPointerWindow);
            triggerOnUnmapWindow(window, focusReverted);
        }
    }

    public Window getFocusedWindow() {
        return focusedWindow;
    }

    public int getFocusWindowId() {
        return focusId(focusedWindow, focusIsPointerRoot);
    }

    public FocusRevertTo getFocusRevertTo() {
        return focusRevertTo;
    }

    void attachFocusPointer(Pointer pointer) {
        focusPointer = pointer;
    }

    public void setFocus(Window window, FocusRevertTo revertTo) {
        setFocus(window, revertTo, false, XServerClock.nowMillis());
    }

    void setFocus(Window window, FocusRevertTo revertTo, boolean takeFocus, long changeTimeMillis) {
        lastFocusChangeTime = Math.max(lastFocusChangeTime, changeTimeMillis);
        changeFocus(window, false, revertTo, null, takeFocus);
    }

    public void setFocus(Window window, FocusRevertTo revertTo, int timestamp) {
        setFocusFromRequest(window, false, revertTo, timestamp);
    }

    public void setFocusPointerRoot(FocusRevertTo revertTo, int timestamp) {
        setFocusFromRequest(rootWindow, true, revertTo, timestamp);
    }

    private void setFocusFromRequest(Window window, boolean pointerRoot, FocusRevertTo revertTo, int timestamp) {
        int oldWinId = getFocusWindowId();
        long now = XServerClock.nowMillis();
        // Resolve the 32-bit monotonic server timestamp near now across wrap without skipping drift.
        long requestedTime = timestamp == 0 ? now : now + (timestamp - (int)now);
        boolean accepted = timestamp == 0 || (requestedTime >= lastFocusChangeTime && requestedTime <= now);
        long count = ++focusRequestCount;
        if (count <= 30 || count % 50 == 0) {
            XServerTelemetry.log("X11-FOCUS", "SetInputFocus oldWinId=" + oldWinId +
                " newWinId=" + (accepted ? focusId(window, pointerRoot) : oldWinId) +
                " requestedWinId=" + focusId(window, pointerRoot) + " revertTo=" + revertTo +
                " takeFocus=false accepted=" + accepted);
        }
        if (accepted) {
            lastFocusChangeTime = requestedTime;
            changeFocus(window, pointerRoot, revertTo, null, false);
        }
    }

    public void revertFocus() {
        revertFocus(null);
    }

    private void revertFocus(Window previousPointerWindow) {
        if (focusedWindow == null || focusIsPointerRoot) return;

        switch (focusRevertTo) {
            case NONE:
                changeFocus(null, false, FocusRevertTo.NONE, previousPointerWindow, false);
                break;
            case POINTER_ROOT:
                changeFocus(rootWindow, true, FocusRevertTo.POINTER_ROOT, previousPointerWindow, false);
                break;
            case PARENT:
                Window ancestor = focusedWindow.getParent();
                while (ancestor != null && ancestor.getMapState() != Window.MapState.VIEWABLE) {
                    ancestor = ancestor.getParent();
                }
                changeFocus(ancestor != null ? ancestor : rootWindow, false, FocusRevertTo.NONE,
                    previousPointerWindow, false);
                break;
        }
    }

    private static int focusId(Window window, boolean pointerRoot) {
        return pointerRoot ? 1 : window != null ? window.id : 0;
    }

    private Window findFocusPointerWindow() {
        Window window = focusPointer != null
            ? findPointWindow(focusPointer.getClampedX(), focusPointer.getClampedY()) : null;
        return window != null ? window : rootWindow;
    }

    private void changeFocus(Window window, boolean pointerRoot, FocusRevertTo revertTo,
                             Window previousPointerWindow, boolean takeFocus) {
        Window oldWindow = focusedWindow;
        boolean oldPointerRoot = focusIsPointerRoot;
        focusRevertTo = revertTo;
        if (oldWindow == window && oldPointerRoot == pointerRoot) return;

        focusedWindow = window;
        focusIsPointerRoot = pointerRoot;
        Window pointerWindow = findFocusPointerWindow();
        Window oldPointerWindow = previousPointerWindow != null ? previousPointerWindow : pointerWindow;

        // PointerRoot uses rootWindow for keyboard routing, but is a distinct protocol focus.
        if (oldPointerRoot || pointerRoot || oldWindow == null || window == null) {
            sendSpecialFocusTransition(oldWindow, oldPointerRoot, oldPointerWindow, window, pointerRoot, pointerWindow);
        }
        else {
            sendWindowFocusTransition(oldWindow, oldPointerWindow, window, pointerWindow);
        }

        long count = ++focusChangeCount;
        if (count <= 30 || count % 50 == 0) {
            XServerTelemetry.log("X11-FOCUS", "FocusChange oldWinId=" + focusId(oldWindow, oldPointerRoot) +
                " newWinId=" + focusId(window, pointerRoot) + " revertTo=" + revertTo + " takeFocus=" + takeFocus);
        }
    }

    private void sendSpecialFocusTransition(Window oldWindow, boolean oldPointerRoot, Window oldPointerWindow,
                                            Window window, boolean pointerRoot, Window pointerWindow) {
        if (oldPointerRoot || oldWindow == null) {
            if (oldPointerRoot) sendFocusOutPath(oldPointerWindow, null, Detail.POINTER);
            sendFocusOut(rootWindow, oldPointerRoot ? Detail.POINTER_ROOT : Detail.NONE);
        }
        else {
            if (oldWindow.isAncestorOf(oldPointerWindow)) {
                sendFocusOutPath(oldPointerWindow, oldWindow, Detail.POINTER);
            }
            sendFocusOut(oldWindow, Detail.NONLINEAR);
            sendFocusOutPath(oldWindow.getParent(), null, Detail.NONLINEAR_VIRTUAL);
        }

        if (pointerRoot || window == null) {
            sendFocusIn(rootWindow, pointerRoot ? Detail.POINTER_ROOT : Detail.NONE);
            if (pointerRoot) sendFocusInPath(pointerWindow, null, Detail.POINTER);
        }
        else {
            sendFocusInPath(window.getParent(), null, Detail.NONLINEAR_VIRTUAL);
            sendFocusIn(window, Detail.NONLINEAR);
            if (window.isAncestorOf(pointerWindow)) {
                sendFocusInPath(pointerWindow, window, Detail.POINTER);
            }
        }
    }

    private static void sendWindowFocusTransition(Window oldWindow, Window oldPointerWindow,
                                                  Window window, Window pointerWindow) {
        if (window.isAncestorOf(oldWindow)) {
            sendFocusOut(oldWindow, Detail.ANCESTOR);
            sendFocusOutPath(oldWindow.getParent(), window, Detail.VIRTUAL);
            sendFocusIn(window, Detail.INFERIOR);
            if (window.isAncestorOf(pointerWindow) && !sameBranch(oldWindow, pointerWindow)) {
                sendFocusInPath(pointerWindow, window, Detail.POINTER);
            }
        }
        else if (oldWindow.isAncestorOf(window)) {
            if (oldWindow.isAncestorOf(oldPointerWindow) && !sameBranch(window, oldPointerWindow)) {
                sendFocusOutPath(oldPointerWindow, oldWindow, Detail.POINTER);
            }
            sendFocusOut(oldWindow, Detail.INFERIOR);
            sendFocusInPath(window.getParent(), oldWindow, Detail.VIRTUAL);
            sendFocusIn(window, Detail.ANCESTOR);
        }
        else {
            HashSet<Window> oldAncestors = new HashSet<>();
            for (Window ancestor = oldWindow.getParent(); ancestor != null; ancestor = ancestor.getParent()) {
                oldAncestors.add(ancestor);
            }
            Window common = window.getParent();
            while (common != null && !oldAncestors.contains(common)) common = common.getParent();

            if (oldWindow.isAncestorOf(oldPointerWindow)) {
                sendFocusOutPath(oldPointerWindow, oldWindow, Detail.POINTER);
            }
            sendFocusOut(oldWindow, Detail.NONLINEAR);
            sendFocusOutPath(oldWindow.getParent(), common, Detail.NONLINEAR_VIRTUAL);
            sendFocusInPath(window.getParent(), common, Detail.NONLINEAR_VIRTUAL);
            sendFocusIn(window, Detail.NONLINEAR);
            if (window.isAncestorOf(pointerWindow)) {
                sendFocusInPath(pointerWindow, window, Detail.POINTER);
            }
        }
    }

    private static boolean sameBranch(Window a, Window b) {
        return a == b || a.isAncestorOf(b) || b.isAncestorOf(a);
    }

    private static void sendFocusOutPath(Window start, Window stop, Detail detail) {
        for (Window window = start; window != null && window != stop; window = window.getParent()) {
            sendFocusOut(window, detail);
        }
    }

    private static void sendFocusInPath(Window start, Window stop, Detail detail) {
        ArrayList<Window> path = new ArrayList<>();
        for (Window window = start; window != null && window != stop; window = window.getParent()) {
            path.add(window);
        }
        for (int i = path.size() - 1; i >= 0; i--) sendFocusIn(path.get(i), detail);
    }

    // This server implements pointer grabs, not keyboard grabs.
    private static void sendFocusOut(Window window, Detail detail) {
        window.sendEvent(Event.FOCUS_CHANGE, new FocusOut(detail, window, FocusEvent.Mode.NORMAL));
    }

    private static void sendFocusIn(Window window, Detail detail) {
        window.sendEvent(Event.FOCUS_CHANGE, new FocusIn(detail, window, FocusEvent.Mode.NORMAL));
    }

    public Window createWindow(int id, Window parent, short x, short y, short width, short height, WindowAttributes.WindowClass windowClass, Visual visual, byte depth, XClient client) throws XRequestError {
        if (windows.indexOfKey(id) >= 0) throw new BadIdChoice(id);

        boolean isInputOutput = false;
        switch (windowClass) {
            case COPY_FROM_PARENT:
                depth = (depth != 0 || !parent.isInputOutput()) ? depth : parent.getContent().visual.depth;
                isInputOutput = parent.isInputOutput();
                break;
            case INPUT_OUTPUT:
                if (parent.isInputOutput()) {
                    depth = depth == 0 ? parent.getContent().visual.depth : depth;
                    isInputOutput = true;
                } else throw new BadMatch();
                break;
            case INPUT_ONLY:
                isInputOutput = false;
                break;
        }

        if (isInputOutput) {
            visual = visual == null ? parent.getContent().visual : visual;
            if (depth != visual.depth) throw new BadMatch();
        }

        Drawable drawable = null;
        if (isInputOutput) {
            drawable = drawableManager.createDrawable(id, width, height, visual);
            if (drawable == null) throw new BadIdChoice(id);
        }

        final Window window = new Window(id, drawable, x, y, width, height, client);
        window.attributes.setWindowClass(windowClass);
        if (drawable != null) drawable.setOnDrawListener(() -> triggerOnUpdateWindowContent(window));
        windows.put(id, window);
        parent.addChild(window);
        triggerOnCreateResourceListener(window);
        return window;
    }

    private void changeWindowGeometry(Window window, short x, short y, short width, short height) {
        boolean resized = window.getWidth() != width || window.getHeight() != height;
        if (resized && window.hasEventListenerFor(Event.RESIZE_REDIRECT)) {
            window.sendEvent(Event.SUBSTRUCTURE_REDIRECT, new ResizeRequest(window, width, height));
            width = window.getWidth();
            height = window.getHeight();
            resized = false;
        }

        if (resized && window.isInputOutput()) {
            Drawable oldContent = window.getContent();
            drawableManager.removeDrawable(oldContent.id);
            Drawable newContent = drawableManager.createDrawable(oldContent.id, width, height, oldContent.visual);
            newContent.setOnDrawListener(() -> triggerOnUpdateWindowContent(window));
            window.setContent(newContent);
        }

        if (resized || window.getX() != x || window.getY() != y) {
            window.setX(x);
            window.setY(y);
            window.setWidth(width);
            window.setHeight(height);
            triggerOnUpdateWindowGeometry(window, resized);
        }

        if (resized && window.isInputOutput() && window.attributes.isMapped()) {
            window.sendEvent(new Expose(window));
        }
    }

    private void changeWindowZOrder(Window.StackMode stackMode, Window window, Window sibling) {
        Window parent = window.getParent();
        switch (stackMode) {
            case ABOVE:
                parent.moveChildAbove(window, sibling);
                break;
            case BELOW:
                parent.moveChildBelow(window, sibling);
                break;
        }
        triggerOnChangeWindowZOrder(window);
    }

    public void configureWindow(Window window, Bitmask valueMask, XInputStream inputStream) {
        short x = window.getX();
        short y = window.getY();
        short width = window.getWidth();
        short height = window.getHeight();
        short borderWidth = window.getBorderWidth();
        Window sibling = null;
        Window.StackMode stackMode = null;

        for (int index : valueMask) {
            switch (index) {
                case Window.FLAG_X:
                    x = (short)inputStream.readInt();
                    break;
                case Window.FLAG_Y:
                    y = (short)inputStream.readInt();
                    break;
                case Window.FLAG_WIDTH:
                    width = (short)inputStream.readInt();
                    break;
                case Window.FLAG_HEIGHT:
                    height = (short)inputStream.readInt();
                    break;
                case Window.FLAG_BORDER_WIDTH:
                    borderWidth = (short)inputStream.readInt();
                    break;
                case Window.FLAG_SIBLING:
                    sibling = getWindow(inputStream.readInt());
                    break;
                case Window.FLAG_STACK_MODE:
                    stackMode = Window.StackMode.values()[inputStream.readInt()];
                    break;
            }
        }

        Window parent = window.getParent();
        boolean overrideRedirect = window.attributes.isOverrideRedirect();
        if (!parent.hasEventListenerFor(Event.SUBSTRUCTURE_REDIRECT) || overrideRedirect) {
            changeWindowGeometry(window, x, y, width, height);

            window.setBorderWidth(borderWidth);
            if (stackMode != null) changeWindowZOrder(stackMode, window, sibling);

            Window previousSibling = window.previousSibling();
            window.sendEvent(Event.STRUCTURE_NOTIFY, new ConfigureNotify(window, window, previousSibling, x, y, width, height, borderWidth, overrideRedirect));
            parent.sendEvent(Event.SUBSTRUCTURE_NOTIFY, new ConfigureNotify(parent, window, previousSibling, x, y, width, height, borderWidth, overrideRedirect));
        }
        else parent.sendEvent(Event.SUBSTRUCTURE_REDIRECT, new ConfigureRequest(parent, window, window.previousSibling(), x, y, width, height, borderWidth, stackMode, valueMask));
    }

    public void reparentWindow(Window window, Window parent) {
        reparentWindow(window, parent, window.getX(), window.getY());
    }

    public void reparentWindow(Window window, Window parent, short x, short y) {
        if (window == parent || window.isAncestorOf(parent)) return;

        boolean focusInSubtree = !focusIsPointerRoot && focusedWindow != null &&
            (focusedWindow == window || window.isAncestorOf(focusedWindow));
        Window previousPointerWindow = focusInSubtree ? findFocusPointerWindow() : null;

        Window oldParent = window.getParent();
        if (oldParent != null) oldParent.removeChild(window);
        parent.addChild(window);
        window.setX(x);
        window.setY(y);
        if (focusInSubtree && focusedWindow.getMapState() != Window.MapState.VIEWABLE) {
            revertFocus(previousPointerWindow);
        }
        if (window.attributes.isMapped()) triggerOnUpdateWindowGeometry(window, false);
    }

    public Window findPointWindow(short rootX, short rootY) {
        return findPointWindow(rootWindow, rootX, rootY);
    }

    private Window findPointWindow(Window window, short rootX, short rootY) {
        if (!(window.attributes.isMapped() && window.containsPoint(rootX, rootY))) return null;
        Window child = window.getChildByCoords(rootX, rootY);
        return child != null ? findPointWindow(child, rootX, rootY) : window;
    }

    public void addOnWindowModificationListener(OnWindowModificationListener onWindowModificationListener) {
        // Preserve reverse registration order. A snapshot iterator also tolerates concurrent
        // Surface removal while an asynchronous Present is notifying content listeners.
        onWindowModificationListeners.add(0, onWindowModificationListener);
    }

    public void removeOnWindowModificationListener(OnWindowModificationListener onWindowModificationListener) {
        onWindowModificationListeners.remove(onWindowModificationListener);
    }

    private void triggerOnMapWindow(Window window) {
        for (OnWindowModificationListener listener : onWindowModificationListeners) {
            listener.onMapWindow(window);
        }
    }

    private void triggerOnUnmapWindow(Window window, boolean focusReverted) {
        for (OnWindowModificationListener listener : onWindowModificationListeners) {
            listener.onUnmapWindow(window, focusReverted);
        }
    }

    public void triggerOnDestroyWindow(Window window) {
        for (OnWindowModificationListener listener : onWindowModificationListeners) {
            listener.onDestroyWindow(window);
        }
    }

    private void triggerOnChangeWindowZOrder(Window window) {
        for (OnWindowModificationListener listener : onWindowModificationListeners) {
            listener.onChangeWindowZOrder(window);
        }
    }

    protected void triggerOnUpdateWindowContent(Window window) {
        for (OnWindowModificationListener listener : onWindowModificationListeners) {
            listener.onUpdateWindowContent(window);
        }
    }

    protected void triggerOnUpdateWindowGeometry(Window window, boolean resized) {
        for (OnWindowModificationListener listener : onWindowModificationListeners) {
            listener.onUpdateWindowGeometry(window, resized);
        }
    }

    public void triggerOnUpdateWindowAttributes(Window window, Bitmask mask) {
        for (OnWindowModificationListener listener : onWindowModificationListeners) {
            listener.onUpdateWindowAttributes(window, mask);
        }
    }

    public void triggerOnModifyWindowProperty(Window window, Property property) {
        for (OnWindowModificationListener listener : onWindowModificationListeners) {
            listener.onModifyWindowProperty(window, property);
        }
    }

    
}
