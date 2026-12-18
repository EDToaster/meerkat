//go:build !unix

package main

// ignoreBrokenPipe does nothing where a write to a closed pipe only returns an error.
func ignoreBrokenPipe() {}
