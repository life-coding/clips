package clickhouse

import (
	"context"
	"strings"
	"testing"
	"time"
)

func TestLoadConfigDiskLimits(t *testing.T) {
	base := map[string]string{KeyURL: "http://127.0.0.1:18123", KeyDatabase: "clips_d"}
	with := func(kv ...string) map[string]string {
		m := map[string]string{}
		for k, v := range base {
			m[k] = v
		}
		for i := 0; i+1 < len(kv); i += 2 {
			m[kv[i]] = kv[i+1]
		}
		return m
	}
	c, _, err := LoadConfig(with())
	if err != nil || c.DiskMaxUsedRatio != 0 {
		t.Fatalf("상한 없는 기본 설정: %+v, %v", c, err)
	}
	c, _, err = LoadConfig(with(KeyDiskMaxUsedRatio, "0.9"))
	if err != nil || c.DiskMaxUsedRatio != 0.9 || c.DiskWarnUsedRatio != DefaultDiskWarnUsedRatio {
		t.Fatalf("상한 0.9: %+v, %v", c, err)
	}
	c, _, err = LoadConfig(with(KeyDiskMaxUsedRatio, "0.7"))
	if err != nil || c.DiskWarnUsedRatio != 0.7 {
		t.Fatalf("상한이 기본 경고선보다 낮으면 경고선을 상한으로 내린다: %+v, %v", c, err)
	}
	c, _, err = LoadConfig(with(KeyDiskMaxUsedRatio, "0.95", KeyDiskWarnUsedRatio, "0.9"))
	if err != nil || c.DiskWarnUsedRatio != 0.9 {
		t.Fatalf("경고선 지정: %+v, %v", c, err)
	}
	for _, bad := range [][]string{
		{KeyDiskMaxUsedRatio, "0"}, {KeyDiskMaxUsedRatio, "1.5"}, {KeyDiskMaxUsedRatio, "90%"},
		{KeyDiskMaxUsedRatio, "0.8", KeyDiskWarnUsedRatio, "0.9"}, {KeyDiskWarnUsedRatio, "0.5"},
	} {
		if _, _, err := LoadConfig(with(bad...)); err == nil {
			t.Fatalf("%v를 받았다", bad)
		}
	}
}

func TestDiskStatusOf(t *testing.T) {
	// 전체 100, 남은 20 → 점유 80. 그중 10은 이미 지운(비활성) part라 곧 치워진다 → 사용률 0.7.
	st := diskStatusOf(50, 10, 20, 100)
	if st.UsedRatio < 0.699 || st.UsedRatio > 0.701 {
		t.Fatalf("사용률 %v, 기대 0.7", st.UsedRatio)
	}
	if st := diskStatusOf(0, 0, 0, 0); st.UsedRatio != 0 {
		t.Fatalf("모르는 볼륨(전체 0)은 사용률 0으로 본다: %v", st.UsedRatio)
	}
	if st := diskStatusOf(0, 500, 20, 100); st.UsedRatio != 0 {
		t.Fatalf("치울 예정이 점유보다 커도 음수가 되지 않는다: %v", st.UsedRatio)
	}
}

func TestIsPartitionID(t *testing.T) {
	for _, ok := range []string{"20261221", "19700101"} {
		if !isPartitionID(ok) {
			t.Fatalf("%q를 거절했다", ok)
		}
	}
	for _, bad := range []string{"", "all", "2026122", "202612211", "2026122'", "2026-12-"} {
		if isPartitionID(bad) {
			t.Fatalf("%q를 받았다", bad)
		}
	}
}

// TestApplyRetentionWithoutLimitDoesNothing은 상한을 정하지 않으면 ClickHouse에 묻지도 않는다는 것을 본다(TTL만 쓴다).
func TestApplyRetentionWithoutLimitDoesNothing(t *testing.T) {
	w, err := New(Config{URL: "http://127.0.0.1:1", Database: "x", Timeout: time.Second})
	if err != nil {
		t.Fatal(err)
	}
	res, err := w.ApplyRetention(context.Background(), time.Now())
	if err != nil || res.More || res.DeletedBytes != 0 {
		t.Fatalf("%+v, %v", res, err)
	}
}

func TestTableNamesParam(t *testing.T) {
	w, err := New(Config{})
	if err != nil {
		t.Fatal(err)
	}
	p := w.tableNamesParam()
	if !strings.HasPrefix(p, "['log_") || !strings.HasSuffix(p, "']") || strings.Contains(p, "rollup") {
		t.Fatalf("원본 테이블 목록 파라미터 %q", p)
	}
}
