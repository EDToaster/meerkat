package com.tailscale.mclink.compat;

import com.mojang.blaze3d.platform.InputConstants;

/** Minecraft 26.4 events use SDL scancodes and one-based button numbers. */
public final class McKeys {
    public static final int SPACE = InputConstants.KEY_SPACE;
    public static final int ESCAPE = InputConstants.KEY_ESCAPE;
    public static final int ENTER = InputConstants.KEY_RETURN;
    public static final int TAB = InputConstants.KEY_TAB;
    public static final int DOWN = InputConstants.KEY_DOWN;
    public static final int UP = InputConstants.KEY_UP;
    public static final int PAGE_UP = InputConstants.KEY_PAGEUP;
    public static final int PAGE_DOWN = InputConstants.KEY_PAGEDOWN;
    public static final int HOME = InputConstants.KEY_HOME;
    public static final int END = InputConstants.KEY_END;
    public static final int KP_ENTER = InputConstants.KEY_NUMPADENTER;
    public static final int MOUSE_LEFT = InputConstants.MOUSE_BUTTON_LEFT;

    private McKeys() {}
}
