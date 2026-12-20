package toolapi

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/netip"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/life-coding/clips/tools/internal/runctl"
	"github.com/life-coding/clips/tools/internal/scenario"
	"github.com/life-coding/clips/tools/internal/store"
	"github.com/life-coding/clips/tools/internal/tmpl"
)

const api = "/api/v1/loadgen"

func (s *Server) routes() {
	m := s.mux
	m.HandleFunc("GET "+api+"/info", s.getInfo)
	m.HandleFunc("GET "+api+"/catalog", s.getCatalog)

	m.HandleFunc("GET "+api+"/targets", s.listTargets)
	m.HandleFunc("POST "+api+"/targets", s.createTarget)
	m.HandleFunc("GET "+api+"/targets/{targetId}", s.getTarget)
	m.HandleFunc("PUT "+api+"/targets/{targetId}", s.replaceTarget)
	m.HandleFunc("DELETE "+api+"/targets/{targetId}", s.deleteTarget)
	m.HandleFunc("POST "+api+"/targets/{targetId}/check", s.checkTarget)

	m.HandleFunc("GET "+api+"/templates", s.listTemplates)
	m.HandleFunc("POST "+api+"/templates", s.createTemplate)
	m.HandleFunc("POST "+api+"/templates/preview", s.previewTemplate)
	m.HandleFunc("POST "+api+"/templates/import", s.importTemplates)
	m.HandleFunc("GET "+api+"/templates/export", s.exportTemplates)
	m.HandleFunc("GET "+api+"/templates/{templateId}", s.getTemplate)
	m.HandleFunc("PUT "+api+"/templates/{templateId}", s.replaceTemplate)
	m.HandleFunc("DELETE "+api+"/templates/{templateId}", s.deleteTemplate)

	m.HandleFunc("GET "+api+"/scenarios", s.listScenarios)
	m.HandleFunc("POST "+api+"/scenarios", s.createScenario)
	m.HandleFunc("POST "+api+"/scenarios/validate", s.validateScenario)
	m.HandleFunc("GET "+api+"/scenarios/{scenarioId}", s.getScenario)
	m.HandleFunc("PUT "+api+"/scenarios/{scenarioId}", s.replaceScenario)
	m.HandleFunc("DELETE "+api+"/scenarios/{scenarioId}", s.deleteScenario)

	m.HandleFunc("GET "+api+"/runs", s.listRuns)
	m.HandleFunc("POST "+api+"/runs", s.startRun)
	m.HandleFunc("GET "+api+"/runs/current", s.currentRun)
	m.HandleFunc("POST "+api+"/runs/current/stop", s.stopRun)
	m.HandleFunc("PUT "+api+"/runs/current/rate", s.setRate)
	m.HandleFunc("GET "+api+"/runs/{runId}", s.getRun)
	m.HandleFunc("DELETE "+api+"/runs/{runId}", s.deleteRun)
	m.HandleFunc("GET "+api+"/runs/{runId}/report", s.getReport)
	m.HandleFunc("POST "+api+"/runs/{runId}/verify", s.verifyRun)

	m.HandleFunc("/api/", func(w http.ResponseWriter, _ *http.Request) {
		writeProblem(w, http.StatusNotFound, problemNotFound, "없는 API 경로다", nil)
	})
	m.HandleFunc("/", s.serveUI)
}

func issuesToItems(issues []tmpl.Issue) []problemItem {
	out := make([]problemItem, 0, len(issues))
	for _, is := range issues {
		out = append(out, problemItem{Reason: is.Message, Field: is.Path})
	}
	return out
}

// storeError는 저장소 오류를 HTTP로 바꾼다.
func storeError(w http.ResponseWriter, err error, what string) {
	switch {
	case errors.Is(err, store.ErrNotFound):
		writeProblem(w, http.StatusNotFound, problemNotFound, what+"가 없다", nil)
	case errors.Is(err, store.ErrBadID):
		writeProblem(w, http.StatusBadRequest, problemBadRequest, err.Error(), []problemItem{{Reason: err.Error(), Field: "id"}})
	default:
		writeProblem(w, http.StatusServiceUnavailable, ProblemStorageUnavailable, "데이터 디렉터리: "+sanitize(err.Error()), nil)
	}
}

// ---------------------------------------------------------------------------
// 정보·목록

