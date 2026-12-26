package app

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strings"
	"time"
	"unicode/utf8"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/services/forwarder/go/internal/msgfmt"
	"github.com/life-coding/clips/services/forwarder/go/internal/record"
	"github.com/life-coding/clips/services/forwarder/go/internal/rule"
	"github.com/life-coding/clips/services/forwarder/go/internal/scope"
	"github.com/life-coding/clips/services/forwarder/go/internal/snapshot"
	"github.com/life-coding/clips/services/forwarder/go/internal/transport"
)

// 내부 API 경로 (forwarding.yaml, ops-metrics.yaml).
const (
	PreviewPath = "/internal/forwarding/preview"
	TestPath    = "/internal/forwarding/test"
	MetricsPath = "/internal/metrics"
)

// 미리 보기·테스트 상한 (forwarding.md §4.10, forwarding.yaml).
const (
	previewWindow     = 60 * time.Second // Journal 꼬리 최근 최대 60초
	previewMaxRecords = 100000           // 또는 10만 건
	previewTimeout    = 5 * time.Second  // 응답 시간 상한
	previewSamples    = 3
	testTimeout       = 15 * time.Second // 전체 응답 상한
	testMaxMessages   = 10
	sampleMaxChars    = 8192
	// maxDraftBytes는 초안 본문 상한이다. PEM 셋(64 KiB씩) + 범위 조건(in 1,000개)이 넉넉히 들어간다.
	maxDraftBytes = 4 << 20
	// metricsWindow는 비율(EPS) 계산 창이다.
	metricsWindow = 5 * time.Second
	// previewConsumer는 미리 보기 reader의 이름이다. **확정하지 않으므로** offset 파일을 만들지 않고 보류도 잡지 않는다.
	previewConsumer = "preview"
)

// Handler는 내부 API 처리기다. /internal/*는 루프백에만 연다(config가 막는다 — ADR-0008). 루프백만으로는 같은 장비의 다른
// 계정·프로세스를 막지 못하므로 미리 보기·테스트 전송은 내부 토큰을 요구한다(FX10, common.yaml internalToken — 본문을 읽기 전에
// 보고 틀리면 401). 지표·건강 확인은 조회만이라 토큰 없이 연다.
func (a *App) Handler() http.Handler {
	token := a.opt.Token.OrDevelopment()
	mux := http.NewServeMux()
	mux.HandleFunc("GET "+MetricsPath, a.handleMetrics)
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusOK) })
	mux.HandleFunc("GET /ready", func(w http.ResponseWriter, _ *http.Request) {
		if a.Ready() {
			w.WriteHeader(http.StatusOK)
			return
		}
		w.WriteHeader(http.StatusServiceUnavailable)
	})
	mux.Handle("POST "+PreviewPath, token.Require(http.HandlerFunc(a.handlePreview)))
	mux.Handle("POST "+TestPath, token.Require(http.HandlerFunc(a.handleTest)))
	return mux
}

// RunMetrics는 지표를 주기마다 미리 계산해 둔다(응답에서 계산하지 않는다 — ops-metrics.yaml /internal/metrics).
// ctx가 끝나면 돌아온다.
func (a *App) RunMetrics(ctx context.Context) {
	a.refreshMetrics(metricsWindow)
	t := time.NewTicker(metricsWindow)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
			a.refreshMetrics(metricsWindow)
		}
	}
}

func (a *App) refreshMetrics(window time.Duration) {
	body, err := json.Marshal(a.collect(window))
	if err != nil {
		a.log.Error("지표를 만들지 못했다", "err", err)
		return
	}
	a.metrics.Store(&body)
}

