package app

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"mime"
	"net/http"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/life-coding/clips/services/ingest/go/internal/clickhouse"
	"github.com/life-coding/clips/services/ingest/go/internal/metrics"
	"github.com/life-coding/clips/services/ingest/go/internal/quarantine"
	"github.com/life-coding/clips/services/ingest/go/internal/unmatched"
)

// 격리 보관 내부 경로 (spec/openapi/ingest-config.yaml /internal/quarantine*, docs/spec/ingest-config.md §4.10).
// server가 관리자 권한을 검사하고 감사 이벤트를 남긴 뒤 부른다 — 이 경로는 루프백에서만 연다(지표 서버와 같은 규칙).
const (
	quarantinePath = "/internal/quarantine"
	reprocessPath  = "/internal/quarantine/reprocess"

	maxRawChars      = 8192 // QuarantineEntry.raw maxLength
	defaultPageLimit = 100
	maxPageLimit     = 200
	maxCommandBytes  = 4 << 10
	// maxCursorSkip은 커서가 가리킬 수 있는 위치의 상한이다(1 GiB를 가장 짧은 줄로 채워도 넘지 않는 수).
	maxCursorSkip = 1 << 30

	problemReprocessNotReady = "urn:problem:data.ingest.reprocess-not-ready"
	problemReprocessBusy     = "urn:problem:data.ingest.reprocess-busy"
)

type quarantineEntryView struct {
	ReceivedAt   string  `json:"received_at"`
	DeviceID     uint64  `json:"device_id"`
	ListenerID   *string `json:"listener_id"`
	SourceIP     *string `json:"source_ip"`
	Raw          string  `json:"raw"`
	RawTruncated bool    `json:"raw_truncated"`
	SizeBytes    int     `json:"size_bytes"`
}

type pageInfo struct {
	NextCursor *string `json:"next_cursor"`
	HasMore    bool    `json:"has_more"`
}

type summaryView struct {
	Lines            int64   `json:"lines"`
	Bytes            int64   `json:"bytes"`
	OldestReceivedAt *string `json:"oldest_received_at"`
	NewestReceivedAt *string `json:"newest_received_at"`
	RetentionSeconds int64   `json:"retention_seconds"`
}

type reprocessView struct {
	State          string  `json:"state"`
	Revision       *uint64 `json:"revision"`
	LinesTotal     *int64  `json:"lines_total"`
	LinesDone      *int64  `json:"lines_done"`
	LinesUnmatched *int64  `json:"lines_unmatched"`
	StartedAt      *string `json:"started_at"`
	FinishedAt     *string `json:"finished_at"`
	Error          *string `json:"error"`
}

type quarantinePage struct {
	CandidateID string                `json:"candidate_id"`
	Entries     []quarantineEntryView `json:"entries"`
	Page        pageInfo              `json:"page"`
	Summary     summaryView           `json:"summary"`
	Reprocess   reprocessView         `json:"reprocess"`
}

func (a *App) mountQuarantineAPI(mux *http.ServeMux) {
	mux.HandleFunc(quarantinePath, a.handleQuarantine)
	mux.HandleFunc(reprocessPath, a.handleReprocess)
}

func (a *App) handleQuarantine(w http.ResponseWriter, req *http.Request) {
	reqID := requestID(w, req)
	if req.Method != http.MethodGet {
		w.Header().Set("Allow", http.MethodGet)
		a.writeProblem(w, reqID, &apiError{http.StatusMethodNotAllowed, "about:blank", "GET만 받는다"})
		return
	}
	q := req.URL.Query()
	// 후보 ID는 경로에 들어간다 — 모양(16진수 32자)을 먼저 본다(경로 조작 방지).
	id, ok := unmatched.ParseID(q.Get("candidate"))
	if !ok {
		a.writeProblem(w, reqID, badRequest("candidate는 소문자 16진수 32자다"))
		return
	}
	limit := defaultPageLimit
	if s := q.Get("limit"); s != "" {
		n, err := strconv.Atoi(s)
		if err != nil || n < 1 || n > maxPageLimit {
			a.writeProblem(w, reqID, badRequest("limit은 1~%d다", maxPageLimit))
			return
		}
		limit = n
	}
	skip := 0
	if c := q.Get("cursor"); c != "" {
		n, ok := parseCursor(c)
		if !ok {
			a.writeProblem(w, reqID, badRequest("cursor를 읽을 수 없다"))
			return
		}
		skip = n
	}
	if a.quarantine == nil {
		a.writeJSON(w, http.StatusOK, quarantinePage{CandidateID: id.String(), Entries: []quarantineEntryView{},
			Reprocess: reprocessView{State: quarantine.StateNone}})
		return
	}
	entries, more, err := a.quarantine.Page(id, skip, limit)
	if err != nil {
		a.log.Error("격리 원본을 읽지 못했다", "request_id", reqID, "candidate", id.String(), "err", err)
		a.writeProblem(w, reqID, &apiError{http.StatusInternalServerError, problemInternal, "격리 원본을 읽지 못했다"})
		return
	}
	out := quarantinePage{CandidateID: id.String(), Entries: make([]quarantineEntryView, 0, len(entries))}
	for i := range entries {
		out.Entries = append(out.Entries, entryView(&entries[i]))
	}
	if more {
		next := "s" + strconv.Itoa(skip+len(entries))
		out.Page = pageInfo{NextCursor: &next, HasMore: true}
	}
	sum := a.quarantine.CandidateSummary(id)
	out.Summary = summaryView{Lines: sum.Lines, Bytes: sum.Bytes, RetentionSeconds: int64(sum.Retention / time.Second),
		OldestReceivedAt: usTime(sum.Oldest), NewestReceivedAt: usTime(sum.Newest)}
	out.Reprocess = stateView(a.quarantine.State(id))
	a.writeJSON(w, http.StatusOK, out)
}

