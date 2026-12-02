package queryset

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// ExampleEnd는 spec/ir/examples의 질의들이 기준으로 삼은 "지금"이다. 예제는 모두 이
// 시각에서 끝나는 절대 시간 범위를 쓴다. 측정할 때는 기간 길이를 그대로 두고 적재한
// 데이터의 끝으로 옮긴다 — 예제를 고치지 않고 같은 질의를 어느 날에나 돌리기 위해서다.
var ExampleEnd = time.Date(2026, 12, 1, 0, 0, 0, 0, time.UTC)

// 응답 본문 상한. Q6(10만 건) 응답이 수십 MB라 넉넉히 두되, 대상이 끝없이 보내도
// bench가 메모리를 다 쓰지 않게 막는다.
const maxResponseBytes = 512 << 20

// Case는 실제로 실행할 질의 하나다. 한 ID에 변형이 여럿일 수 있다(Q7의 두 Top-N 등).
type Case struct {
	Name string // 리포트에 쓰는 이름. 예: "Q7", "Q7.sig"
	ID   ID
	Kind Kind
	// FollowPage가 참이면 첫 페이지의 next_cursor로 다음 페이지를 한 번 더 읽고, 그 시간까지
	// 한 표본으로 센다(Q1 "페이지 이동").
	FollowPage bool
	ir         map[string]any
}

// IR은 실행할 IR을 JSON으로 돌려준다.
func (c Case) IR() ([]byte, error) { return json.Marshal(c.ir) }

// caseFile은 변형 하나의 정의다. Example은 spec/ir/examples 아래 상대 경로다.
type caseFile struct {
	name, example string
	id            ID
	kind          Kind
	followPage    bool
}

// cases는 측정할 변형 목록이다. 순서를 바꾸지 않는다(리포트가 이 순서로 적는다).
// Q11은 여기 없다 — 위젯 여러 개를 동시에 도는 부하라 Dashboard가 따로 만든다.
var cases = []caseFile{
	{"Q1", "search/q01-recent-logs.json", "Q1", KindSearch, true},
	{"Q2", "search/q02-field-match.json", "Q2", KindSearch, false},
	{"Q3", "search/q03-ip-history.json", "Q3", KindSearch, false},
	{"Q4", "search/q04-partial-match.json", "Q4", KindSearch, false},
	{"Q5", "search/q05-composite.json", "Q5", KindSearch, false},
	{"Q6", "search/q06-export.json", "Q6", KindSearch, false},
	{"Q7", "stats/q07-top-n-src-ip.json", "Q7", KindStats, false},
	{"Q7.sig", "stats/q07-top-n-signature.json", "Q7", KindStats, false},
	{"Q8.5m", "stats/q08-time-series-5m.json", "Q8", KindStats, false},
	{"Q8.1d", "stats/q08-time-series-daily.json", "Q8", KindStats, false},
	{"Q9", "stats/q09-group-by.json", "Q9", KindStats, false},
	{"Q10", "stats/q10-distinct-count.json", "Q10", KindStats, false},
	{"Q12", "search/q12-session-trace.json", "Q12", KindSearch, false},
}

// DashboardWidgets는 Q11 위젯 하나가 쓰는 질의 이름이다. q11 예제의 설명("이 질의와
// Q7·Q8을 동시에 반복 실행")대로 Q11 위젯 + Q7 두 개 + Q8 두 개를 쓰고, 위젯 10개를
// 채우도록 두 번 돈다.
var DashboardWidgets = []string{"Q11.w", "Q7", "Q7.sig", "Q8.5m", "Q8.1d"}

// Anchors는 예제 시간 범위를 옮길 기준이다.
//
// Event는 event_time 범위의 끝(적재한 데이터의 마지막 이벤트 시각), Recv는 recv_time
// 범위의 끝(보통 지금)이다. 과거 데이터를 채워 넣으면 event_time은 과거지만 recv_time은
// 적재한 때라서 둘을 따로 둔다.
type Anchors struct {
	Event time.Time
	Recv  time.Time
}

