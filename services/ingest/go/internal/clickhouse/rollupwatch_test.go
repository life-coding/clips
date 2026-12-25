package clickhouse

import (
	"testing"
	"time"
)

func TestParseRollupErrors(t *testing.T) {
	n, view, last, err := parseRollupErrors("2\tclips_d.mv_stats_1m_traffic\t1798243200000001\n")
	if err != nil || n != 2 || view != "clips_d.mv_stats_1m_traffic" || !last.Equal(time.UnixMicro(1798243200000001)) {
		t.Fatalf("%d %q %v %v", n, view, last, err)
	}
	// 오류가 없으면 argMax·max는 빈 값·0이다 — 건수만 본다.
	if n, _, _, err := parseRollupErrors("0\t\t0\n"); err != nil || n != 0 {
		t.Fatalf("빈 결과 %d %v", n, err)
	}
	for _, bad := range []string{"", "x\ty\t1", "1\tv\tz", "1\t2"} {
		if _, _, _, err := parseRollupErrors(bad); err == nil {
			t.Errorf("%q: 오류여야 한다", bad)
		}
	}
}
