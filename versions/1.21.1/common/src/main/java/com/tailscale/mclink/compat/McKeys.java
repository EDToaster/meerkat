package com.tailscale.mclink.compat;

/**
 * The key and mouse-button codes that the {@code on...} hooks of {@link McScreen},
 * {@link McWidget} and {@link McEditBox} receive: GLFW's codes, which every supported version
 * uses. They are literals rather than references to {@code GLFW} so that they stay
 * compile-time constants, which shared code relies on in {@code switch} labels.
 */
public final class McKeys {
    public static final int SPACE = 32;
    public static final int ESCAPE = 256;
    public static final int ENTER = 257;
    public static final int TAB = 258;
    public static final int DOWN = 264;
    public static final int UP = 265;
    public static final int PAGE_UP = 266;
    public static final int PAGE_DOWN = 267;
    public static final int HOME = 268;
    public static final int END = 269;
    public static final int KP_ENTER = 335;
    /** The primary mouse button. */
    public static final int MOUSE_LEFT = 0;

    private McKeys() {}
}
