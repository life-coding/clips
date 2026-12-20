// loggen serve: 웹 화면 + 제어 API(spec/openapi/loadgen.yaml). loggen run: 같은 시나리오 파일을
// 화면 없이 실행한다 (작업 B3).
package main

import (
	"context"
	"crypto/rand"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/netip"
	"os"
	"strings"
	"time"

	"github.com/life-coding/clips/tools/internal/allow"
	"github.com/life-coding/clips/tools/internal/assets"
	"github.com/life-coding/clips/tools/internal/cli"
	"github.com/life-coding/clips/tools/internal/library"
	"github.com/life-coding/clips/tools/internal/runctl"
	"github.com/life-coding/clips/tools/internal/safepath"
	"github.com/life-coding/clips/tools/internal/scenario"
	"github.com/life-coding/clips/tools/internal/store"
	"github.com/life-coding/clips/tools/internal/toolapi"
)

// version은 빌드 때 -ldflags "-X main.version=..."로 넣는다.
var version = "dev"

// 환경 변수 (ADR-0008: 제품명 없음).
const (
	envToken      = "LOADGEN_TOKEN"       //nolint:gosec // 환경 변수 이름이다. 값이 아니다 gitleaks:allow
	envQueryToken = "LOADGEN_QUERY_TOKEN" //nolint:gosec // 위와 같다 gitleaks:allow
	envDataDir    = "LOADGEN_DATA_DIR"
)

const (
	defaultListen  = "127.0.0.1:8090"
	tokenBytes     = 32
	minTokenLength = 16
	maxSecretBytes = 4096
)

type serveOptions struct {
	listen         string
	dataDir        string
	schemaPath     string
	tokenFile      string
	tlsCert        string
	tlsKey         string
	plainHTTP      bool
	allowTargets   string
	queryURL       string
	queryTokenFile string
	queryCA        string
}

func defaultDataDir() string {
	if v := os.Getenv(envDataDir); v != "" {
		return v
	}
	if base, err := os.UserConfigDir(); err == nil {
		return base + string(os.PathSeparator) + "loadgen"
	}
	return "loadgen-data"
}

func parseServe(args []string, stderr io.Writer) (*serveOptions, error) {
	o := &serveOptions{}
	fs := flag.NewFlagSet("loggen serve", flag.ContinueOnError)
	fs.SetOutput(stderr)
	fs.StringVar(&o.listen, "listen", defaultListen, "바인딩 주소. 기본은 루프백. 다른 PC에서 쓰려면 0.0.0.0:8090 (그때 TLS가 기본으로 켜진다)")
	fs.StringVar(&o.dataDir, "data-dir", defaultDataDir(), "데이터 디렉터리(대상·템플릿·시나리오·실행 기록·인증서). 환경 변수 "+envDataDir)
	fs.StringVar(&o.schemaPath, "schema", "", "log-schema.json 경로. 비우면 바이너리에 넣은 사본 → 상위 디렉터리")
	fs.StringVar(&o.tokenFile, "token-file", "", "접근 토큰 파일. 비우면 환경 변수 "+envToken+", 그것도 없으면 시작할 때 만들어 한 번 찍는다")
	fs.StringVar(&o.tlsCert, "tls-cert", "", "화면 HTTPS 인증서(PEM). 원격 수신에서 비우면 자체 서명을 데이터 디렉터리에 만들어 다시 쓴다")
	fs.StringVar(&o.tlsKey, "tls-key", "", "화면 HTTPS 키(PEM)")
	fs.BoolVar(&o.plainHTTP, "plain-http", false, "원격 수신에서도 TLS를 쓰지 않는다(토큰이 평문으로 흐른다)")
	fs.StringVar(&o.allowTargets, "allow-target", "", "보낼 수 있는 대상(쉼표): 10.0.0.0/24,192.0.2.10:5514,ingest.lab:6514. 비우면 루프백만")
	fs.StringVar(&o.queryURL, "query-url", "", "저장 건수 대조용 제품 server 주소(https://server:8443). 허용 목록 안이어야 한다")
	fs.StringVar(&o.queryTokenFile, "query-token-file", "", "저장 건수 대조용 질의 토큰 파일. 비우면 환경 변수 "+envQueryToken)
	fs.StringVar(&o.queryCA, "query-ca", "", "질의 server의 TLS CA(PEM) 경로")
	if err := fs.Parse(args); err != nil {
		return nil, err
	}
	if fs.NArg() > 0 {
		return nil, fmt.Errorf("모르는 인자: %v", fs.Args())
	}
	return o, nil
}

