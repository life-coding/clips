package clickhouse

// FX11: 디스크 상한이 보관 기간(표 TTL) 안의 날을 지우면 센다(io.store_retention_early_deleted_days_total). 보관 기간이 이미 지난
// 날(TTL 병합을 기다리던 것)은 세지 않는다. 표의 지금 TTL을 읽는다 — 보관 기간은 화면에서 바뀐다.

import (
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestDeletesEarly(t *testing.T) {
	today := time.Date(2026, 12, 26, 0, 0, 0, 0, time.UTC)
	day := func(back int) time.Time { return today.AddDate(0, 0, -back) }
	tables := []partitionTable{
		{name: "log_traffic", rows: 5, ttlDays: 90},
		{name: "log_threat", rows: 5, ttlDays: 180},
		{name: "log_metrics", rows: 0, ttlDays: 30}, // 행이 없으면 보지 않는다
	}
	for _, tc := range []struct {
		back int
		want []string
	}{
		{back: 200, want: nil},                                  // 둘 다 기간이 지났다
		{back: 181, want: nil},                                  // 위협 180일도 지났다
		{back: 180, want: []string{"log_threat"}},               // 오늘 − 180일: 일부가 아직 기간 안
		{back: 91, want: []string{"log_threat"}},                // 트래픽만 지났다
		{back: 90, want: []string{"log_threat", "log_traffic"}}, // 트래픽도 아직 기간 안
		{back: 10, want: []string{"log_threat", "log_traffic"}},
	} {
		if got := deletesEarly(day(tc.back), today, tables); !slices.Equal(got, tc.want) {
			t.Errorf("%d일 전: %v, 기대 %v", tc.back, got, tc.want)
		}
	}
	// TTL이 없는 표(무기한)의 행을 지우면 언제나 이르다.
	if got := deletesEarly(day(5000), today, []partitionTable{{name: "log_raw", rows: 1}}); !slices.Equal(got, []string{"log_raw"}) {
		t.Errorf("TTL 없는 표: %v", got)
	}
}

func TestParsePartitionTables(t *testing.T) {
	out := "log_traffic\t12\tMergeTree PARTITION BY toYYYYMMDD(event_time) ORDER BY x TTL toDateTime(event_time) + toIntervalDay(30) SETTINGS a = 1\n" +
		"log_threat\t3\tMergeTree TTL toDateTime(event_time) + INTERVAL 180 DAY\n" +
		"log_raw\t1\tMergeTree ORDER BY x\n"
	got, err := parsePartitionTables(out)
	if err != nil {
		t.Fatal(err)
	}
	want := []partitionTable{{"log_traffic", 12, 30}, {"log_threat", 3, 180}, {"log_raw", 1, 0}}
	if !slices.Equal(got, want) {
		t.Fatalf("%+v, 기대 %+v", got, want)
	}
	for _, bad := range []string{"log_traffic\t12\n", "log_traffic\tx\tMergeTree\n", "log_traffic\t1\tTTL toIntervalDay(0)\n"} {
		if _, err := parsePartitionTables(bad); err == nil {
			t.Errorf("%q: 오류여야 한다", bad)
		}
	}
}

// fakeDiskGuardServer는 디스크 상한 정리가 묻는 질의 셋(가장 오래된 파티션, 그 파티션의 표·TTL, DROP)에 답한다.
// tables가 빈 문자열이면 표·TTL 질의에 500으로 답한다(확인 실패).
func fakeDiskGuardServer(t *testing.T, part, tables string, drops *atomic.Int32) *httptest.Server {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(rw http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body) //nolint:errcheck // 시험 서버
		query := r.URL.Query().Get("query") + string(body)
		switch {
		case strings.Contains(query, "DROP PARTITION ID '"+part+"'"):
			drops.Add(1)
		case strings.Contains(query, "INNER JOIN system.tables"):
			if tables == "" {
				http.Error(rw, "boom", http.StatusInternalServerError)
				return
			}
			_, _ = rw.Write([]byte(tables))
		case strings.Contains(query, "GROUP BY partition_id"):
			_, _ = rw.Write([]byte(part + "\t10\t1000\n"))
		default:
			t.Errorf("모르는 질의: %s", query)
			http.Error(rw, "unexpected", http.StatusBadRequest)
		}
	}))
	t.Cleanup(srv.Close)
	return srv
}

