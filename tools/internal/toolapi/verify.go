package toolapi

import (
	"context"
	"crypto/tls"
	"errors"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strconv"
	"time"

	"github.com/life-coding/clips/tools/internal/allow"
	"github.com/life-coding/clips/tools/internal/runctl"
	"github.com/life-coding/clips/tools/internal/scenario"
	"github.com/life-coding/clips/tools/internal/store"
	"github.com/life-coding/clips/tools/internal/verify"
)

// verifyRun은 저장 건수 대조다. 질의 주소도 허용 목록 검사를 받는다(SSRF 방지, B3 §결정 2).
// 본문의 질의 토큰은 이번 요청에만 쓰고 저장·기록하지 않는다.
func (s *Server) verifyRun(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("runId")
	rec, ok := s.loadRun(w, id)
	if !ok {
		return
	}
	var body scenario.VerifySpec
	if r.ContentLength != 0 {
		if !readJSON(w, r, &body) {
			return
		}
	}
	spec := mergeVerify(rec, &body)
	if rec.Summary.EndedAt == nil {
		writeProblem(w, http.StatusConflict, problemConflict, "아직 끝나지 않은 실행이다", nil)
		return
	}
	ended, err := time.Parse(time.RFC3339, *rec.Summary.EndedAt)
	started, err2 := time.Parse(time.RFC3339, rec.Summary.StartedAt)
	if err != nil || err2 != nil {
		writeProblem(w, http.StatusConflict, problemConflict, "실행 기록의 시각을 읽지 못했다", nil)
		return
	}
	grace := time.Duration(spec.Grace()) * time.Second
	if wait := ended.Add(grace).Sub(s.cfg.Now()); wait > 0 {
		writeProblem(w, http.StatusConflict, problemConflict, "실행이 끝난 지 grace_seconds가 지나지 않았다(아직 저장 중일 수 있다). "+strconv.Itoa(int(wait.Seconds())+1)+"초 뒤에 다시 한다", nil)
		return
	}
	client, status, perr := s.queryClient(r.Context(), spec)
	if perr != "" {
		typ := problemBadRequest
		if status == http.StatusForbidden {
			typ = ProblemTargetNotAllowed
		}
		writeProblem(w, status, typ, perr, []problemItem{{Reason: perr, Field: "query.base_url"}})
		return
	}
	in := verify.Input{
		Started: started, Ended: ended, Sent: deref64(rec.Totals.SentEvents), DeviceIDs: spec.DeviceIDs,
		SourceIPs: runctl.SourceIPs(rec), TimeField: spec.TimeField, Grace: grace,
		ByModule: spec.ByModule == nil || *spec.ByModule, UDP: runctl.HasUDP(rec),
	}
	for _, m := range rec.Modules {
		in.Modules = append(in.Modules, verify.ModuleCount{Template: m.Template, ModuleID: m.ModuleID, Sent: deref64(m.SentEvents)})
	}
	in.ExcludeModuleIDs = s.counterModuleIDs(rec)
	ctx, cancel := context.WithTimeout(r.Context(), 60*time.Second)
	defer cancel()
	res, err := verify.Run(ctx, client, in, s.cfg.Now())
	if err != nil {
		// 질의 server의 응답은 줄여서만 싣는다(토큰은 애초에 오류에 들어가지 않는다).
		writeProblem(w, http.StatusBadGateway, ProblemQueryFailed, sanitize(err.Error()), nil)
		return
	}
	rec.Stored = res
	if err := s.cfg.Lib.Store.Put(store.KindRuns, id, rec); err != nil {
		storeError(w, err, "실행 기록")
		return
	}
	writeJSON(w, http.StatusOK, res)
}

func deref64(p *int64) int64 {
	if p == nil {
		return 0
	}
	return *p
}

// mergeVerify는 실행 시나리오의 대조 설정 위에 본문 값을 덮는다(본문에 있는 칸만).
func mergeVerify(rec *runctl.RunRecord, body *scenario.VerifySpec) *scenario.VerifySpec {
	out := scenario.VerifySpec{}
	if rec.Scenario != nil && rec.Scenario.Verify != nil {
		out = *rec.Scenario.Verify
	}
	if body.Query != nil {
		q := scenario.VerifyQuery{}
		if out.Query != nil {
			q = *out.Query
		}
		if body.Query.BaseURL != nil {
			q.BaseURL = body.Query.BaseURL
		}
		if body.Query.Engine != nil {
			q.Engine = body.Query.Engine
		}
		if body.Query.Token != nil {
			q.Token = body.Query.Token
		}
		if body.Query.TLSCAFile != nil {
			q.TLSCAFile = body.Query.TLSCAFile
		}
		out.Query = &q
	}
	if len(body.DeviceIDs) > 0 {
		out.DeviceIDs = body.DeviceIDs
	}
	if body.TimeField != "" {
		out.TimeField = body.TimeField
	}
	if body.GraceSeconds != nil {
		out.GraceSeconds = body.GraceSeconds
	}
	if body.ByModule != nil {
		out.ByModule = body.ByModule
	}
	return &out
}

