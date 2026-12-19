package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"testing"

	"github.com/tailscale/mclink/helper/internal/invite"
)

func encodeInvite(t *testing.T, payload string) string {
	t.Helper()
	return invite.LegacyPrefix + base64.RawURLEncoding.EncodeToString([]byte(payload))
}

func TestInviteErrorCode(t *testing.T) {
	t.Parallel()
	tests := []struct {
		name string
		err  error
		want string
	}{
		{"unsupported version", invite.ErrUnsupportedVersion, "unsupported_invite"},
		{"wrapped unsupported version", fmt.Errorf("decode: %w", invite.ErrUnsupportedVersion), "unsupported_invite"},
		{"anything else", errors.New("illegal base64 data"), "invalid_invite"},
	}
	for _, tt := range tests {
		if got := inviteErrorCode(tt.err); got != tt.want {
			t.Errorf("%s: inviteErrorCode = %q, want %q", tt.name, got, tt.want)
		}
	}
}

// runJoin must reject a bad invitation with the right code before it reports ready.
func TestRunJoinRejectsBadInvitations(t *testing.T) {
	t.Parallel()
	sampleCode := mustInvite(t, 301)
	mistyped := "j"
	if sampleCode[70] == 'j' {
		mistyped = "k"
	}
	tests := []struct {
		name   string
		invite string
		want   string
	}{
		{"empty", "", "invalid_invite"},
		{"wrong prefix", "hello", "invalid_invite"},
		{"not base64", invite.LegacyPrefix + "!!!", "invalid_invite"},
		{"not JSON", encodeInvite(t, "nope"), "invalid_invite"},
		{"no Tailcat token", encodeInvite(t, `{"version":1,"tailcat":"x"}`), "invalid_invite"},
		{"unparseable Tailcat token", encodeInvite(t, `{"version":1,"tailcat":"tc_not-a-token"}`), "invalid_invite"},
		{"newer version", encodeInvite(t, `{"version":2,"tailcat":"tc_x"}`), "unsupported_invite"},
		{"empty object", encodeInvite(t, `{}`), "invalid_invite"},
		{"null", encodeInvite(t, `null`), "invalid_invite"},
		{"version zero", encodeInvite(t, `{"version":0,"tailcat":"tc_x"}`), "invalid_invite"},
		{"negative version", encodeInvite(t, `{"version":-1,"tailcat":"tc_x"}`), "invalid_invite"},
		{"newer version without a token", encodeInvite(t, `{"version":2}`), "invalid_invite"},
		{"newer version with a damaged token", encodeInvite(t, `{"version":2,"tailcat":"x"}`), "invalid_invite"},
		{"mistyped code", sampleCode[:70] + mistyped + sampleCode[71:], "invalid_invite"},
		{"truncated code", sampleCode[:100], "invalid_invite"},
		{"another version mark", "3" + sampleCode[1:], "unsupported_invite"},
		{"another version mark and a character outside the alphabet", "3" + sampleCode[1:50] + "0" + sampleCode[51:], "invalid_invite"},
	}
	for _, tt := range tests {
		var out bytes.Buffer
		code, err := runJoin(context.Background(), newEventWriter(&out), []string{"--invite", tt.invite})
		if err == nil {
			t.Errorf("%s: runJoin succeeded", tt.name)
			continue
		}
		if code != tt.want {
			t.Errorf("%s: code = %q, want %q (error: %v)", tt.name, code, tt.want, err)
		}
		if out.Len() != 0 {
			t.Errorf("%s: runJoin wrote %q before failing", tt.name, out.String())
		}
	}
}

func TestRunHostRejectsBadArguments(t *testing.T) {
	t.Parallel()
	for _, args := range [][]string{{}, {"--target", "example.com:25565"}, {"--target", "10.0.0.1:25565"}, {"--bogus"}} {
		var out bytes.Buffer
		code, err := runHost(context.Background(), newEventWriter(&out), args)
		if err == nil || code != "usage" {
			t.Errorf("runHost(%q) = %q, %v; want a usage error", args, code, err)
		}
	}
}

func TestHostUnreachableEvent(t *testing.T) {
	t.Parallel()
	var out bytes.Buffer
	if err := newEventWriter(&out).send(hostUnreachable(context.DeadlineExceeded)); err != nil {
		t.Fatal(err)
	}
	var got map[string]string
	if err := json.Unmarshal(out.Bytes(), &got); err != nil {
		t.Fatalf("event is not one JSON object: %v", err)
	}
	if got["type"] != "error" || got["code"] != "host_unreachable" {
		t.Errorf("event = %v, want an error with code host_unreachable", got)
	}
	if !strings.Contains(got["message"], context.DeadlineExceeded.Error()) {
		t.Errorf("message %q does not carry the cause", got["message"])
	}
}
