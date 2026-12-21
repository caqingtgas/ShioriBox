package com.winlator.cmod.xserver.events;

import com.winlator.cmod.xserver.Window;

public final class FocusOut extends FocusEvent {
    public FocusOut(Detail detail, Window window, Mode mode) {
        super(10, detail, window, mode);
    }
}
