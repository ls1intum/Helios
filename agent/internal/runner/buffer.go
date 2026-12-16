package runner

import (
	"encoding/json"
	"fmt"
	"sync"
)

// MaxBatchBytes is the largest JSON body of one log request; Helios rejects
// bodies above 64 KiB with 413.
const MaxBatchBytes = 64 * 1024

// DefaultBufferBytes bounds the log lines kept while Helios is unreachable.
const DefaultBufferBytes = 10 << 20

// bodyOverhead is len(`{"lines":[]}`).
const bodyOverhead = 12

// LogBuffer is a bounded FIFO of log lines waiting to be sent. When it is
// full the oldest lines are dropped and a marker line reporting how many
// were lost is sent in their place. It is safe for concurrent use.
type LogBuffer struct {
	mu      sync.Mutex
	lines   []string
	size    int // sum of entrySize(line)
	max     int
	dropped int
}

// entrySize is what a line counts against the limit: its bytes plus one for
// the entry itself, so that empty lines are bounded too.
func entrySize(line string) int { return len(line) + 1 }

// NewLogBuffer returns a buffer holding at most maxBytes bytes of lines.
func NewLogBuffer(maxBytes int) *LogBuffer {
	return &LogBuffer{max: maxBytes}
}

// Add appends a line, dropping the oldest lines if the buffer is full.
// Lines longer than MaxLineBytes are cut so that every line fits a request.
func (b *LogBuffer) Add(line string) {
	if len(line) > MaxLineBytes {
		line = line[:cutPoint([]byte(line), MaxLineBytes)] + truncatedSuffix
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	b.lines = append(b.lines, line)
	b.size += entrySize(line)
	b.trim()
}

// Requeue puts lines that could not be sent back in front of the buffer.
func (b *LogBuffer) Requeue(lines []string) {
	if len(lines) == 0 {
		return
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	merged := make([]string, 0, len(lines)+len(b.lines))
	merged = append(merged, lines...)
	merged = append(merged, b.lines...)
	b.lines = merged
	for _, l := range lines {
		b.size += entrySize(l)
	}
	b.trim()
}

func (b *LogBuffer) trim() {
	drop := 0
	for b.size > b.max && drop < len(b.lines) {
		b.size -= entrySize(b.lines[drop])
		drop++
	}
	if drop > 0 {
		b.dropped += drop
		b.lines = append([]string(nil), b.lines[drop:]...)
	}
}

// Empty reports whether there is nothing to send.
func (b *LogBuffer) Empty() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return len(b.lines) == 0 && b.dropped == 0
}

// Take removes and returns the oldest lines whose JSON request body
// ({"lines":[...]}) is at most maxBody bytes. A pending "lines dropped"
// marker comes first. It returns nil when the buffer is empty.
func (b *LogBuffer) Take(maxBody int) []string {
	b.mu.Lock()
	defer b.mu.Unlock()
	var batch []string
	size := bodyOverhead
	add := func(line string) bool {
		n := jsonLen(line)
		if len(batch) > 0 {
			n++ // comma
		}
		if size+n > maxBody {
			return false
		}
		size += n
		batch = append(batch, line)
		return true
	}
	if b.dropped > 0 {
		marker := fmt.Sprintf("[helios-agent] %d log lines dropped because Helios was unreachable and the buffer was full", b.dropped)
		if add(marker) {
			b.dropped = 0
		}
	}
	n := 0
	for n < len(b.lines) && add(b.lines[n]) {
		b.size -= entrySize(b.lines[n])
		n++
	}
	b.lines = b.lines[n:]
	if len(b.lines) == 0 {
		b.lines = nil
	}
	return batch
}

// jsonLen is the length of s encoded as a JSON string, as encoding/json does it.
func jsonLen(s string) int {
	raw, err := json.Marshal(s)
	if err != nil {
		return len(s) * 6
	}
	return len(raw)
}
