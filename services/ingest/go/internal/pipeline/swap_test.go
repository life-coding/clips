package pipeline

import (
	"context"
	"io"
	"log/slog"
	"sync"
	"sync/atomic"
	"testing"

	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/metrics"
	"github.com/life-coding/clips/services/ingest/go/internal/parse"
	"google.golang.org/protobuf/proto"
)

// leefLine은 aips-leef2-v1 파서가 Aips_Event로 읽는 줄이다.
const leefLine = "LEEF:2.0|Clips|AIPS|1|event||stime=20190528T111400.671\tsrc_ip=192.0.2.1\tblock=1"

func catalogWithVersion(t *testing.T, v uint32, drop string) *catalog.Catalog {
	t.Helper()
	tables := catalog.Generated()
	tables.SchemaVersion = v
	if drop != "" {
		var parsers []schemagen.Parser
		for _, p := range tables.Parsers {
			if p.ID != drop {
				parsers = append(parsers, p)
			}
		}
		var modules []schemagen.Module
		for _, m := range tables.Modules {
			if m.ParserID != drop {
				modules = append(modules, m)
			}
		}
		tables.Parsers, tables.Modules = parsers, modules
	}
	cat, err := catalog.BuildFrom(tables)
	if err != nil {
		t.Fatal(err)
	}
	return cat
}

func swapPipeline(t *testing.T, first *catalog.Catalog, workers int) *Pipeline {
	t.Helper()
	reg := metrics.New(first.SchemaVersion, make([]uint32, len(first.Modules)), make([]string, len(first.Modules)),
		first.DeviceTypeName, 1e9)
	p := New(Options{Catalog: first, Writer: &fakeWriter{durableHead: ^uint64(0)}, Metrics: reg, Workers: workers,
		QueueBatches: 4, MaxRawBytes: 1 << 20, Logger: slog.New(slog.NewTextHandler(io.Discard, nil))})
	t.Cleanup(p.Close)
	return p
}

// batchVersions는 처리된 배치의 레코드마다 schema_version을 읽는다.
func batchVersions(t *testing.T, b *Batch) map[uint32]int {
	t.Helper()
	out := map[uint32]int{}
	for _, r := range b.recs {
		var rec journalv1alpha1.JournalRecord
		if err := proto.Unmarshal(b.out[r.start:r.end], &rec); err != nil {
			t.Error(err)
			return out
		}
		out[rec.GetSchemaVersion()]++
	}
	return out
}

// TestSwapAtBatchBoundary는 배치를 처리하는 동안 표를 계속 바꿔도 배치 하나의 레코드는 모두 한 버전의 표로 만들어지는지
// 본다(D3 완료 기준: 교체 테스트, -race). 두 표는 schema_version만 달라서 레코드에서 어느 표가 썼는지 보인다.
func TestSwapAtBatchBoundary(t *testing.T) {
	a, b := catalogWithVersion(t, 1001, ""), catalogWithVersion(t, 1002, "")
	p := swapPipeline(t, a, 4)
	srcA := &parse.Source{Parser: a.ParserByID("aips-leef2-v1"), DeviceType: 5}

	stop := make(chan struct{})
	var swaps atomic.Int64
	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		for i := 0; ; i++ {
			select {
			case <-stop:
				return
			default:
			}
			if i%2 == 0 {
				p.Active().Store(b)
			} else {
				p.Active().Store(a)
			}
			swaps.Add(1)
		}
	}()

	var seen sync.Map
	var senders sync.WaitGroup
	for s := 0; s < 4; s++ {
		senders.Add(1)
		go func() {
			defer senders.Done()
			for n := 0; n < 50; n++ {
				bt := p.NewBatch(&metrics.Listener{ID: "t"})
				for i := 0; i < 200; i++ {
					bt.Add([]byte(leefLine), srcA, 1)
				}
				if err := p.SubmitWait(context.Background(), bt); err != nil {
					t.Error(err)
					return
				}
				versions := batchVersions(t, bt)
				if len(versions) != 1 {
					t.Errorf("배치 하나에 표 버전이 섞였다: %v", versions)
				}
				for v := range versions {
					seen.Store(v, true)
				}
				p.Release(bt)
			}
		}()
	}
	senders.Wait()
	close(stop)
	wg.Wait()
	_, sawA := seen.Load(uint32(1001))
	_, sawB := seen.Load(uint32(1002))
	if !sawA || !sawB || swaps.Load() < 2 {
		t.Fatalf("교체가 처리 중에 일어나지 않았다(본 버전 1001:%v 1002:%v, 교체 %d번)", sawA, sawB, swaps.Load())
	}
}

