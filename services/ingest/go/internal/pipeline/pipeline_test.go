package pipeline

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"net/netip"
	"testing"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/devtable"
	"github.com/life-coding/clips/services/ingest/go/internal/live"
	"github.com/life-coding/clips/services/ingest/go/internal/metrics"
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

// testResolver는 로그 유형 ID = 파서 id로 푼다.
type testResolver struct{ cat *catalog.Catalog }

func (r testResolver) LogType(id string) (*catalog.Parser, bool) {
	p := r.cat.ParserByID(id)
	return p, p != nil
}
func (r testResolver) DefaultLogType(uint32) (string, *catalog.Parser) { return "", nil }

// Selector는 목록 ID를 그대로 로그 유형 ID로 쓴 고르기 표다(캐시 없음 — 시험용).
func (r testResolver) Selector(ids []string) (*catalog.Selector, error) {
	list := make([]catalog.ListEntry, 0, len(ids))
	for _, id := range ids {
		p, _ := r.LogType(id)
		list = append(list, catalog.ListEntry{LogTypeID: id, Parser: p})
	}
	return catalog.NewSelector(list)
}

// 시험 장비: 192.0.2.7 = IPS(aips-leef2-v1), 192.0.2.8 = 로그 유형 없는 장비.
var (
	ipsAddr   = netip.MustParseAddr("192.0.2.7")
	bareAddr  = netip.MustParseAddr("192.0.2.8")
	strayAddr = netip.MustParseAddr("198.51.100.99")
)

func testState(t testing.TB, cat *catalog.Catalog, tenant uint32) *live.State {
	t.Helper()
	devs, probs := devtable.Build([]devtable.Spec{
		{ID: 7, TenantID: tenant, DeviceTypeCode: 5, SourceIPs: []string{ipsAddr.String()}, LogTypeID: "aips-leef2-v1", Enabled: true},
		{ID: 8, TenantID: tenant, DeviceTypeCode: 1000, SourceIPs: []string{bareAddr.String()}, Enabled: true},
		{ID: 9, TenantID: tenant, DeviceTypeCode: 5, IdentMode: devtable.IdentHostnameFirst, Hostnames: []string{"relay-ips"},
			AllowedSources: []string{"203.0.113.0/24"}, LogTypeID: "aips-leef2-v1", Enabled: true},
	}, testResolver{cat})
	if probs != nil {
		t.Fatal(probs)
	}
	return &live.State{Revision: uint64(cat.SchemaVersion), Catalog: cat, Devices: devs}
}

func newTestPipeline(t *testing.T, w journal.Writer) (*Pipeline, *catalog.Catalog) {
	t.Helper()
	cat, err := catalog.Build()
	if err != nil {
		t.Fatal(err)
	}
	reg := metrics.New(cat.SchemaVersion, nil, cat.DeviceTypeName, 1e9)
	p := New(Options{Catalog: cat, Active: live.NewActive(testState(t, cat, 0)), Writer: w, Metrics: reg, Workers: 1,
		QueueBatches: 2, MaxRawBytes: 1 << 20, Logger: slog.New(slog.NewTextHandler(io.Discard, nil))})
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
			p, _ := newTestPipeline(t, w)
			b := p.NewBatch(&metrics.Listener{ID: "t"})
			for i := 0; i < 5; i++ {
				b.AddFor([]byte(leefLine), netip.Addr{}, 7, 1)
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
