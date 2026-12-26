package com.winlator.cmod.xserver;

import com.winlator.cmod.xserver.events.Event;
import com.winlator.cmod.xserver.events.PropertyNotify;
import com.winlator.cmod.xserver.events.SelectionClear;
import com.winlator.cmod.xserver.events.SelectionEvent;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.concurrent.CountDownLatch;

/** Selection ownership and properties are guarded by WINDOW_MANAGER. */
public class SelectionManager implements XResourceManager.OnResourceLifecycleListener {
    private static final int CLIPBOARD = Atom.internAtom("CLIPBOARD");
    private static final int TARGETS = Atom.internAtom("TARGETS");
    private static final int UTF8 = Atom.internAtom("UTF8_STRING");
    private final HashMap<Integer, Selection> selections = new HashMap<>();
    private final Window root;
    private Clipboard clipboard;
    private long lastRefreshMs;

    public SelectionManager(WindowManager windowManager) {
        root = windowManager.rootWindow;
        windowManager.addOnResourceLifecycleListener(this);
    }

    public static class Selection {
        public Window owner;
        private XClient client;
    }

    // winex11.drv caches TARGETS for 2 s without XFixes. The text itself is requested
    // lazily on paste (WM_RENDERFORMAT). Wait only on the input worker, outside X locks.
    static final class Clipboard {
        final byte[] text;
        final CountDownLatch targetsRead = new CountDownLatch(1);
        final CountDownLatch textRead = new CountDownLatch(1);
        final long refreshDeadlineMs;
        Property targetsProperty, textProperty;

        Clipboard(String text, long refreshDeadlineMs) {
            this.text = text.getBytes(StandardCharsets.UTF_8);
            this.refreshDeadlineMs = refreshDeadlineMs;
        }
    }

    Clipboard publishClipboard(String text) {
        Selection previous = getSelection(CLIPBOARD);
        // An existing client owner gets SelectionClear and immediately re-queries us.
        long deadline = previous.client != null ? XServerClock.nowMillis() + 500L
            : lastRefreshMs == 0L ? 0L : lastRefreshMs + 2100L;
        setSelection(CLIPBOARD, root, null, XServerClock.currentTimestamp());
        return clipboard = new Clipboard(text, deadline);
    }

    boolean ownsClipboard(Clipboard value) {
        return clipboard == value;
    }

    public void setSelection(int atom, Window owner, XClient client, int timestamp) {
        Selection selection = getSelection(atom);
        if (selection.client != null && (owner == null || selection.client != client)) {
            int time = timestamp != 0 ? timestamp : XServerClock.currentTimestamp();
            selection.client.sendEvent(new SelectionClear(time, selection.owner, atom));
        }
        if (atom == CLIPBOARD && clipboard != null) {
            clipboard.targetsRead.countDown();
            clipboard.textRead.countDown();
            clipboard = null;
        }
        selection.owner = owner;
        selection.client = owner == null ? null : client;
    }

    public Selection getSelection(int atom) {
        return selections.computeIfAbsent(atom, ignored -> new Selection());
    }

    public Window getOwner(int atom) {
        if (atom == CLIPBOARD && lastRefreshMs == 0L) lastRefreshMs = XServerClock.nowMillis();
        return getSelection(atom).owner;
    }

    public void convertSelection(XClient client, Window requestor, int atom, int target, int property, int timestamp) {
        Selection selection = getSelection(atom);
        if (selection.client != null) {
            selection.client.sendEvent(new SelectionEvent(selection.owner, requestor.id, atom, target, property, timestamp));
            return;
        }

        Property result = null;
        if (atom == CLIPBOARD && clipboard != null) {
            int name = property != 0 ? property : target;
            if (target == TARGETS) {
                byte[] atoms = ByteBuffer.allocate(8).order(client.getOutputStream().buffer.order())
                    .putInt(TARGETS).putInt(UTF8).array();
                result = new Property(name, Atom.getId("ATOM"), Property.Format.INT_ARRAY, atoms);
                clipboard.targetsProperty = result;
            } else if (target == UTF8 || target == Atom.getId("TEXT")) {
                result = new Property(name, UTF8, Property.Format.BYTE_ARRAY, clipboard.text);
                clipboard.textProperty = result;
            }
        }
        if (result != null) {
            requestor.addProperty(result);
            requestor.sendEvent(Event.PROPERTY_CHANGE, new PropertyNotify(requestor, result.name, false));
        }
        // None on failure lets clients try another target without waiting for a timeout.
        client.sendEvent(new SelectionEvent(null, requestor.id, atom, target, result != null ? result.name : 0, timestamp));
    }

    public void onPropertyRead(Property property) {
        if (clipboard == null) return;
        if (property == clipboard.targetsProperty) {
            lastRefreshMs = XServerClock.nowMillis();
            clipboard.targetsRead.countDown();
        } else if (property == clipboard.textProperty) {
            clipboard.textRead.countDown();
        }
    }

    @Override
    public void onFreeResource(XResource resource) {
        for (Selection selection : selections.values()) {
            if (selection.owner == resource) {
                selection.owner = null;
                selection.client = null;
            }
        }
    }
}