func (a *App) handleMetrics(w http.ResponseWriter, _ *http.Request) {
	body := a.metrics.Load()
	if body == nil {
		w.WriteHeader(http.StatusServiceUnavailable)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	_, _ = w.Write(*body) //nolint:errcheck // 응답 쓰기 실패는 연결이 끊긴 것이다
}

// draftCommand는 ForwardDraftCommand다.
type draftCommand struct {
	MaxMessages *int          `json:"max_messages"`
	Rule        snapshot.Rule `json:"rule"`
	TenantID    uint32        `json:"tenant_id"`
}

type sample struct {
	ReceivedAt *string `json:"received_at,omitempty"`
	Message    string  `json:"message"`
	SizeBytes  int     `json:"size_bytes"`
	Truncated  bool    `json:"truncated"`
	Sanitized  bool    `json:"sanitized"`
}

type previewResult struct {
	EstimatedEPS         *float64 `json:"estimated_eps"`
	EstimatedBytesPerSec *float64 `json:"estimated_bytes_per_sec"`
	Samples              []sample `json:"samples"`
	Notices              []string `json:"notices"`
	MatchedRecords       int64    `json:"matched_records"`
	ScannedRecords       int64    `json:"scanned_records"`
	ScannedSeconds       float64  `json:"scanned_seconds"`
}

type testResult struct {
	Category     *string `json:"category"`
	Message      *string `json:"message"`
	Result       string  `json:"result"`
	AttemptedAt  string  `json:"attempted_at"`
	LatencyMs    int64   `json:"latency_ms"`
	MessagesSent int     `json:"messages_sent"`
}

// readDraft는 초안을 읽고 컴파일한다. 실패하면 응답을 이미 썼고 nil이다.
func (a *App) readDraft(w http.ResponseWriter, r *http.Request) (*draftCommand, *rule.Compiled) {
	body, err := io.ReadAll(io.LimitReader(r.Body, maxDraftBytes+1))
	if err != nil {
		problem(w, r, http.StatusBadRequest, "urn:problem:common.bad-request", "본문을 읽을 수 없다", "")
		return nil, nil
	}
	if len(body) > maxDraftBytes {
		problem(w, r, http.StatusRequestEntityTooLarge, "urn:problem:common.payload-too-large", "본문이 너무 크다", "")
		return nil, nil
	}
	var cmd draftCommand
	if json.Unmarshal(body, &cmd) != nil {
		problem(w, r, http.StatusBadRequest, "urn:problem:common.bad-request", "초안 모양이 맞지 않다", "")
		return nil, nil
	}
	if cmd.MaxMessages != nil && (*cmd.MaxMessages < 0 || *cmd.MaxMessages > testMaxMessages) {
		problem(w, r, http.StatusBadRequest, "urn:problem:common.bad-request", "max_messages는 0~10이다", "")
		return nil, nil
	}
	cmd.Rule.TenantID = cmd.TenantID
	if cmd.Rule.RuleID < 1 {
		cmd.Rule.RuleID = 1 // 저장 전 초안은 번호가 없을 수 있다. 미리 보기·테스트는 소비자를 만들지 않아 번호를 쓰지 않는다
	}
	tables, names := a.currentTables()
	c, err := rule.Compile(cmd.Rule, tables, names)
	if err != nil {
		typ := "urn:problem:data.forwarding.rule-rejected"
		if errors.Is(err, scope.ErrUnsupported) {
			typ = "urn:problem:data.forwarding.unsupported-filter"
		}
		problem(w, r, http.StatusUnprocessableEntity, typ, "초안을 실행할 수 없다", err.Error())
		return nil, nil
	}
	return &cmd, c
}

func (a *App) handlePreview(w http.ResponseWriter, r *http.Request) {
	_, c := a.readDraft(w, r)
	if c == nil {
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), previewTimeout)
	defer cancel()
	res, err := a.scan(ctx, c, previewSamples)
	if err != nil {
		problem(w, r, http.StatusServiceUnavailable, "urn:problem:common.service-unavailable", "Journal을 읽을 수 없다", "")
		a.log.Warn("미리 보기가 Journal을 읽지 못했다", "err", err)
		return
	}
	writeJSON(w, http.StatusOK, res)
}

// handleTest는 초안 대상에 **새로** 연결해(돌고 있는 규칙의 연결을 쓰지 않는다) 테스트 표시 한 줄 + 미리 보기 메시지를 보낸다
// (forwarding.md §4.10 4단계). 결과는 분류만 준다 — 대상의 응답 본문을 돌려주지 않는다(§4.11). 동시에 하나만(겹치면 409).
func (a *App) handleTest(w http.ResponseWriter, r *http.Request) {
	if !a.testBusy.CompareAndSwap(false, true) {
		problem(w, r, http.StatusConflict, "urn:problem:common.conflict", "테스트 전송이 이미 진행 중이다", "")
		return
	}
	defer a.testBusy.Store(false)
	cmd, c := a.readDraft(w, r)
	if c == nil {
		return
	}
	n := 3
	if cmd.MaxMessages != nil {
		n = *cmd.MaxMessages
	}
	ctx, cancel := context.WithTimeout(r.Context(), testTimeout)
	defer cancel()
	var msgs [][]byte
	if n > 0 {
		sctx, scancel := context.WithTimeout(ctx, previewTimeout)
		res, err := a.scanMessages(sctx, c, n)
		scancel()
		if err != nil {
			a.log.Warn("테스트 전송이 Journal을 읽지 못했다. 테스트 표시 줄만 보낸다", "err", err)
		}
		msgs = res
	}
	writeJSON(w, http.StatusOK, a.sendTest(ctx, c, msgs))
}

