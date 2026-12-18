package main

import (
	"errors"

	"github.com/tailscale/mclink/helper/internal/invite"
)

// The mod turns each error code into a translated message for the player, so a code names
// a cause the player can act on. Every code needs an entry in the mod's ErrorMessages
// class; a unit test there reads the codes out of this package's source.

// inviteErrorCode classifies a failure to decode an invitation.
func inviteErrorCode(err error) string {
	if errors.Is(err, invite.ErrUnsupportedVersion) {
		// Well formed, but written by a build that uses another invitation format.
		return "unsupported_invite"
	}
	return "invalid_invite"
}

// hostUnreachable describes a joiner's failed dial through the tunnel. It is sent after
// the ready event: the relay address inside the invitation was usable, but the host never
// answered through it, which is what a stale invitation or an offline host looks like.
func hostUnreachable(err error) event {
	return event{Type: "error", Code: "host_unreachable", Message: "dial remote Minecraft port: " + err.Error()}
}

// hostStopped is sent by a joiner's helper when the host said that it is stopping, once the
// helper has ended the game's connection and just before it stops as well. The game would
// otherwise show a frozen world until its own timeout.
func hostStopped() event {
	return event{Type: "error", Code: "host_stopped", Message: "the host stopped sharing"}
}
