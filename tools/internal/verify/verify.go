// Package verify는 저장 건수 대조다: 끝난 실행이 보낸 수와 제품 저장소에 실제로 저장된 수를 맞춘다.
//
// 제품 코드를 바꾸지 않고 기존 필드만 쓴다 (B3 §결정 3, spec loadgen.yaml "실행과 저장 데이터의 대응"):
// device_id(대상의 송신 주소를 ingest에 등록한 장비) + recv_time 구간 + module_id. 질의는 제품의
// POST /api/v1/stats/query(data-query.yaml) IR 형식이다.
//
// **셀 수 없으면 unverifiable이지 loss가 아니다**(lead 결정 2026-12-06). 장비가 등록되지 않으면
// ingest는 device_id = 0으로 저장해 실행 device_id로는 0건이 나온다. 그것을 유실로 보고하지 않는다.
package verify

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// 판정 (spec StoredCountResult.verdict).
const (
	VerdictMatch        = "match"
	VerdictLoss         = "loss"
	VerdictContaminated = "contaminated"
	VerdictPartial      = "partial"
	VerdictUnverifiable = "unverifiable"
)

// unverifiable 이유.
const (
	ReasonNoDeviceIDs        = "no_device_ids"
	ReasonSenderUnregistered = "sender_unregistered"
	ReasonNoRecords          = "no_records"
)

// StatsPath는 제품의 통계 API 경로다 (spec/openapi/data-query.yaml).
const StatsPath = "/api/v1/stats/query"

// TimeRange는 대조 구간이다.
type TimeRange struct {
	Field string `json:"field,omitempty"`
	From  string `json:"from"`
	To    string `json:"to"`
}

// ModuleCount는 템플릿 하나의 보낸 수·저장 수다.
type ModuleCount struct {
	Template      string `json:"template"`
	ModuleID      *int64 `json:"module_id"`
	Sent          int64  `json:"sent"`
	Stored        *int64 `json:"stored"`
	NotComparable bool   `json:"not_comparable,omitempty"`
}

// Registration은 등록해야 할 송신 주소와 방법이다(화면이 그대로 보여 준다).
type Registration struct {
	SourceIPs []string `json:"source_ips"`
	DeviceIDs []int64  `json:"device_ids"`
	Steps     []string `json:"steps"`
}

// Result는 대조 결과다 (spec StoredCountResult).
type Result struct {
	Verdict              string        `json:"verdict"`
	UnverifiableReason   *string       `json:"unverifiable_reason"`
	Sent                 int64         `json:"sent"`
	Stored               *int64        `json:"stored"`
	LossRatio            *float64      `json:"loss_ratio"`
	UnregisteredInWindow *int64        `json:"unregistered_in_window"`
	Registration         *Registration `json:"registration"`
	TimeRange            TimeRange     `json:"time_range"`
	Engine               *string       `json:"engine"`
	QueryTookMS          *float64      `json:"query_took_ms"`
	ByModule             []ModuleCount `json:"by_module,omitempty"`
	Notes                []string      `json:"notes"`
	CheckedAt            string        `json:"checked_at"`
}

// Input은 대조할 실행의 사실이다.
type Input struct {
	Started, Ended time.Time
	Sent           int64
	Modules        []ModuleCount // Sent·Template·ModuleID만 채운다
	DeviceIDs      []int64
	SourceIPs      []string
	TimeField      string
	Grace          time.Duration
	ByModule       bool
	UDP            bool // UDP 대상이 있으면 유실을 판정하지 않고 비율만 낸다
	// ExcludeModuleIDs는 세지 않을 module_id다 — 시나리오 카운터 모듈(B6). 카운터 한 줄은 수신에서 여러 레코드로
	// 펼쳐져 보낸 줄 수와 맞지 않으므로, 이벤트(mix)만 맞춰 본다.
	ExcludeModuleIDs []int64
}

// Client는 질의 server 호출 설정이다.
type Client struct {
	BaseURL string // 허용 목록 검사를 통과한 주소(scheme://host:port)
	Engine  string
	Token   string // 비밀. 기록하지 않는다
	HTTP    *http.Client
}

// maxResponseBytes는 통계 응답 상한이다(질의 server를 신뢰하지 않는다). group_by module_id는
// 모듈 수만큼의 행이라 작다.
const maxResponseBytes = 4 << 20

