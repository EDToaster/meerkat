package status

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"time"
)

// The latency stream is one extra TCP stream per guest, opened by the guest's helper to the
// host's status port. Each side writes one JSON object per line. The host sends
// {"ping":N,"relay":"<region name>"} and the guest answers {"pong":N}. The host times the
// round trip; the guest learns the relay's display name, which its invitation does not
// carry. Unknown fields are ignored so either side can add to this later.
//
// Neither side trusts the other. A line is short, a ping is answered within a deadline, and
// each side accepts only a few more lines than the exchange needs before it drops the
// stream, so the other helper cannot make this one parse without end.

const (
	// maxStreamLine bounds a line from the other helper, which is not trusted.
	maxStreamLine = 512
	// PingTimeout is how long the host waits for the answer to one ping.
	PingTimeout = 5 * time.Second
	// IdleTimeout is how long the guest waits for the next ping before giving up on the
	// stream. It is well above the slowest ping interval.
	IdleTimeout = 30 * time.Second
	// maxRelayName bounds the relay name a guest accepts from the host.
	maxRelayName = 64
	// MaxStrayLines is how many lines other than the awaited answer the host puts up with
	// while it waits for one pong. A guest has no reason to send any.
	MaxStrayLines = 4
	// MaxLinesPerInterval is how many lines a guest reads from the host within one
	// FastInterval. The host sends one per ping, so this leaves room for a few extras.
	MaxLinesPerInterval = 8
)

var (
	errStrayLines   = errors.New("the guest sent too many lines that are not the awaited pong")
	errTooManyLines = errors.New("the host sent more lines than the latency stream needs")
)

type streamMessage struct {
	Ping  *uint64 `json:"ping,omitempty"`
	Pong  *uint64 `json:"pong,omitempty"`
	Relay string  `json:"relay,omitempty"`
}

func readMessage(r *bufio.Reader) (streamMessage, error) {
	var message streamMessage
	line, err := r.ReadSlice('\n')
	if err != nil {
		if errors.Is(err, bufio.ErrBufferFull) {
			return message, errors.New("status stream line is too long")
		}
		return message, err
	}
	if err := json.Unmarshal(line, &message); err != nil {
		return message, fmt.Errorf("status stream line is not JSON: %w", err)
	}
	return message, nil
}

func writeMessage(w io.Writer, message streamMessage) error {
	line, err := json.Marshal(message)
	if err != nil {
		return err
	}
	_, err = w.Write(append(line, '\n'))
	return err
}

// Pinger is the host's side of a latency stream.
type Pinger struct {
	// Relay returns the relay name to pass along. It may return an empty string while the
	// name is not known.
	Relay func() string
	// Record receives each measured round trip and the time its ping was sent.
	Record func(sent time.Time, roundTrip time.Duration)
	// Interval returns how long to wait after the ping with the given zero-based index.
	// Nil means the package's Interval.
	Interval func(n int) time.Duration
	// Timeout is how long to wait for the answer to one ping. Zero means PingTimeout.
	Timeout time.Duration
}

// Run pings over conn until ctx is done or the stream fails. A guest that stops answering
// ends the stream within Timeout, and one that sends anything else ends it after
// MaxStrayLines lines, whether or not they are well formed; nothing else in the helper
// waits on this stream.
func (p Pinger) Run(ctx context.Context, conn net.Conn) error {
	interval, timeout := p.Interval, p.Timeout
	if interval == nil {
		interval = Interval
	}
	if timeout == 0 {
		timeout = PingTimeout
	}
	stop := context.AfterFunc(ctx, func() { conn.SetDeadline(time.Now()) })
	defer stop()
	reader := bufio.NewReaderSize(conn, maxStreamLine)
	for n := 0; ; n++ {
		sequence := uint64(n)
		// One deadline covers the ping and everything read until its pong, so lines that
		// are not the awaited pong cannot extend the wait.
		conn.SetDeadline(time.Now().Add(timeout))
		if ctx.Err() != nil {
			return ctx.Err()
		}
		sent := time.Now()
		if err := writeMessage(conn, streamMessage{Ping: &sequence, Relay: p.Relay()}); err != nil {
			return err
		}
		for stray := 0; ; {
			message, err := readMessage(reader)
			if err != nil {
				return err
			}
			if message.Pong != nil && *message.Pong == sequence {
				break
			}
			if stray++; stray > MaxStrayLines {
				return errStrayLines
			}
		}
		p.Record(sent, time.Since(sent))
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(interval(n)):
		}
	}
}

