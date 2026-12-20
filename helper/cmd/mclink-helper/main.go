package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"os/signal"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/tailscale/mclink/helper/internal/relay"
	"github.com/tailscale/mclink/helper/internal/status"
	"github.com/tailscale/tailcat"
	"tailscale.com/wgengine/filter"
)

const (
	virtualPort    = 25565
	maxConnections = 64
)

type event struct {
	Type    string `json:"type"`
	Mode    string `json:"mode,omitempty"`
	Invite  string `json:"invite,omitempty"`
	Address string `json:"address,omitempty"`
	Code    string `json:"code,omitempty"`
	Message string `json:"message,omitempty"`
	// Ports, Busy and Voice belong to the udp event: the UDP ports being carried, the
	// ones that could not be, and which port among them is for voice chat.
	Ports []int `json:"ports,omitempty"`
	Busy  []int `json:"busy,omitempty"`
	Voice int   `json:"voice,omitempty"`
}

type eventWriter struct {
	mu  sync.Mutex
	enc *json.Encoder
	// statusEnded is set when the helper's last events begin; see endStatus.
	statusEnded atomic.Bool
}

func newEventWriter(w io.Writer) *eventWriter { return &eventWriter{enc: json.NewEncoder(w)} }
func (w *eventWriter) send(e any) error {
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.enc.Encode(e)
}

func main() {
	ignoreBrokenPipe()
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	runCommand(ctx, os.Args[1:])
}

// runCommand serves one session on the process's standard streams. Only the
// standalone executable handles interrupt and termination signals; the child JVM owns
// those. A broken pipe is ignored on both paths: the shared library enters here without
// main, in a child JVM whose stdout is just as much a pipe the mod may close.
func runCommand(parent context.Context, args []string) {
	ignoreBrokenPipe()
	log.SetFlags(log.Ldate | log.Ltime | log.Lmicroseconds)
	out := newEventWriter(os.Stdout)
	ctx, cancel := context.WithCancel(parent)
	defer cancel()
	stdin := newInput(os.Stdin, cancel)
	stdin.rest = func(r io.Reader) { readCommands(r, stdinUDPPorts) }

	if len(args) == 0 {
		_ = out.send(event{Type: "error", Code: "usage", Message: "expected host, join, probe or reset command"})
		return
	}
	var code string
	var err error
	switch args[0] {
	case "host":
		stdin.untilClosed()
		code, err = runHost(ctx, out, args[1:])
	case "join":
		code, err = joinFromInput(ctx, out, stdin, args[1:])
	case "probe":
		code, err = runProbe(ctx, out, stdin, args[1:])
	case "reset":
		code, err = runReset(out, args[1:])
	default:
		code, err = "usage", errors.New("unknown command")
	}
	out.endStatus()
	exitIfOutputStalls()
	if err != nil && !errors.Is(err, context.Canceled) {
		_ = out.send(event{Type: "error", Code: code, Message: err.Error()})
	}
	if out.send(event{Type: "stopped"}) == nil {
		// Everything has been written. The JVM may take its time to exit from here.
		outputFinished()
	}
}

func runHost(ctx context.Context, out *eventWriter, args []string) (string, error) {
	fs := flag.NewFlagSet("host", flag.ContinueOnError)
	fs.SetOutput(io.Discard)
	target := fs.String("target", "", "loopback Minecraft address")
	udp := fs.String("udp", "", "UDP ports to forward to loopback, as PORT or PORT=TARGET, comma-separated")
	var source identitySource
	fs.StringVar(&source.file, "identity", "", "file that holds a permanent identity")
	fs.StringVar(&source.world, "world", "", "world folder whose permanent identity to use")
	fs.StringVar(&source.store, "identities", "", "folder that holds the identities of this game's worlds")
	if err := fs.Parse(args); err != nil {
		return "usage", err
	}
	if (source.world == "") != (source.store == "") || (source.file != "" && source.world != "") {
		return "usage", errors.New("give --world with --identities, or --identity alone")
	}
	if *target == "" {
		return "usage", errors.New("--target is required")
	}
	if err := validateLoopbackTarget(*target); err != nil {
		return "usage", err
	}
	udpMappings, err := parseUDPFlag(*udp)
	if err != nil {
		return "usage", err
	}

	relays, relayNames := rememberingRelayNames(relayMapFrom(relayMapURL, true))
	session, code, err := startHostSession(ctx, hostStartupBudget, source, relays, relay.Probe)
	if err != nil {
		return code, err
	}
	// Deferred before the server is, so the identity is given up after the server has closed.
	defer session.close()
	server := &tailcat.Server{Logf: tailcatLogf(), Key: session.key, Region: session.region, PresharedKey: sessionKey(session.secret)}
	idle := newIdlePeers(server)
	sem := make(chan struct{}, maxConnections)
	server.ServedTCPPorts = []filter.PortRange{{First: virtualPort, Last: virtualPort}, {First: statusPort, Last: statusPort}}
	guests := newHostStatus(ctx, status.SettleTime, func(remote net.Addr) (string, bool) {
		key, ok := server.PeerKey(remote)
		return key.String(), ok
	}, nil)
	guests.preflight = stdinPreflight
	server.OnTCP = func(port uint16) func(net.Conn) {
		if port == statusPort {
			return guests.serveStatusStream
		}
		if port != virtualPort {
			return nil
		}
		return func(tunnel net.Conn) {
			// A host that is stopping is saying goodbye on the latency streams, and a game
			// stream that began now would reach Minecraft without having been told.
			if ctx.Err() != nil {
				tunnel.Close()
				return
			}
			select {
			case sem <- struct{}{}:
				defer func() { <-sem }()
			default:
				tunnel.Close()
				return
			}
			defer tunnel.Close()
			defer idle.gameStream(tunnel.RemoteAddr())()
			backend, err := net.DialTimeout("tcp", *target, 5*time.Second)
			if err != nil {
				log.Printf("dial Minecraft backend: %v", err)
				return
			}
			guests.proxy(tunnel, backend)
		}
	}
	if err := server.StartContext(ctx); err != nil {
		return "derp_unreachable", fmt.Errorf("start Tailcat server: %w", err)
	}
	defer server.Close()
	defer idle.start(ctx)()
	// The invitation carries the server's public keys and the session secret, and names
	// the relay region; see address.go.
	encoded, err := hostInvitation(server.TailcatAddr(), session.regionID, session.secret)
	if err != nil {
		return "helper_failed", err
	}
	// Once the mod has closed stdin it is no longer waiting for this session.
	if err := ctx.Err(); err != nil {
		return "", err
	}
	if err := out.send(event{Type: "ready", Mode: "host", Invite: encoded}); err != nil {
		return "helper_failed", err
	}
	// The UDP relays stop with ctx. They are waited for after the guests have been told
	// that the host is stopping and before the server is closed.
	defer startUDPHost(ctx, server, out, udpMappings, stdinUDPPorts)()
	guests.links = serverLinks(server, relayNames())
	guests.serve(out)
	guests.farewell()
	return "", ctx.Err()
}