// Run은 대조한다. 질의가 실패하면 오류다(판정을 지어내지 않는다).
func Run(ctx context.Context, c Client, in Input, now time.Time) (*Result, error) {
	field := in.TimeField
	if field == "" {
		field = "recv_time"
	}
	tr := TimeRange{
		Field: field,
		From:  in.Started.Add(-time.Second).UTC().Format(time.RFC3339),
		To:    in.Ended.Add(in.Grace).UTC().Add(time.Second).Format(time.RFC3339),
	}
	res := &Result{Sent: in.Sent, TimeRange: tr, CheckedAt: now.UTC().Format(time.RFC3339), Notes: []string{}}
	if c.Engine != "" {
		e := c.Engine
		res.Engine = &e
	}
	if len(in.DeviceIDs) == 0 {
		return unverifiable(res, in, ReasonNoDeviceIDs), nil
	}
	started := time.Now()
	stored, byModule, err := c.count(ctx, tr, runFilter(in.DeviceIDs, in.ExcludeModuleIDs), in.ByModule)
	if err != nil {
		return nil, err
	}
	took := float64(time.Since(started).Microseconds()) / 1000
	res.QueryTookMS = &took
	res.Stored = &stored

	if stored == 0 && in.Sent > 0 {
		unreg, _, err := c.count(ctx, tr, runFilter([]int64{0}, in.ExcludeModuleIDs), false)
		if err != nil {
			return nil, err
		}
		res.UnregisteredInWindow = &unreg
		reason := ReasonNoRecords
		if unreg > 0 {
			reason = ReasonSenderUnregistered
		}
		return unverifiable(res, in, reason), nil
	}

	allComparable := true
	if in.ByModule {
		for _, m := range in.Modules {
			mc := m
			if m.ModuleID == nil {
				mc.NotComparable = true
				allComparable = false
			} else {
				v := byModule[*m.ModuleID]
				mc.Stored = &v
			}
			res.ByModule = append(res.ByModule, mc)
		}
	}
	if in.Sent > 0 {
		r := 1 - float64(stored)/float64(in.Sent)
		res.LossRatio = &r
	}
	switch {
	case stored > in.Sent:
		res.Verdict = VerdictContaminated
		res.Notes = append(res.Notes, "저장 수가 보낸 수보다 많다: 같은 device_id·구간에 다른 트래픽이 있었거나 재전송 중복(at-least-once)이다")
	case !allComparable:
		res.Verdict = VerdictPartial
		res.Notes = append(res.Notes, "module_id가 없는 템플릿(사용자 템플릿·새 로그 유형)은 모듈별로 셀 수 없다")
	case stored == in.Sent:
		res.Verdict = VerdictMatch
	default:
		res.Verdict = VerdictLoss
		if in.UDP {
			res.Notes = append(res.Notes, "UDP 대상이 있다: UDP 유실은 정상 동작일 수 있다(B1 §3)")
		}
	}
	return res, nil
}

func unverifiable(res *Result, in Input, reason string) *Result {
	res.Verdict = VerdictUnverifiable
	res.UnverifiableReason = &reason
	res.Stored = nil
	res.LossRatio = nil
	res.Registration = registration(in)
	switch reason {
	case ReasonNoDeviceIDs:
		res.Notes = append(res.Notes, "대조 설정에 device_id가 없어 이 실행의 레코드를 가려낼 수 없다")
	case ReasonSenderUnregistered:
		res.Notes = append(res.Notes, "실행 device_id로는 0건이고 같은 구간에 미등록 장비(device_id 0) 레코드가 있다: 송신 주소가 ingest 장비 대장에 없을 가능성이 크다")
	case ReasonNoRecords:
		res.Notes = append(res.Notes, "실행 device_id로 0건이고 미등록 레코드도 없다: 전부 유실인지 등록·주소 문제인지 구분할 수 없다")
	}
	return res
}

func registration(in Input) *Registration {
	ids := in.DeviceIDs
	example := int64(9001)
	if len(ids) > 0 {
		example = ids[0]
	}
	ips := in.SourceIPs
	addr := "<송신 주소>"
	if len(ips) > 0 && ips[0] != "" {
		addr = ips[0]
	}
	return &Registration{
		SourceIPs: ips,
		DeviceIDs: ids,
		Steps: []string{
			"1. 대상의 source_ip를 정한다(같은 기계면 127.0.0.2 같은 루프백 주소, 다른 기계면 loggen 기계의 IP).",
			fmt.Sprintf(`2. ingest 설정의 장비 대장에 넣고 다시 띄운다: "devices": [{"addr": "%s", "device_id": %d, "site_id": 1}]`, addr, example),
			"3. 시나리오의 대조 설정(verify.device_ids)에 그 device_id를 적는다(0은 미등록 값이라 쓸 수 없다).",
			"4. 다시 실행하고, 끝난 뒤 grace_seconds가 지나면 대조한다.",
		},
	}
}

// deviceFilter는 device_id in [...] IR 필터다.
func deviceFilter(ids []int64) map[string]any {
	vals := make([]map[string]any, len(ids))
	for i, id := range ids {
		vals[i] = map[string]any{"type": "int64", "value": id}
	}
	if len(ids) == 1 {
		return map[string]any{"op": "eq", "field": "device_id", "value": vals[0]}
	}
	return map[string]any{"op": "in", "field": "device_id", "values": vals}
}

