package confsync

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"sync"
	"time"

	"github.com/life-coding/clips/services/ingest/go/internal/config"
	"github.com/life-coding/clips/services/ingest/go/internal/internaltoken"
	"github.com/life-coding/clips/services/ingest/go/internal/metrics"
)

// 경로 (ingest-config.yaml). server의 내부 포트에 붙는다.
const (
	SnapshotPath = "/internal/config/snapshot"
	AppliedPath  = "/internal/config/applied"

	// localFile은 마지막으로 적용한 스냅샷을 받은 그대로 둔 파일이다(§4.7 4단계). 토큰 해시가 들어 있어 0600으로 쓴다.
	localFile = "snapshot.json"

	// 출처 (ConfigApplyState.source).
	SourceServer = "server"
	SourceLocal  = "local"
	SourceSeed   = "seed"
	SourceNone   = "none"

	// startupTimeout은 기동 때 server에 한 번 묻는 상한이다. 닿지 못하면 로컬 스냅샷으로 받기 시작한다(IC-N7).
	startupTimeout = 5 * time.Second
	backoffMin     = time.Second
	backoffMax     = 30 * time.Second
	// minPollInterval은 304 뒤 다음 요청까지의 최소 간격이다. server가 기다리지 않고 304를 바로 돌려주면(wait 0, 계약과 다른
	// server) 쉬지 않고 server 내부 API를 두드리게 되므로 이만큼은 쉰다.
	minPollInterval = time.Second
)

// Target은 적용의 받는 쪽이다(app). 메서드는 Client 고루틴 하나에서만 불린다.
type Target interface {
	// Swap은 리스너 밖의 표를 한 번에 바꾼다(데이터 경로가 다음 배치부터 새 판을 쓴다).
	Swap(b *Built)
	// Reconcile은 리스너를 b.Listeners에 맞춘다(더할 것·뺄 것·바꿀 것만). 열지 못한 리스너를 돌려준다 — 스냅샷 실패가 아니다.
	Reconcile(ctx context.Context, listeners []config.Listener) []ListenerError
}

// ListenerError는 적용은 됐지만 열지 못한 리스너다.
type ListenerError struct {
	ListenerID string `json:"listener_id"`
	Error      string `json:"error"`
}

// Options는 클라이언트 설정이다.
type Options struct {
	ServerURL  string              // 비면 server에 묻지 않는다
	Token      internaltoken.Token // server 내부 포트에 보낼 공유 토큰(FX10). 비면 개발 기본값
	Dir        string              // 로컬 스냅샷 디렉터리
	Wait       time.Duration
	MaxBytes   int64
	Process    string
	Instance   string
	Base       *Base
	Seed       *config.Config
	Target     Target
	Logger     *slog.Logger
	HTTPClient *http.Client
}

// Client는 설정 스냅샷을 따라간다. Start(기동 복원) 뒤 Run(long-poll)을 고루틴 하나에서 돌린다.
type Client struct {
	opt  Options
	log  *slog.Logger
	http *http.Client

	mu    sync.Mutex
	state metrics.ConfigApplyState
	// pending은 server에 아직 보내지 못한 마지막 적용 보고다(멱등이라 다음 long-poll 때 다시 보낸다).
	pending *report
	// failedRev는 마지막으로 적용에 실패한 리비전이다. 같은 번호가 다시 오면 검증 없이 실패로 본다(ingest-config.yaml).
	failedRev  uint64
	failedErr  *Failure
	appliedRev uint64
	seeded     bool
}

type report struct {
	Process              string          `json:"process"`
	Instance             string          `json:"instance,omitempty"`
	Result               string          `json:"result"`
	AttemptedRevision    uint64          `json:"attempted_revision"`
	AppliedRevision      uint64          `json:"applied_revision"`
	Source               string          `json:"source"`
	ContentSchemaVersion uint32          `json:"content_schema_version"`
	Reason               *string         `json:"reason"`
	Problems             []Problem       `json:"problems,omitempty"`
	ListenerErrors       []ListenerError `json:"listener_errors,omitempty"`
	ReportedAt           string          `json:"reported_at"`
}

// New는 클라이언트를 만든다.
func New(opt Options) *Client {
	if opt.Logger == nil {
		opt.Logger = slog.Default()
	}
	hc := opt.HTTPClient
	if hc == nil {
		// long-poll 대기 + 여유. 응답이 오지 않는 server에 영원히 붙어 있지 않는다.
		hc = &http.Client{Timeout: opt.Wait + 30*time.Second}
	}
	c := &Client{opt: opt, log: opt.Logger, http: hc}
	c.state.Source = SourceNone
	return c
}

// State는 지금 적용 상태다(ProcessMetrics.config).
func (c *Client) State() *metrics.ConfigApplyState {
	c.mu.Lock()
	defer c.mu.Unlock()
	s := c.state
	return &s
}