func (s *Server) getInfo(w http.ResponseWriter, _ *http.Request) {
	rules := make([]map[string]string, 0)
	for _, r := range s.cfg.Allow.Rules() {
		rules = append(rules, map[string]string{"kind": r.Kind, "value": r.Value})
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"version":           s.cfg.Version,
		"listen":            s.cfg.Listen,
		"remote":            s.cfg.Remote,
		"tls":               s.cfg.TLSMode,
		"allow_targets":     rules,
		"data_dir_writable": s.cfg.Lib.Store.Writable(),
		"query_configured":  s.cfg.Query.BaseURL != "",
		"builtin_schema":    map[string]any{"source": s.cfg.Lib.Source, "modules": s.cfg.Lib.BuiltinCount()},
		"limits": map[string]int{
			"max_body_bytes": MaxBodyBytes, "max_targets": scenario.MaxTargets, "max_mix": scenario.MaxMix,
			"max_steps": scenario.MaxSteps, "max_fields": tmpl.MaxFields, "max_enum_values": tmpl.MaxEnumValues,
			"max_eps": scenario.MaxEPS, "max_preview_lines": maxPreviewLines,
		},
	})
}

var generatorLabels = map[string]string{
	tmpl.KindFixed: "고정값", tmpl.KindEnum: "가중치 목록", tmpl.KindIntRange: "정수 범위", tmpl.KindFloatRange: "실수 범위",
	tmpl.KindSequence: "순번", tmpl.KindIP: "IP 주소(CIDR)", tmpl.KindPort: "포트 분포", tmpl.KindTimestamp: "시각",
	tmpl.KindUUID: "UUID", tmpl.KindPattern: "문자 패턴", tmpl.KindCharset: "문자 집합 + 길이",
	tmpl.KindDictionary: "스키마 사전 값", tmpl.KindRef: "다른 필드 복사",
}

func (s *Server) getCatalog(w http.ResponseWriter, _ *http.Request) {
	gens := make([]map[string]string, 0, len(tmpl.Kinds))
	for _, k := range tmpl.Kinds {
		gens = append(gens, map[string]string{"kind": k, "label": generatorLabels[k]})
	}
	dicts := s.cfg.Lib.Dicts.List()
	if dicts == nil {
		dicts = []tmpl.Dictionary{}
	}
	types := s.cfg.Lib.Dicts.DeviceTypes()
	if types == nil {
		types = []tmpl.DeviceType{}
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"generators":   gens,
		"formats":      []string{tmpl.FormatCSV, tmpl.FormatLEEF, tmpl.FormatKV, tmpl.FormatJSON},
		"headers":      []string{tmpl.HeaderNone, tmpl.HeaderRFC5424, tmpl.HeaderRFC3164},
		"dictionaries": dicts,
		"device_types": types,
		// B6: 시나리오 counters.modules에 쓸 수 있는 카운터 모듈.
		"counter_modules": s.cfg.Lib.CounterInfos(),
	})
}

// ---------------------------------------------------------------------------
// 대상

type savedTarget struct {
	Target       scenario.Target `json:"target"`
	Allowed      bool            `json:"allowed"`
	DeniedReason *string         `json:"denied_reason"`
}

func (s *Server) annotate(ctx context.Context, t scenario.Target) savedTarget {
	out := savedTarget{Target: t}
	rctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	if _, _, err := s.cfg.Allow.Resolve(rctx, t.Host, t.Port); err != nil {
		msg := sanitize(err.Error())
		out.DeniedReason = &msg
	} else {
		out.Allowed = true
	}
	return out
}

