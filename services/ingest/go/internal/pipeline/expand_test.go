package pipeline

import (
	"bytes"
	"context"
	"io"
	"log/slog"
	"net/netip"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/devtable"
	"github.com/life-coding/clips/services/ingest/go/internal/live"
	"github.com/life-coding/clips/services/ingest/go/internal/metrics"
	"google.golang.org/protobuf/proto"
)

// recordingWriter는 append한 레코드 바이트를 offset 순서대로 남긴다.
type recordingWriter struct {
	fakeWriter
	recs [][]byte
}

func (w *recordingWriter) AppendRaw(rec []byte, ev int64) (uint64, error) {
	w.recs = append(w.recs, append([]byte(nil), rec...))
	return w.fakeWriter.AppendRaw(rec, ev)
}

func bridgePortLine(t *testing.T) []byte {
	t.Helper()
	dir, _ := os.Getwd()
	for ; ; dir = filepath.Dir(dir) {
		if _, err := os.Stat(filepath.Join(dir, "go.work")); err == nil {
			break
		}
	}
	b, err := os.ReadFile(filepath.Join(dir, "schema", "golden", "bridgePort", "input.txt"))
	if err != nil {
		t.Fatal(err)
	}
	return bytes.TrimRight(b, "\r\n")
}

// TestExpandedLineGroupIsContiguous는 펼친 줄의 레코드 N개가 다른 줄과 섞이지 않고 expand_index 순서대로 연속 offset에
// 들어가는지(expand.md §4.1), 지표가 줄 수(parse)와 레코드 수(journal_append)를 가르는지 본다.
func TestExpandedLineGroupIsContiguous(t *testing.T) {
	cat, err := catalog.Build()
	if err != nil {
		t.Fatal(err)
	}
	var dpxParser string
	for _, m := range cat.Modules {
		if m.Key == "bridgePort" {
			dpxParser = m.Parser.ID
		}
	}
	st := testState(t, cat, 0)
	devs, probs := devtable.Build([]devtable.Spec{
		{ID: 7, DeviceTypeCode: 5, SourceIPs: []string{ipsAddr.String()}, LogTypeID: "aips-leef2-v1", Enabled: true},
		{ID: 10, DeviceTypeCode: 4, SourceIPs: []string{"192.0.2.10"}, LogTypeID: dpxParser, Enabled: true},
	}, testResolver{cat})
	if probs != nil {
		t.Fatal(probs)
	}
	st.Devices = devs
	w := &recordingWriter{}
	reg := metrics.New(cat.SchemaVersion, nil, cat.DeviceTypeName, 1e9)
	p := New(Options{Catalog: cat, Active: live.NewActive(st), Writer: w, Metrics: reg, Workers: 1, QueueBatches: 2,
		MaxRawBytes: 1 << 20, Logger: slog.New(slog.NewTextHandler(io.Discard, nil))})
	t.Cleanup(p.Close)

	line := bridgePortLine(t)
	b := p.NewBatch(&metrics.Listener{ID: "t"})
	b.AddFor(line, netip.Addr{}, 10, 1)
	b.AddFor([]byte(leefLine), netip.Addr{}, 7, 1)
	b.AddFor(line, netip.Addr{}, 10, 1)
	if err := p.SubmitWait(context.Background(), b); err != nil {
		t.Fatal(err)
	}
	if first, err := b.Result(); first != -1 || err != nil {
		t.Fatalf("결과 %d %v", first, err)
	}
	p.Release(b)

	wantIdx := []uint32{}
	for range 2 {
		for k := range uint32(30) {
			wantIdx = append(wantIdx, k)
		}
		if len(wantIdx) == 30 {
			wantIdx = append(wantIdx, 0) // 사이의 LEEF 줄(펼치지 않음)
		}
	}
	if len(w.recs) != len(wantIdx) {
		t.Fatalf("레코드 %d개, 기대 %d개", len(w.recs), len(wantIdx))
	}
	for off, raw := range w.recs {
		var r journalv1alpha1.JournalRecord
		if err := proto.Unmarshal(raw, &r); err != nil {
			t.Fatal(err)
		}
		if r.GetExpandIndex() != wantIdx[off] {
			t.Fatalf("offset %d: expand_index %d, 기대 %d — 묶음이 끊겼다", off, r.GetExpandIndex(), wantIdx[off])
		}
		// 원문 줄 = offset − expand_index의 레코드(머리)가 원문을 가진다(expand.md §4.2).
		if head := off - int(r.GetExpandIndex()); len(w.recs[head]) == 0 || (len(r.GetRaw()) > 0) != (r.GetExpandIndex() == 0) {
			t.Fatalf("offset %d: 원문은 머리(offset %d)에만", off, head)
		}
	}
	if n := reg.Parse.Events.Load(); n != 3 {
		t.Errorf("parse events %d, 기대 줄 3", n)
	}
	if n := reg.Append.Events.Load(); n != uint64(len(wantIdx)) {
		t.Errorf("journal_append events %d, 기대 레코드 %d", n, len(wantIdx))
	}
}

// TestRecordGate는 레코드 기준 역압을 본다: 상한을 넘으면 기다리고, 돌려받으면 깨어나며, 비어 있을 때는 상한보다 큰
// 배치도 들여보낸다(영원히 막히지 않게).
func TestRecordGate(t *testing.T) {
	var g recordGate
	g.init(100)
	if !g.tryAcquire(500) {
		t.Fatal("비어 있을 때는 큰 배치도 들어가야 한다")
	}
	if g.tryAcquire(1) {
		t.Fatal("상한을 넘었는데 들여보냈다")
	}
	var wg sync.WaitGroup
	done := make(chan struct{})
	wg.Add(1)
	go func() {
		defer wg.Done()
		g.acquire(60)
		close(done)
	}()
	select {
	case <-done:
		t.Fatal("돌려받기 전에 들어갔다")
	case <-time.After(50 * time.Millisecond):
	}
	g.release(500)
	wg.Wait()
	if !g.tryAcquire(40) || g.tryAcquire(1) {
		t.Fatal("60 + 40 = 상한 100까지만 들어가야 한다")
	}
}

var _ journal.Writer = (*recordingWriter)(nil)