// AppliedRevision은 지금 판의 리비전이다.
func (c *Client) AppliedRevision() uint64 {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.appliedRev
}

// Start는 기동 복원이다(§4.7): server 최신 → 로컬 마지막 스냅샷 → 씨앗. 셋 다 안 되면 오류(씨앗까지 틀린 설정).
func (c *Client) Start(ctx context.Context) error {
	if c.opt.ServerURL != "" {
		sctx, cancel := context.WithTimeout(ctx, startupTimeout)
		body, status, _, err := c.fetch(sctx, 0, false, 0)
		cancel()
		switch {
		case err != nil:
			c.setReachable(false)
			c.log.Warn("기동 때 server에서 설정 스냅샷을 받지 못했다. 로컬 스냅샷으로 시작한다", "err", err)
		case status == http.StatusOK:
			c.setReachable(true)
			if c.applyBody(ctx, body, SourceServer, true, true) {
				return nil
			}
		default:
			c.setReachable(status < 500)
			c.log.Warn("기동 때 server가 설정 스냅샷을 주지 않았다. 로컬 스냅샷으로 시작한다", "status", status)
		}
	}
	if body, err := c.readLocal(); err == nil {
		if c.applyBody(ctx, body, SourceLocal, false, true) {
			return nil
		}
		c.log.Warn("로컬 스냅샷을 적용하지 못했다. 씨앗으로 시작한다")
	} else if !errors.Is(err, os.ErrNotExist) {
		c.log.Warn("로컬 스냅샷을 읽지 못했다. 씨앗으로 시작한다", "err", err)
	}
	b, err := c.opt.Base.Seed(c.opt.Seed)
	if err != nil {
		return err
	}
	c.opt.Target.Swap(b)
	lerrs := c.opt.Target.Reconcile(ctx, b.Listeners)
	c.mu.Lock()
	c.seeded = true
	c.appliedRev = b.State.Revision
	c.state.AppliedRevision, c.state.Source = b.State.Revision, SourceSeed
	c.state.AppliedAt = strp(nowRFC3339())
	c.state.ServerReachable = boolp(false)
	c.mu.Unlock()
	c.log.Info("설정 스냅샷이 없어 씨앗으로 시작했다", "listeners", len(b.Listeners), "devices", b.State.Devices.Len())
	c.queueReport(&report{Result: "applied", AttemptedRevision: b.State.Revision, AppliedRevision: b.State.Revision,
		Source: SourceSeed, ListenerErrors: lerrs})
	return nil
}

// Run은 long-poll로 설정을 따라간다. ctx가 끝나면 돌아온다(app이 Stop에서 끝낸다). server 주소가 없으면 바로 돌아온다.
func (c *Client) Run(ctx context.Context) {
	if c.opt.ServerURL == "" {
		return
	}
	backoff := backoffMin
	for ctx.Err() == nil {
		c.flushReport(ctx)
		since := c.AppliedRevision()
		asked := time.Now()
		body, status, reset, err := c.fetch(ctx, since, true, c.opt.Wait)
		if ctx.Err() != nil {
			return
		}
		if err != nil || status >= 500 || (status != http.StatusOK && status != http.StatusNotModified) {
			c.setReachable(err == nil && status < 500)
			if err != nil {
				c.log.Warn("설정 스냅샷을 묻지 못했다. 지금 판으로 계속 받는다", "err", err, "retry_in", backoff.String())
			} else {
				c.log.Warn("설정 스냅샷 요청이 실패했다. 지금 판으로 계속 받는다", "status", status, "retry_in", backoff.String())
			}
			if !sleep(ctx, backoff) {
				return
			}
			backoff = min(backoff*2, backoffMax)
			continue
		}
		c.setReachable(true)
		if status == http.StatusNotModified {
			backoff = backoffMin
			if d := minPollInterval - time.Since(asked); d > 0 && !sleep(ctx, d) {
				return
			}
			continue
		}
		prevFailed := c.lastFailed()
		if !c.applyBody(ctx, body, SourceServer, reset, false) {
			// 고쳐진 다음 리비전이 올 때까지 같은 판이 바로 다시 온다(server 리비전 > since). 바쁜 고리를 막으려고 쉰다.
			// 새로 실패한 판이면 처음 간격부터 — 고친 판을 늦게 받지 않게.
			if c.lastFailed() != prevFailed {
				backoff = backoffMin
			}
			if !sleep(ctx, backoff) {
				return
			}
			backoff = min(backoff*2, backoffMax)
			continue
		}
		backoff = backoffMin
	}
}