// TestSwapRemovesParser는 새 표에 수신기의 파서가 없으면(사용자 등록 로그 유형을 내렸다) 그 줄을 버리지 않고
// unknown_module로 raw만 남기고 미등록 후보로 세는지 본다. 같은 id의 파서가 있으면 새 표의 것으로 옮긴다.
func TestSwapRemovesParser(t *testing.T) {
	a := catalogWithVersion(t, 1001, "")
	p := swapPipeline(t, a, 1)
	srcA := &parse.Source{Parser: a.ParserByID("aips-leef2-v1"), DeviceType: 5}
	submit := func() *Batch {
		bt := p.NewBatch(&metrics.Listener{ID: "t"})
		bt.Add([]byte(leefLine), srcA, 1)
		if err := p.SubmitWait(context.Background(), bt); err != nil {
			t.Fatal(err)
		}
		return bt
	}
	parsed := func(bt *Batch) *journalv1alpha1.JournalRecord {
		var rec journalv1alpha1.JournalRecord
		if err := proto.Unmarshal(bt.out[bt.recs[0].start:bt.recs[0].end], &rec); err != nil {
			t.Fatal(err)
		}
		return &rec
	}

	// 같은 콘텐츠의 새 표: 앞 표에서 고른 파서를 id로 옮겨 정상 처리한다.
	p.Active().Store(catalogWithVersion(t, 1002, ""))
	if rec := parsed(submit()); rec.GetModuleId() != 1000004 || rec.GetSchemaVersion() != 1002 {
		t.Fatalf("새 표로 옮기지 못했다: module %d, version %d", rec.GetModuleId(), rec.GetSchemaVersion())
	}
	// 파서가 빠진 표: raw만 남고 FLAG_PARSE_FAILED, 미등록 후보 하나.
	p.Active().Store(catalogWithVersion(t, 1003, "aips-leef2-v1"))
	rec := parsed(submit())
	if rec.GetFlags()&parse.FlagParseFailed == 0 || string(rec.GetRaw()) != leefLine || rec.GetSchemaVersion() != 1003 {
		t.Fatalf("파서가 없는 줄: flags %x, raw %q, version %d", rec.GetFlags(), rec.GetRaw(), rec.GetSchemaVersion())
	}
	cands, _ := p.Unmatched().Snapshot()
	if len(cands) != 1 || cands[0].Count != 1 || cands[0].DeviceType != 5 {
		t.Fatalf("미등록 후보 %v", cands)
	}
}

// TestUnmatchedCandidates는 unknown_module 줄을 (장비 종류, 파서, 모듈 칸 값)으로 세는지 본다. 원본은 남기지 않는다.
func TestUnmatchedCandidates(t *testing.T) {
	a := catalogWithVersion(t, 1001, "")
	p := swapPipeline(t, a, 1)
	src := &parse.Source{Parser: a.ParserByID("aips-leef2-v1"), DeviceType: 5}
	bt := p.NewBatch(&metrics.Listener{ID: "t"})
	for i := 0; i < 3; i++ {
		bt.Add([]byte("LEEF:2.0|Clips|AIPS|1|newlog||k=v"), src, 1)
	}
	bt.Add([]byte("LEEF:2.0|Clips|AIPS|1|other||k=v"), src, 1)
	bt.Add([]byte(leefLine), src, 1)
	if err := p.SubmitWait(context.Background(), bt); err != nil {
		t.Fatal(err)
	}
	cands, other := p.Unmatched().Snapshot()
	if len(cands) != 2 || other != 0 || cands[0].Token != "newlog" || cands[0].Count != 3 ||
		cands[0].ParserID != "aips-leef2-v1" || cands[1].Token != "other" {
		t.Fatalf("후보 %+v, 기타 %d", cands, other)
	}
}
