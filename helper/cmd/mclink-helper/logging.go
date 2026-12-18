package main

import (
	"errors"
	"log"
	"net"
	"os"
)

// verboseEnv is the environment variable that switches on Tailcat's own logging when set
// to 1. The mod starts the helper with its own environment, so setting it for the game is
// enough.
const verboseEnv = "MCLINK_HELPER_VERBOSE"

// tailcatLogf returns the logger to hand to Tailcat. Tailcat's log names the node keys and
// the network endpoints of the host and its guests. The mod copies the helper's stderr into
// the game log, which players share when they ask for help, and a node key is what a peer
// is recognised by. So Tailcat's log is dropped unless it was asked for; the helper's own
// messages, which name neither, are always written.
func tailcatLogf() func(format string, args ...any) {
	if os.Getenv(verboseEnv) != "1" {
		return func(string, ...any) {}
	}
	return quietProbes(log.Printf)
}

// dialCause returns why a dial failed without the address that was dialled. A guest dials
// the host's virtual address, which is derived from the host's public key, and the helper's
// own messages name neither keys nor endpoints.
func dialCause(err error) error {
	var op *net.OpError
	for errors.As(err, &op) && op.Err != nil {
		err = op.Err
	}
	return err
}
