package clickhouse

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// TestParseRollupPlanFromCreateSQL: 생성기 산출물 create.sql에서 롤업 MV와 원본 보관 일수를 모두 읽는다. MV가 늘거나 모양이
// 바뀌면(WHERE·FROM 줄) 재계산이 조용히 어떤 롤업을 빠뜨리지 않게 여기서 드러난다.
func TestParseRollupPlanFromCreateSQL(t *testing.T) {
	ddl, err := os.ReadFile(filepath.Join(repoRoot(t), "schema", "ddl", "clickhouse", "create.sql"))
	if err != nil {
		t.Fatal(err)
	}
	plan, err := ParseRollupPlan(string(ddl))
	if err != nil {
		t.Fatal(err)
	}
	if got := strings.Count(string(ddl), "TO `rollup_"); len(plan.Views) != got {
		t.Fatalf("롤업 MV %d개를 읽었다, create.sql에는 %d개", len(plan.Views), got)
	}
	if len(plan.Targets()) != 10 {
		t.Fatalf("롤업 테이블 %v, 기대 10개(storage.properties rollup.names × intervals)", plan.Targets())
	}
	if plan.Retention["log_metrics"] != 30 || plan.Retention["log_threat"] != 180 {
		t.Fatalf("보관 일수 %v", plan.Retention)
	}
	for _, v := range plan.Views {
		if !strings.HasPrefix(v.Select, "SELECT") || !strings.Contains(v.Select, "FROM `"+v.Source+"`") {
			t.Fatalf("%s SELECT 모양: %q", v.Name, v.Select[:40])
		}
	}
}

func TestParseRollupPlanRejectsWhere(t *testing.T) {
	ddl := "CREATE TABLE IF NOT EXISTS `log_x` (a Int8)\nTTL toDateTime(`event_time`) + INTERVAL 9 DAY;\n" +
		"CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_r_1m_x` TO `rollup_r_1m` AS\nSELECT 1\nFROM `log_x`\nWHERE a = 1\nGROUP BY a;\n"
	if _, err := ParseRollupPlan(ddl); err == nil {
		t.Fatal("WHERE가 있는 롤업 MV는 거절해야 한다")
	}
}

// TestRecomputeValidatesRange: 범위 검사는 ClickHouse에 묻기 전에 한다(잘못된 요청이 아무것도 지우지 않는다).
func TestRecomputeValidatesRange(t *testing.T) {
	w, err := New(Config{URL: "http://127.0.0.1:1", Database: "none", Timeout: time.Second})
	if err != nil {
		t.Fatal(err)
	}
	plan := RollupPlan{Views: []RollupView{{Name: "mv_r_1m_x", Target: "rollup_r_1m", Source: "log_x"}},
		Retention: map[string]int{"log_x": 30}}
	day := time.Date(2026, 12, 20, 0, 0, 0, 0, time.UTC)
	now := day.Add(72 * time.Hour)
	for name, req := range map[string]RecomputeRequest{
		"날 경계 아님": {From: day.Add(time.Hour), To: day.Add(24 * time.Hour), Now: now},
		"빈 기간":    {From: day, To: day, Now: now},
		"상한 넘음":   {From: day.Add(-40 * 24 * time.Hour), To: day, Now: now},
		"미래":      {From: now.Add(48 * time.Hour), To: now.Add(72 * time.Hour), Now: now},
		"모르는 테이블": {From: day, To: day.Add(24 * time.Hour), Now: now, Targets: []string{"rollup_nope"}},
		"보관 기간 밖": {From: now.Add(-31 * 24 * time.Hour).Truncate(24 * time.Hour), To: now.Add(-30 * 24 * time.Hour).Truncate(24 * time.Hour), Now: now},
	} {
		if _, err := w.Recompute(context.Background(), plan, req); err == nil {
			t.Errorf("%s: 오류여야 한다", name)
		} else if strings.Contains(err.Error(), "127.0.0.1") {
			t.Errorf("%s: ClickHouse에 묻기 전에 거절해야 한다: %v", name, err)
		}
	}
}
