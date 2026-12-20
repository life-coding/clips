package pipeline

import (
	"context"
	"io"
	"log/slog"
	"net/netip"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/live"
	"github.com/life-coding/clips/services/ingest/go/internal/metrics"
	"github.com/life-coding/clips/services/ingest/go/internal/parse"
	"github.com/life-coding/clips/services/ingest/go/internal/quarantine"
	"google.golang.org/protobuf/proto"
)

// leefLine은 aips-leef2-v1 파서가 Aips_Event로 읽는 줄이다.
const leefLine = "LEEF:2.0|Clips|AIPS|1|event||stime=20190528T111400.671\tsrc_ip=192.0.2.1\tblock=1"

// unknownLine은 같은 파서가 읽지만 모듈(newlog)이 없는 줄이다(처음 보는 로그 종류).
const unknownLine = "LEEF:2.0|Clips|AIPS|1|newlog||k=v"

func catalogWithVersion(t testing.TB, v uint32) *catalog.Catalog {
	t.Helper()
	tables := catalog.Generated()
	tables.SchemaVersion = v
	cat, err := catalog.BuildFrom(tables)
	if err != nil {
		t.Fatal(err)
	}
	return cat
}

func swapPipeline(t testing.TB, first *live.State, workers int, q *quarantine.Store) *Pipeline {
	t.Helper()
	reg := metrics.New(first.Catalog.SchemaVersion, nil, first.Catalog.DeviceTypeName, 1e9)
	p := New(Options{Catalog: first.Catalog, Active: live.NewActive(first), Quarantine: q,
		Writer: &fakeWriter{durableHead: ^uint64(0)}, Metrics: reg, Workers: workers,
		QueueBatches: 4, MaxRawBytes: 1 << 20, Logger: slog.New(slog.NewTextHandler(io.Discard, nil))})
	t.Cleanup(p.Close)
	return p
}

func records(t testing.TB, b *Batch) []*journalv1alpha1.JournalRecord {
	t.Helper()
	var out []*journalv1alpha1.JournalRecord
	for _, r := range b.recs {
		var rec journalv1alpha1.JournalRecord
		if err := proto.Unmarshal(b.out[r.start:r.end], &rec); err != nil {
			t.Fatal(err)
		}
		out = append(out, &rec)
	}
	return out
}

func submit(t testing.TB, p *Pipeline, lines []string, addr netip.Addr) *Batch {
	t.Helper()
	bt := p.NewBatch(&metrics.Listener{ID: "udp-514"})
	for _, l := range lines {
		bt.Add([]byte(l), addr, time.Now().UnixMicro())
	}
	if err := p.SubmitWait(context.Background(), bt); err != nil {
		t.Fatal(err)
	}
	return bt
}

// TestSwapAtBatchBoundary는 배치를 처리하는 동안 설정 판(로그 유형 표 + 장비 표)을 계속 바꿔도 배치 하나의 레코드는 모두 한
// 판으로 만들어지는지 본다(IC-R13, D4 완료 기준 "배치 하나는 한 판", -race). 두 판은 schema_version과 장비의 테넌트가
// 다르다 — 레코드에서 어느 판이 썼는지와 두 표가 함께 바뀌었는지가 보인다. 버림도 없어야 한다.
func TestSwapAtBatchBoundary(t *testing.T) {
	a := testState(t, catalogWithVersion(t, 1001), 1)
	b := testState(t, catalogWithVersion(t, 1002), 2)
	p := swapPipeline(t, a, 4, nil)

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

	type pair struct{ version, tenant uint32 }
	var seen sync.Map
	var total atomic.Int64
	var senders sync.WaitGroup
	for s := 0; s < 4; s++ {
		senders.Add(1)
		go func() {
			defer senders.Done()
			for n := 0; n < 50; n++ {
				bt := p.NewBatch(&metrics.Listener{ID: "t"})
				for i := 0; i < 200; i++ {
					bt.Add([]byte(leefLine), ipsAddr, 1)
				}
				if err := p.SubmitWait(context.Background(), bt); err != nil {
					t.Error(err)
					return
				}
				kinds := map[pair]int{}
				for _, rec := range records(t, bt) {
					kinds[pair{rec.GetSchemaVersion(), rec.GetTenantId()}]++
				}
				total.Add(int64(len(bt.recs)))
				if len(kinds) != 1 {
					t.Errorf("배치 하나에 판이 섞였다: %v", kinds)
				}
				for k := range kinds {
					if k.version-1000 != k.tenant {
						t.Errorf("로그 유형 표와 장비 표가 다른 판이다: %+v", k)
					}
					seen.Store(k, true)
				}
				p.Release(bt)
			}
		}()
	}
	senders.Wait()
	close(stop)
	wg.Wait()
	_, sawA := seen.Load(pair{1001, 1})
	_, sawB := seen.Load(pair{1002, 2})
	if !sawA || !sawB || swaps.Load() < 2 {
		t.Fatalf("교체가 처리 중에 일어나지 않았다(1001:%v 1002:%v, 교체 %d번)", sawA, sawB, swaps.Load())
	}
	if total.Load() != 4*50*200 {
		t.Fatalf("교체 중 버림: 레코드 %d, 기대 %d", total.Load(), 4*50*200)
	}
}