// Params는 데이터에 따라 바꿔 넣는 질의 값이다. 예제의 IP·session_id는 생성 데이터에
// 없을 가능성이 높고, 결과가 0건이면 엔진이 일을 덜 해서 빠르게 보인다.
// 비어 있으면 예제 값을 그대로 쓴다.
type Params struct {
	IP        string // Q3
	SessionID string // Q12
	// DevField·DevModule은 "모듈 하나 범위의 장비 고유 필드 Top-10"(docs/ui/search.md §4.3)
	// 변형 Q7.dev를 만든다. 둘 중 하나라도 비면 이 변형을 만들지 않는다.
	DevField  string
	DevModule int64
}

// LoadCases는 examplesDir(spec/ir/examples)에서 측정 변형을 읽고 시간 범위를 옮긴다.
//
// 반환 목록에는 Q11 위젯용 "Q11.w"가 마지막에 들어 있다(단독 측정에는 쓰지 않는다).
func LoadCases(examplesDir string, at Anchors, p Params) ([]Case, error) {
	if at.Event.IsZero() || at.Recv.IsZero() {
		return nil, errors.New("기준 시각(event·recv)이 필요하다")
	}
	list := append([]caseFile(nil), cases...)
	list = append(list, caseFile{"Q11.w", "stats/q11-dashboard-widget.json", "Q11", KindStats, false})
	out := make([]Case, 0, len(list)+1)
	for _, cf := range list {
		ir, err := readExample(examplesDir, cf.example)
		if err != nil {
			return nil, err
		}
		if err := shiftTimeRange(ir, at); err != nil {
			return nil, fmt.Errorf("%s: %w", cf.example, err)
		}
		switch cf.name {
		case "Q3":
			if p.IP != "" {
				setFilterValues(ir, "src_ip", p.IP)
				setFilterValues(ir, "dst_ip", p.IP)
			}
		case "Q12":
			if p.SessionID != "" {
				setFilterValues(ir, "session_id", p.SessionID)
			}
		}
		out = append(out, Case{Name: cf.name, ID: cf.id, Kind: cf.kind, FollowPage: cf.followPage, ir: ir})
		if cf.name == "Q7.sig" && p.DevField != "" && p.DevModule != 0 {
			// Q7.dev는 Q7.sig와 같은 1일 범위에 모듈 하나로 좁힌 장비 고유 필드 Top-10이다.
			dev := map[string]any{
				"version":    "v0",
				"time_range": ir["time_range"],
				"filter": map[string]any{"op": "eq", "field": "module_id",
					"value": map[string]any{"type": "int64", "value": p.DevModule}},
				"aggregation": map[string]any{"kind": "top_n", "field": p.DevField, "limit": 10},
			}
			out = append(out, Case{Name: "Q7.dev", ID: "Q7", Kind: KindStats, ir: dev})
		}
	}
	return out, nil
}

// readExample은 예제 하나를 읽는다. 숫자는 json.Number로 둬서 int64 값이 실수로 바뀌지
// 않게 한다. "$comment"는 계약 밖 설명이라 뺀다.
func readExample(dir, rel string) (map[string]any, error) {
	path := filepath.Join(dir, filepath.FromSlash(rel))
	b, err := os.ReadFile(path) //nolint:gosec // G304: 명령줄로 받은 예제 폴더 안의 고정 이름(cases)이다
	if err != nil {
		return nil, fmt.Errorf("IR 예제를 읽지 못했다: %w", err)
	}
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.UseNumber()
	var ir map[string]any
	if err := dec.Decode(&ir); err != nil {
		return nil, fmt.Errorf("IR 예제 %s: %w", rel, err)
	}
	delete(ir, "$comment")
	return ir, nil
}

// shiftTimeRange는 time_range의 from·to를 ExampleEnd 기준에서 anchor 기준으로 옮긴다.
func shiftTimeRange(ir map[string]any, at Anchors) error {
	tr, ok := ir["time_range"].(map[string]any)
	if !ok {
		return errors.New("time_range가 없다")
	}
	anchor := at.Event
	if f, ok := tr["field"].(string); ok && f == "recv_time" {
		anchor = at.Recv
	}
	delta := anchor.Sub(ExampleEnd)
	for _, k := range []string{"from", "to"} {
		s, ok := tr[k].(string)
		if !ok {
			continue
		}
		t, err := time.Parse(time.RFC3339, s)
		if err != nil {
			return fmt.Errorf("time_range.%s: %w", k, err)
		}
		tr[k] = t.Add(delta).UTC().Format(time.RFC3339)
	}
	return nil
}

