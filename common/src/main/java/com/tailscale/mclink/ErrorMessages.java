package com.tailscale.mclink;

import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Maps each failure code to the translated message that explains it to the player. This class
 * uses no Minecraft types; callers pass {@link Text#key()} and {@link Text#arguments()} to
 * {@code Component.translatable}.
 *
 * <p>A code comes either from an {@code error} event written by the Go helper or from the mod
 * itself. Every message says what happened and what the player can try. The raw detail behind a
 * failure is for the log only and never reaches a message, apart from the short
 * {@link HelperFailure#detail()} of the few codes whose {@link Message#usesDetail()} is true.
 */
public final class ErrorMessages {
    private ErrorMessages() {}

    // Reported by the Go helper; see helper/cmd/mclink-helper.
    public static final String USAGE = "usage";
    public static final String INVALID_INVITE = "invalid_invite";
    public static final String UNSUPPORTED_INVITE = "unsupported_invite";
    public static final String DERP_UNREACHABLE = "derp_unreachable";
    public static final String HOST_UNREACHABLE = "host_unreachable";
    public static final String HOST_STOPPED = "host_stopped";
    public static final String HELPER_FAILED = "helper_failed";
    /** Reported in a {@code udp} event and not an {@code error} event: the session carries on without UDP. */
    public static final String UDP_UNAVAILABLE = "udp_unavailable";
    public static final String HOST_OFFLINE = "host_offline";
    public static final String IDENTITY_CORRUPT = "identity_corrupt";
    public static final String IDENTITY_IO = "identity_io";
    public static final String IDENTITY_IN_USE = "identity_in_use";
    public static final String IDENTITY_OWNER_UNKNOWN = "identity_owner_unknown";
    public static final String RELAY_UNREACHABLE = "relay_unreachable";
    public static final String RELAY_RETIRED = "relay_retired";

    // Raised by the mod.
    public static final String UNEXPECTED_EXIT = "unexpected_exit";
    public static final String STARTUP_TIMEOUT = "startup_timeout";
    public static final String UNSUPPORTED_PLATFORM = "unsupported_platform";
    public static final String HELPER_CORRUPT = "helper_corrupt";
    public static final String EXTRACT_FAILED = "extract_failed";
    public static final String START_FAILED = "start_failed";
    public static final String PUBLISH_FAILED = "publish_failed";
    /** The host's settings may hold an allowlist and cannot be read, so the world is not shared. */
    public static final String HOST_SETTINGS_UNREADABLE = "host_settings_unreadable";

    /** The translation key for a code, and whether its text has a {@code %s} for a detail. */
    public record Message(String key, boolean usesDetail) {}

    /** A message ready to translate: the key and the arguments its text expects. */
    public record Text(String key, Object... arguments) {}

    private static final Message FALLBACK = new Message("mclink.error.unknown", true);
    /** Says only that something went wrong, for a failure with nothing printable to name it by. */
    private static final Message GENERIC = new Message("mclink.error.helper_failed", false);

    private static final Map<String, Message> MESSAGES = Map.ofEntries(
            // A usage error is a fault in the mod, so the player gets the same advice as for
            // any other internal failure.
            Map.entry(USAGE, GENERIC),
            Map.entry(HELPER_FAILED, GENERIC),
            Map.entry(INVALID_INVITE, new Message("mclink.error.invalid_invite", false)),
            Map.entry(UNSUPPORTED_INVITE, new Message("mclink.error.unsupported_invite", false)),
            Map.entry(DERP_UNREACHABLE, new Message("mclink.error.derp_unreachable", false)),
            Map.entry(HOST_UNREACHABLE, new Message("mclink.error.host_unreachable", false)),
            Map.entry(HOST_STOPPED, new Message("mclink.error.host_stopped", false)),
            Map.entry(UDP_UNAVAILABLE, new Message("mclink.error.udp_unavailable", false)),
            Map.entry(HOST_OFFLINE, new Message("mclink.error.host_offline", false)),
            Map.entry(IDENTITY_CORRUPT, new Message("mclink.error.identity_corrupt", false)),
            Map.entry(IDENTITY_IO, new Message("mclink.error.identity_io", false)),
            Map.entry(IDENTITY_IN_USE, new Message("mclink.error.identity_in_use", false)),
            Map.entry(IDENTITY_OWNER_UNKNOWN, new Message("mclink.error.identity_owner_unknown", false)),
            Map.entry(RELAY_UNREACHABLE, new Message("mclink.error.relay_unreachable", false)),
            Map.entry(RELAY_RETIRED, new Message("mclink.error.relay_retired", false)),
            Map.entry(UNEXPECTED_EXIT, new Message("mclink.error.unexpected_exit", false)),
            Map.entry(STARTUP_TIMEOUT, new Message("mclink.error.startup_timeout", false)),
            Map.entry(UNSUPPORTED_PLATFORM, new Message("mclink.error.unsupported_platform", true)),
            Map.entry(HELPER_CORRUPT, new Message("mclink.error.helper_corrupt", false)),
            Map.entry(EXTRACT_FAILED, new Message("mclink.error.extract_failed", false)),
            Map.entry(START_FAILED, new Message("mclink.error.start_failed", false)),
            Map.entry(PUBLISH_FAILED, new Message("mclink.error.publish_failed", false)),
            Map.entry(HOST_SETTINGS_UNREADABLE, new Message("mclink.error.host_settings_unreadable", false)));

    private static final Pattern PLAIN_CODE = Pattern.compile("[a-z0-9_]{1,40}");
    private static final int MAX_DETAIL_LENGTH = 40;

    /** Every code with a message of its own. Anything else gets the fallback. */
    public static Set<String> knownCodes() {
        return MESSAGES.keySet();
    }

    /** The message for {@code code}, or the generic fallback when the code is null or unknown. */
    public static Message forCode(String code) {
        return code == null ? FALLBACK : MESSAGES.getOrDefault(code, FALLBACK);
    }

    /** The fallback used for a code this build has no message for. */
    public static Message fallback() {
        return FALLBACK;
    }

    /**
     * The message and arguments for a failure. The fallback names the unknown code, so a
     * player's bug report can say which one it was. A message whose argument is missing or
     * unprintable gives way to the generic one, so the player never reads a placeholder.
     */
    public static Text describe(String code, String detail) {
        Message message = forCode(code);
        if (!message.usesDetail()) {
            return new Text(message.key());
        }
        String argument = message == FALLBACK ? printableCode(code) : printableDetail(detail);
        return argument == null ? new Text(GENERIC.key()) : new Text(message.key(), argument);
    }

    public static Text describe(HelperFailure failure) {
        return describe(failure.code(), failure.detail());
    }

    /**
     * The translation key of the sentence for a reason the invitation decoders reject text
     * with (see {@link InviteCode.Problem#reason()}). The join screen shows it before any
     * helper runs. The two reasons the helper has codes for share those codes' sentences, and
     * a reason this build does not know reads as an invitation that is not valid.
     */
    public static String forInviteProblem(String reason) {
        return switch (reason) {
            case "empty" -> "mclink.invite.empty";
            case "invalid_character" -> "mclink.invite.invalid_character";
            case "too_short" -> "mclink.invite.too_short";
            case "too_long" -> "mclink.invite.too_long";
            case "bad_checksum" -> "mclink.invite.bad_checksum";
            case "unknown_version" -> forCode(UNSUPPORTED_INVITE).key();
            default -> forCode(INVALID_INVITE).key();
        };
    }

    /** A code comes from another process, so only a plain identifier is echoed to the player. Null otherwise. */
    private static String printableCode(String code) {
        return code != null && PLAIN_CODE.matcher(code).matches() ? code : null;
    }

    /** The detail cut down to one short printable line, or null when nothing is left of it. */
    private static String printableDetail(String detail) {
        if (detail == null) {
            return null;
        }
        // The section sign starts a formatting code in Minecraft text.
        String printable = detail.replaceAll("[\\p{Cntrl}\u00a7]", " ").strip();
        if (printable.isEmpty()) {
            return null;
        }
        return printable.length() <= MAX_DETAIL_LENGTH ? printable : printable.substring(0, MAX_DETAIL_LENGTH - 1) + "…";
    }
}
