package status

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"reflect"
	"strings"
	"testing"
	"time"
)

var samplePreflight = Preflight{
	Minecraft: "1.21.1",
	Loader:    "fabric",
	Meerkat:   "0.1.0",
	Mods: []PreflightMod{
		{ID: "meerkat", Name: "Meerkat", Version: "0.1.0"},
		{ID: "voicechat", Name: "Simple Voice Chat", Version: "2.6.28"},
	},
}

func payloadOf(t *testing.T, p Preflight) json.RawMessage {
	t.Helper()
	payload, err := p.Payload()
	if err != nil {
		t.Fatal(err)
	}
	return payload
}

// hostRun is one Pinger run by a host that has the given preflight, or none when nil.
type hostRun struct {
	done     chan error
	admitted chan struct{}
	samples  chan time.Duration
}

func runHost(t *testing.T, conn net.Conn, preflight func() json.RawMessage) *hostRun {
	t.Helper()
	run := &hostRun{done: make(chan error, 1), admitted: make(chan struct{}, 8), samples: make(chan time.Duration, 64)}
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	go func() {
		run.done <- Pinger{
			Relay: func() string { return "Frankfurt" },
			Record: func(_ time.Time, d time.Duration) {
				select {
				case run.samples <- d:
				default:
				}
			},
			Interval:  func(int) time.Duration { return time.Millisecond },
			Timeout:   5 * time.Second,
			Preflight: preflight,
			Admit: func() bool {
				run.admitted <- struct{}{}
				return true
			},
		}.Run(ctx, conn)
	}()
	return run
}

func (r *hostRun) result(t *testing.T) error {
	t.Helper()
	select {
	case err := <-r.done:
		return err
	case <-time.After(10 * time.Second):
		t.Fatal("the host is still serving the stream")
		return nil
	}
}

func TestNewHostAnswersANewGuestsPreflightQuery(t *testing.T) {
	t.Parallel()
	host, guest := net.Pipe()
	defer host.Close()
	defer guest.Close()
	payload := payloadOf(t, samplePreflight)
	run := runHost(t, host, func() json.RawMessage { return payload })

	got, err := QueryPreflight(guest, 5*time.Second)
	if err != nil {
		t.Fatalf("QueryPreflight: %v", err)
	}
	if !reflect.DeepEqual(got, samplePreflight) {
		t.Fatalf("preflight = %+v, want %+v", got, samplePreflight)
	}
	if err := run.result(t); err != nil {
		t.Fatalf("the host's side ended with %v, want nil after an answered query", err)
	}
	if len(run.admitted) != 0 || len(run.samples) != 0 {
		t.Fatal("a preflight query was counted as a latency stream")
	}
	// The answer is the last thing the host says on the stream.
	host.Close()
	if line, err := bufio.NewReader(guest).ReadString('\n'); err == nil {
		t.Fatalf("the host wrote %q after the preflight", line)
	}
}

func TestOldHostIsLeftAfterItsFirstLine(t *testing.T) {
	t.Parallel()
	for name, first := range map[string]string{
		"a host from before preflights": `{"ping":0,"relay":"Frankfurt"}`,
		"a host that names version 1":   `{"ping":0,"v":1}`,
	} {
		t.Run(name, func(t *testing.T) {
			host, guest := net.Pipe()
			defer host.Close()
			// The old host writes its ping and then waits for a pong that never comes.
			received := script(t, host, first+"\n")
			start := time.Now()
			_, err := QueryPreflight(guest, time.Minute)
			if !errors.Is(err, ErrNoPreflight) {
				t.Fatalf("QueryPreflight = %v, want ErrNoPreflight", err)
			}
			if took := time.Since(start); took > 5*time.Second {
				t.Fatalf("the guest took %v to give up on a host without preflights", took)
			}
			guest.Close()
			select {
			case sent := <-received:
				if sent != "" {
					t.Fatalf("the guest sent %q to a host that does not know the query", sent)
				}
			case <-time.After(10 * time.Second):
				t.Fatal("the guest's stream never closed")
			}
		})
	}
}