// TestIdentifyAndRoute는 줄 하나의 갈래를 본다(ingest-config.md §4.2·§4.3·§4.10, lead 결정 2026-12-07).
func TestIdentifyAndRoute(t *testing.T) {
	cat := catalogWithVersion(t, 4)
	q, err := quarantine.Open(quarantine.Config{Dir: t.TempDir()})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	go q.Run(ctx)
	t.Cleanup(func() { cancel(); <-q.Done() })
	p := swapPipeline(t, testState(t, cat, 3), 1, q)

	// 등록 장비 + 맞는 모듈: 정규화, 장비의 테넌트·번호.
	recs := records(t, submit(t, p, []string{leefLine}, ipsAddr))
	if len(recs) != 1 || recs[0].GetDeviceId() != 7 || recs[0].GetTenantId() != 3 || recs[0].GetModuleId() == 0 {
		t.Fatalf("등록 장비 레코드 %+v", recs)
	}
	// 등록 장비 + 처음 보는 로그 종류: Journal에 없고 후보 + 격리.
	if got := records(t, submit(t, p, []string{unknownLine, unknownLine}, ipsAddr)); len(got) != 0 {
		t.Fatalf("처음 보는 로그 종류가 Journal에 들어갔다: %d건", len(got))
	}
	// 로그 유형 없는 등록 장비: 원문 저장(PARSE_FAILED) + 후보 + 격리.
	recs = records(t, submit(t, p, []string{"<13>Dec  6 10:00:00 vendorx app: hello"}, bareAddr))
	if len(recs) != 1 || recs[0].GetDeviceId() != 8 || recs[0].GetFlags()&parse.FlagParseFailed == 0 {
		t.Fatalf("로그 유형 없는 장비 레코드 %+v", recs)
	}
	// 미등록 출발지: device_id 0 + DEVICE_UNKNOWN, 격리하지 않는다. 미등록 표에 호스트 이름과 함께.
	recs = records(t, submit(t, p, []string{"<13>Dec  6 10:00:00 strayhost app: x"}, strayAddr))
	if len(recs) != 1 || recs[0].GetDeviceId() != 0 || recs[0].GetFlags()&parse.FlagDeviceUnknown == 0 {
		t.Fatalf("미등록 레코드 %+v", recs)
	}
	// 호스트 이름 우선 장비: 허용 출발지 안이면 그 장비, 밖이면(위조) 출발지 IP로 넘어간다.
	relay := "<13>Dec  6 10:00:00 RELAY-IPS " + leefLine
	if recs := records(t, submit(t, p, []string{relay}, netip.MustParseAddr("203.0.113.5"))); recs[0].GetDeviceId() != 9 {
		t.Fatalf("허용 출발지 안의 호스트 이름: device %d", recs[0].GetDeviceId())
	}
	if recs := records(t, submit(t, p, []string{relay}, netip.MustParseAddr("198.51.100.5"))); recs[0].GetDeviceId() != 0 {
		t.Fatalf("허용 출발지 밖에서 위조한 호스트 이름을 받았다: device %d", recs[0].GetDeviceId())
	}

	cands := p.Unmatched().Snapshot()
	if len(cands) != 2 {
		t.Fatalf("후보 %+v", cands)
	}
	for _, c := range cands {
		switch c.DeviceID {
		case 7:
			if c.Count != 2 || c.LogTypeID != "aips-leef2-v1" || c.ModuleValue == nil || *c.ModuleValue != "newlog" {
				t.Fatalf("후보 %+v", c)
			}
		case 8:
			if c.Count != 1 || c.LogTypeID != "" || c.ModuleValue != nil {
				t.Fatalf("로그 유형 없는 장비 후보 %+v", c)
			}
		default:
			t.Fatalf("모르는 후보 %+v", c)
		}
	}
	srcs := p.Unregistered().Snapshot()
	if len(srcs) != 2 || srcs[1].Addr != strayAddr || srcs[1].Hostname != "strayhost" || srcs[1].ListenerID != "udp-514" {
		t.Fatalf("미등록 출발지 %+v", srcs)
	}
	waitFor(t, func() bool { return q.Usage().WrittenLines == 3 })
	for _, c := range cands {
		if sum := q.CandidateSummary(c.ID); sum.Lines != int64(c.Count) {
			t.Fatalf("후보 %d의 격리 줄 %d, 기대 %d", c.DeviceID, sum.Lines, c.Count)
		}
	}
}