// applyBody는 받은 본문 하나를 검증·컴파일·적용한다. 성공이면 true. 결과는 보고 큐에 넣는다.
// startup이면 같은 리비전도 받는다(아직 아무것도 적용하지 않았다).
func (c *Client) applyBody(ctx context.Context, body []byte, source string, reset, startup bool) bool {
	snap, f := Decode(body, c.opt.MaxBytes)
	var rev uint64
	if snap != nil {
		rev = snap.Revision
	}
	c.mu.Lock()
	cur, failedRev, failedErr := c.appliedRev, c.failedRev, c.failedErr
	c.mu.Unlock()
	if f == nil && !startup && !reset && rev <= cur {
		// 늦게 온 옛 판이다(§4.5 "증가만"). 버린다.
		c.log.Info("지금보다 작거나 같은 리비전을 버렸다", "applied", cur, "received", rev)
		return true
	}
	if rev != 0 && rev == failedRev && failedErr != nil {
		// 이미 실패한 판이 다시 왔다. 검증하지 않고 같은 실패로 본다(ingest-config.yaml "흐름").
		c.recordFailure(rev, failedErr, false)
		return false
	}
	var built *Built
	if f == nil {
		built, f = c.opt.Base.Build(snap, c.opt.Instance)
	}
	if f != nil {
		c.log.Error("설정 스냅샷을 적용하지 못해 앞 판을 유지한다", "revision", rev, "source", source, "reason", f.Reason, "detail", f.Error())
		c.recordFailure(rev, f, true)
		return false
	}
	if built.ContentMismatch {
		c.log.Warn("server가 아는 콘텐츠 판과 이 빌드의 판이 다르다. 그대로 적용한다",
			"server", snap.ContentSchemaVersion, "ingest", c.opt.Base.Tables.SchemaVersion)
	}
	start := time.Now()
	c.opt.Target.Swap(built)
	lerrs := c.opt.Target.Reconcile(ctx, built.Listeners)
	if source == SourceServer {
		if err := c.writeLocal(body); err != nil {
			// 적용은 했다. 다음 기동 때 server에 닿지 못하면 더 옛 스냅샷으로 시작할 수 있다는 뜻이라 크게 남긴다.
			c.log.Error("로컬 스냅샷을 쓰지 못했다", "err", err)
		}
	}
	c.mu.Lock()
	wasSeeded := c.seeded
	c.seeded = false
	c.appliedRev = rev
	c.failedRev, c.failedErr = 0, nil
	c.state.AppliedRevision, c.state.Source = rev, source
	c.state.AppliedAt = strp(nowRFC3339())
	c.state.LastAttemptedRevision = u64p(rev)
	c.state.LastResult, c.state.LastError = strp("applied"), nil
	c.mu.Unlock()
	if wasSeeded && (len(c.opt.Seed.Listeners) > 0 || len(c.opt.Seed.Devices) > 0) {
		c.log.Warn("설정 스냅샷을 적용했다. 설정 파일의 씨앗(listeners·devices)은 이제 무시한다(IC-D10)")
	}
	c.log.Info("설정 스냅샷을 적용했다", "revision", rev, "source", source, "devices", built.State.Devices.Len(),
		"listeners", len(built.Listeners), "log_types", len(snap.LogTypes), "took", time.Since(start).String())
	c.queueReport(&report{Result: "applied", AttemptedRevision: rev, AppliedRevision: rev, Source: source, ListenerErrors: lerrs})
	return true
}

func (c *Client) recordFailure(rev uint64, f *Failure, fresh bool) {
	c.mu.Lock()
	c.failedRev, c.failedErr = rev, f
	c.state.LastAttemptedRevision = u64p(rev)
	c.state.LastResult = strp("failed")
	c.state.LastError = strp(clipN(f.Error(), 512))
	applied, source := c.appliedRev, c.state.Source
	c.mu.Unlock()
	if !fresh {
		return // 같은 실패를 거듭 보고하지 않는다(멱등 — 마지막 보고가 그대로다)
	}
	reason := f.Reason
	c.queueReport(&report{Result: "failed", AttemptedRevision: rev, AppliedRevision: applied, Source: source,
		Reason: &reason, Problems: f.Problems})
}

func (c *Client) lastFailed() uint64 {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.failedRev
}

func (c *Client) setReachable(ok bool) {
	c.mu.Lock()
	c.state.ServerReachable = boolp(ok)
	c.mu.Unlock()
}

func (c *Client) queueReport(r *report) {
	r.Process, r.Instance = c.opt.Process, c.opt.Instance
	r.ContentSchemaVersion = c.opt.Base.Tables.SchemaVersion
	r.ReportedAt = nowRFC3339()
	if r.Source == "" {
		r.Source = SourceNone
	}
	c.mu.Lock()
	c.pending = r
	c.mu.Unlock()
	if c.opt.ServerURL != "" {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		c.flushReport(ctx)
		cancel()
	}
}

