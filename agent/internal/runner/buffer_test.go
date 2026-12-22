package runner

import (
	"encoding/json"
	"fmt"
	"strings"
	"testing"
)

func bodySize(t *testing.T, lines []string) int {
	t.Helper()
	if lines == nil {
		lines = []string{}
	}
	b, err := json.Marshal(map[string][]string{"lines": lines})
	if err != nil {
		t.Fatal(err)
	}
	return len(b)
}

func TestLogBuffer_batchesRespectMaxBodyAndKeepOrder(t *testing.T) {
	b := NewLogBuffer(1 << 20)
	var want []string
	for i := 0; i < 500; i++ {
		// HTML-escaped and control characters grow when JSON-encoded.
		l := fmt.Sprintf("line %d <tag> & \"q\" \x01 ü", i)
		want = append(want, l)
		b.Add(l)
	}
	var got []string
	for !b.Empty() {
		batch := b.Take(1024)
		if len(batch) == 0 {
			t.Fatal("Take returned nothing although the buffer is not empty")
		}
		if size := bodySize(t, batch); size > 1024 {
			t.Fatalf("batch body is %d bytes, limit 1024", size)
		}
		got = append(got, batch...)
	}
	if strings.Join(got, "\n") != strings.Join(want, "\n") {
		t.Fatal("lines lost or reordered")
	}
}

func TestLogBuffer_defaultLimitFitsServerCap(t *testing.T) {
	b := NewLogBuffer(10 << 20)
	line := strings.Repeat("<", MaxLineBytes) // worst case: every byte becomes <
	for i := 0; i < 50; i++ {
		b.Add(line)
	}
	for !b.Empty() {
		batch := b.Take(MaxBatchBytes)
		if len(batch) == 0 {
			t.Fatal("a single maximum-length line does not fit into a batch")
		}
		if size := bodySize(t, batch); size > 64*1024 {
			t.Fatalf("batch body is %d bytes, server cap is 64 KiB", size)
		}
	}
}

func TestLogBuffer_dropsOldestWhenFull(t *testing.T) {
	b := NewLogBuffer(100)
	for i := 0; i < 20; i++ {
		b.Add(fmt.Sprintf("line-%02d", i)) // 7 bytes plus 1 per entry
	}
	batch := b.Take(1 << 20)
	if len(batch) == 0 || !strings.Contains(batch[0], "dropped") {
		t.Fatalf("first line should report dropped lines, got %q", batch)
	}
	if !strings.Contains(batch[0], "8 ") {
		t.Fatalf("expected 8 dropped lines to be reported, got %q", batch[0])
	}
	if batch[len(batch)-1] != "line-19" || batch[1] != "line-08" {
		t.Fatalf("expected the newest lines to be kept, got %q", batch)
	}
}

func TestLogBuffer_requeuePutsLinesBackInFront(t *testing.T) {
	b := NewLogBuffer(1 << 20)
	b.Add("a")
	b.Add("b")
	batch := b.Take(1 << 20)
	b.Add("c")
	b.Requeue(batch)
	got := b.Take(1 << 20)
	if strings.Join(got, ",") != "a,b,c" {
		t.Fatalf("got %q", got)
	}
}

func TestLogBuffer_takeOnEmptyReturnsNil(t *testing.T) {
	if got := NewLogBuffer(10).Take(100); got != nil {
		t.Fatalf("got %q", got)
	}
}

func TestLogBuffer_emptyLinesAreBounded(t *testing.T) {
	b := NewLogBuffer(100)
	for i := 0; i < 10_000; i++ {
		b.Add("")
	}
	b.Requeue(make([]string, 10_000))
	b.mu.Lock()
	n := len(b.lines)
	b.mu.Unlock()
	if n > 100 {
		t.Fatalf("buffer of 100 bytes holds %d empty lines", n)
	}
	batch := b.Take(1 << 20)
	if len(batch) == 0 || !strings.Contains(batch[0], "dropped") {
		t.Fatalf("first line should report dropped lines, got %q", batch)
	}
	if !b.Empty() {
		t.Fatal("buffer not empty after taking everything")
	}
	b.Add("x")
	if b.size != entrySize("x") {
		t.Fatalf("size after emptying and adding one line = %d, want %d", b.size, entrySize("x"))
	}
}