// setFilterValues는 filter 트리에서 field가 같은 eq 노드의 값을 v로 바꾼다.
func setFilterValues(ir map[string]any, field, v string) {
	var walk func(n any)
	walk = func(n any) {
		m, ok := n.(map[string]any)
		if !ok {
			return
		}
		if m["field"] == field {
			if val, ok := m["value"].(map[string]any); ok {
				val["value"] = v
			}
		}
		if nodes, ok := m["nodes"].([]any); ok {
			for _, c := range nodes {
				walk(c)
			}
		}
		walk(m["node"])
	}
	walk(ir["filter"])
}

// Meta는 응답의 실행 정보에서 리포트에 쓰는 값이다. 포인터가 nil이면 엔진이 모른다는
// 뜻이다(spec/openapi/common.yaml §6).
type Meta struct {
	Engine       string   `json:"engine"`
	TookMS       *float64 `json:"took_ms"`
	StoreTookMS  *float64 `json:"store_took_ms"`
	ScannedRows  *int64   `json:"scanned_rows"`
	ReturnedRows *int64   `json:"returned_rows"`
	Truncated    *bool    `json:"truncated"`
	FromRollup   *bool    `json:"from_rollup"`
}

// Sample은 질의 한 번의 결과다. Client는 bench가 요청을 보내고 본문 끝까지 읽은
// 시간이다(네트워크·직렬화 포함). 서버가 잰 took_ms·store_took_ms와 구분한다(S2).
type Sample struct {
	Client time.Duration
	Meta   Meta
}

// Client는 clips-server 질의 API(spec/openapi/data-query.yaml)를 부른다.
type Client struct {
	BaseURL string // 예: http://127.0.0.1:8080
	Engine  string // 비면 서버 기본 엔진
	HTTP    *http.Client
}

// NewClient는 timeout을 건 Client를 만든다. baseURL은 http(s) URL이어야 한다.
func NewClient(baseURL, engine string, timeout time.Duration) (*Client, error) {
	u, err := url.Parse(baseURL)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
		return nil, fmt.Errorf("서버 주소가 http(s) URL이 아니다: %q", baseURL)
	}
	return &Client{BaseURL: strings.TrimRight(baseURL, "/"), Engine: engine,
		HTTP: &http.Client{Timeout: timeout}}, nil
}

type searchResp struct {
	Meta Meta `json:"meta"`
	Rows []struct {
		Fields map[string]any `json:"fields"`
	} `json:"rows"`
	Page struct {
		NextCursor *string `json:"next_cursor"`
	} `json:"page"`
}

type statsResp struct {
	Meta   Meta `json:"meta"`
	Result struct {
		Rows [][]any `json:"rows"`
	} `json:"result"`
}

// Do는 질의 하나를 실행한다. FollowPage면 다음 페이지까지 읽는다.
func (c *Client) Do(ctx context.Context, cs Case) (Sample, error) {
	body, err := cs.IR()
	if err != nil {
		return Sample{}, err
	}
	start := time.Now()
	raw, err := c.post(ctx, cs.Kind, body)
	if err != nil {
		return Sample{}, err
	}
	var s Sample
	s.Client = time.Since(start)
	if cs.Kind == KindSearch {
		// 행은 건너뛰고 meta·page만 해석한다. 해석은 bench 쪽 비용이라 표본에 섞지 않는다.
		var r struct {
			Meta Meta `json:"meta"`
			Page struct {
				NextCursor *string `json:"next_cursor"`
			} `json:"page"`
		}
		if err := json.Unmarshal(raw, &r); err != nil {
			return Sample{}, fmt.Errorf("검색 응답을 해석하지 못했다: %w", err)
		}
		s.Meta = r.Meta
		if cs.FollowPage && r.Page.NextCursor != nil && *r.Page.NextCursor != "" {
			next := cloneMap(cs.ir)
			next["page"] = map[string]any{"cursor": *r.Page.NextCursor}
			nb, err := json.Marshal(next)
			if err != nil {
				return Sample{}, err
			}
			if _, err := c.post(ctx, cs.Kind, nb); err != nil {
				return Sample{}, fmt.Errorf("다음 페이지: %w", err)
			}
			s.Client = time.Since(start)
		}
	} else {
		var r statsResp
		if err := json.Unmarshal(raw, &r); err != nil {
			return Sample{}, fmt.Errorf("통계 응답을 해석하지 못했다: %w", err)
		}
		s.Meta = r.Meta
	}
	return s, nil
}