func (a *App) sendTest(ctx context.Context, c *rule.Compiled, msgs [][]byte) testResult {
	started := time.Now()
	res := testResult{AttemptedAt: started.UTC().Format(time.RFC3339Nano), Result: "ok"}
	fail := func(err error) testResult {
		cat := transport.Category(err)
		msg := "대상에 보내지 못했습니다"
		var te *transport.Error
		if errors.As(err, &te) {
			msg = te.Msg
		}
		res.Result, res.Category, res.Message = "failed", &cat, &msg
		res.LatencyMs = time.Since(started).Milliseconds()
		a.log.Info("테스트 전송 실패", "rule_id", c.Rule.RuleID, "dest", c.Dest.Addr(), "category", cat)
		return res
	}
	conn, err := transport.Dial(ctx, &c.Dest)
	if err != nil {
		return fail(err)
	}
	// 테스트 표시 줄: `forward test rule=<이름>`. 이름은 화면 입력이라 프레이밍이 CR·LF를 처리한다.
	var buf []byte
	var bounds []int
	buf, _ = c.Framer.Append(buf, []byte("forward test rule="+c.Rule.Name))
	bounds = append(bounds, len(buf))
	for _, m := range msgs {
		buf, _ = c.Framer.Append(buf, m)
		bounds = append(bounds, len(buf))
	}
	failed, werr := conn.Write(buf, bounds)
	cerr := conn.Close()
	if werr != nil {
		res.MessagesSent = len(bounds) - failed
		return fail(werr)
	}
	if cerr != nil {
		return fail(cerr)
	}
	res.MessagesSent = len(bounds)
	res.LatencyMs = time.Since(started).Milliseconds()
	a.log.Info("테스트 전송", "rule_id", c.Rule.RuleID, "dest", c.Dest.Addr(), "messages", res.MessagesSent)
	return res
}

// scanCore는 Journal 꼬리(최근 최대 60초 또는 10만 건)를 **위치를 확정하지 않고** 훑는다(forwarding.md §4.10 3단계).
//
// 확정 없는 읽기: 소비자 이름 previewConsumer로 reader를 열고 Commit을 부르지 않는다 — offset 파일이 생기지 않으므로 일반 삭제·
// 보류에 영향이 없다. TODO(T2): Journal의 "확정 없는 꼬리 읽기" API가 나오면 그것으로 바꾼다.
// visit은 범위에 맞고 보낼 레코드마다 불린다(형식을 입힌 메시지와 프레임 결과).
func (a *App) scanCore(ctx context.Context, c *rule.Compiled, visit func(v *record.View, msg []byte)) (scanned int64, firstRecvUS int64, err error) {
	cfg, err := a.opt.JournalConfig(c.Rule.Stream)
	if err != nil {
		return 0, 0, wrapJournal(err)
	}
	reader, err := journal.OpenReader(cfg, journal.ReaderConfig{Consumer: previewConsumer, Start: journal.StartLatest})
	if err != nil {
		return 0, 0, wrapJournal(err)
	}
	defer func() {
		if cerr := reader.Close(); cerr != nil {
			a.log.Warn("미리 보기 reader를 닫지 못했다", "err", cerr)
		}
	}()
	head, err := reader.HeadNextOffset()
	if err != nil {
		return 0, 0, wrapJournal(err)
	}
	earliest, err := journal.EarliestOffset(cfg)
	if err != nil {
		return 0, 0, wrapJournal(err)
	}
	start := earliest
	if head > previewMaxRecords && head-previewMaxRecords > start {
		start = head - previewMaxRecords
	}
	if err := reader.SeekToOffset(start); err != nil {
		return 0, 0, wrapJournal(err)
	}
	cutoff := time.Now().Add(-previewWindow).UnixMicro()
	var v record.View
	var pick rule.Picker
	var msg []byte
	for reader.NextReadOffset() < head {
		ok, nerr := reader.Next(ctx)
		if nerr != nil || !ok {
			break // 시간 상한: 훑은 만큼으로 답한다
		}
		if v.Parse(reader.RecordBytes()) != nil || v.RecvTimeUS < cutoff {
			continue
		}
		scanned++
		if firstRecvUS == 0 || v.RecvTimeUS < firstRecvUS {
			firstRecvUS = v.RecvTimeUS
		}
		out, off, send, _ := pick.Pick(c, &v, reader.RecordBytes(), reader.Offset())
		if !send {
			continue
		}
		msg = c.Encoder.Append(msg[:0], out, off)
		visit(out, msg)
	}
	return scanned, firstRecvUS, nil
}

