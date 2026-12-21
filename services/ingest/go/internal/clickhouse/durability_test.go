package clickhouse

import (
	"context"
	"net/http"
	"net/http/httptest"
	"slices"
	"testing"
	"time"
)

func TestInsertDurabilityOffParses(t *testing.T) {
	for _, tc := range []struct {
		body string
		want []string
	}{
		{"fsync_after_insert\t1\nfsync_part_directory\t1\n", nil},
		{"fsync_after_insert\t0\nfsync_part_directory\t1\n", []string{"fsync_after_insert"}},
		{"", []string{"fsync_after_insert", "fsync_part_directory"}}, // 모르는 서버(설정 없음)는 꺼진 것으로 본다
	} {
		srv := httptest.NewServer(http.HandlerFunc(func(rw http.ResponseWriter, _ *http.Request) {
			_, _ = rw.Write([]byte(tc.body))
		}))
		w, err := New(Config{URL: srv.URL, Database: "x", Timeout: 5 * time.Second})
		if err != nil {
			t.Fatal(err)
		}
		off, err := w.InsertDurabilityOff(context.Background())
		srv.Close()
		if err != nil || !slices.Equal(off, tc.want) {
			t.Fatalf("응답 %q: %v, %v, 기대 %v", tc.body, off, err, tc.want)
		}
	}
}