func cloneMap(m map[string]any) map[string]any {
	out := make(map[string]any, len(m)+1)
	for k, v := range m {
		out[k] = v
	}
	return out
}

// post는 IR을 보내고 본문 전체를 읽어 돌려준다. 2xx가 아니면 상태와 본문 앞부분을 오류로 낸다.
// 본문 앞부분만 쓰는 이유: 서버 오류 본문(problem+json)은 짧고, 긴 본문을 오류에 넣으면
// 리포트가 망가진다.
func (c *Client) post(ctx context.Context, kind Kind, ir []byte) ([]byte, error) {
	path := "/api/v1/logs/search"
	if kind == KindStats {
		path = "/api/v1/stats/query"
	}
	req := map[string]json.RawMessage{"ir": ir}
	if c.Engine != "" {
		e, err := json.Marshal(c.Engine)
		if err != nil {
			return nil, err
		}
		req["engine"] = e
	}
	b, err := json.Marshal(req)
	if err != nil {
		return nil, err
	}
	hr, err := http.NewRequestWithContext(ctx, http.MethodPost, c.BaseURL+path, bytes.NewReader(b))
	if err != nil {
		return nil, err
	}
	hr.Header.Set("Content-Type", "application/json")
	resp, err := c.HTTP.Do(hr)
	if err != nil {
		return nil, err
	}
	defer func() { _ = resp.Body.Close() }() //nolint:errcheck // 읽기 경로의 Close. 본문은 아래에서 다 읽는다
	raw, err := io.ReadAll(io.LimitReader(resp.Body, maxResponseBytes+1))
	if err != nil {
		return nil, fmt.Errorf("응답을 끝까지 읽지 못했다(스트림 중단): %w", err)
	}
	if len(raw) > maxResponseBytes {
		return nil, fmt.Errorf("응답이 %d바이트 상한을 넘었다", maxResponseBytes)
	}
	if resp.StatusCode/100 != 2 {
		msg := raw
		if len(msg) > 300 {
			msg = msg[:300]
		}
		return nil, fmt.Errorf("HTTP %d: %s", resp.StatusCode, bytes.TrimSpace(msg))
	}
	return raw, nil
}

// Stats는 IR 통계 질의 하나를 실행해 결과 표를 돌려준다(값 고르기·건수 세기용).
func (c *Client) Stats(ctx context.Context, ir map[string]any) ([][]any, Meta, error) {
	b, err := json.Marshal(ir)
	if err != nil {
		return nil, Meta{}, err
	}
	raw, err := c.post(ctx, KindStats, b)
	if err != nil {
		return nil, Meta{}, err
	}
	var r statsResp
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	if err := dec.Decode(&r); err != nil {
		return nil, Meta{}, fmt.Errorf("통계 응답을 해석하지 못했다: %w", err)
	}
	return r.Result.Rows, r.Meta, nil
}

// Search는 IR 검색 질의 하나를 실행해 행의 fields를 돌려준다.
func (c *Client) Search(ctx context.Context, ir map[string]any) ([]map[string]any, error) {
	b, err := json.Marshal(ir)
	if err != nil {
		return nil, err
	}
	raw, err := c.post(ctx, KindSearch, b)
	if err != nil {
		return nil, err
	}
	var r searchResp
	if err := json.Unmarshal(raw, &r); err != nil {
		return nil, fmt.Errorf("검색 응답을 해석하지 못했다: %w", err)
	}
	out := make([]map[string]any, len(r.Rows))
	for i := range r.Rows {
		out[i] = r.Rows[i].Fields
	}
	return out, nil
}

// TimeRange는 IR의 time_range 객체를 만든다.
func TimeRange(field string, from, to time.Time) map[string]any {
	tr := map[string]any{"from": from.UTC().Format(time.RFC3339Nano), "to": to.UTC().Format(time.RFC3339Nano)}
	if field != "" {
		tr["field"] = field
	}
	return tr
}