// queryClient는 질의 server 호출 준비다. 주소를 허용 목록으로 검사하고 **푼 주소로** 연결한다.
// 문제가 있으면 (상태, 이유)를 돌려준다.
func (s *Server) queryClient(ctx context.Context, spec *scenario.VerifySpec) (verify.Client, int, string) {
	base, token, ca := s.cfg.Query.BaseURL, s.cfg.Query.Token, s.cfg.Query.TLSCAFile
	engine := ""
	if q := spec.Query; q != nil {
		if q.BaseURL != nil && *q.BaseURL != "" {
			base = *q.BaseURL
		}
		if q.Token != nil && *q.Token != "" {
			token = *q.Token // gitleaks:allow — 요청 본문의 값을 옮기는 대입이다
		}
		if q.Engine != nil {
			engine = *q.Engine
		}
		if q.TLSCAFile != nil && *q.TLSCAFile != "" {
			p, err := s.cfg.Lib.Store.CertPath(*q.TLSCAFile)
			if err != nil {
				return verify.Client{}, http.StatusBadRequest, sanitize(err.Error())
			}
			ca = p
		}
	}
	if base == "" {
		return verify.Client{}, http.StatusBadRequest, "질의 server 주소가 없다(--query-url 또는 verify.query.base_url)"
	}
	u, err := url.Parse(base)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" || u.User != nil {
		return verify.Client{}, http.StatusBadRequest, "질의 server 주소는 http(s)://host:port 모양이다"
	}
	port := 80
	if u.Scheme == "https" {
		port = 443
	}
	if p := u.Port(); p != "" {
		n, convErr := strconv.Atoi(p)
		if convErr != nil || n < 1 || n > 65535 {
			return verify.Client{}, http.StatusBadRequest, "질의 server 주소의 포트가 1~65535가 아니다"
		}
		port = n
	}
	addr, _, err := s.cfg.Allow.Resolve(ctx, u.Hostname(), port)
	if err != nil {
		st := http.StatusBadRequest
		if errors.Is(err, allow.ErrNotAllowed) {
			st = http.StatusForbidden
		}
		return verify.Client{}, st, sanitize(err.Error())
	}
	conf := &tls.Config{MinVersion: tls.VersionTLS12}
	if _, perr := netip.ParseAddr(u.Hostname()); perr != nil {
		conf.ServerName = u.Hostname()
	}
	if ca != "" {
		pool, err := s.caPoolPath(ca)
		if err != nil {
			return verify.Client{}, http.StatusBadRequest, sanitize(err.Error())
		}
		conf.RootCAs = pool
	}
	dialAddr := netip.AddrPortFrom(addr, uint16(port)).String()
	d := &net.Dialer{Timeout: 5 * time.Second}
	tr := &http.Transport{
		TLSClientConfig: conf,
		// 이름을 다시 풀지 않고 검사한 주소로만 연결한다.
		DialContext: func(ctx context.Context, network, _ string) (net.Conn, error) {
			return d.DialContext(ctx, network, dialAddr)
		},
		Proxy: nil,
	}
	return verify.Client{BaseURL: u.Scheme + "://" + u.Host, Engine: engine, Token: token, HTTP: &http.Client{Transport: tr, Timeout: 30 * time.Second}}, 0, ""
}

// counterModuleIDs는 실행이 보낸 카운터 모듈의 module_id다(B6 — 대조에서 뺀다). 카운터가 없으면 nil.
func (s *Server) counterModuleIDs(rec *runctl.RunRecord) []int64 {
	if rec.Scenario == nil || rec.Scenario.Counters == nil {
		return nil
	}
	keys := rec.Scenario.Counters.Modules
	if keys == nil {
		keys = s.cfg.Lib.CounterKeys()
	}
	var ids []int64
	for _, k := range keys {
		if _, id, ok := s.cfg.Lib.CounterModule(k); ok && id != nil {
			ids = append(ids, *id)
		}
	}
	return ids
}
