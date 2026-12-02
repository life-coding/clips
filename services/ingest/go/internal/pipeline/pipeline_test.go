package pipeline

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"testing"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/metrics"
	"github.com/life-coding/clips/services/ingest/go/internal/parse"
)

// fakeWriter는 append는 받지만 Commit이 실패하는 Journal이다. head는 durableHead에 고정된다
// — 앞 요청의 Commit이 이 배치의 앞부분까지 내보낸 상황을 흉내 낸다.
type fakeWriter struct {
	next        uint64
	durableHead uint64
	commitErr   error
}

func (f *fakeWriter) Append(*journal.Record) (uint64, error) {
	return 0, errors.New("쓰지 않는다")
}
func (f *fakeWriter) AppendBatch([]*journal.Record) (uint64, error) {
	return 0, errors.New("쓰지 않는다")
}
func (f *fakeWriter) AppendRaw([]byte, int64) (uint64, error) {
	off := f.next
	f.next++
	return off, nil
}
func (f *fakeWriter) Commit() error      { return f.commitErr }
func (f *fakeWriter) NextOffset() uint64 { return f.next }
func (f *fakeWriter) Close() error       { return nil }
func (f *fakeWriter) Metrics() journal.WriterMetrics {
	return journal.WriterMetrics{HeadNextOffset: f.durableHead, NextOffset: f.next}
}

func newTestPipeline(t *testing.T, w journal.Writer) (*Pipeline, *catalog.Catalog) {
	t.Helper()
	cat, err := catalog.Build()
	if err != nil {
		t.Fatal(err)
	}
	reg := metrics.New(cat.SchemaVersion, make([]uint32, len(cat.Modules)), make([]string, len(cat.Modules)),
		cat.DeviceTypeName, 1e9)
	p := New(Options{Catalog: cat, Writer: w, Metrics: reg, Workers: 1, QueueBatches: 2, MaxRawBytes: 1 << 20,
		Logger: slog.New(slog.NewTextHandler(io.Discard, nil))})
	t.Cleanup(p.Close)
	return p, cat
}

// TestCommitFailureCountsDurablePrefix: HTTP 배치의 Commit이 실패하면 head 앞까지만 지속된 것으로
// 센다(lead 결정 2026-12-02). 나머지 첫 줄이 unprocessed_from_line이 된다.
func TestCommitFailureCountsDurablePrefix(t *testing.T) {
	cases := []struct {
		name      string
		head      uint64
		wantFirst int
	}{
		{"앞 3건은 앞 Commit이 내보냈다", 13, 3},
		{"하나도 지속되지 않았다", 10, 0},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			w := &fakeWriter{next: 10, durableHead: tc.head, commitErr: journal.ErrNoSpace}
			p, cat := newTestPipeline(t, w)
			src := &parse.Source{Parser: cat.Parsers[0], DeviceType: cat.Parsers[0].DeviceTypeCodes[0]}
			b := p.NewBatch(&metrics.Listener{ID: "t"})
			for i := 0; i < 5; i++ {
				b.Add([]byte("LEEF:2.0|v|p|1|event||k=v"), src, 1)
			}
			if err := p.SubmitWait(context.Background(), b); err != nil {
				t.Fatal(err)
			}
			first, err := b.Result()
			if !errors.Is(err, journal.ErrNoSpace) || first != tc.wantFirst {
				t.Fatalf("첫 미지속 줄 %d(%v), 기대 %d", first, err, tc.wantFirst)
			}
		})
	}
}
