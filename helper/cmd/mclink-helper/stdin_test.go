package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// stopped reports whether the helper was told to stop within a short wait.
func stopped(ctx context.Context) bool {
	select {
	case <-ctx.Done():
		return true
	case <-time.After(2 * time.Second):
		return false
	}
}

func TestInviteIsReadFromFirstLineOfInput(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	reader, writer := io.Pipe()
	in := newInput(reader, cancel)
	go io.WriteString(writer, "  mcl1_example\r\n")

	encoded := ""
	if code, err := readInvite(ctx, in, &encoded); err != nil {
		t.Fatalf("readInvite: %s: %v", code, err)
	}
	if encoded != "mcl1_example" {
		t.Fatalf("invitation = %q, want the first line without white space", encoded)
	}
	if ctx.Err() != nil {
		t.Fatal("the helper was stopped although its input is still open")
	}
	// After the invitation, the input is only the lifetime signal.
	go io.WriteString(writer, "ignored\n")
	writer.Close()
	if !stopped(ctx) {
		t.Fatal("closing the input after the invitation did not stop the helper")
	}
}

// A command the mod writes straight after the invitation arrives in the same read, so it
// must come out of the reader that returned the invitation.
func TestInputAfterInviteReachesItsConsumer(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	in := newInput(strings.NewReader("mcl1_example\n{\"type\":\"later\"}\n"), cancel)
	rest := make(chan string, 1)
	in.rest = func(r io.Reader) {
		got, _ := io.ReadAll(r)
		rest <- string(got)
	}

	encoded := ""
	if code, err := readInvite(ctx, in, &encoded); err != nil {
		t.Fatalf("readInvite: %s: %v", code, err)
	}
	if encoded != "mcl1_example" {
		t.Fatalf("invitation = %q, want the first line", encoded)
	}
	select {
	case got := <-rest:
		if got != "{\"type\":\"later\"}\n" {
			t.Fatalf("what followed the invitation arrived as %q", got)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("what followed the invitation was never handed over")
	}
	if !stopped(ctx) {
		t.Fatal("the end of the input did not stop the helper")
	}
}

// The mod may send the UDP ports right behind the invitation. They are read by the same
// reader as any other command, with the command's own line limit and not the
// invitation's, and the end of the input still stops the helper.
func TestCommandsAfterInviteAreApplied(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	reader, writer := io.Pipe()
	in := newInput(reader, cancel)
	ports := newPortsWatch()
	in.rest = func(r io.Reader) { readCommands(r, ports) }
	overlong := `{"type":"udp","ports":[24454],"pad":"` + strings.Repeat("a", maxControlLine) + `"}`
	go io.WriteString(writer, "mcl1_example\n"+overlong+"\n"+`{"type":"udp","ports":[24455],"voice":24455}`+"\n")

	encoded := ""
	if code, err := readInvite(ctx, in, &encoded); err != nil {
		t.Fatalf("readInvite: %s: %v", code, err)
	}
	if encoded != "mcl1_example" {
		t.Fatalf("invitation = %q, want the first line", encoded)
	}
	want := newPortList([]int{24455}, 24455)
	deadline := time.After(2 * time.Second)
	for {
		list, changed := ports.get()
		if list.equal(want) {
			break
		}
		if len(list.ports) != 0 {
			t.Fatalf("ports = %v, want only those of the command that fits in a line", list.ports)
		}
		select {
		case <-changed:
		case <-deadline:
			t.Fatal("the command after the invitation was never applied")
		}
	}
	if ctx.Err() != nil {
		t.Fatal("the helper was stopped although its input is still open")
	}
	writer.Close()
	if !stopped(ctx) {
		t.Fatal("closing the input after a command did not stop the helper")
	}
}

func TestInviteFlagLeavesInputAsLifetimeSignal(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	reader, writer := io.Pipe()
	in := newInput(reader, cancel)

	encoded := "mcl1_from_flag"
	if code, err := readInvite(ctx, in, &encoded); err != nil {
		t.Fatalf("readInvite: %s: %v", code, err)
	}
	if encoded != "mcl1_from_flag" {
		t.Fatalf("invitation = %q, want the one from the flag", encoded)
	}
	writer.Close()
	if !stopped(ctx) {
		t.Fatal("closing the input did not stop the helper")
	}
}

func TestInputClosedBeforeInviteStopsQuietly(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	in := newInput(strings.NewReader("mcl1_cut_off"), cancel)

	encoded := ""
	_, err := readInvite(ctx, in, &encoded)
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("err = %v, want context.Canceled so that no error event is sent", err)
	}
	if encoded != "" {
		t.Fatalf("a line without an ending was used as the invitation: %q", encoded)
	}
	if !stopped(ctx) {
		t.Fatal("the helper was not stopped")
	}
}