// parseCursor는 "s<건너뛸 수>"다. 불투명 문자열이라 클라이언트가 만들지 않는다(common.yaml Cursor).
func parseCursor(c string) (int, bool) {
	rest, ok := strings.CutPrefix(c, "s")
	if !ok || len(rest) == 0 || len(rest) > 10 {
		return 0, false
	}
	n, err := strconv.Atoi(rest)
	if err != nil || n < 0 || n > maxCursorSkip {
		return 0, false
	}
	return n, true
}

// entryView는 원본을 화면용으로 바꾼다. 원본은 적대적 입력이다 — UTF-8이 아닌 바이트는 U+FFFD, 8,192자에서 자른다.
// 디스크의 원본은 바꾸지 않는다.
func entryView(e *quarantine.Entry) quarantineEntryView {
	raw := strings.ToValidUTF8(string(e.Raw), "�")
	truncated := false
	if utf8.RuneCountInString(raw) > maxRawChars {
		n, i := 0, 0
		for i = range raw {
			if n == maxRawChars {
				break
			}
			n++
		}
		raw, truncated = raw[:i], true
	}
	v := quarantineEntryView{ReceivedAt: time.UnixMicro(e.RecvUS).UTC().Format(time.RFC3339Nano), DeviceID: e.DeviceID,
		Raw: raw, RawTruncated: truncated, SizeBytes: len(e.Raw)}
	if e.Listener != "" {
		l := e.Listener
		v.ListenerID = &l
	}
	if e.Addr.IsValid() {
		s := e.Addr.String()
		v.SourceIP = &s
	}
	return v
}

func usTime(us int64) *string {
	if us == 0 {
		return nil
	}
	s := time.UnixMicro(us).UTC().Format(time.RFC3339Nano)
	return &s
}

func stateView(st quarantine.ReprocessState) reprocessView {
	v := reprocessView{State: st.State}
	if st.State == quarantine.StateNone {
		return v
	}
	rev, total, done, um := st.Revision, st.LinesTotal, st.LinesDone, st.LinesUnmatched
	v.Revision, v.LinesTotal, v.LinesDone, v.LinesUnmatched = &rev, &total, &done, &um
	if !st.StartedAt.IsZero() {
		s := st.StartedAt.Format(time.RFC3339Nano)
		v.StartedAt = &s
	}
	if !st.FinishedAt.IsZero() {
		s := st.FinishedAt.Format(time.RFC3339Nano)
		v.FinishedAt = &s
	}
	if st.Error != "" {
		e := st.Error
		v.Error = &e
	}
	return v
}

type reprocessCommand struct {
	CandidateID *string `json:"candidate_id"`
	MinRevision *uint64 `json:"min_revision"`
}

func (a *App) handleReprocess(w http.ResponseWriter, req *http.Request) {
	reqID := requestID(w, req)
	if req.Method != http.MethodPost {
		w.Header().Set("Allow", http.MethodPost)
		a.writeProblem(w, reqID, &apiError{http.StatusMethodNotAllowed, "about:blank", "POST만 받는다"})
		return
	}
	if e := internalCommandError(req); e != nil {
		a.writeProblem(w, reqID, e)
		return
	}
	body, err := io.ReadAll(io.LimitReader(req.Body, maxCommandBytes+1))
	if err != nil || len(body) > maxCommandBytes {
		a.writeProblem(w, reqID, badRequest("본문을 읽을 수 없거나 %d바이트를 넘는다", maxCommandBytes))
		return
	}
	var cmd reprocessCommand
	dec := json.NewDecoder(bytes.NewReader(body))
	dec.DisallowUnknownFields()
	if derr := dec.Decode(&cmd); derr != nil || cmd.CandidateID == nil || cmd.MinRevision == nil {
		a.writeProblem(w, reqID, badRequest("본문은 {candidate_id, min_revision}이다"))
		return
	}
	id, ok := unmatched.ParseID(*cmd.CandidateID)
	if !ok {
		a.writeProblem(w, reqID, badRequest("candidate_id는 소문자 16진수 32자다"))
		return
	}
	if a.quarantine == nil {
		a.writeProblem(w, reqID, &apiError{http.StatusServiceUnavailable, problemUnavailable, "격리 보관을 쓰지 않는 구성이다"})
		return
	}
	applied := a.active.Load().Revision
	if applied < *cmd.MinRevision {
		a.writeProblem(w, reqID, &apiError{http.StatusConflict, problemReprocessNotReady,
			"새 로그 유형이 아직 이 ingest에 없다(적용 리비전 " + strconv.FormatUint(applied, 10) + ")"})
		return
	}
	st, err := a.quarantine.StartReprocess(a.serveCtx, id, applied, a.reprocessBatch)
	if errors.Is(err, quarantine.ErrBusy) {
		a.writeProblem(w, reqID, &apiError{http.StatusConflict, problemReprocessBusy, "그 후보의 재처리가 이미 돌고 있다"})
		return
	}
	a.log.Info("격리분 재처리를 시작했다", "request_id", reqID, "candidate", id.String(), "revision", applied, "lines", st.LinesTotal)
	a.writeJSON(w, http.StatusAccepted, stateView(st))
}

