package recv

import (
	"bytes"
	"compress/gzip"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/life-coding/clips/tools/internal/ingestapi"
	"github.com/life-coding/clips/tools/internal/opsapi"
)

func TestCheckIngestLine(t *testing.T) {
	cases := []struct {
		line   string
		raw    string
		reason string
	}{
		{`{"raw":"a` + "`" + `b"}`, "a`b", ""},
		{` { "x" : [1, {"raw": 2}], "raw" : "v\"q" , "tenant_id": 9 } `, `v\"q`, ""},
		{`{"raw":"esc"}`, "esc", ""},
		{`{"raw":"x","raw":5}`, "x", ""},
		{`{"raw":"x"`, "", ingestapi.ReasonInvalidJSON},
		{`not json`, "", ingestapi.ReasonInvalidJSON},
		{`["raw"]`, "", ingestapi.ReasonNotAnObject},
		{`"raw"`, "", ingestapi.ReasonNotAnObject},
		{`{}`, "", ingestapi.ReasonRawMissing},
		{`{"other":"x","nested":{"raw":"y"}}`, "", ingestapi.ReasonRawMissing},
		{`{"raw":1}`, "", ingestapi.ReasonRawNotString},
		{`{"raw":null}`, "", ingestapi.ReasonRawNotString},
		{`{"raw":""}`, "", ingestapi.ReasonRawEmpty},
		{`{"raw":"` + strings.Repeat("a", 100) + `"}`, "", ingestapi.ReasonLineTooLong},
	}
	for _, c := range cases {
		raw, reason := checkIngestLine([]byte(c.line), 64)
		if reason != c.reason || string(raw) != c.raw {
			t.Errorf("%s -> (%q, %q). (%q, %q)를 기대했다", c.line, raw, reason, c.raw, c.reason)
		}
	}
}

// TestCheckIngestLineDeepNesting은 깊은 중첩에도 재귀 없이 끝나는지 본다.
func TestCheckIngestLineDeepNesting(t *testing.T) {
	line := `{"a":` + strings.Repeat("[", 5000) + strings.Repeat("]", 5000) + `,"raw":"ok"}`
	raw, reason := checkIngestLine([]byte(line), 1<<20)
	if reason != "" || string(raw) != "ok" {
		t.Errorf("(%q, %q)가 나왔다", raw, reason)
	}
}

func newTestServer(t *testing.T, cfg Config) (*Server, *Counter) {
	t.Helper()
	cfg.Protocol = opsapi.ProtocolHTTP
	counter := NewCounter()
	s, err := NewServer(cfg, counter)
	if err != nil {
		t.Fatal(err)
	}
	return s, counter
}

func post(s *Server, body []byte, header map[string]string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(http.MethodPost, ingestapi.Path, bytes.NewReader(body))
	req.Header.Set("Content-Type", ingestapi.ContentType)
	for k, v := range header {
		req.Header.Set(k, v)
	}
	rec := httptest.NewRecorder()
	s.handleIngest(rec, req)
	return rec
}

func decodeResult(t *testing.T, rec *httptest.ResponseRecorder) ingestapi.Result {
	t.Helper()
	if rec.Code != http.StatusOK {
		t.Fatalf("상태 %d: %s", rec.Code, rec.Body.String())
	}
	var r ingestapi.Result
	if err := json.Unmarshal(rec.Body.Bytes(), &r); err != nil {
		t.Fatalf("응답 해석: %v", err)
	}
	return r
}

// TestHandleIngestResult는 줄 번호(빈 줄 포함, 1부터)와 사유별 요약을 본다.
func TestHandleIngestResult(t *testing.T) {
	s, counter := newTestServer(t, Config{})
	body := "{\"raw\":\"a\"}\r\n\n   \n{\"raw\":1}\nbroken\n{\"raw\":\"b\"}"
	r := decodeResult(t, post(s, []byte(body), nil))
	if r.Accepted != 2 || r.Rejected != 2 || r.UnprocessedFromLine != nil {
		t.Fatalf("결과가 %+v다", r)
	}
	want := []ingestapi.Rejection{
		{Reason: ingestapi.ReasonInvalidJSON, Count: 1, Lines: []int{5}},
		{Reason: ingestapi.ReasonRawNotString, Count: 1, Lines: []int{4}},
	}
	got, _ := json.Marshal(r.Rejections) //nolint:errcheck // 테스트 비교용
	wantJSON, _ := json.Marshal(want)    //nolint:errcheck // 테스트 비교용
	if !bytes.Equal(got, wantJSON) {
		t.Errorf("rejections가 %s다. %s를 기대했다", got, wantJSON)
	}
	if st := counter.Snapshot(); st.Frames != 2 || st.Rejected != 2 {
		t.Errorf("카운터가 %+v다", st)
	}
}