// oldGuest answers pings the way a helper from before preflights does: it reads only the
// fields it knows and never asks for anything.
func oldGuest(conn net.Conn, relay chan<- string) {
	reader := bufio.NewReader(conn)
	for {
		line, err := reader.ReadBytes('\n')
		if err != nil {
			return
		}
		var message struct {
			Ping  *uint64 `json:"ping,omitempty"`
			Relay string  `json:"relay,omitempty"`
			Bye   bool    `json:"bye,omitempty"`
		}
		if json.Unmarshal(line, &message) != nil || message.Ping == nil {
			return
		}
		select {
		case relay <- message.Relay:
		default:
		}
		fmt.Fprintf(conn, `{"pong":%d}`+"\n", *message.Ping)
	}
}

func TestOldGuestOfANewHostMeasuresAsBefore(t *testing.T) {
	t.Parallel()
	host, guest := net.Pipe()
	defer host.Close()
	defer guest.Close()
	payload := payloadOf(t, samplePreflight)
	run := runHost(t, host, func() json.RawMessage { return payload })
	relay := make(chan string, 1)
	go oldGuest(guest, relay)

	for range 3 {
		select {
		case <-run.samples:
		case err := <-run.done:
			t.Fatalf("the latency stream of an old guest ended: %v", err)
		case <-time.After(10 * time.Second):
			t.Fatal("no round trip was measured for an old guest")
		}
	}
	if name := <-relay; name != "Frankfurt" {
		t.Fatalf("the old guest was told relay %q", name)
	}
	if len(run.admitted) != 1 {
		t.Fatalf("the stream was admitted %d times, want once", len(run.admitted))
	}
}

func TestNewGuestsLatencyStreamIsUnchangedByTheOffer(t *testing.T) {
	t.Parallel()
	host, guest := net.Pipe()
	defer host.Close()
	defer guest.Close()
	payload := payloadOf(t, samplePreflight)
	run := runHost(t, host, func() json.RawMessage { return payload })
	relay := make(chan string, 1)
	go Respond(context.Background(), guest, func(name string) { relay <- name })
	select {
	case <-run.samples:
	case <-time.After(10 * time.Second):
		t.Fatal("no round trip was measured")
	}
	if name := <-relay; name != "Frankfurt" {
		t.Fatalf("relay = %q", name)
	}
}

// firstLines returns the host's first n lines, answering each ping.
func firstLines(t *testing.T, guest net.Conn, n int) []string {
	t.Helper()
	reader := bufio.NewReader(guest)
	var lines []string
	for i := range n {
		guest.SetDeadline(time.Now().Add(10 * time.Second))
		line, err := reader.ReadString('\n')
		if err != nil {
			t.Fatalf("reading the host's line %d: %v", i, err)
		}
		lines = append(lines, strings.TrimSpace(line))
		fmt.Fprintf(guest, `{"pong":%d}`+"\n", i)
	}
	return lines
}

func TestOnlyTheFirstPingOffersThePreflight(t *testing.T) {
	t.Parallel()
	host, guest := net.Pipe()
	defer host.Close()
	defer guest.Close()
	payload := payloadOf(t, samplePreflight)
	runHost(t, host, func() json.RawMessage { return payload })
	lines := firstLines(t, guest, 2)
	if want := `{"ping":0,"relay":"Frankfurt","v":2}`; lines[0] != want {
		t.Errorf("first line = %s, want %s", lines[0], want)
	}
	if want := `{"ping":1,"relay":"Frankfurt"}`; lines[1] != want {
		t.Errorf("second line = %s, want %s", lines[1], want)
	}
}