// TestReprocessBatch는 재처리 배치가 맞는 줄만 Journal에 쓰고 맞지 않는 줄의 번호를 돌려주는지, 후보·미등록 표에 다시 세지
// 않는지 본다(IC-R18, lead 결정 2026-12-07).
func TestReprocessBatch(t *testing.T) {
	p := swapPipeline(t, testState(t, catalogWithVersion(t, 4), 0), 1, nil)
	bt := p.NewBatch(&metrics.Listener{ID: "reprocess"})
	bt.SetReprocess()
	bt.AddFor([]byte(leefLine), ipsAddr, 7, 42)
	bt.AddFor([]byte(unknownLine), ipsAddr, 7, 43)
	bt.AddFor([]byte(leefLine), ipsAddr, 999, 44) // 그사이 지운 장비
	if err := p.SubmitWait(context.Background(), bt); err != nil {
		t.Fatal(err)
	}
	recs := records(t, bt)
	if len(recs) != 1 || recs[0].GetRecvTimeUs() != 42 || recs[0].GetDeviceId() != 7 {
		t.Fatalf("재처리 레코드 %+v", recs)
	}
	if um := bt.Unmatched(); len(um) != 2 || um[0] != 1 || um[1] != 2 {
		t.Fatalf("맞지 않은 줄 %v", um)
	}
	if n := len(p.Unmatched().Snapshot()); n != 0 {
		t.Fatalf("재처리가 후보를 다시 셌다: %d", n)
	}
}

// TestIdentifyParseDoesNotAllocate는 장비 식별·파서 선택·파싱 경로(배치 하나)가 줄마다 할당하지 않는지 본다(D4 완료 기준,
// IC-N1). 등록 장비(IP), 호스트 이름 우선 장비, 미등록 출발지를 섞는다. 격리 쓰기(다른 고루틴)는 빼고 잰다.
func TestIdentifyParseDoesNotAllocate(t *testing.T) {
	st := testState(t, catalogWithVersion(t, 4), 0)
	p := swapPipeline(t, st, 1, nil)
	bt := p.NewBatch(&metrics.Listener{ID: "udp-514"})
	relay := "<13>Dec  6 10:00:00 relay-ips " + leefLine
	for i := 0; i < 64; i++ {
		bt.Add([]byte(leefLine), ipsAddr, int64(i))
		bt.Add([]byte(relay), netip.MustParseAddr("203.0.113.5"), int64(i))
		bt.Add([]byte("<13>Dec  6 10:00:00 strayhost app: x"), strayAddr, int64(i))
	}
	parser := parse.New(st.Catalog, 1<<20)
	acc := newCounters(len(st.Catalog.Modules))
	acc.unmatched = p.Unmatched().NewLocal()
	run := func() {
		p.parseBatch(parser, st, bt, acc)
		acc.flush(p.opt.Metrics, st.Catalog)
		p.Unmatched().Flush(acc.unmatched)
		acc.tally.Flush(p.Unregistered(), p.Devices())
	}
	run()
	if n := testing.AllocsPerRun(20, run); n != 0 {
		t.Fatalf("배치당 할당 %.1f, 기대 0", n)
	}
	if len(bt.recs) != 3*64 {
		t.Fatalf("레코드 %d", len(bt.recs))
	}
}

func waitFor(t testing.TB, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatal("시간 안에 조건이 맞지 않았다")
		}
		time.Sleep(5 * time.Millisecond)
	}
}