func TestOverlongInviteLineIsRejected(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	in := newInput(strings.NewReader(strings.Repeat("a", maxInviteLine+1)+"\n"), cancel)

	encoded := ""
	code, err := readInvite(ctx, in, &encoded)
	if code != "invalid_invite" || err == nil {
		t.Fatalf("readInvite = %q, %v; want invalid_invite", code, err)
	}
}

func TestInterruptWhileWaitingForInvite(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithCancel(context.Background())
	reader, _ := io.Pipe()
	in := newInput(reader, cancel)
	cancel()

	encoded := ""
	if _, err := readInvite(ctx, in, &encoded); !errors.Is(err, context.Canceled) {
		t.Fatalf("err = %v, want context.Canceled", err)
	}
}

// soleReader is an input that never delivers anything and notes when a second read starts
// while one is still waiting, which is what two readers of one input look like.
type soleReader struct {
	reading  atomic.Int32
	overlap  atomic.Bool
	released chan struct{}
}

func (r *soleReader) Read([]byte) (int, error) {
	if r.reading.Add(1) > 1 {
		r.overlap.Store(true)
	}
	defer r.reading.Add(-1)
	<-r.released
	return 0, io.EOF
}

// An interrupt arrives while the helper still waits for the invitation. The read of the
// first line is then still in progress, so the lifetime reader must not start on the same
// input.
func TestLifetimeReaderDoesNotStartDuringFirstRead(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithCancel(context.Background())
	reader := &soleReader{released: make(chan struct{})}
	defer close(reader.released)
	in := newInput(reader, cancel)

	failed := make(chan error, 1)
	go func() {
		encoded := ""
		_, err := readInvite(ctx, in, &encoded)
		failed <- err
	}()
	for reader.reading.Load() == 0 {
		time.Sleep(time.Millisecond)
	}
	cancel()
	if err := <-failed; !errors.Is(err, context.Canceled) {
		t.Fatalf("err = %v, want context.Canceled", err)
	}
	// A second reader would have reached the input by now.
	time.Sleep(50 * time.Millisecond)
	if reader.overlap.Load() {
		t.Fatal("a second read of standard input started while the first was still waiting")
	}
}

// A malformed invitation from standard input is reported like one from the flag, and the
// event does not repeat the invitation.
func TestJoinReportsBadInviteFromInput(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	var events bytes.Buffer
	in := newInput(strings.NewReader("mcl1_not-a-real-invitation\n"), cancel)

	code, err := joinFromInput(ctx, newEventWriter(&events), in, nil)
	if code != "invalid_invite" || err == nil {
		t.Fatalf("joinFromInput = %q, %v; want invalid_invite", code, err)
	}
	if strings.Contains(err.Error(), "not-a-real-invitation") {
		t.Fatalf("the error repeats the invitation: %v", err)
	}
	if events.Len() != 0 {
		var e event
		_ = json.Unmarshal(events.Bytes(), &e)
		t.Fatalf("unexpected event %+v", e)
	}
}