func (a *App) scan(ctx context.Context, c *rule.Compiled, maxSamples int) (previewResult, error) {
	res := previewResult{Samples: []sample{}, Notices: notices(c)}
	var bytes int64
	var frame []byte
	scanned, firstRecv, err := a.scanCore(ctx, c, func(v *record.View, msg []byte) {
		res.MatchedRecords++
		var fr msgfmt.FrameResult
		frame, fr = c.Framer.Append(frame[:0], msg)
		bytes += int64(fr.Size)
		if len(res.Samples) < maxSamples {
			out := msg[:fr.Size]
			if c.Framer.Framing == msgfmt.FramingLF {
				// 실제로 나갈 모양을 보인다: LF 구분이면 CR·LF가 공백으로 바뀐 것(프레임에서 끝 LF를 뺀 것).
				out = frame[:fr.Size]
			}
			s := sample{Message: displayText(out), SizeBytes: fr.Size, Truncated: fr.Truncated, Sanitized: fr.Sanitized}
			if v.RecvTimeUS > 0 {
				t := time.UnixMicro(v.RecvTimeUS).UTC().Format(time.RFC3339Nano)
				s.ReceivedAt = &t
			}
			res.Samples = append(res.Samples, s)
		}
	})
	if err != nil {
		return res, err
	}
	res.ScannedRecords = scanned
	if firstRecv > 0 {
		secs := min(time.Since(time.UnixMicro(firstRecv)).Seconds(), previewWindow.Seconds())
		res.ScannedSeconds = max(secs, 0)
	}
	if res.ScannedSeconds > 0 {
		eps := float64(res.MatchedRecords) / res.ScannedSeconds
		bps := float64(bytes) / res.ScannedSeconds
		res.EstimatedEPS, res.EstimatedBytesPerSec = &eps, &bps
	}
	return res, nil
}

// scanMessages는 테스트 전송에 쓸 메시지를 n개까지 모은다(형식을 입힌 것, 프레이밍 전).
func (a *App) scanMessages(ctx context.Context, c *rule.Compiled, n int) ([][]byte, error) {
	var out [][]byte
	cctx, cancel := context.WithCancel(ctx)
	defer cancel()
	_, _, err := a.scanCore(cctx, c, func(_ *record.View, msg []byte) {
		if len(out) < n {
			out = append(out, append([]byte(nil), msg...))
		}
		if len(out) >= n {
			cancel()
		}
	})
	return out, err
}

// notices는 미리 보기 아래 안내다(forwarding.yaml ForwardPreviewResult.notices).
func notices(c *rule.Compiled) []string {
	out := []string{}
	if c.Encoder.Kind() == msgfmt.KindRaw {
		out = append(out, "source_is_appliance") // FW-D5
	}
	if c.Dest.Protocol == "udp" {
		out = append(out, "udp_best_effort") // FW-D3
	}
	if c.Framer.Framing == msgfmt.FramingLF {
		out = append(out, "lf_sanitizes")
	}
	return out
}

// displayText는 화면 표시용 글자다: 잘못된 UTF-8은 U+FFFD, 8,192자에서 자른다(forwarding.yaml ForwardSample.message).
func displayText(b []byte) string {
	s := strings.ToValidUTF8(string(b), "�")
	if utf8.RuneCountInString(s) <= sampleMaxChars {
		return s
	}
	n := 0
	for i := range s {
		if n == sampleMaxChars {
			return s[:i]
		}
		n++
	}
	return s
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	body, err := json.Marshal(v)
	if err != nil {
		w.WriteHeader(http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_, _ = w.Write(body) //nolint:errcheck // 응답 쓰기 실패는 연결이 끊긴 것이다
}

// problem은 RFC 9457 오류 본문이다(spec/openapi/common.yaml Problem). detail에 비밀 값·원본을 넣지 않는다.
func problem(w http.ResponseWriter, r *http.Request, status int, typ, title, detail string) {
	p := map[string]any{"type": typ, "title": title, "status": status}
	if detail != "" {
		p["detail"] = detail
	}
	if id := r.Header.Get("X-Request-Id"); id != "" && len(id) <= 128 {
		p["request_id"] = id
		w.Header().Set("X-Request-Id", id)
	}
	body, err := json.Marshal(p)
	if err != nil {
		w.WriteHeader(status)
		return
	}
	w.Header().Set("Content-Type", "application/problem+json")
	w.WriteHeader(status)
	_, _ = w.Write(body) //nolint:errcheck // 응답 쓰기 실패는 연결이 끊긴 것이다
}
