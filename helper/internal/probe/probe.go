// Package probe checks a bounded page of worlds without opening game streams.
package probe

import (
	"bufio"
	"context"
	"encoding/json"
	"io"
	"regexp"
	"sync"
)

const (
	MaxWorlds = 24
	workers   = 4
	Online    = "online"
	Offline   = "offline"
	Unknown   = "unknown"
)

type Request struct {
	ID     string `json:"id"`
	Invite string `json:"invite"`
	Key    string `json:"key,omitempty"`
	Done   bool   `json:"done,omitempty"`
}

type Result struct {
	Type      string `json:"type"`
	ID        string `json:"id"`
	State     string `json:"state"`
	LatencyMS *int64 `json:"latency_ms,omitempty"`
}

// Only this short, opaque token can be echoed. It cannot contain a full invitation.
var validID = regexp.MustCompile(`^[a-zA-Z0-9_.-]{1,40}$`)

// Read must keep reading even while every worker is busy: EOF cancels the batch,
// including after the sender has sealed it with done. The entire batch fits in jobs.
func Read(r io.Reader, jobs chan<- Request) {
	lines := bufio.NewReaderSize(r, 64<<10)
	for n := 0; n < MaxWorlds; n++ {
		line, err := lines.ReadSlice('\n')
		if err == bufio.ErrBufferFull {
			for err == bufio.ErrBufferFull {
				_, err = lines.ReadSlice('\n')
			}
			continue
		}
		if err != nil {
			break
		}
		var request Request
		if json.Unmarshal(line, &request) != nil {
			continue
		}
		if request.Done {
			break
		}
		if validID.MatchString(request.ID) {
			jobs <- request
		}
	}
	close(jobs)
	_, _ = io.Copy(io.Discard, r)
}

// Run waits for all clients to close before the caller writes its stopped event.
func Run(ctx context.Context, jobs <-chan Request, ping func(context.Context, Request) Result, report func(Result)) {
	var group sync.WaitGroup
	for range workers {
		group.Go(func() {
			for {
				select {
				case <-ctx.Done():
					return
				case job, ok := <-jobs:
					if !ok || ctx.Err() != nil {
						return
					}
					result := ping(ctx, job)
					if ctx.Err() != nil {
						return
					}
					result.Type, result.ID = "probe", job.ID
					report(result)
				}
			}
		})
	}
	group.Wait()
}
