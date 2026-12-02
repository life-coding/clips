package queryset

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func examplesDir(t *testing.T) string {
	t.Helper()
	return filepath.Join("..", "..", "..", "spec", "ir", "examples")
}

// 예제 시간 범위가 기간 길이를 유지한 채 기준 시각으로 옮겨지는지, recv_time 범위는
// recv 기준을 쓰는지, 데이터에서 고른 값이 들어가는지 본다.
func TestLoadCasesShiftsAndParams(t *testing.T) {
	ev := time.Date(2027, 3, 10, 12, 0, 0, 0, time.UTC)
	rv := time.Date(2027, 3, 11, 0, 0, 0, 0, time.UTC)
	cs, err := LoadCases(examplesDir(t), Anchors{Event: ev, Recv: rv},
		Params{IP: "10.1.2.3", SessionID: "s-1", DevField: "host_name", DevModule: 2101})
	if err != nil {
		t.Fatal(err)
	}
	got := map[string]map[string]any{}
	for _, c := range cs {
		got[c.Name] = c.ir
	}
	for _, name := range []string{"Q1", "Q2", "Q3", "Q4", "Q5", "Q6", "Q7", "Q7.sig", "Q7.dev",
		"Q8.5m", "Q8.1d", "Q9", "Q10", "Q12", "Q11.w"} {
		if got[name] == nil {
			t.Fatalf("%s가 없다", name)
		}
	}
	tr := asMap(t, got["Q3"]["time_range"])
	if tr["to"] != "2027-03-10T12:00:00Z" || tr["from"] != "2027-02-08T12:00:00Z" {
		t.Errorf("Q3 범위(30일)가 옮겨지지 않았다: %v", tr)
	}
	tr = asMap(t, got["Q11.w"]["time_range"])
	if tr["to"] != "2027-03-11T00:00:00Z" || tr["from"] != "2027-03-10T22:00:00Z" {
		t.Errorf("Q11 recv_time 범위는 recv 기준이어야 한다: %v", tr)
	}
	b := mustJSON(t, got["Q3"])
	if strings.Count(b, "10.1.2.3") != 2 || strings.Contains(b, "203.0.113.45") {
		t.Errorf("Q3 IP가 바뀌지 않았다: %s", b)
	}
	b = mustJSON(t, got["Q12"])
	if !strings.Contains(b, `"s-1"`) {
		t.Errorf("Q12 session_id가 바뀌지 않았다: %s", b)
	}
	// int64 값이 실수로 바뀌지 않아야 한다(json.Number 유지).
	b = mustJSON(t, got["Q2"])
	if !strings.Contains(b, `"value":445`) {
		t.Errorf("Q2 int64 값이 바뀌었다: %s", b)
	}
	if _, ok := got["Q1"]["$comment"]; ok {
		t.Error("$comment가 남았다")
	}
}

func TestLoadCasesNeedsAnchors(t *testing.T) {
	if _, err := LoadCases(examplesDir(t), Anchors{}, Params{}); err == nil {
		t.Fatal("기준 시각 없이 성공했다")
	}
}

// Do는 검색 응답의 meta를 읽고, FollowPage면 next_cursor로 두 번째 요청을 보낸다.
func TestClientDoFollowsPage(t *testing.T) {
	var calls int
	var second map[string]any
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls++
		if r.URL.Path != "/api/v1/logs/search" {
			t.Errorf("경로: %s", r.URL.Path)
		}
		body, err := io.ReadAll(r.Body)
		var req map[string]any
		if err == nil {
			err = json.Unmarshal(body, &req)
		}
		if err != nil {
			t.Errorf("요청 본문: %v", err)
		}
		if req["engine"] != "lucene" {
			t.Errorf("engine이 없다: %s", body)
		}
		if calls == 2 {
			// 핸들러는 테스트 goroutine이 아니라 Fatal을 쓰지 않는다.
			if m, ok := req["ir"].(map[string]any); ok {
				second = m
			}
		}
		w.Header().Set("Content-Type", "application/json")
		writeBody(t, w, `{"meta":{"engine":"lucene","took_ms":12.5,"store_took_ms":null,"returned_rows":1,"truncated":false},
			"rows":[{"fields":{"event_time":"2027-01-01T00:00:00Z"}}],"page":{"next_cursor":"abc","has_more":true}}`)
	}))
	defer srv.Close()
	c, err := NewClient(srv.URL, "lucene", 5*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	cs, err := LoadCases(examplesDir(t), Anchors{Event: time.Now(), Recv: time.Now()}, Params{})
	if err != nil {
		t.Fatal(err)
	}
	s, err := c.Do(context.Background(), cs[0]) // Q1
	if err != nil {
		t.Fatal(err)
	}
	if calls != 2 || asMap(t, second["page"])["cursor"] != "abc" {
		t.Fatalf("다음 페이지를 읽지 않았다: calls=%d %v", calls, second)
	}
	if s.Meta.TookMS == nil || *s.Meta.TookMS != 12.5 || s.Meta.StoreTookMS != nil {
		t.Errorf("meta: %+v", s.Meta)
	}
}

func TestClientErrorStatus(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusUnprocessableEntity)
		writeBody(t, w, `{"title":"unsupported"}`)
	}))
	defer srv.Close()
	c, err := NewClient(srv.URL, "", time.Second)
	if err != nil {
		t.Fatal(err)
	}
	_, _, err = c.Stats(context.Background(), map[string]any{"version": "v0"})
	if err == nil || !strings.Contains(err.Error(), "HTTP 422") {
		t.Fatalf("오류가 상태를 담지 않았다: %v", err)
	}
}

func TestNewClientRejectsNonHTTP(t *testing.T) {
	for _, u := range []string{"", "file:///etc/passwd", "127.0.0.1:8080"} {
		if _, err := NewClient(u, "", time.Second); err == nil {
			t.Errorf("%q를 받았다", u)
		}
	}
}

func asMap(t *testing.T, v any) map[string]any {
	t.Helper()
	m, ok := v.(map[string]any)
	if !ok {
		t.Fatalf("객체가 아니다: %T", v)
	}
	return m
}

func mustJSON(t *testing.T, v any) string {
	t.Helper()
	b, err := json.Marshal(v)
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}

func writeBody(t *testing.T, w io.Writer, s string) {
	t.Helper()
	if _, err := io.WriteString(w, s); err != nil {
		t.Error(err)
	}
}