// flushReport는 남은 보고를 보낸다. 실패하면 남겨 두고 다음에 다시 보낸다.
func (c *Client) flushReport(ctx context.Context) {
	c.mu.Lock()
	r := c.pending
	c.mu.Unlock()
	if r == nil || c.opt.ServerURL == "" {
		return
	}
	body, err := json.Marshal(r)
	if err != nil {
		return
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.opt.ServerURL+AppliedPath, bytes.NewReader(body))
	if err != nil {
		return
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("X-Request-Id", newRequestID())
	c.opt.Token.OrDevelopment().Set(req.Header)
	resp, err := c.http.Do(req)
	if err != nil {
		c.log.Debug("적용 보고를 보내지 못했다. 다음에 다시 보낸다", "err", err)
		return
	}
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 64<<10)) //nolint:errcheck // 본문은 쓰지 않는다
	_ = resp.Body.Close()                                         //nolint:errcheck // 읽기 전용
	if resp.StatusCode >= 500 {
		return
	}
	if resp.StatusCode >= 400 {
		c.log.Warn("server가 적용 보고를 거절했다", "status", resp.StatusCode)
	}
	c.mu.Lock()
	if c.pending == r {
		c.pending = nil
	}
	c.mu.Unlock()
}

// fetch는 스냅샷을 묻는다. withSince가 false면 since를 빼고 최신을 바로 받는다(기동 복원). 본문은 MaxBytes+1까지만 읽는다.
func (c *Client) fetch(ctx context.Context, since uint64, withSince bool, wait time.Duration) (body []byte, status int, reset bool, err error) {
	q := url.Values{}
	if withSince {
		q.Set("since", strconv.FormatUint(since, 10))
	}
	q.Set("wait", strconv.Itoa(int(wait/time.Second)))
	if c.opt.Process != "" {
		q.Set("process", c.opt.Process)
	}
	if c.opt.Instance != "" {
		q.Set("instance", c.opt.Instance)
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.opt.ServerURL+SnapshotPath+"?"+q.Encode(), nil)
	if err != nil {
		return nil, 0, false, err
	}
	req.Header.Set("X-Request-Id", newRequestID())
	c.opt.Token.OrDevelopment().Set(req.Header)
	resp, err := c.http.Do(req)
	if err != nil {
		return nil, 0, false, err
	}
	defer func() { _ = resp.Body.Close() }() //nolint:errcheck // 읽기 전용
	if resp.StatusCode != http.StatusOK {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 64<<10)) //nolint:errcheck // 연결 재사용용
		return nil, resp.StatusCode, false, nil
	}
	body, err = io.ReadAll(io.LimitReader(resp.Body, c.opt.MaxBytes+1))
	if err != nil {
		return nil, 0, false, fmt.Errorf("스냅샷 본문 읽기: %w", err)
	}
	return body, http.StatusOK, resp.Header.Get("X-Config-Revision-Reset") == "true", nil
}

func (c *Client) localPath() string { return filepath.Join(c.opt.Dir, localFile) }

func (c *Client) readLocal() ([]byte, error) {
	f, err := os.Open(c.localPath())
	if err != nil {
		return nil, err
	}
	body, rerr := io.ReadAll(io.LimitReader(f, c.opt.MaxBytes+1))
	return body, errors.Join(rerr, f.Close())
}

// writeLocal은 받은 본문을 그대로 쓴다(임시 파일 → fsync → 이름 바꾸기). 중간에 죽어도 앞 파일이 남는다.
// 무결성은 기동 때 digest를 다시 계산해 본다(Decode).
func (c *Client) writeLocal(body []byte) error {
	if err := os.MkdirAll(c.opt.Dir, 0o700); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(c.opt.Dir, localFile+".*.tmp")
	if err != nil {
		return err
	}
	name := tmp.Name()
	_, werr := tmp.Write(body)
	serr := tmp.Sync()
	cerr := tmp.Close()
	if err := errors.Join(werr, serr, cerr, os.Chmod(name, 0o600)); err != nil {
		_ = os.Remove(name) //nolint:errcheck // 정리. 실패해도 다음 쓰기가 새 이름을 쓴다
		return err
	}
	if err := os.Rename(name, c.localPath()); err != nil {
		_ = os.Remove(name) //nolint:errcheck // 위와 같다
		return err
	}
	return nil
}

func sleep(ctx context.Context, d time.Duration) bool {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-t.C:
		return true
	}
}

func nowRFC3339() string    { return time.Now().UTC().Format(time.RFC3339Nano) }
func strp(s string) *string { return &s }
func u64p(v uint64) *uint64 { return &v }
func boolp(v bool) *bool    { return &v }

func newRequestID() string {
	var b [16]byte
	if _, err := rand.Read(b[:]); err != nil {
		return strconv.FormatInt(time.Now().UnixNano(), 36)
	}
	return hex.EncodeToString(b[:])
}
