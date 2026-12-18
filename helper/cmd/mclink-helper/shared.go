//go:build meerkat_shared && cgo

package main

import "C"

import (
	"context"
	"encoding/json"
	"strings"
	"sync/atomic"
	"unicode/utf8"
	"unsafe"
)

var started atomic.Bool

// MeerkatRun blocks for one command in a dedicated child JVM. The caller must
// exit on return: stdin, the UDP port watch and the final-write watchdog all
// belong to this one process. Session failures are events, just as for the CLI.
// Return 2 for a bad invocation without printing the supplied bytes.
//
//export MeerkatRun
func MeerkatRun(data unsafe.Pointer, length C.int) C.int {
	if data == nil || length <= 0 || length > 1<<20 || !started.CompareAndSwap(false, true) {
		return 2
	}
	args := sharedArgs(C.GoBytes(data, length))
	if args == nil {
		return 2
	}
	runCommand(context.Background(), args)
	return 0
}

// sharedArgs decodes the UTF-8 JSON argument vector without an executable name.
// Only the standalone CLI accepts --invite; the mod sends it on stdin.
func sharedArgs(data []byte) []string {
	var args []string
	if !utf8.Valid(data) || json.Unmarshal(data, &args) != nil || len(args) == 0 {
		return nil
	}
	for _, arg := range args {
		// Unmarshaling JSON null into a string also yields an empty string.
		if arg == "" || strings.ContainsRune(arg, 0) {
			return nil
		}
	}
	if (args[0] == "join" || args[0] == "probe") && len(args) != 1 {
		return nil
	}
	return args
}