// readSecret은 비밀 파일을 읽는다. 끝의 줄바꿈을 지운다. 내용은 어디에도 찍지 않는다.
func readSecret(path string) (string, error) {
	abs, err := safepath.ValidateExistingFile(path)
	if err != nil {
		return "", err
	}
	f, err := os.Open(abs) //nolint:gosec // 운영자가 준 시작 옵션 경로다(safepath 검증)
	if err != nil {
		return "", err
	}
	defer func() { _ = f.Close() }() //nolint:errcheck // 읽기 전용이다
	raw, err := io.ReadAll(io.LimitReader(f, maxSecretBytes+1))
	if err != nil {
		return "", err
	}
	if len(raw) > maxSecretBytes {
		return "", fmt.Errorf("비밀 파일이 %d바이트를 넘는다", maxSecretBytes)
	}
	return strings.TrimSpace(string(raw)), nil
}

func newToken() (string, error) {
	b := make([]byte, tokenBytes)
	if _, err := rand.Read(b); err != nil {
		return "", fmt.Errorf("토큰 생성: %w", err)
	}
	return base64.RawURLEncoding.EncodeToString(b), nil
}

// resolveToken은 접근 토큰을 정한다. 만들었으면 generated가 true다(그때만 화면 주소에 싣는다).
func resolveToken(o *serveOptions) (token string, generated bool, err error) {
	switch {
	case o.tokenFile != "":
		token, err = readSecret(o.tokenFile)
	case os.Getenv(envToken) != "":
		token = strings.TrimSpace(os.Getenv(envToken))
	default:
		token, err = newToken()
		generated = true
	}
	if err != nil {
		return "", false, fmt.Errorf("접근 토큰: %w", err)
	}
	if len(token) < minTokenLength {
		return "", false, fmt.Errorf("접근 토큰은 %d자 이상이어야 한다", minTokenLength)
	}
	return token, generated, nil
}

func isLoopbackListen(listen string) (bool, string, error) {
	host, _, err := net.SplitHostPort(listen)
	if err != nil {
		return false, "", fmt.Errorf("--listen %q: %w", listen, err)
	}
	if host == "localhost" {
		return true, host, nil
	}
	a, err := netip.ParseAddr(host)
	if err != nil {
		return false, host, fmt.Errorf("--listen의 주소는 IP여야 한다: %q", host)
	}
	return a.IsLoopback(), host, nil
}

func runServe(ctx context.Context, args []string, stderr io.Writer) error {
	o, err := parseServe(args, stderr)
	if err != nil {
		return err
	}
	loopback, host, err := isLoopbackListen(o.listen)
	if err != nil {
		return err
	}
	al, err := allow.Parse(o.allowTargets)
	if err != nil {
		return err
	}
	token, generated, err := resolveToken(o)
	if err != nil {
		return err
	}
	st, err := store.Open(o.dataDir)
	if err != nil {
		return err
	}
	lib, err := library.Load(o.schemaPath, st)
	if err != nil {
		return err
	}
	q := toolapi.QueryConfig{BaseURL: o.queryURL, TLSCAFile: o.queryCA}
	switch {
	case o.queryTokenFile != "":
		if q.Token, err = readSecret(o.queryTokenFile); err != nil {
			return fmt.Errorf("질의 토큰: %w", err)
		}
	case os.Getenv(envQueryToken) != "":
		q.Token = strings.TrimSpace(os.Getenv(envQueryToken))
	}

	// TLS: 원격이면 기본으로 켠다(lead 결정 1). 루프백은 인증서를 줄 때만.
	tlsMode := "none"
	var tlsConf *tls.Config
	fingerprint := ""
	switch {
	case o.tlsCert != "" || o.tlsKey != "":
		cert, certErr := tls.LoadX509KeyPair(o.tlsCert, o.tlsKey)
		if certErr != nil {
			return fmt.Errorf("--tls-cert/--tls-key: %w", certErr)
		}
		tlsConf, tlsMode, fingerprint = &tls.Config{Certificates: []tls.Certificate{cert}, MinVersion: tls.VersionTLS12}, "provided", toolapi.Fingerprint(cert.Certificate[0])
	case !loopback && !o.plainHTTP:
		crt, key := st.TLSPaths()
		cert, fp, created, certErr := toolapi.LoadOrCreateCert(crt, key, toolapi.CertHosts(host), time.Now())
		if certErr != nil {
			return certErr
		}
		tlsConf, tlsMode, fingerprint = &tls.Config{Certificates: []tls.Certificate{cert}, MinVersion: tls.VersionTLS12}, "self_signed", fp
		if created {
			cli.Logf(stderr, "자체 서명 인증서를 만들었다: %s\n", crt)
		}
	}

	logger := slog.New(slog.NewTextHandler(stderr, &slog.HandlerOptions{Level: slog.LevelInfo}))
	runs := runctl.New(runctl.Options{Store: st, Version: version, CertPath: st.CertPath})
	var ui = assets.UI()
	if !assets.HasUI() {
		ui = nil
	}
	srv := toolapi.New(toolapi.Config{
		Token: token, Listen: o.listen, Remote: !loopback, TLSMode: tlsMode, Version: version,
		Lib: lib, Allow: al, Runs: runs, Query: q, UI: ui, Log: logger,
	})

	ln, err := net.Listen("tcp", o.listen)
	if err != nil {
		return fmt.Errorf("--listen %s: %w", o.listen, err)
	}
	hs := &http.Server{
		Handler:           srv,
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       30 * time.Second,
		WriteTimeout:      60 * time.Second,
		IdleTimeout:       120 * time.Second,
		MaxHeaderBytes:    16 << 10,
		TLSConfig:         tlsConf,
		ErrorLog:          slog.NewLogLogger(logger.Handler(), slog.LevelWarn),
	}

	printBanner(stderr, o, ln.Addr().String(), loopback, tlsMode, fingerprint, token, generated, al, lib, st)

	errc := make(chan error, 1)
	go func() {
		if tlsConf != nil {
			errc <- hs.ServeTLS(ln, "", "")
		} else {
			errc <- hs.Serve(ln)
		}
	}()
	select {
	case <-ctx.Done():
	case err := <-errc:
		if !errors.Is(err, http.ErrServerClosed) {
			return err
		}
	}
	runs.Stop()
	shutdownCtx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	if _, err := runs.Wait(shutdownCtx); err != nil && !errors.Is(err, runctl.ErrNoActiveRun) {
		cli.Logf(stderr, "실행을 마무리하지 못했다: %v\n", err)
	}
	return hs.Shutdown(shutdownCtx)
}

