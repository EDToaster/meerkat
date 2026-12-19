//go:build meerkat_shared && cgo

package main

import (
	"context"
	"fmt"
	"os"
	"os/exec"
	"slices"
	"testing"
	"time"
	"unsafe"
)

func TestProbeSharedInvocation(t *testing.T) {
	t.Parallel()
	if os.Getenv("MCLINK_TEST_SHARED_PROBE") == "1" {
		data := []byte(`["probe"]`)
		if MeerkatRun(unsafe.Pointer(&data[0]), 9) != 0 {
			t.Fatal("probe command rejected by shared entry point")
		}
		return
	}
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	child := exec.CommandContext(ctx, os.Args[0], "-test.run=^TestProbeSharedInvocation$")
	child.Env = append(os.Environ(), "MCLINK_TEST_SHARED_PROBE=1")
	stdin, err := child.StdinPipe()
	if err != nil {
		t.Fatal(err)
	}
	stdout, err := child.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	if err := child.Start(); err != nil {
		t.Fatal(err)
	}
	defer child.Process.Kill()
	fmt.Fprintln(stdin, `{"id":"a","invite":"invalid"}`)
	fmt.Fprintln(stdin, `{"done":true}`)
	var probeLine, stopped string
	if _, err := fmt.Fscanln(stdout, &probeLine); err != nil || probeLine != `{"type":"probe","id":"a","state":"unknown"}` {
		t.Fatal("missing probe result from shared entry point")
	}
	if _, err := fmt.Fscanln(stdout, &stopped); err != nil || stopped != `{"type":"stopped"}` || child.Wait() != nil {
		t.Fatal("shared probe did not stop")
	}
}

func TestSharedArgs(t *testing.T) {
	t.Parallel()
	for _, tc := range []struct {
		json string
		want []string
	}{
		{`["join"]`, []string{"join"}},
		{`["probe"]`, []string{"probe"}},
		{`["frobnicate"]`, []string{"frobnicate"}},
		{`["host","--target","127.0.0.1:25565"]`, []string{"host", "--target", "127.0.0.1:25565"}},
		{`["reset","--world","C:\\saves\\山 谷","--identities","C:\\ids"]`,
			[]string{"reset", "--world", `C:\saves\山 谷`, "--identities", `C:\ids`}},
	} {
		if got := sharedArgs([]byte(tc.json)); !slices.Equal(got, tc.want) {
			t.Errorf("sharedArgs(%s) = %q, want %q", tc.json, got, tc.want)
		}
	}
}

func TestSharedArgsRejectsInvalidInvocations(t *testing.T) {
	t.Parallel()
	for _, input := range []string{
		`null`, `[]`, `["join"][]`, `["host",null]`, `["reset",3]`,
		`["join","--invite=secret"]`,
		`["probe","--invite=secret"]`,
		`["reset","--world","prefix\u0000suffix"]`,
		`["reset","--world","` + "\xff" + `"]`,
	} {
		if sharedArgs([]byte(input)) != nil {
			t.Errorf("accepted invalid invocation %q", input)
		}
	}
}