func TestHostWithoutAPreflightOffersNone(t *testing.T) {
	t.Parallel()
	for name, preflight := range map[string]func() json.RawMessage{
		"no source":       nil,
		"nothing yet set": func() json.RawMessage { return nil },
	} {
		t.Run(name, func(t *testing.T) {
			host, guest := net.Pipe()
			defer host.Close()
			defer guest.Close()
			run := runHost(t, host, preflight)
			reader := bufio.NewReader(guest)
			line, err := reader.ReadString('\n')
			if err != nil {
				t.Fatal(err)
			}
			if want := `{"ping":0,"relay":"Frankfurt"}` + "\n"; line != want {
				t.Fatalf("first line = %q, want %q", line, want)
			}
			// A query all the same is a line that means nothing, and the pong still counts.
			fmt.Fprint(guest, `{"preflight":true}`+"\n"+`{"pong":0}`+"\n")
			select {
			case <-run.samples:
			case err := <-run.done:
				t.Fatalf("the stream ended: %v", err)
			case <-time.After(10 * time.Second):
				t.Fatal("the pong after an unanswered query was not counted")
			}
		})
	}
}

func TestPreflightQueryAfterTheFirstPongIsNotAnswered(t *testing.T) {
	t.Parallel()
	host, guest := net.Pipe()
	defer host.Close()
	defer guest.Close()
	payload := payloadOf(t, samplePreflight)
	run := runHost(t, host, func() json.RawMessage { return payload })
	reader := bufio.NewReader(guest)
	if _, err := reader.ReadString('\n'); err != nil {
		t.Fatal(err)
	}
	fmt.Fprint(guest, `{"pong":0}`+"\n")
	second, err := reader.ReadString('\n')
	if err != nil || !strings.Contains(second, `"ping":1`) {
		t.Fatalf("second line = %q, %v", second, err)
	}
	go func() {
		for range MaxStrayLines + 1 {
			fmt.Fprint(guest, `{"preflight":true}`+"\n")
		}
	}()
	if err := run.result(t); !errors.Is(err, errStrayLines) {
		t.Fatalf("the stream ended with %v, want the stray line limit", err)
	}
	guest.SetReadDeadline(time.Now().Add(100 * time.Millisecond))
	if line, err := reader.ReadString('\n'); err == nil {
		t.Fatalf("a query on a latency stream was answered with %d bytes", len(line))
	}
}

func TestStreamThatIsNotAdmittedEnds(t *testing.T) {
	t.Parallel()
	host, guest := net.Pipe()
	defer host.Close()
	defer guest.Close()
	done := make(chan error, 1)
	samples := 0
	go func() {
		done <- Pinger{
			Relay:   func() string { return "" },
			Record:  func(time.Time, time.Duration) { samples++ },
			Timeout: 5 * time.Second,
			Admit:   func() bool { return false },
		}.Run(context.Background(), host)
	}()
	go Respond(context.Background(), guest, func(string) {})
	select {
	case err := <-done:
		if !errors.Is(err, errNotAdmitted) || samples != 0 {
			t.Fatalf("err = %v with %d samples, want the stream refused before any sample", err, samples)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("a stream that was not admitted was kept")
	}
}

func TestParsePreflightCleansWhatItKeeps(t *testing.T) {
	t.Parallel()
	long := strings.Repeat("n", 3*MaxPreflightText)
	got, err := ParsePreflight([]byte(`{"type":"preflight","minecraft":" 1.21.1\n","loader":"fab\u00a7cric\u0000","meerkat":"0.1.0","future":[1,2],
		"mods":[
			{"id":"voicechat","name":"Simple\tVoice \u001b[31mChat","version":"2.6.28","extra":true},
			{"id":"voicechat","name":"A second one","version":"9"},
			{"id":"","name":"No ID","version":"1"},
			{"id":"\u0007","name":"Nothing printable","version":"1"},
			{"id":"` + long + `","name":"` + long + `","version":"` + long + `"},
			{"id":"only-id"}
		]}`))
	if err != nil {
		t.Fatal(err)
	}
	cut := strings.Repeat("n", MaxPreflightText)
	want := Preflight{Minecraft: "1.21.1", Loader: "fabcric", Meerkat: "0.1.0", Mods: []PreflightMod{
		{ID: "voicechat", Name: "SimpleVoice [31mChat", Version: "2.6.28"},
		{ID: cut, Name: cut, Version: cut},
		{ID: "only-id"},
	}}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got  %+v\nwant %+v", got, want)
	}
}