// Respond runs the guest's side of one latency stream until ctx is done or the stream
// fails. It answers every ping and passes on the relay name when the host sends a new one.
// A host that sends more than MaxLinesPerInterval lines within a FastInterval ends the
// stream, whatever the lines say.
func Respond(ctx context.Context, conn net.Conn, relay func(string)) error {
	stop := context.AfterFunc(ctx, func() { conn.SetDeadline(time.Now()) })
	defer stop()
	reader := bufio.NewReaderSize(conn, maxStreamLine)
	named := ""
	var windowStart time.Time
	lines := 0
	for {
		conn.SetDeadline(time.Now().Add(IdleTimeout))
		if ctx.Err() != nil {
			return ctx.Err()
		}
		message, err := readMessage(reader)
		if err != nil {
			return err
		}
		if now := time.Now(); now.Sub(windowStart) >= FastInterval {
			windowStart, lines = now, 0
		}
		if lines++; lines > MaxLinesPerInterval {
			return errTooManyLines
		}
		if name := cleanName(message.Relay); name != "" && name != named {
			named = name
			relay(name)
		}
		if message.Ping == nil {
			continue
		}
		if err := writeMessage(conn, streamMessage{Pong: message.Ping}); err != nil {
			return err
		}
	}
}

// ErrNoLatencyStream is returned by Responder.Run when the host never accepted a latency
// stream, as a host running an older helper does not.
var ErrNoLatencyStream = errors.New("the host does not offer a latency stream")

const (
	// RetryDelay is how long a guest waits before opening a new latency stream after one
	// failed or ended.
	RetryDelay = 5 * time.Second
	// MaxDialFailures is how many attempts in a row may fail before a guest that never got
	// a latency stream stops asking for one.
	MaxDialFailures = 3
)

// Responder keeps the guest's side of the latency stream going for a whole session.
type Responder struct {
	// Dial opens a new stream to the host's status port. It must give up on its own after
	// a bounded time.
	Dial func(ctx context.Context) (net.Conn, error)
	// Relay receives the relay name whenever the host sends one.
	Relay func(string)
	// RetryDelay overrides the package's RetryDelay when not zero.
	RetryDelay time.Duration
}

// Run opens a latency stream and answers on it, reopening it when it ends, until ctx is
// done. It returns ErrNoLatencyStream once MaxDialFailures attempts in a row have failed
// without any having succeeded, so a guest of an older host stops trying.
func (r Responder) Run(ctx context.Context) error {
	delay := r.RetryDelay
	if delay == 0 {
		delay = RetryDelay
	}
	connected := false
	for failures := 0; ; {
		conn, err := r.Dial(ctx)
		if err != nil {
			failures++
			if !connected && failures >= MaxDialFailures {
				return ErrNoLatencyStream
			}
		} else {
			connected = true
			failures = 0
			_ = Respond(ctx, conn, r.Relay)
			conn.Close()
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(delay):
		}
	}
}

// cleanName keeps a relay name short and printable. It comes from the host and ends up on
// the guest's screen.
func cleanName(name string) string {
	clean := make([]rune, 0, len(name))
	for _, r := range name {
		if r < 0x20 || r == 0x7f || r == '\u00a7' {
			continue
		}
		if clean = append(clean, r); len(clean) == maxRelayName {
			break
		}
	}
	return string(clean)
}
