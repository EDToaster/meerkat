package main

import (
	"bufio"
	"context"
	"errors"
	"flag"
	"io"
	"slices"
	"strings"
	"sync"
)

// maxInviteLine bounds the line that carries an invitation on standard input.
const maxInviteLine = 64 << 10

var errInviteTooLong = errors.New("the invitation on standard input is too long")

// input is the helper's standard input. The mod uses it for three things: optionally to
// hand over an invitation as the first line, then for commands (readCommands), and
// throughout as the lifetime signal, since the helper stops when it closes.
//
// The invitation travels here rather than on the command line because a command line can
// be read by every user on the machine for as long as the process runs, and an invitation
// to a world with a permanent code stays valid until the host resets it.
//
// Everything is read through one buffered reader, so that a command that follows the
// invitation is not lost in a buffer of its own.
type input struct {
	reader *bufio.Reader
	stop   context.CancelFunc
	watch  sync.Once
	// rest consumes what follows the invitation until the input closes. It must return
	// when the input ends and wait on nothing else, or the helper would not stop.
	rest func(io.Reader)
}

func newInput(r io.Reader, stop context.CancelFunc) *input {
	return &input{
		reader: bufio.NewReaderSize(r, maxInviteLine),
		stop:   stop,
		rest:   func(r io.Reader) { _, _ = io.Copy(io.Discard, r) },
	}
}

// untilClosed hands whatever else arrives to rest and stops the helper once the input
// closes.
func (in *input) untilClosed() {
	in.watch.Do(func() {
		go func() {
			// Handed over as a plain reader: a consumer that sets its own line limit
			// with bufio would otherwise be given this larger buffer back.
			in.rest(struct{ io.Reader }{in.reader})
			in.stop()
		}()
	})
}

// firstLine returns the first line of input without its line ending. It must be called
// before untilClosed. An input that closes before a whole line arrives counts as the
// helper being stopped, and yields context.Canceled.
//
// If ctx ends first, the read is still in progress when firstLine returns and nothing else
// may use the input afterwards. The helper is stopping at that point, so nothing needs to.
func (in *input) firstLine(ctx context.Context) (string, error) {
	type result struct {
		line string
		err  error
	}
	done := make(chan result, 1)
	go func() {
		line, err := in.reader.ReadSlice('\n')
		done <- result{strings.TrimRight(string(line), "\r\n"), err}
	}()
	select {
	case <-ctx.Done():
		return "", ctx.Err()
	case got := <-done:
		switch {
		case errors.Is(got.err, bufio.ErrBufferFull):
			return "", errInviteTooLong
		case got.err != nil:
			in.stop()
			return "", context.Canceled
		}
		return got.line, nil
	}
}

// readInvite fills in the invitation from standard input unless the command line gave
// one, and then starts treating standard input as the lifetime signal. The lifetime reader
// starts only once the first line has been handed over, so the two never read at the same
// time. After a failure the helper reports the failure and exits without it.
func readInvite(ctx context.Context, stdin *input, encoded *string) (string, error) {
	if *encoded != "" {
		stdin.untilClosed()
		return "", nil
	}
	line, err := stdin.firstLine(ctx)
	if errors.Is(err, errInviteTooLong) {
		return "invalid_invite", err
	}
	if err != nil {
		return "", err
	}
	stdin.untilClosed()
	*encoded = strings.TrimSpace(line)
	return "", nil
}

// joinFromInput runs the join command for the mod: the invitation comes from the first
// line of standard input unless the command line already gave one.
func joinFromInput(ctx context.Context, out *eventWriter, stdin *input, args []string) (string, error) {
	fs := flag.NewFlagSet("join", flag.ContinueOnError)
	fs.SetOutput(io.Discard)
	encoded := fs.String("invite", "", "")
	if err := fs.Parse(args); err != nil {
		// runJoin reports what is wrong with the command line.
		stdin.untilClosed()
		return runJoin(ctx, out, args)
	}
	given := *encoded != ""
	if code, err := readInvite(ctx, stdin, encoded); err != nil {
		return code, err
	}
	if !given {
		args = append(slices.Clone(args), "--invite="+*encoded)
	}
	return runJoin(ctx, out, args)
}