func TestParsePreflightKeepsAtMostTheMaximumOfMods(t *testing.T) {
	t.Parallel()
	var mods []PreflightMod
	for i := range MaxPreflightMods + 40 {
		mods = append(mods, PreflightMod{ID: fmt.Sprintf("mod%d", i), Version: "1"})
	}
	encoded, err := json.Marshal(Preflight{Minecraft: "1.21.1", Mods: mods})
	if err != nil {
		t.Fatal(err)
	}
	got, err := ParsePreflight(encoded)
	if err != nil {
		t.Fatal(err)
	}
	if len(got.Mods) != MaxPreflightMods || got.Mods[MaxPreflightMods-1].ID != fmt.Sprintf("mod%d", MaxPreflightMods-1) {
		t.Fatalf("kept %d mods, want the first %d", len(got.Mods), MaxPreflightMods)
	}
}

func TestParsePreflightRefusesWhatItCannotUse(t *testing.T) {
	t.Parallel()
	for name, encoded := range map[string]string{
		"not JSON":            `{"minecraft":`,
		"not an object":       `["1.21.1"]`,
		"mods not a list":     `{"minecraft":"1.21.1","mods":"voicechat"}`,
		"a mod not an object": `{"mods":["voicechat"]}`,
		"a number for text":   `{"minecraft":1.21}`,
	} {
		if got, err := ParsePreflight([]byte(encoded)); err == nil {
			t.Errorf("%s: parsed as %+v", name, got)
		} else if strings.Contains(err.Error(), "voicechat") || strings.Contains(err.Error(), "1.21") {
			t.Errorf("%s: the error quotes the input: %v", name, err)
		}
	}
	// A preflight without mods is one of a game without mods.
	got, err := ParsePreflight([]byte(`{"minecraft":"1.21.1","mods":null}`))
	if err != nil || got.Mods == nil || len(got.Mods) != 0 {
		t.Fatalf("no mods: %+v, %v", got, err)
	}
	if payload := payloadOf(t, got); !strings.Contains(string(payload), `"mods":[]`) {
		t.Fatalf("payload = %s, want an empty list of mods", payload)
	}
}

// fullPreflight is as large as the limits on mods and text allow, which is more than the
// limit on the whole.
func fullPreflight() Preflight {
	p := Preflight{Minecraft: "1.21.1", Loader: "fabric", Meerkat: "0.1.0"}
	for i := range MaxPreflightMods {
		text := fmt.Sprintf("%04d", i) + strings.Repeat("x", MaxPreflightText-4)
		p.Mods = append(p.Mods, PreflightMod{ID: text, Name: text, Version: text})
	}
	return p
}

func TestOversizedPreflightIsRefused(t *testing.T) {
	t.Parallel()
	full := fullPreflight()
	if _, err := full.Payload(); !errors.Is(err, ErrPreflightTooLarge) {
		t.Fatalf("Payload of a full preflight = %v, want ErrPreflightTooLarge", err)
	}
	encoded, err := json.Marshal(full)
	if err != nil {
		t.Fatal(err)
	}
	if len(encoded) <= MaxPreflightPayload {
		t.Fatalf("the test's preflight is only %d bytes", len(encoded))
	}
	if _, err := ParsePreflight(encoded); !errors.Is(err, ErrPreflightTooLarge) {
		t.Fatalf("ParsePreflight of %d bytes = %v, want ErrPreflightTooLarge", len(encoded), err)
	}
	// The largest preflight that is accepted fits the line that carries it.
	if MaxPreflightPayload+len(`{"preflight":}`)+1 > MaxPreflightLine {
		t.Fatal("the largest payload does not fit the line")
	}
}

// answerWith plays a host that offers a preflight and answers the query with the given
// bytes, whatever they are.
func answerWith(t *testing.T, answer []byte) net.Conn {
	t.Helper()
	host, guest := net.Pipe()
	t.Cleanup(func() { host.Close(); guest.Close() })
	go func() {
		fmt.Fprint(host, `{"ping":0,"v":2}`+"\n")
		if _, err := bufio.NewReader(host).ReadString('\n'); err != nil {
			return
		}
		host.SetWriteDeadline(time.Now().Add(10 * time.Second))
		host.Write(answer)
	}()
	return guest
}

