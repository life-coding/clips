//go:build integration

package clickhouse

import (
	"context"
	"slices"
	"testing"
)

// TestInsertDurabilityOff는 확정 설정을 실제 ClickHouse에서 읽을 수 있는지 본다. 공유 서버가 새 설정 파일로 다시 떴는지는
// 환경마다 달라 값은 단정하지 않는다 — 돌려준 이름이 아는 설정 안에 있는지만 본다.
func TestInsertDurabilityOff(t *testing.T) {
	w, err := New(itConfig())
	if err != nil {
		t.Fatal(err)
	}
	off, err := w.InsertDurabilityOff(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	for _, name := range off {
		if !slices.Contains(durabilitySettings, name) {
			t.Fatalf("모르는 설정 이름 %q", name)
		}
	}
	t.Logf("꺼진 확정 설정: %v", off)
}
