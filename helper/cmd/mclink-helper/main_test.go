package main

import (
	"bufio"
	"bytes"
	"io"
	"os"
	"os/exec"
	"sync"
	"testing"
)

// helperProcess is the helper running as a child process.
type helperProcess struct {
	cmd    *exec.Cmd
	stdin  io.WriteCloser
	stdout io.ReadCloser
	// events reads stdout line by line for readEvent.
	events *bufio.Reader

	mu     sync.Mutex
	stderr bytes.Buffer

	waitOnce sync.Once
	waitErr  error
}

// wait waits for the helper to exit and returns how it did. It may be called more than
// once and from several goroutines.
func (p *helperProcess) wait() error {
	p.waitOnce.Do(func() { p.waitErr = p.cmd.Wait() })
	return p.waitErr
}

// exited returns a channel that delivers how the helper exited, once it has.
func (p *helperProcess) exited() <-chan error {
	exited := make(chan error, 1)
	go func() { exited <- p.wait() }()
	return exited
}

// lockedWriter appends to a helperProcess's stderr copy.
type lockedWriter struct{ p *helperProcess }

func (w lockedWriter) Write(b []byte) (int, error) {
	w.p.mu.Lock()
	defer w.p.mu.Unlock()
	return w.p.stderr.Write(b)
}

// startHelperProcess runs the helper with the given arguments and extra environment. The
// caller reads stdout and ends the helper with stop.
func startHelperProcess(t *testing.T, env []string, args ...string) *helperProcess {
	t.Helper()
	p, _ := startHelperOn(t, false, env, args...)
	return p
}

// startHelperOn is startHelperProcess. With keepStdout the test keeps the write end of the
// helper's stdout as well, so that it can fill the pipe and stop reading while the pipe
// stays open, as a mod that hangs would.
func startHelperOn(t *testing.T, keepStdout bool, env []string, args ...string) (p *helperProcess, stdout *os.File) {
	t.Helper()
	// TestMain, beside the test that defines runAsHelper, turns this test binary into the
	// helper.
	p = &helperProcess{cmd: exec.Command(os.Args[0], args...)}
	p.cmd.Env = append(append(os.Environ(), runAsHelper+"=1"), env...)
	var err error
	p.cmd.Stderr = lockedWriter{p}
	if p.stdin, err = p.cmd.StdinPipe(); err != nil {
		t.Fatal(err)
	}
	if keepStdout {
		read, write, err := os.Pipe()
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() {
			read.Close()
			write.Close()
		})
		p.cmd.Stdout, p.stdout, stdout = write, read, write
	} else if p.stdout, err = p.cmd.StdoutPipe(); err != nil {
		t.Fatal(err)
	}
	p.events = bufio.NewReader(p.stdout)
	if err := p.cmd.Start(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		p.stdin.Close()
		p.cmd.Process.Kill()
		p.wait()
	})
	return p, stdout
}

// logged returns what the helper has written to stderr so far.
func (p *helperProcess) logged() string {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.stderr.String()
}

// stop closes the helper's stdin, which is how the mod asks it to stop, waits for it to
// exit and returns everything it wrote to stderr.
func (p *helperProcess) stop() string {
	p.stdin.Close()
	io.Copy(io.Discard, p.stdout)
	p.wait()
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.stderr.String()
}