// runFilter는 장비 조건에 뺄 모듈 조건을 더한다. 뺄 모듈이 없으면 장비 조건 그대로다(옛 질의와 같다).
func runFilter(deviceIDs, excludeModules []int64) map[string]any {
	f := deviceFilter(deviceIDs)
	if len(excludeModules) == 0 {
		return f
	}
	vals := make([]map[string]any, len(excludeModules))
	for i, id := range excludeModules {
		vals[i] = map[string]any{"type": "int64", "value": id}
	}
	not := map[string]any{"op": "not", "node": map[string]any{"op": "in", "field": "module_id", "values": vals}}
	return map[string]any{"op": "and", "nodes": []map[string]any{f, not}}
}

// count는 건수(byModule이면 module_id별도)를 센다.
func (c Client) count(ctx context.Context, tr TimeRange, filter map[string]any, byModule bool) (int64, map[int64]int64, error) {
	agg := map[string]any{"kind": "count"}
	if byModule {
		agg = map[string]any{
			"kind": "group_by", "fields": []string{"module_id"},
			"metrics": []map[string]any{{"op": "count", "alias": "events"}}, "limit": 1000,
		}
	}
	body := map[string]any{"ir": map[string]any{
		"version": "v0", "time_range": tr, "filter": filter, "aggregation": agg,
	}}
	if c.Engine != "" {
		body["engine"] = c.Engine
	}
	raw, err := json.Marshal(body)
	if err != nil {
		return 0, nil, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, strings.TrimSuffix(c.BaseURL, "/")+StatsPath, bytes.NewReader(raw))
	if err != nil {
		return 0, nil, fmt.Errorf("질의 요청 만들기: %w", err)
	}
	req.Header.Set("Content-Type", "application/json")
	if c.Token != "" {
		req.Header.Set("Authorization", "Bearer "+c.Token)
	}
	resp, err := c.HTTP.Do(req)
	if err != nil {
		return 0, nil, fmt.Errorf("질의 server %s: %w", c.BaseURL, err)
	}
	defer func() { _ = resp.Body.Close() }() //nolint:errcheck // 읽기만 했다
	payload, err := io.ReadAll(io.LimitReader(resp.Body, maxResponseBytes+1))
	if err != nil {
		return 0, nil, fmt.Errorf("질의 응답 읽기: %w", err)
	}
	if len(payload) > maxResponseBytes {
		return 0, nil, fmt.Errorf("질의 응답이 %d바이트 상한을 넘는다", maxResponseBytes)
	}
	if resp.StatusCode != http.StatusOK {
		return 0, nil, fmt.Errorf("질의 server가 %d로 답했다: %s", resp.StatusCode, problemSummary(payload))
	}
	return parseStats(payload, byModule)
}

// problemSummary는 RFC 9457 Problem에서 title·detail만 짧게 뽑는다(비밀정보가 섞일 수 있는 나머지는 버린다).
func problemSummary(b []byte) string {
	var p struct {
		Type   string `json:"type"`
		Title  string `json:"title"`
		Detail string `json:"detail"`
	}
	if json.Unmarshal(b, &p) != nil {
		return "(본문을 읽지 못했다)"
	}
	s := strings.TrimSpace(p.Type + " " + p.Title + ": " + p.Detail)
	if len(s) > 300 {
		s = s[:300]
	}
	return strings.Map(func(r rune) rune {
		if r < 0x20 {
			return ' '
		}
		return r
	}, s)
}

// parseStats는 StatsResponse의 result 표에서 건수를 읽는다.
func parseStats(b []byte, byModule bool) (int64, map[int64]int64, error) {
	var doc struct {
		Result struct {
			Columns []struct {
				Name string `json:"name"`
			} `json:"columns"`
			Rows [][]json.RawMessage `json:"rows"`
		} `json:"result"`
	}
	if err := json.Unmarshal(b, &doc); err != nil {
		return 0, nil, fmt.Errorf("질의 응답이 StatsResponse가 아니다: %w", err)
	}
	cntCol, modCol := -1, -1
	for i, c := range doc.Result.Columns {
		switch c.Name {
		case "count", "events":
			cntCol = i
		case "module_id":
			modCol = i
		}
	}
	if cntCol < 0 {
		return 0, nil, fmt.Errorf("질의 응답에 건수 컬럼이 없다")
	}
	var total int64
	per := map[int64]int64{}
	for _, row := range doc.Result.Rows {
		if cntCol >= len(row) {
			continue
		}
		n, err := strconv.ParseInt(strings.Trim(string(row[cntCol]), `"`), 10, 64)
		if err != nil || n < 0 {
			return 0, nil, fmt.Errorf("질의 응답의 건수가 숫자가 아니다: %s", row[cntCol])
		}
		total += n
		if byModule && modCol >= 0 && modCol < len(row) {
			if id, err := strconv.ParseInt(strings.Trim(string(row[modCol]), `"`), 10, 64); err == nil {
				per[id] += n
			}
		}
	}
	return total, per, nil
}