func TestHandleIngestRejectionLinesCapped(t *testing.T) {
	s, _ := newTestServer(t, Config{})
	r := decodeResult(t, post(s, []byte(strings.Repeat("x\n", 25)), nil))
	if r.Rejected != 25 || len(r.Rejections) != 1 || r.Rejections[0].Count != 25 ||
		len(r.Rejections[0].Lines) != ingestapi.MaxRejectionLines {
		t.Errorf("결과가 %+v다", r)
	}
}

func TestHandleIngestStatus(t *testing.T) {
	gz := func(b []byte) []byte {
		var buf bytes.Buffer
		zw := gzip.NewWriter(&buf)
		_, _ = zw.Write(b) //nolint:errcheck // 메모리 버퍼
		_ = zw.Close()     //nolint:errcheck // 메모리 버퍼
		return buf.Bytes()
	}
	limits := ingestapi.Limits{MaxRequestBytes: 1024, MaxLines: 3}
	cases := []struct {
		name   string
		body   []byte
		header map[string]string
		want   int
	}{
		{"형식", []byte(`{"raw":"a"}`), map[string]string{"Content-Type": "text/plain"}, http.StatusUnsupportedMediaType},
		{"인코딩", []byte(`{"raw":"a"}`), map[string]string{"Content-Encoding": "br"}, http.StatusUnsupportedMediaType},
		{"charset 허용", []byte(`{"raw":"a"}`), map[string]string{"Content-Type": "application/x-ndjson; charset=utf-8"}, http.StatusOK},
		{"줄 수", []byte("{\"raw\":\"a\"}\n{\"raw\":\"a\"}\n\n{\"raw\":\"a\"}\n{\"raw\":\"a\"}"), nil, http.StatusRequestEntityTooLarge},
		{"빈 줄은 줄 수에 넣지 않는다", []byte("{\"raw\":\"a\"}\n\n\n\n{\"raw\":\"a\"}"), nil, http.StatusOK},
		{"본문 크기", bytes.Repeat([]byte("a"), 2000), nil, http.StatusRequestEntityTooLarge},
		{"gzip", gz([]byte(`{"raw":"a"}`)), map[string]string{"Content-Encoding": "gzip"}, http.StatusOK},
		{"압축 폭탄", gz(bytes.Repeat([]byte(" "), 100000)), map[string]string{"Content-Encoding": "gzip"}, http.StatusRequestEntityTooLarge},
		{"깨진 gzip", []byte("not gzip"), map[string]string{"Content-Encoding": "gzip"}, http.StatusBadRequest},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			s, counter := newTestServer(t, Config{HTTPLimits: limits})
			rec := post(s, c.body, c.header)
			if rec.Code != c.want {
				t.Fatalf("상태 %d. %d를 기대했다: %s", rec.Code, c.want, rec.Body.String())
			}
			if c.want != http.StatusOK {
				if ct := rec.Header().Get("Content-Type"); ct != ingestapi.ProblemContentType {
					t.Errorf("오류 본문 형식이 %q다", ct)
				}
				if counter.Snapshot().Frames != 0 {
					t.Error("거절한 요청의 줄을 셌다. 아무 줄도 넣지 않아야 한다")
				}
			}
		})
	}
}

func TestHandleIngestBackpressure(t *testing.T) {
	s, _ := newTestServer(t, Config{FailFirst: 1, FailStatus: http.StatusTooManyRequests})
	rec := post(s, []byte(`{"raw":"a"}`), nil)
	if rec.Code != http.StatusTooManyRequests || rec.Header().Get("Retry-After") != "1" {
		t.Errorf("상태 %d, Retry-After %q", rec.Code, rec.Header().Get("Retry-After"))
	}
	if rec = post(s, []byte(`{"raw":"a"}`), nil); rec.Code != http.StatusOK {
		t.Errorf("두 번째 요청이 %d다. FailFirst=1이면 200이어야 한다", rec.Code)
	}

	s, counter := newTestServer(t, Config{PartialFirst: 1})
	rec = post(s, []byte("{\"raw\":\"1\"}\n\n{\"raw\":\"2\"}\n{\"raw\":\"3\"}\n{\"raw\":\"4\"}"), nil)
	r := decodeResult(t, rec)
	// 공백 아닌 줄 4개 중 앞 2개를 처리한다. 다음 줄(3번째 줄)은 빈 줄 때문에 번호 4다.
	if r.Accepted != 2 || r.UnprocessedFromLine == nil || *r.UnprocessedFromLine != 4 {
		t.Errorf("결과가 %+v다", r)
	}
	if rec.Header().Get("Retry-After") == "" {
		t.Error("unprocessed_from_line이 있으면 Retry-After도 있어야 한다")
	}
	if counter.Snapshot().Frames != 2 {
		t.Errorf("처리하지 않은 줄까지 셌다: %d", counter.Snapshot().Frames)
	}
}

func TestNewServerRejectsBadFailStatus(t *testing.T) {
	if _, err := NewServer(Config{FailStatus: 500}, NewCounter()); err == nil {
		t.Error("fail-status 500을 받아들였다")
	}
}