func TestGuestRefusesAnAnswerThatIsNotAPreflight(t *testing.T) {
	t.Parallel()
	large := fullPreflight()
	large.Mods = large.Mods[:260] // above the payload limit, below the line limit
	tooLarge, err := json.Marshal(large)
	if err != nil {
		t.Fatal(err)
	}
	if len(tooLarge) <= MaxPreflightPayload || len(tooLarge)+16 >= MaxPreflightLine {
		t.Fatalf("the test's payload is %d bytes", len(tooLarge))
	}
	for name, answer := range map[string]string{
		"a goodbye":                   `{"bye":true}` + "\n",
		"another ping":                `{"ping":1}` + "\n",
		"not JSON":                    "\x00\xff\n",
		"a preflight that is a list":  `{"preflight":["x"]}` + "\n",
		"the query echoed":            `{"preflight":true}` + "\n",
		"a payload over the limit":    `{"preflight":` + string(tooLarge) + "}\n",
		"a line over the limit":       `{"preflight":{"minecraft":"` + strings.Repeat("x", MaxPreflightLine) + `"}}` + "\n",
		"a line that never ends":      strings.Repeat("x", 2*MaxPreflightLine),
		"an answer that stops midway": `{"preflight":{"minecraft":"1.2`,
	} {
		t.Run(name, func(t *testing.T) {
			guest := answerWith(t, []byte(answer))
			start := time.Now()
			got, err := QueryPreflight(guest, 500*time.Millisecond)
			if err == nil {
				t.Fatalf("accepted as %+v", got)
			}
			if errors.Is(err, ErrNoPreflight) {
				t.Fatal("a host that offered a preflight and sent something else counts as having none to offer")
			}
			if took := time.Since(start); took > 5*time.Second {
				t.Fatalf("took %v", took)
			}
		})
	}
}

func TestGuestAcceptsTheLargestPreflight(t *testing.T) {
	t.Parallel()
	// Grow a preflight until one more mod would not fit.
	p := Preflight{Minecraft: "1.21.1", Loader: "fabric", Meerkat: "0.1.0"}
	for _, mod := range fullPreflight().Mods {
		p.Mods = append(p.Mods, mod)
		if _, err := p.Payload(); err != nil {
			p.Mods = p.Mods[:len(p.Mods)-1]
			break
		}
	}
	payload := payloadOf(t, p)
	if len(payload) < MaxPreflightPayload-512 {
		t.Fatalf("the test's payload is only %d bytes", len(payload))
	}
	host, guest := net.Pipe()
	defer host.Close()
	defer guest.Close()
	run := runHost(t, host, func() json.RawMessage { return payload })
	got, err := QueryPreflight(guest, 5*time.Second)
	if err != nil || !reflect.DeepEqual(got, p) {
		t.Fatalf("a preflight of %d bytes: %v", len(payload), err)
	}
	if err := run.result(t); err != nil {
		t.Fatal(err)
	}
}

func TestPreflightQueryEndsAtItsDeadline(t *testing.T) {
	t.Parallel()
	for name, greet := range map[string]string{
		"a host that says nothing":      "",
		"a host that offers and stalls": `{"ping":0,"v":2}` + "\n",
		"a first line that is too long": `{"ping":0,"v":2,"relay":"` + strings.Repeat("x", 2*maxStreamLine) + `"}` + "\n",
	} {
		t.Run(name, func(t *testing.T) {
			host, guest := net.Pipe()
			defer host.Close()
			defer guest.Close()
			go func() {
				host.Write([]byte(greet))
				// Reads the query, if one comes, and never answers it.
				buffer := make([]byte, 256)
				for {
					if _, err := host.Read(buffer); err != nil {
						return
					}
				}
			}()
			start := time.Now()
			_, err := QueryPreflight(guest, 200*time.Millisecond)
			if err == nil || errors.Is(err, ErrNoPreflight) {
				t.Fatalf("err = %v, want a failure of the stream", err)
			}
			if took := time.Since(start); took > 2*time.Second {
				t.Fatalf("the query took %v with a timeout of 200ms", took)
			}
		})
	}
}