// printBanner는 시작 정보를 표준오류에 한 번 찍는다. 토큰은 만들었을 때만, 화면 주소의 조각(#)에
// 실어 찍는다 — 조각은 서버로 가지 않아 접근 기록에 남지 않는다(lead 결정 2). 로거로 찍지 않는다.
func printBanner(w io.Writer, o *serveOptions, addr string, loopback bool, tlsMode, fp, token string, generated bool, al *allow.List, lib *library.Library, st *store.Store) {
	scheme := "http"
	if tlsMode != "none" {
		scheme = "https"
	}
	host, port, err := net.SplitHostPort(addr)
	if err != nil {
		host, port = addr, ""
	}
	if host == "0.0.0.0" || host == "::" {
		host = "<이 기계의 주소>"
	} else if strings.Contains(host, ":") {
		host = "[" + host + "]"
	}
	cli.Logf(w, "loggen %s — 부하 생성 화면\n", version)
	cli.Logf(w, "  수신       %s (%s)\n", addr, map[bool]string{true: "루프백만", false: "원격 허용"}[loopback])
	cli.Logf(w, "  데이터     %s\n", st.Root())
	cli.Logf(w, "  내장 템플릿 %d개 (%s)\n", lib.BuiltinCount(), lib.Source)
	if al.Empty() {
		cli.Logf(w, "  허용 대상  루프백만 (--allow-target으로 넓힌다)\n")
	} else {
		var vals []string
		for _, r := range al.Rules() {
			vals = append(vals, r.Value)
		}
		cli.Logf(w, "  허용 대상  %s\n", strings.Join(vals, ", "))
	}
	if fp != "" {
		cli.Logf(w, "  TLS        %s, SHA-256 지문 %s\n", tlsMode, fp)
	}
	if !loopback && tlsMode == "none" {
		cli.Logf(w, "  경고       --plain-http: 토큰과 화면이 평문으로 흐른다. 믿을 수 있는 망에서만 쓴다\n")
	}
	if generated {
		cli.Logf(w, "\n  화면 주소(토큰 포함, 이번에만 찍는다):\n    %s://%s:%s/#token=%s\n\n", scheme, host, port, token)
	} else {
		cli.Logf(w, "\n  화면 주소: %s://%s:%s/ (토큰은 --token-file 또는 %s의 값)\n\n", scheme, host, port, envToken)
	}
}

// ---------------------------------------------------------------------------
// loggen run --scenario x.json

