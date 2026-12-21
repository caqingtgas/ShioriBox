package com.winlator.cmod.xserver.events;

import com.winlator.cmod.xserver.Window;

public final class FocusIn extends FocusEvent {
    public FocusIn(Detail detail, Window window, Mode mode) {
        super(9, detail, window, mode);
    }
}
