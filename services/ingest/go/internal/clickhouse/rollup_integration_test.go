//go:build integration

// 롤업 안정성 통합 테스트(작업 H39 PA-4): MV 오류가 원본 저장을 막지 않는다, 오류를 센다, 원본에서 롤업을 다시 만든다.
// 접속·DB는 writer_integration_test.go와 같다(CLIPS_CH_TEST_DB, 기본 clips_d).
package clickhouse

import (
	"context"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/life-coding/clips/journal/go/store"
)

// TestMVErrorDoesNotBlockRawInsert: 원천 테이블에 붙은 MV 하나가 늘 오류를 내도 INSERT가 성공하고 원본·다른 롤업은 들어간다.
// 기본값(materialized_views_ignore_errors=0)이면 INSERT가 매번 실패해 저장 소비자가 같은 배치를 계속 다시 보내고 원본 저장이
// 멈춘다(H39 결과 1). 감시는 그 오류를 센다.
func TestMVErrorDoesNotBlockRawInsert(t *testing.T) {
	w := resetTestDatabase(t, repoRoot(t))
	ctx := context.Background()
	start := time.Now().Add(-time.Second)
	for _, stmt := range []string{
		"CREATE TABLE IF NOT EXISTS `h39_broken_sink` (`n` UInt64) ENGINE = MergeTree ORDER BY tuple()",
		// throwIf: 블록마다 늘 실패하는 MV(형 변환 실패 같은 실제 오류를 대신한다).
		"CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_h39_broken` TO `h39_broken_sink` AS " +
			"SELECT throwIf(count() > 0, 'h39 broken view') AS `n` FROM `log_traffic`",
	} {
		w.query(t, stmt)
	}
	t.Cleanup(func() {
		w.query(t, "DROP VIEW IF EXISTS `mv_h39_broken`")
		w.query(t, "DROP TABLE IF EXISTS `h39_broken_sink`")
	})

	res, err := w.Write(ctx, batchOf(0, record(0, 2101), record(1, 2101), record(2, 2101)))
	if err != nil || res.Status != store.WriteOK || res.DurableNextOffset != 3 {
		t.Fatalf("MV 오류가 있어도 쓰기는 OK여야 한다: %+v %v", res, err)
	}
	if got := w.query(t, "SELECT count() FROM log_traffic"); got != "3" {
		t.Fatalf("원본 행 %s, 기대 3", got)
	}
	if got := w.query(t, "SELECT sum(event_count) FROM rollup_stats_1m"); got != "3" {
		t.Fatalf("다른 롤업 event_count %s, 기대 3 — 오류 난 MV만 빠져야 한다", got)
	}

	watch := NewRollupWatch(w, start, nil)
	if _, ok := watch.Total(); ok {
		t.Fatal("첫 확인 전에는 모른다여야 한다")
	}
	deadline := time.Now().Add(30 * time.Second)
	for {
		w.query(t, "SYSTEM FLUSH LOGS")
		if err := watch.Check(ctx); err != nil {
			t.Fatal(err)
		}
		if n, ok := watch.Total(); ok && n > 0 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("system.query_views_log에서 MV 오류를 세지 못했다")
		}
		time.Sleep(200 * time.Millisecond)
	}
	if got := watch.LastView(); got != "mv_h39_broken" {
		t.Fatalf("마지막 오류 MV %q, 기대 mv_h39_broken", got)
	}
	// 같은 오류를 두 번 세지 않는다.
	before, _ := watch.Total()
	if err := watch.Check(ctx); err != nil {
		t.Fatal(err)
	}
	if after, _ := watch.Total(); after != before {
		t.Fatalf("다시 확인했더니 %d → %d — 이미 센 오류를 또 셌다", before, after)
	}
}

// TestRecomputeRebuildsRollup: 롤업을 지워도(빠진 블록 흉내) 재계산이 원본에서 같은 값을 다시 만들고, 두 번 돌려도 같다.
func TestRecomputeRebuildsRollup(t *testing.T) {
	root := repoRoot(t)
	w := resetTestDatabase(t, root)
	ctx := context.Background()
	if _, err := w.Write(ctx, batchOf(0, record(0, 2101), record(1, 2101), record(2, 2101), record(3, 2101))); err != nil {
		t.Fatal(err)
	}
	want := w.query(t, "SELECT sum(event_count), sum(sum_bytes), uniqMerge(distinct_src_ip) FROM rollup_stats_1m FORMAT TSV")
	w.query(t, "TRUNCATE TABLE rollup_stats_1m")
	w.query(t, "TRUNCATE TABLE rollup_stats_1d")

	ddl, err := os.ReadFile(filepath.Join(root, "schema", "ddl", "clickhouse", "create.sql"))
	if err != nil {
		t.Fatal(err)
	}
	plan, err := ParseRollupPlan(string(ddl))
	if err != nil {
		t.Fatal(err)
	}
	day := time.UnixMicro(baseTimeUS).UTC().Truncate(24 * time.Hour)
	req := RecomputeRequest{From: day, To: day.Add(24 * time.Hour), Targets: []string{"rollup_stats_1m", "rollup_stats_1d"},
		// 이틀 뒤로 본다 — 그날 구간이 모두 끝난 것으로 보여 건너뛰지 않는다.
		Now: time.Now().Add(48 * time.Hour)}
	for round := range 2 {
		var seen int
		req.Progress = func(RecomputeStep) { seen++ }
		steps, err := w.Recompute(ctx, plan, req)
		if err != nil {
			t.Fatalf("%d회: %v", round+1, err)
		}
		if len(steps) != 2 || seen != 2 || steps[1].Done != 2 || steps[1].Total != 2 {
			t.Fatalf("%d회 단계 %+v(진행 %d)", round+1, steps, seen)
		}
		if got := w.query(t, "SELECT sum(event_count), sum(sum_bytes), uniqMerge(distinct_src_ip) FROM rollup_stats_1m FORMAT TSV"); got != want {
			t.Fatalf("%d회 재계산 1m = %q, 기대 %q", round+1, got, want)
		}
		if got := w.query(t, "SELECT sum(event_count) FROM rollup_stats_1d"); got != "4" {
			t.Fatalf("%d회 재계산 1d event_count %s, 기대 4", round+1, got)
		}
	}

	// 지금 시각 기준으로는 오늘 1d 구간이 끝나지 않았다 — 건너뛴다(지금 들어오는 MV 행과 겹치지 않게).
	req.Now, req.Progress = time.Time{}, nil
	req.Targets = []string{"rollup_stats_1d"}
	steps, err := w.Recompute(ctx, plan, req)
	if err != nil || len(steps) != 1 || !steps[0].Skipped {
		t.Fatalf("열린 1d 구간은 건너뛰어야 한다: %+v %v", steps, err)
	}
	// 원본이 없는 날(보관 기간 밖)은 거절한다.
	old := day.Add(-200 * 24 * time.Hour)
	if _, err := w.Recompute(ctx, plan, RecomputeRequest{From: old, To: old.Add(24 * time.Hour)}); err == nil {
		t.Fatal("보관 기간 밖은 거절해야 한다")
	}
}