func runScenario(ctx context.Context, args []string, stdout, stderr io.Writer) error {
	fs := flag.NewFlagSet("loggen run", flag.ContinueOnError)
	fs.SetOutput(stderr)
	path := fs.String("scenario", "", "시나리오 파일(화면에서 내보낸 것과 같은 형식)")
	dataDir := fs.String("data-dir", "", "데이터 디렉터리(저장한 대상·사용자 템플릿을 쓰고 실행 기록을 남긴다). 비우면 시나리오 파일만 쓴다")
	schemaPath := fs.String("schema", "", "log-schema.json 경로. 비우면 바이너리 사본 → 상위 디렉터리")
	allowSpec := fs.String("allow-target", "", "보낼 수 있는 대상(쉼표). 비우면 루프백만 — serve와 같은 규칙")
	dryRun := fs.Bool("dry-run", false, "점검만 하고 보내지 않는다(화면의 \"점검\"과 같다)")
	jsonOut := fs.Bool("json", false, "끝나면 실행 기록 요약을 JSON으로 표준출력에")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if *path == "" {
		return fmt.Errorf("--scenario가 필요하다")
	}
	abs, err := safepath.ValidateExistingFile(*path)
	if err != nil {
		return err
	}
	f, err := os.Open(abs) //nolint:gosec // safepath로 검증한 명령줄 경로다
	if err != nil {
		return err
	}
	sc, err := scenario.Read(f)
	_ = f.Close() //nolint:errcheck // 읽기 전용이다
	if err != nil {
		return err
	}
	al, err := allow.Parse(*allowSpec)
	if err != nil {
		return err
	}
	var st *store.Store
	dir := *dataDir
	if dir == "" {
		dir, err = os.MkdirTemp("", "loggen-run-*")
		if err != nil {
			return err
		}
		defer func() { _ = os.RemoveAll(dir) }() //nolint:errcheck // 임시 디렉터리 정리
	}
	if st, err = store.Open(dir); err != nil {
		return err
	}
	lib, err := library.Load(*schemaPath, st)
	if err != nil {
		return err
	}
	plan, v := scenario.Build(ctx, sc, scenario.Env{Resolver: lib, Dicts: lib.Dicts, Allow: al, Counters: lib})
	for _, w := range v.Warnings {
		cli.Logf(stderr, "경고: %s\n", w)
	}
	if !v.OK {
		for _, e := range v.Errors {
			cli.Logf(stderr, "오류: %s: %s\n", e.Path, e.Message)
		}
		return fmt.Errorf("시나리오 점검 실패(%d건)", len(v.Errors))
	}
	cli.Logf(stderr, "시나리오 %q: seed %d, 대상 %d, 템플릿 %d\n", sc.Name, plan.Seed, len(plan.Targets), len(plan.Mix))
	if *dryRun {
		return json.NewEncoder(stdout).Encode(v)
	}
	keep := st
	if *dataDir == "" {
		keep = nil // 임시 디렉터리에는 기록을 남겨 봐야 지워진다
	}
	runs := runctl.New(runctl.Options{Store: keep, Version: version, CertPath: st.CertPath})
	if _, startErr := runs.Start(plan); startErr != nil {
		return startErr
	}
	done := make(chan struct{})
	go progress(runs, stderr, done)
	waitCtx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go func() {
		select {
		case <-ctx.Done():
			runs.Stop() // Ctrl+C: 마무리하고 요약을 낸다
		case <-done:
		}
	}()
	rec, err := runs.Wait(waitCtx)
	close(done)
	if err != nil {
		return err
	}
	cli.Logf(stderr, "끝: %s, 보낸 %d건, 평균 %.0f EPS, 전송 실패 %d\n", rec.Summary.State,
		derefI(rec.Totals.SentEvents), derefF(rec.Summary.AvgEPS), derefI(rec.Totals.SendErrors))
	if *jsonOut {
		enc := json.NewEncoder(stdout)
		enc.SetIndent("", "  ")
		if err := enc.Encode(rec); err != nil {
			return err
		}
	}
	if rec.Error != nil {
		return errors.New(*rec.Error)
	}
	return nil
}

func progress(runs *runctl.Controller, w io.Writer, done <-chan struct{}) {
	t := time.NewTicker(5 * time.Second)
	defer t.Stop()
	for {
		select {
		case <-done:
			return
		case <-t.C:
			s := runs.Status(1 << 62)
			if s.Totals == nil {
				continue
			}
			step := ""
			if s.Step != nil {
				step = fmt.Sprintf(" 단계 %d/%d(%d EPS)", s.Step.Index+1, s.Step.Count, s.Step.EPS)
			}
			cli.Logf(w, "  %.0fs  %.0f EPS  누적 %d  오류 %d%s\n", derefF(s.ElapsedSeconds), derefF(s.Totals.EPS), derefI(s.Totals.SentEvents), derefI(s.Totals.SendErrors), step)
		}
	}
}

func derefI(p *int64) int64 {
	if p == nil {
		return 0
	}
	return *p
}

func derefF(p *float64) float64 {
	if p == nil {
		return 0
	}
	return *p
}