func runJoin(ctx context.Context, out *eventWriter, args []string) (string, error) {
	fs := flag.NewFlagSet("join", flag.ContinueOnError)
	fs.SetOutput(io.Discard)
	encoded := fs.String("invite", "", "invitation code")
	if err := fs.Parse(args); err != nil {
		return "usage", err
	}
	started := time.Now()
	client, failure, err := connectToHost(ctx, *encoded, relayMapFrom(relayMapURL, false), relay.Probe, joinReadyBudget)
	if err != nil {
		return failure, err
	}
	// A host that says it is stopping ends this helper as if the mod had stopped it.
	ctx, stop := context.WithCancel(ctx)
	defer stop()
	leaving := newHostDeparture(out, stop, exitIfOutputStalls)
	quality := newJoinStatus(leaving.announce)
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		client.Close()
		return "helper_failed", fmt.Errorf("listen on loopback: %w", err)
	}
	// The mod compares the host's game with its own before it lets Minecraft connect, so
	// the preflight comes before ready, within what is left of the time ready may take.
	askForPreflight(ctx, func(ctx context.Context) (net.Conn, error) { return client.DialTCPPort(ctx, statusPort) },
		out, quality, preflightWait(time.Until(started.Add(joinReadyBudget))))
	// Once the mod has closed stdin the player has gone back, and a ready event would
	// make Minecraft connect to a listener that is about to close.
	if err := ctx.Err(); err != nil {
		listener.Close()
		client.Close()
		return "", err
	}
	if err := out.send(event{Type: "ready", Mode: "join", Address: listener.Addr().String()}); err != nil {
		listener.Close()
		client.Close()
		return "helper_failed", err
	}

	go newUDPJoin(client, out).run(ctx)

	sem := make(chan struct{}, maxConnections)
	var wg sync.WaitGroup
	go func() {
		<-ctx.Done()
		listener.Close()
		client.Close()
	}()
	defer func() {
		listener.Close()
		client.Close()
		wg.Wait()
	}()
	for {
		local, err := listener.Accept()
		if err != nil {
			if ctx.Err() != nil {
				leaving.wait()
				return "", ctx.Err()
			}
			return "helper_failed", err
		}
		select {
		case sem <- struct{}{}:
		default:
			local.Close()
			continue
		}
		wg.Add(1)
		go func() {
			defer wg.Done()
			defer func() { <-sem }()
			defer local.Close()
			// The game's connection ends with the helper, whichever side stops it.
			defer context.AfterFunc(ctx, func() { local.Close() })()
			dialCtx, cancel := context.WithTimeout(ctx, 15*time.Second)
			tunnel, err := client.DialTCPPort(dialCtx, virtualPort)
			cancel()
			if err != nil {
				// The mod logs the cause it receives in the event. A dial that fails
				// because the helper is stopping is not worth reporting.
				if ctx.Err() == nil {
					_ = out.send(hostUnreachable(dialCause(err)))
				}
				return
			}
			quality.begin(ctx, client, out)
			proxyGuestStream(local, tunnel, halfCloseGrace, writeStallLimit)
		}()
	}
}

func validateLoopbackTarget(target string) error {
	host, _, err := net.SplitHostPort(target)
	if err != nil {
		return fmt.Errorf("invalid --target: %w", err)
	}
	ip := net.ParseIP(host)
	if ip == nil || !ip.IsLoopback() {
		return errors.New("--target must be a numeric loopback address")
	}
	return nil
}