func TestApplyRetentionCountsEarlyDeletes(t *testing.T) {
	now := time.Date(2026, 12, 26, 12, 0, 0, 0, time.UTC)
	for _, tc := range []struct {
		name   string
		part   string
		tables string
		want   uint64
	}{
		{"보관 기간 안", "20261201", "log_traffic\t10\tMergeTree TTL toDateTime(event_time) + toIntervalDay(90)\n", 1},
		{"보관 기간이 지난 날", "20260901", "log_traffic\t10\tMergeTree TTL toDateTime(event_time) + toIntervalDay(90)\n", 0},
		{"확인 실패는 이르게 지운 것으로", "20260901", "", 1},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var drops atomic.Int32
			srv := fakeDiskGuardServer(t, tc.part, tc.tables, &drops)
			w, err := New(Config{URL: srv.URL, Database: "x", Timeout: 5 * time.Second, DiskMaxUsedRatio: 0.9,
				DiskWarnUsedRatio: 0.8})
			if err != nil {
				t.Fatal(err)
			}
			w.diskProbe = func(context.Context) (DiskStatus, error) { return DiskStatus{TotalBytes: 100, UsedRatio: 0.95}, nil }
			if n, ok := w.EarlyDeletedDays(); !ok || n != 0 {
				t.Fatalf("처음: %d %v", n, ok)
			}
			res, err := w.ApplyRetention(context.Background(), now)
			if err != nil || !res.More || res.DeletedRecords != 10 {
				t.Fatalf("%+v, %v", res, err)
			}
			// DROP은 원본 표마다 하나다. 확인이 실패해도 공간은 만든다.
			if int(drops.Load()) != len(w.tableNames()) {
				t.Fatalf("DROP %d번, 원본 표 %d개", drops.Load(), len(w.tableNames()))
			}
			if n, _ := w.EarlyDeletedDays(); n != tc.want {
				t.Fatalf("이르게 지운 날 %d, 기대 %d", n, tc.want)
			}
		})
	}
}

// 상한을 쓰지 않으면 지표가 null이다(0이면 "일찍 지운 적 없음"으로 읽힌다).
func TestEarlyDeletedDaysUnknownWithoutLimit(t *testing.T) {
	w, err := New(Config{})
	if err != nil {
		t.Fatal(err)
	}
	if _, ok := w.EarlyDeletedDays(); ok {
		t.Fatal("상한이 없는데 값이 있다")
	}
}

// 감독이 런너를 다시 띄우면 writer가 바뀐다. 누적 수는 부르는 쪽이 넘긴 곳에 남아야 한다 — 0으로 돌아가면 알람(늘었을 때 발동)이
// 기준만 다시 잡고 그 사이의 이른 삭제를 놓친다.
func TestEarlyDeletedSharedAcrossWriters(t *testing.T) {
	var shared atomic.Uint64
	first, err := New(Config{DiskMaxUsedRatio: 0.9, DiskWarnUsedRatio: 0.8, EarlyDeleted: &shared})
	if err != nil {
		t.Fatal(err)
	}
	first.earlyDeleted.Add(2)
	second, err := New(Config{DiskMaxUsedRatio: 0.9, DiskWarnUsedRatio: 0.8, EarlyDeleted: &shared})
	if err != nil {
		t.Fatal(err)
	}
	if n, ok := second.EarlyDeletedDays(); !ok || n != 2 {
		t.Fatalf("새 writer: %d %v", n, ok)
	}
}