func (s *Server) listTargets(w http.ResponseWriter, r *http.Request) {
	entries, err := s.cfg.Lib.Store.List(store.KindTargets)
	if err != nil {
		storeError(w, err, "대상")
		return
	}
	items := make([]savedTarget, 0, len(entries))
	for _, e := range entries {
		if t, ok := s.cfg.Lib.Target(e.ID); ok {
			items = append(items, s.annotate(r.Context(), *t))
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{"items": items})
}

// slugID는 이름에서 저장 ID를 만든다(겹치면 번호를 붙인다).
func slugID(name string, exists func(string) bool) string {
	var b strings.Builder
	for _, c := range strings.ToLower(name) {
		switch {
		case c >= 'a' && c <= 'z' || c >= '0' && c <= '9':
			b.WriteRune(c)
		case c == '-' || c == '_' || c == ' ' || c == '.':
			if b.Len() > 0 {
				b.WriteByte('-')
			}
		}
		if b.Len() >= 48 {
			break
		}
	}
	base := strings.Trim(b.String(), "-")
	if base == "" {
		base = "item"
	}
	id := base
	for n := 2; exists(id); n++ {
		id = base + "-" + strconv.Itoa(n)
	}
	return id
}

func (s *Server) saveTarget(w http.ResponseWriter, r *http.Request, t scenario.Target, status int) {
	if issues := scenario.CheckTarget(&t); len(issues) > 0 {
		writeProblem(w, http.StatusBadRequest, problemBadRequest, "대상 정의가 틀렸다", issuesToItems(issues))
		return
	}
	if err := s.cfg.Lib.Store.Put(store.KindTargets, t.ID, t); err != nil {
		storeError(w, err, "대상")
		return
	}
	writeJSON(w, status, s.annotate(r.Context(), t))
}

func (s *Server) createTarget(w http.ResponseWriter, r *http.Request) {
	var t scenario.Target
	if !readJSON(w, r, &t) {
		return
	}
	st := s.cfg.Lib.Store
	if t.ID == "" {
		t.ID = slugID(t.Name, func(id string) bool { return st.Exists(store.KindTargets, id) })
	} else if st.Exists(store.KindTargets, t.ID) {
		writeProblem(w, http.StatusConflict, problemConflict, "같은 ID의 대상이 있다", nil)
		return
	}
	s.saveTarget(w, r, t, http.StatusCreated)
}

func (s *Server) getTarget(w http.ResponseWriter, r *http.Request) {
	t, ok := s.cfg.Lib.Target(r.PathValue("targetId"))
	if !ok {
		writeProblem(w, http.StatusNotFound, problemNotFound, "대상이 없다", nil)
		return
	}
	writeJSON(w, http.StatusOK, s.annotate(r.Context(), *t))
}

func (s *Server) replaceTarget(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("targetId")
	if !s.cfg.Lib.Store.Exists(store.KindTargets, id) {
		writeProblem(w, http.StatusNotFound, problemNotFound, "대상이 없다", nil)
		return
	}
	var t scenario.Target
	if !readJSON(w, r, &t) {
		return
	}
	t.ID = id
	s.saveTarget(w, r, t, http.StatusOK)
}

func (s *Server) deleteTarget(w http.ResponseWriter, r *http.Request) {
	if err := s.cfg.Lib.Store.Delete(store.KindTargets, r.PathValue("targetId")); err != nil {
		storeError(w, err, "대상")
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

// checkTarget은 이름 풀기 → 허용 → 연결을 한 번 해 본다. 로그는 보내지 않는다.
func (s *Server) checkTarget(w http.ResponseWriter, r *http.Request) {
	t, ok := s.cfg.Lib.Target(r.PathValue("targetId"))
	if !ok {
		writeProblem(w, http.StatusNotFound, problemNotFound, "대상이 없다", nil)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 5*time.Second)
	defer cancel()
	res := map[string]any{"resolved": []string{}}
	addr, all, err := s.cfg.Allow.Resolve(ctx, t.Host, t.Port)
	resolved := make([]string, 0, len(all))
	for _, a := range all {
		resolved = append(resolved, a.String())
	}
	res["resolved"] = resolved
	if err != nil {
		res["result"] = "dns_error"
		if len(all) > 0 {
			res["result"] = "not_allowed"
		}
		res["detail"] = sanitize(err.Error())
		writeJSON(w, http.StatusOK, res)
		return
	}
	if t.Protocol == scenario.ProtoUDP {
		res["result"] = "unknown"
		res["detail"] = "UDP는 연결이 없어 닿는지 알 수 없다"
		writeJSON(w, http.StatusOK, res)
		return
	}
	started := time.Now()
	result, detail := s.dialCheck(ctx, t, addr)
	took := float64(time.Since(started).Microseconds()) / 1000
	res["result"], res["took_ms"] = result, took
	if detail != "" {
		res["detail"] = detail
	}
	writeJSON(w, http.StatusOK, res)
}

func (s *Server) dialCheck(ctx context.Context, t *scenario.Target, addr netip.Addr) (string, string) {
	d := &net.Dialer{}
	if t.SourceIP != nil {
		if ip := net.ParseIP(*t.SourceIP); ip != nil {
			d.LocalAddr = &net.TCPAddr{IP: ip}
		}
	}
	conn, err := d.DialContext(ctx, "tcp", netip.AddrPortFrom(addr, uint16(t.Port)).String())
	if err != nil {
		if errors.Is(err, context.DeadlineExceeded) {
			return "timeout", sanitize(err.Error())
		}
		return "refused", sanitize(err.Error())
	}
	defer func() { _ = conn.Close() }() //nolint:errcheck // 점검용 연결이다
	if t.Protocol != scenario.ProtoTLS && t.Protocol != scenario.ProtoHTTPS {
		return "ok", ""
	}
	conf, err := s.tlsClientConfig(t)
	if err != nil {
		return "tls_error", sanitize(err.Error())
	}
	tc := tls.Client(conn, conf)
	if err := tc.HandshakeContext(ctx); err != nil {
		return "tls_error", sanitize(err.Error())
	}
	return "ok", ""
}

// tlsClientConfig는 대상 TLS 설정이다. 검증을 끄지 않는다(docs/coding-rules.md §3.6).
func (s *Server) tlsClientConfig(t *scenario.Target) (*tls.Config, error) {
	conf := &tls.Config{MinVersion: tls.VersionTLS12}
	if _, err := netip.ParseAddr(t.Host); err != nil {
		conf.ServerName = t.Host
	}
	if t.TLS != nil {
		if t.TLS.ServerName != "" {
			conf.ServerName = t.TLS.ServerName
		}
		if t.TLS.CAFile != "" {
			pool, err := s.caPool(t.TLS.CAFile)
			if err != nil {
				return nil, err
			}
			conf.RootCAs = pool
		}
	}
	return conf, nil
}

func (s *Server) caPool(name string) (*x509.CertPool, error) {
	p, err := s.cfg.Lib.Store.CertPath(name)
	if err != nil {
		return nil, err
	}
	return s.caPoolPath(p)
}

// caPoolPath는 PEM CA 파일을 읽는다. path는 CertPath가 만들었거나 시작 옵션으로 받은 경로다.
func (s *Server) caPoolPath(path string) (*x509.CertPool, error) {
	pem, err := os.ReadFile(path) //nolint:gosec // CertPath(certs/ 안의 파일 이름) 또는 운영자가 준 시작 옵션이다
	if err != nil {
		return nil, fmt.Errorf("CA 파일: %w", err)
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(pem) {
		return nil, fmt.Errorf("CA 파일에 PEM 인증서가 없다")
	}
	return pool, nil
}

// ---------------------------------------------------------------------------
// 템플릿

func (s *Server) listTemplates(w http.ResponseWriter, _ *http.Request) {
	items, err := s.cfg.Lib.List()
	if err != nil {
		storeError(w, err, "템플릿")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"items": items})
}

func (s *Server) putTemplate(w http.ResponseWriter, t *tmpl.Template, status int) {
	if err := s.cfg.Lib.PutUserTemplate(t, s.cfg.Now()); err != nil {
		var ce *tmpl.CompileError
		if errors.As(err, &ce) {
			writeProblem(w, http.StatusUnprocessableEntity, ProblemTemplateInvalid, "템플릿을 생성 계획으로 컴파일하지 못했다", issuesToItems(ce.Issues))
			return
		}
		if errors.Is(err, store.ErrBadID) {
			writeProblem(w, http.StatusBadRequest, problemBadRequest, sanitize(err.Error()), []problemItem{{Reason: sanitize(err.Error()), Field: "id"}})
			return
		}
		storeError(w, err, "템플릿")
		return
	}
	writeJSON(w, status, t)
}

func (s *Server) createTemplate(w http.ResponseWriter, r *http.Request) {
	var t tmpl.Template
	if !readJSON(w, r, &t) {
		return
	}
	if !strings.HasPrefix(t.ID, tmpl.UserPrefix) {
		writeProblem(w, http.StatusBadRequest, problemBadRequest, "새 템플릿의 ID는 user:<id>다", []problemItem{{Reason: "user:로 시작해야 한다", Field: "id"}})
		return
	}
	if _, err := s.cfg.Lib.UserTemplate(t.ID); err == nil {
		writeProblem(w, http.StatusConflict, problemConflict, "같은 ID의 템플릿이 있다", nil)
		return
	}
	s.putTemplate(w, &t, http.StatusCreated)
}

func (s *Server) getTemplate(w http.ResponseWriter, r *http.Request) {
	t, ok := s.cfg.Lib.Template(r.PathValue("templateId"))
	if !ok {
		writeProblem(w, http.StatusNotFound, problemNotFound, "템플릿이 없다", nil)
		return
	}
	writeJSON(w, http.StatusOK, t)
}

func (s *Server) replaceTemplate(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("templateId")
	if strings.HasPrefix(id, tmpl.BuiltinPrefix) {
		writeProblem(w, http.StatusConflict, ProblemBuiltinReadonly, "내장 템플릿은 고칠 수 없다. 복제(based_on)해서 user: 템플릿으로 저장한다", nil)
		return
	}
	if _, err := s.cfg.Lib.UserTemplate(id); err != nil {
		storeError(w, err, "템플릿")
		return
	}
	var t tmpl.Template
	if !readJSON(w, r, &t) {
		return
	}
	t.ID = id
	s.putTemplate(w, &t, http.StatusOK)
}

func (s *Server) deleteTemplate(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("templateId")
	if strings.HasPrefix(id, tmpl.BuiltinPrefix) {
		writeProblem(w, http.StatusConflict, ProblemBuiltinReadonly, "내장 템플릿은 지울 수 없다", nil)
		return
	}
	if err := s.cfg.Lib.DeleteUserTemplate(id); err != nil {
		storeError(w, err, "템플릿")
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

const maxPreviewLines = 50

func (s *Server) previewTemplate(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Template tmpl.Template `json:"template"`
		Seed     *uint64       `json:"seed"`
		Count    int           `json:"count"`
	}
	if !readJSON(w, r, &req) {
		return
	}
	if req.Count == 0 {
		req.Count = 10
	}
	if req.Count < 1 || req.Count > maxPreviewLines {
		writeProblem(w, http.StatusBadRequest, problemBadRequest, fmt.Sprintf("count는 1~%d다", maxPreviewLines), nil)
		return
	}
	var seed uint64
	if req.Seed != nil {
		seed = *req.Seed
	} else {
		seed = uint64(s.cfg.Now().UnixNano()) & (1<<53 - 1)
	}
	if req.Template.ID == "" {
		req.Template.ID = "user:preview"
	}
	if req.Template.Name == "" {
		req.Template.Name = "preview"
	}
	prog, err := tmpl.Compile([]tmpl.MixEntry{{Template: &req.Template, Weight: 1}}, tmpl.Options{Seed: seed, Dicts: s.cfg.Lib.Dicts})
	if err != nil {
		var ce *tmpl.CompileError
		if errors.As(err, &ce) {
			writeProblem(w, http.StatusUnprocessableEntity, ProblemTemplateInvalid, "템플릿을 컴파일하지 못했다", issuesToItems(ce.Issues))
			return
		}
		writeProblem(w, http.StatusBadRequest, problemBadRequest, sanitize(err.Error()), nil)
		return
	}
	now := s.cfg.Now()
	lines := make([]string, 0, req.Count)
	var total int
	buf := make([]byte, 0, 4096)
	for i := 0; i < req.Count; i++ {
		buf = prog.Append(buf[:0], uint64(i), now)
		lines = append(lines, string(buf))
		total += len(buf)
	}
	writeJSON(w, http.StatusOK, map[string]any{"seed": seed, "lines": lines, "avg_bytes": float64(total) / float64(req.Count), "warnings": []string{}})
}

type templateBundle struct {
	FormatVersion int             `json:"format_version"`
	ExportedAt    *string         `json:"exported_at,omitempty"`
	Templates     []tmpl.Template `json:"templates"`
}

func (s *Server) importTemplates(w http.ResponseWriter, r *http.Request) {
	onConflict := r.URL.Query().Get("on_conflict")
	if onConflict == "" {
		onConflict = "fail"
	}
	if onConflict != "fail" && onConflict != "replace" && onConflict != "rename" {
		writeProblem(w, http.StatusBadRequest, problemBadRequest, "on_conflict는 fail, replace, rename 중 하나다", nil)
		return
	}
	var b templateBundle
	if !readJSON(w, r, &b) {
		return
	}
	if b.FormatVersion != 1 || len(b.Templates) > 500 {
		writeProblem(w, http.StatusBadRequest, problemBadRequest, "format_version 1, 템플릿 500개까지다", nil)
		return
	}
	lib := s.cfg.Lib
	var items []problemItem
	renamed := map[string]string{}
	skipped := 0
	var todo []*tmpl.Template
	for i := range b.Templates {
		t := &b.Templates[i]
		if !strings.HasPrefix(t.ID, tmpl.UserPrefix) {
			skipped++
			continue
		}
		if _, err := lib.UserTemplate(t.ID); err == nil {
			switch onConflict {
			case "fail":
				writeProblem(w, http.StatusConflict, problemConflict, "이미 있는 템플릿: "+t.ID, nil)
				return
			case "rename":
				old := t.ID
				base := strings.TrimPrefix(old, tmpl.UserPrefix)
				t.ID = tmpl.UserPrefix + slugID(base, func(id string) bool {
					_, err := lib.UserTemplate(tmpl.UserPrefix + id)
					return err == nil || id == base
				})
				renamed[old] = t.ID
			}
		}
		if err := tmpl.Check(t, tmpl.Options{Seed: 1, Dicts: lib.Dicts}); err != nil {
			var ce *tmpl.CompileError
			if errors.As(err, &ce) {
				for _, is := range ce.Issues {
					items = append(items, problemItem{Reason: is.Message, Field: fmt.Sprintf("templates[%d].%s", i, is.Path)})
				}
				continue
			}
			items = append(items, problemItem{Reason: sanitize(err.Error()), Field: fmt.Sprintf("templates[%d]", i)})
		}
		todo = append(todo, t)
	}
	if len(items) > 0 {
		writeProblem(w, http.StatusUnprocessableEntity, ProblemTemplateInvalid, "컴파일하지 못한 템플릿이 있어 아무것도 저장하지 않았다", items)
		return
	}
	imported := make([]string, 0, len(todo))
	for _, t := range todo {
		if err := lib.PutUserTemplate(t, s.cfg.Now()); err != nil {
			storeError(w, err, "템플릿")
			return
		}
		imported = append(imported, t.ID)
	}
	writeJSON(w, http.StatusOK, map[string]any{"imported": imported, "renamed": renamed, "skipped": skipped})
}

func (s *Server) exportTemplates(w http.ResponseWriter, r *http.Request) {
	ids := r.URL.Query()["id"]
	if len(ids) > 2000 {
		writeProblem(w, http.StatusBadRequest, problemBadRequest, "id는 2000개까지다", nil)
		return
	}
	out := templateBundle{FormatVersion: 1, Templates: []tmpl.Template{}}
	now := s.cfg.Now().UTC().Format(time.RFC3339)
	out.ExportedAt = &now
	if len(ids) == 0 {
		list, err := s.cfg.Lib.List()
		if err != nil {
			storeError(w, err, "템플릿")
			return
		}
		for _, it := range list {
			if it.Source == tmpl.SourceUser {
				ids = append(ids, it.ID)
			}
		}
	}
	for _, id := range ids {
		t, ok := s.cfg.Lib.Template(id)
		if !ok {
			writeProblem(w, http.StatusNotFound, problemNotFound, "템플릿이 없다: "+sanitize(id), nil)
			return
		}
		out.Templates = append(out.Templates, *t)
	}
	w.Header().Set("Content-Disposition", `attachment; filename="loggen-templates.json"`)
	writeJSON(w, http.StatusOK, out)
}

// ---------------------------------------------------------------------------
// 시나리오

type scenarioSummary struct {
	ID             string  `json:"id"`
	Name           string  `json:"name"`
	RateMode       string  `json:"rate_mode"`
	Targets        int     `json:"targets"`
	Mix            int     `json:"mix"`
	PlannedSeconds *int64  `json:"planned_seconds"`
	UpdatedAt      *string `json:"updated_at"`
}

func (s *Server) env(skipResolve bool) scenario.Env {
	return scenario.Env{Resolver: s.cfg.Lib, Dicts: s.cfg.Lib.Dicts, Allow: s.cfg.Allow, SkipResolve: skipResolve, Counters: s.cfg.Lib}
}

func (s *Server) listScenarios(w http.ResponseWriter, _ *http.Request) {
	entries, err := s.cfg.Lib.Store.List(store.KindScenarios)
	if err != nil {
		storeError(w, err, "시나리오")
		return
	}
	items := make([]scenarioSummary, 0, len(entries))
	for _, e := range entries {
		var sc scenario.Scenario
		if s.cfg.Lib.Store.Get(store.KindScenarios, e.ID, &sc) != nil {
			continue
		}
		sum := scenarioSummary{ID: e.ID, Name: sc.Name, RateMode: sc.Rate.Mode, Targets: len(sc.Targets), Mix: len(sc.Mix), UpdatedAt: sc.UpdatedAt}
		if p, _ := scenario.Build(context.Background(), &sc, s.env(true)); p != nil && p.PlannedSeconds > 0 {
			ps := p.PlannedSeconds
			sum.PlannedSeconds = &ps
		}
		items = append(items, sum)
	}
	writeJSON(w, http.StatusOK, map[string]any{"items": items})
}

func readScenario(w http.ResponseWriter, r *http.Request) (*scenario.Scenario, bool) {
	sc, err := scenario.Read(r.Body)
	if err != nil {
		var tooBig *http.MaxBytesError
		if errors.As(err, &tooBig) || strings.Contains(err.Error(), "상한") {
			writeProblem(w, http.StatusRequestEntityTooLarge, problemTooLarge, sanitize(err.Error()), nil)
			return nil, false
		}
		writeProblem(w, http.StatusBadRequest, problemBadRequest, sanitize(err.Error()), nil)
		return nil, false
	}
	return sc, true
}

// saveScenario는 시나리오를 점검(이름 풀기 없이)하고 저장한다. 질의 토큰은 저장하지 않는다.
func (s *Server) saveScenario(w http.ResponseWriter, sc *scenario.Scenario, status int) {
	if _, v := scenario.Build(context.Background(), sc, s.env(true)); !v.OK {
		writeProblem(w, http.StatusUnprocessableEntity, problemUnprocessable, "시나리오에 문제가 있다", issuesToItems(v.Errors))
		return
	}
	clean := sc.WithoutSecrets()
	now := s.cfg.Now().UTC().Format(time.RFC3339)
	clean.UpdatedAt = &now
	if err := s.cfg.Lib.Store.Put(store.KindScenarios, clean.ID, clean); err != nil {
		storeError(w, err, "시나리오")
		return
	}
	writeJSON(w, status, clean)
}

func (s *Server) createScenario(w http.ResponseWriter, r *http.Request) {
	sc, ok := readScenario(w, r)
	if !ok {
		return
	}
	st := s.cfg.Lib.Store
	if sc.ID == "" {
		sc.ID = slugID(sc.Name, func(id string) bool { return st.Exists(store.KindScenarios, id) })
	} else if st.Exists(store.KindScenarios, sc.ID) {
		writeProblem(w, http.StatusConflict, problemConflict, "같은 ID의 시나리오가 있다", nil)
		return
	}
	if !store.ValidID(sc.ID) {
		storeError(w, store.ErrBadID, "시나리오")
		return
	}
	s.saveScenario(w, sc, http.StatusCreated)
}

func (s *Server) loadScenario(id string) (*scenario.Scenario, error) {
	var sc scenario.Scenario
	if err := s.cfg.Lib.Store.Get(store.KindScenarios, id, &sc); err != nil {
		return nil, err
	}
	sc.ID = id
	return &sc, nil
}

func (s *Server) getScenario(w http.ResponseWriter, r *http.Request) {
	sc, err := s.loadScenario(r.PathValue("scenarioId"))
	if err != nil {
		storeError(w, err, "시나리오")
		return
	}
	if r.URL.Query().Get("inline_templates") == "true" {
		have := map[string]bool{}
		for _, t := range sc.Templates {
			have[t.ID] = true
		}
		for _, m := range sc.Mix {
			if strings.HasPrefix(m.Template, tmpl.UserPrefix) && !have[m.Template] {
				if t, err := s.cfg.Lib.UserTemplate(m.Template); err == nil {
					sc.Templates = append(sc.Templates, *t)
					have[m.Template] = true
				}
			}
		}
		w.Header().Set("Content-Disposition", fmt.Sprintf(`attachment; filename="%s.json"`, sc.ID))
	}
	writeJSON(w, http.StatusOK, sc)
}

func (s *Server) replaceScenario(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("scenarioId")
	if !s.cfg.Lib.Store.Exists(store.KindScenarios, id) {
		writeProblem(w, http.StatusNotFound, problemNotFound, "시나리오가 없다", nil)
		return
	}
	sc, ok := readScenario(w, r)
	if !ok {
		return
	}
	sc.ID = id
	s.saveScenario(w, sc, http.StatusOK)
}

func (s *Server) deleteScenario(w http.ResponseWriter, r *http.Request) {
	if err := s.cfg.Lib.Store.Delete(store.KindScenarios, r.PathValue("scenarioId")); err != nil {
		storeError(w, err, "시나리오")
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) validateScenario(w http.ResponseWriter, r *http.Request) {
	sc, ok := readScenario(w, r)
	if !ok {
		return
	}
	_, v := scenario.Build(r.Context(), sc, s.env(false))
	writeJSON(w, http.StatusOK, v)
}

// ---------------------------------------------------------------------------
// 실행

func (s *Server) startRun(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Scenario   *scenario.Scenario `json:"scenario"`
		ScenarioID *string            `json:"scenario_id"`
	}
	if !readJSON(w, r, &req) {
		return
	}
	var sc *scenario.Scenario
	switch {
	case req.Scenario != nil && req.ScenarioID == nil:
		sc = req.Scenario
	case req.ScenarioID != nil && req.Scenario == nil:
		loaded, err := s.loadScenario(*req.ScenarioID)
		if err != nil {
			storeError(w, err, "시나리오")
			return
		}
		sc = loaded
	default:
		writeProblem(w, http.StatusBadRequest, problemBadRequest, "scenario와 scenario_id 중 하나만 준다", nil)
		return
	}
	if s.cfg.Runs.IsActive() {
		writeProblem(w, http.StatusConflict, ProblemRunActive, runctl.ErrRunActive.Error(), nil)
		return
	}
	plan, v := scenario.Build(r.Context(), sc, s.env(false))
	if !v.OK {
		if v.NotAllowed {
			writeProblem(w, http.StatusForbidden, ProblemTargetNotAllowed, "허용 목록 밖의 대상이 있다", issuesToItems(v.Errors))
			return
		}
		writeProblem(w, http.StatusUnprocessableEntity, problemUnprocessable, "시나리오에 문제가 있다", issuesToItems(v.Errors))
		return
	}
	st, err := s.cfg.Runs.Start(plan)
	if errors.Is(err, runctl.ErrRunActive) {
		writeProblem(w, http.StatusConflict, ProblemRunActive, err.Error(), nil)
		return
	}
	if err != nil {
		// 연결 실패 같은 실행 오류. 상태(error)와 기록은 남았다.
		writeProblem(w, http.StatusUnprocessableEntity, problemUnprocessable, "실행을 시작하지 못했다: "+sanitize(err.Error()), nil)
		return
	}
	s.cfg.Log.Info("실행 시작", "run", deref(st.RunID), "scenario", sanitize(sc.Name))
	writeJSON(w, http.StatusAccepted, st)
}

func deref(p *string) string {
	if p == nil {
		return ""
	}
	return *p
}

func (s *Server) currentRun(w http.ResponseWriter, r *http.Request) {
	var since int64
	if v := r.URL.Query().Get("since_seq"); v != "" {
		n, err := strconv.ParseInt(v, 10, 64)
		if err != nil || n < 0 {
			writeProblem(w, http.StatusBadRequest, problemBadRequest, "since_seq는 0 이상의 정수다", nil)
			return
		}
		since = n
	}
	writeJSON(w, http.StatusOK, s.cfg.Runs.Status(since))
}

func (s *Server) stopRun(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, s.cfg.Runs.Stop())
}

func (s *Server) setRate(w http.ResponseWriter, r *http.Request) {
	var req struct {
		EPS int64 `json:"eps"`
	}
	if !readJSON(w, r, &req) {
		return
	}
	st, err := s.cfg.Runs.SetRate(req.EPS)
	switch {
	case errors.Is(err, runctl.ErrNoActiveRun):
		writeProblem(w, http.StatusConflict, ProblemNoActiveRun, err.Error(), nil)
	case errors.Is(err, runctl.ErrNotConstant):
		writeProblem(w, http.StatusConflict, problemConflict, err.Error(), nil)
	case err != nil:
		writeProblem(w, http.StatusBadRequest, problemBadRequest, sanitize(err.Error()), nil)
	default:
		writeJSON(w, http.StatusOK, st)
	}
}

func (s *Server) listRuns(w http.ResponseWriter, r *http.Request) {
	limit := 100
	if v := r.URL.Query().Get("limit"); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 1 || n > 1000 {
			writeProblem(w, http.StatusBadRequest, problemBadRequest, "limit는 1~1000이다", nil)
			return
		}
		limit = n
	}
	offset := 0
	if c := r.URL.Query().Get("cursor"); c != "" {
		raw, err := base64.RawURLEncoding.DecodeString(c)
		n, err2 := strconv.Atoi(string(raw))
		if err != nil || err2 != nil || n < 0 {
			writeProblem(w, http.StatusBadRequest, problemBadRequest, "cursor가 틀렸다", nil)
			return
		}
		offset = n
	}
	entries, err := s.cfg.Lib.Store.List(store.KindRuns)
	if err != nil {
		storeError(w, err, "실행 기록")
		return
	}
	items := []runctl.RunSummary{}
	for i := offset; i < len(entries) && len(items) < limit; i++ {
		var rec runctl.RunRecord
		if s.cfg.Lib.Store.Get(store.KindRuns, entries[i].ID, &rec) != nil {
			continue
		}
		items = append(items, runctl.SummaryOf(&rec))
	}
	page := map[string]any{"has_more": offset+limit < len(entries), "next_cursor": nil}
	if offset+limit < len(entries) {
		page["next_cursor"] = base64.RawURLEncoding.EncodeToString([]byte(strconv.Itoa(offset + limit)))
	}
	writeJSON(w, http.StatusOK, map[string]any{"items": items, "page": page})
}

func (s *Server) loadRun(w http.ResponseWriter, id string) (*runctl.RunRecord, bool) {
	var rec runctl.RunRecord
	if err := s.cfg.Lib.Store.Get(store.KindRuns, id, &rec); err != nil {
		storeError(w, err, "실행 기록")
		return nil, false
	}
	return &rec, true
}

func (s *Server) getRun(w http.ResponseWriter, r *http.Request) {
	rec, ok := s.loadRun(w, r.PathValue("runId"))
	if !ok {
		return
	}
	rec.Summary = runctl.SummaryOf(rec)
	writeJSON(w, http.StatusOK, rec)
}

func (s *Server) deleteRun(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("runId")
	if id == s.cfg.Runs.ActiveID() {
		writeProblem(w, http.StatusConflict, ProblemRunActive, "지금 실행 중인 것은 지울 수 없다", nil)
		return
	}
	if err := s.cfg.Lib.Store.Delete(store.KindRuns, id); err != nil {
		storeError(w, err, "실행 기록")
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) getReport(w http.ResponseWriter, r *http.Request) {
	rec, ok := s.loadRun(w, r.PathValue("runId"))
	if !ok {
		return
	}
	format := r.URL.Query().Get("format")
	rep := runctl.Report(rec)
	switch format {
	case "", "json":
		w.Header().Set("Content-Disposition", fmt.Sprintf(`attachment; filename="%s.json"`, rec.Summary.RunID))
		writeJSON(w, http.StatusOK, rep)
	case "markdown":
		w.Header().Set("Content-Type", "text/markdown; charset=utf-8")
		w.Header().Set("Content-Disposition", fmt.Sprintf(`attachment; filename="%s.md"`, rec.Summary.RunID))
		if err := runctl.WriteMarkdown(w, rec); err != nil {
			s.cfg.Log.Warn("리포트 쓰기 실패", "run", rec.Summary.RunID, "error", sanitize(err.Error()))
		}
	default:
		writeProblem(w, http.StatusBadRequest, problemBadRequest, "format은 json 또는 markdown이다", nil)
	}
}
