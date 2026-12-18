package com.tailscale.mclink;

import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

/**
 * A failure to start the helper or to keep it running, tagged with a code that
 * {@link ErrorMessages} can explain to the player. {@link #getMessage()} is the raw cause and
 * belongs in the log, never on screen.
 */
public final class HelperFailure extends IOException {
    private final String code;
    private final String detail;

    public HelperFailure(String code, String message) {
        this(code, null, message, null);
    }

    public HelperFailure(String code, String message, Throwable cause) {
        this(code, null, message, cause);
    }

    /** @param detail a short value that is safe to show the player, for codes whose message uses one */
    public HelperFailure(String code, String detail, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.detail = detail;
    }

    public String code() { return code; }

    /** A short value to show inside the message, or null. */
    public String detail() { return detail; }

    /**
     * Finds the coded failure behind an exception from a share or join attempt, looking through
     * the wrappers that futures add. Anything without a code becomes a generic helper failure.
     */
    public static HelperFailure of(Throwable error) {
        Throwable cause = error;
        for (int depth = 0; cause != null && depth < 16; depth++, cause = cause.getCause()) {
            if (cause instanceof HelperFailure failure) {
                return failure;
            }
            if (cause instanceof TimeoutException) {
                return new HelperFailure(ErrorMessages.STARTUP_TIMEOUT, "the helper did not become ready in time", error);
            }
        }
        return new HelperFailure(ErrorMessages.HELPER_FAILED, String.valueOf(error), error);
    }

    /** Whether an attempt ended because it was stopped on purpose, which is not a failure to report. */
    public static boolean isCancellation(Throwable error) {
        Throwable cause = error;
        for (int depth = 0; cause != null && depth < 16; depth++, cause = cause.getCause()) {
            if (cause instanceof CancellationException) {
                return true;
            }
        }
        return false;
    }
}
