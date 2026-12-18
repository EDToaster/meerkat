//go:build meerkat_shared && cgo

package main

import (
	"slices"
	"testing"
)

func TestSharedArgs(t *testing.T) {
	for _, tc := range []struct {
		json string
		want []string
	}{
		{`["join"]`, []string{"join"}},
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
	for _, input := range []string{
		`null`, `[]`, `["join"][]`, `["host",null]`, `["reset",3]`,
		`["join","--invite=secret"]`,
		`["reset","--world","prefix\u0000suffix"]`,
		`["reset","--world","` + "\xff" + `"]`,
	} {
		if sharedArgs([]byte(input)) != nil {
			t.Errorf("accepted invalid invocation %q", input)
		}
	}
}