// internalCommandError는 바꾸는 내부 요청(재처리)이 server가 보낸 모양인지 본다. 아니면 돌려줄 오류다.
//
// 이 경로는 루프백에서만 열지만, 같은 장비의 브라우저가 연 다른 사이트도 루프백으로 요청을 보낼 수 있다. 브라우저가 검사 없이
// 보내는 요청(단순 요청)은 Content-Type이 application/json일 수 없고, 브라우저는 다른 출처로 POST할 때 Origin을 붙인다. server는
// 서버끼리 부르므로 Origin을 붙이지 않고 본문은 JSON이다(ingest-config.yaml requestBody). 그래서 둘 다 본다.
func internalCommandError(req *http.Request) *apiError {
	if req.Header.Get("Origin") != "" {
		return &apiError{http.StatusForbidden, "about:blank", "브라우저 요청은 받지 않는다"}
	}
	if mt, _, err := mime.ParseMediaType(req.Header.Get("Content-Type")); err != nil || mt != "application/json" {
		return &apiError{http.StatusUnsupportedMediaType, "about:blank", "Content-Type은 application/json이어야 한다"}
	}
	return nil
}

// reprocessListener는 재처리 배치의 리스너 자리다(로그·오류 위치용). 리스너 지표에 등록하지 않는다 — 재처리는 수신이 아니다.
var reprocessListener = &metrics.Listener{ID: "reprocess"}

// reprocessBatch는 격리 원본 묶음 하나를 지금 활성 판으로 다시 파싱해 Journal에 쓴다(수신 시각·장비는 격리할 때 값).
// 쓰기 속도는 data.ingest.quarantine.reprocess_eps로 묶는다 — 수신을 굶기지 않게(ingest-config.yaml).
func (a *App) reprocessBatch(ctx context.Context, entries []quarantine.Entry) ([]int, error) {
	start := time.Now()
	b := a.pipe.NewBatch(reprocessListener)
	b.SetReprocess()
	for i := range entries {
		e := &entries[i]
		b.AddFor(e.Raw, e.Addr, e.DeviceID, e.RecvUS)
	}
	if err := a.pipe.SubmitWait(ctx, b); err != nil {
		return nil, err
	}
	first, err := b.Result()
	um := append([]int(nil), b.Unmatched()...)
	end, wrote := b.AppendedEnd()
	a.pipe.Release(b)
	if err != nil {
		return nil, errors.Join(err, errors.New("재처리 묶음 일부만 Journal에 들어갔다(줄 "+strconv.Itoa(first)+"부터)"))
	}
	if wrote {
		a.cleanRawAfter(end, entries, um)
	}
	if eps := a.cfg.Ingest.ReprocessEPS; eps > 0 {
		want := time.Duration(float64(len(entries)) / float64(eps) * float64(time.Second))
		if d := want - time.Since(start); d > 0 {
			t := time.NewTimer(d)
			select {
			case <-ctx.Done():
				t.Stop()
				return um, nil
			case <-t.C:
			}
		}
	}
	return um, nil
}

// cleanRawAfter는 재처리가 성공한 줄(unmatched가 아닌 줄)의 원문 행을 지우도록 맡긴다. 저장 소비자가 end까지 커밋한 뒤에
// 지운다(clickhouse.RawCleaner) — 재처리 레코드가 ClickHouse에 들어가기 전에 원문을 지우면 그 사이 줄이 검색에서 사라진다.
func (a *App) cleanRawAfter(end uint64, entries []quarantine.Entry, unmatchedLines []int) {
	if a.rawCleaner == nil || a.store == nil {
		return
	}
	skip := make(map[int]bool, len(unmatchedLines))
	for _, i := range unmatchedLines {
		skip[i] = true
	}
	lines := make([]clickhouse.RawLine, 0, len(entries)-len(unmatchedLines))
	for i := range entries {
		if skip[i] {
			continue
		}
		e := &entries[i]
		// 격리 파일 버퍼를 붙잡지 않게 원문을 복사한다(재처리는 가끔이라 비용을 감수한다).
		lines = append(lines, clickhouse.RawLine{DeviceID: e.DeviceID, RecvUS: e.RecvUS, Raw: append([]byte(nil), e.Raw...)})
	}
	a.rawCleaner.Add(clickhouse.RawCleanup{Stream: Stream, After: end, Lines: lines})
}
