//go:build integration

// ST-K5 통합 테스트: 디스크 상한에 닿으면 가장 오래된 날의 파티션부터 원본 테이블에서 지우고, 오늘 파티션과 롤업은 남긴다.
// 볼륨 사용률은 바꿔 끼운다 — 공유 ClickHouse의 디스크를 실제로 채우지 않는다. 지우기·찾기는 실제 ClickHouse(clips_d)에서 한다.
//
//	go test -tags integration -p 1 ./services/ingest/go/...
package clickhouse

import (
	"context"
	"fmt"
	"testing"
	"time"

	"github.com/life-coding/clips/journal/go/store"
)

func TestDiskLimitDropsOldestPartitionsFirst(t *testing.T) {
	w := resetTestDatabase(t, repoRoot(t))
	ctx := context.Background()
	now := time.Now().UTC()
	day := func(back int) time.Time { return now.AddDate(0, 0, -back) }

	// 5일 전·3일 전·오늘에 각 10건. 5일 전은 위협 테이블에도 둔다(파티션 하나를 모든 원본 테이블에서 지우는지).
	var recs []store.StoredRecord
	for i, d := range []time.Time{day(5), day(3), now} {
		for j := range 10 {
			r := record(uint64(i*10+j), 2101)
			r.EventTimeMicros = d.UnixMicro() + int64(j)
			recs = append(recs, r)
		}
	}
	threat := record(30, 1000004)
	threat.EventTimeMicros = day(5).UnixMicro()
	threat.Fields = nil
	recs = append(recs, threat)
	if res, err := w.Write(ctx, batchOf(0, recs...)); err != nil || res.Status != store.WriteOK {
		t.Fatalf("Write: %+v, %v", res, err)
	}
	rollupsBefore := w.query(t, "SELECT count() FROM rollup_stats_1d")

	ratio := 0.85
	w.diskProbe = func(context.Context) (DiskStatus, error) { return DiskStatus{TotalBytes: 100, UsedRatio: ratio}, nil }
	w.cfg.DiskMaxUsedRatio, w.cfg.DiskWarnUsedRatio = 0.9, 0.8
	var seen []DiskStatus
	w.cfg.ObserveDisk = func(st DiskStatus) { seen = append(seen, st) }

	// 경고선 위, 상한 아래: 경고만 하고 지우지 않는다.
	res, err := w.ApplyRetention(ctx, now)
	if err != nil || res.More || res.DeletedRecords != 0 {
		t.Fatalf("경고 구간: %+v, %v", res, err)
	}
	if len(seen) != 1 || !seen[0].Warning {
		t.Fatalf("경고 지표가 나가지 않았다: %+v", seen)
	}

	// 상한 위: 가장 오래된 날(5일 전, 원본 11건)부터.
	ratio = 0.95
	res, err = w.ApplyRetention(ctx, now)
	if err != nil || !res.More || res.DeletedRecords != 11 || res.DeletedBytes == 0 {
		t.Fatalf("첫 삭제: %+v, %v", res, err)
	}
	if got := w.query(t, "SELECT count() FROM log_threat"); got != "0" {
		t.Fatalf("5일 전 파티션이 log_threat에 남았다: %s", got)
	}
	// 5일 전은 traffic(90일)·threat(180일) 보관 기간 안이다 — 보관 기간보다 일찍 지운 날로 센다(FX11). 표의 지금 TTL을 읽는다.
	if n, ok := w.EarlyDeletedDays(); !ok || n != 1 {
		t.Fatalf("이르게 지운 날 %d %v, 기대 1", n, ok)
	}
	res, err = w.ApplyRetention(ctx, now)
	if err != nil || !res.More || res.DeletedRecords != 10 {
		t.Fatalf("둘째 삭제(3일 전): %+v, %v", res, err)
	}
	if n, _ := w.EarlyDeletedDays(); n != 2 {
		t.Fatalf("이르게 지운 날 %d, 기대 2", n)
	}
	// 오늘 파티션만 남았다. 상한을 넘어도 오늘은 지우지 않는다.
	res, err = w.ApplyRetention(ctx, now)
	if err != nil || res.More || res.DeletedRecords != 0 {
		t.Fatalf("오늘만 남은 뒤: %+v, %v", res, err)
	}
	want := fmt.Sprintf("10\t%s", now.Format("20060102"))
	if got := w.query(t, "SELECT count(), toString(toYYYYMMDD(min(event_time))) FROM log_traffic FORMAT TSVRaw"); got != want {
		t.Fatalf("log_traffic 남은 것 %q, 기대 %q", got, want)
	}
	if got := w.query(t, "SELECT count() FROM rollup_stats_1d"); got != rollupsBefore {
		t.Fatalf("롤업이 지워졌다: %s → %s", rollupsBefore, got)
	}
}

// TestMeasureDisk는 실제 ClickHouse에서 볼륨·DB 사용량을 읽을 수 있는지 본다(권한·응답 모양).
func TestMeasureDisk(t *testing.T) {
	w := resetTestDatabase(t, repoRoot(t))
	if _, err := w.Write(context.Background(), batchOf(0, record(0, 2101))); err != nil {
		t.Fatal(err)
	}
	st, err := w.measureDisk(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if st.TotalBytes == 0 || st.FreeBytes > st.TotalBytes || st.UsedBytes == 0 || st.UsedRatio <= 0 || st.UsedRatio >= 1 {
		t.Fatalf("디스크 상태 %+v", st)
	}
}
