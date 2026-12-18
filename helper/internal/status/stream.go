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
// A host that is stopping sends {"bye":true} and waits a moment for the guest to close the
// stream. Without it the guest would learn nothing: the tunnel goes away with the host's
// process, and the game would wait for its own timeout.
//
// The host's first ping may also carry "v":2, and a guest may then ask for the host's
// preflight instead of answering; see preflight.go.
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
	Bye   bool    `json:"bye,omitempty"`
	// V and Preflight belong to the preflight query; see preflight.go.
	V         int             `json:"v,omitempty"`
	Preflight json.RawMessage `json:"preflight,omitempty"`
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
	// Preflight returns the host's preflight as a JSON object, or nil while it has none.
	// A nil func means the host never has one.
	Preflight func() json.RawMessage
	// Admit is called once, when the guest has answered the first ping and the stream is
	// therefore a latency stream. Returning false ends the stream. Nil admits every stream.
	Admit func() bool
}

// Run pings over conn until ctx is done or the stream fails. A guest that stops answering
// ends the stream within Timeout, and one that sends anything else ends it after
// MaxStrayLines lines, whether or not they are well formed; nothing else in the helper
// waits on this stream. Once Run has returned it no longer changes conn's deadlines, so
// the caller may go on to use conn.
//
// A guest that asks for the preflight instead of answering the first ping gets it, within
// the same Timeout, and Run returns nil without Admit or Record having been called. That
// is the only way it returns nil.
func (p Pinger) Run(ctx context.Context, conn net.Conn) error {
	interval, timeout := p.Interval, p.Timeout
	if interval == nil {
		interval = Interval
	}
	if timeout == 0 {
		timeout = PingTimeout
	}
	interrupted := make(chan struct{})
	stop := context.AfterFunc(ctx, func() {
		defer close(interrupted)
		conn.SetDeadline(time.Now())
	})
	defer func() {
		if !stop() {
			<-interrupted
		}
	}()
	reader := bufio.NewReaderSize(conn, maxStreamLine)
	for n := 0; ; n++ {
		sequence := uint64(n)
		// One deadline covers the ping and everything read until its pong, so lines that
		// are not the awaited pong cannot extend the wait.
		conn.SetDeadline(time.Now().Add(timeout))
		if ctx.Err() != nil {
			return ctx.Err()
		}
		ping := streamMessage{Ping: &sequence, Relay: p.Relay()}
		// Only the first ping offers the preflight, and only it can be answered with a query.
		var preflight json.RawMessage
		if n == 0 && p.Preflight != nil {
			if preflight = p.Preflight(); preflight != nil {
				ping.V = ProtocolVersion
			}
		}
		sent := time.Now()
		if err := writeMessage(conn, ping); err != nil {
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
			if preflight != nil && message.asksForPreflight() {
				return answerPreflight(conn, preflight)
			}
			if stray++; stray > MaxStrayLines {
				return errStrayLines
			}
		}
		roundTrip := time.Since(sent)
		if n == 0 && p.Admit != nil && !p.Admit() {
			return errNotAdmitted
		}
		p.Record(sent, roundTrip)
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(interval(n)):
		}
	}
}

// ErrHostStopped is returned by Respond and Responder.Run when the host said that it is
// stopping.
var ErrHostStopped = errors.New("the host stopped sharing")

// Farewell tells the guest on a latency stream that the host is stopping, then waits until
// the guest has closed the stream or timeout has passed. The wait is what gets the line
// delivered: the caller is about to take the tunnel down, and whatever was written but not
// yet sent would go with it.
func Farewell(conn net.Conn, timeout time.Duration) {
	conn.SetDeadline(time.Now().Add(timeout))
	if err := writeMessage(conn, streamMessage{Bye: true}); err != nil {
		return
	}
	// Whatever the guest still sends, such as the answer to the last ping, is of no
	// interest; only the end of the stream is.
	_, _ = io.Copy(io.Discard, conn)
}

// Respond runs the guest's side of one latency stream until ctx is done, the stream fails,
// or the host says that it is stopping, which is ErrHostStopped. It answers every ping and
// passes on the relay name when the host sends a new one.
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
		if message.Bye {
			return ErrHostStopped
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
// without any having succeeded, so a guest of an older host stops trying, and
// ErrHostStopped as soon as the host says that it is stopping.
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
			err := Respond(ctx, conn, r.Relay)
			conn.Close()
			if errors.Is(err, ErrHostStopped) {
				return err
			}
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
