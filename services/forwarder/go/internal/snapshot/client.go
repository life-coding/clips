package snapshot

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

	"github.com/life-coding/clips/services/forwarder/go/internal/internaltoken"
)

// 경로 (forwarding.yaml). server의 내부 포트에 붙는다.
const (
	SnapshotPath = "/internal/forwarding/snapshot"
	AppliedPath  = "/internal/forwarding/applied"

	// localFile은 마지막으로 적용한 스냅샷을 받은 그대로 둔 파일이다(§4.9 기동 복원). 클라이언트 키(평문 PEM)가 들어 있어
	// 0600으로 쓴다(forwarding.yaml "보안": forwarder 계정만 읽는다).
	localFile = "forwarding-snapshot.json"

	// 출처 (ForwardingApplyReport.source).
	SourceServer = "server"
	SourceLocal  = "local"
	SourceNone   = "none"

	// startupTimeout은 기동 때 server에 한 번 묻는 상한이다. 닿지 못하면 로컬 스냅샷으로 시작한다.
	startupTimeout = 5 * time.Second
	backoffMin     = time.Second
	backoffMax     = 30 * time.Second
	// minPollInterval은 304 뒤 다음 요청까지의 최소 간격이다. server가 기다리지 않고 304를 바로 돌려주면(wait 0, 계약과 다른
	// server) 쉬지 않고 server 내부 API를 두드리게 되므로 이만큼은 쉰다.
	minPollInterval = time.Second
	// maxReportReason은 보고의 reason 칸 길이 상한이다(forwarding.yaml).
	maxReportReason = 512
)

// RuleResult는 규칙 하나의 적용 결과다(ForwardingApplyReport.rules[]).
type RuleResult struct {
	Reason *string `json:"reason"`
	Result string  `json:"result"`
	RuleID int64   `json:"rule_id"`
}

// Applied는 Target.Apply의 결과다.
type Applied struct {
	Rules           []RuleResult
	OrphanConsumers []string
}

// Target은 적용의 받는 쪽이다(app). Apply는 Client 고루틴 하나에서만 불린다.
type Target interface {
	// Apply는 검증을 마친 스냅샷을 적용한다: 새 규칙 시작(latest), 지운 규칙 멈춤 + offset 파일 삭제, 바뀐 규칙은 배치 경계에서 교체.
	// 규칙 하나가 실패해도 나머지는 적용한다(그 규칙만 앞 판 유지 — §4.9).
	Apply(s *Snapshot) Applied
}

// Options는 클라이언트 설정이다.
type Options struct {
	Target     Target
	Logger     *slog.Logger
	HTTPClient *http.Client
	ServerURL  string              // 비면 server에 묻지 않는다(로컬 스냅샷만)
	Token      internaltoken.Token // server 내부 포트에 보낼 공유 토큰(FX10). 비면 개발 기본값
	Dir        string              // 로컬 스냅샷 디렉터리
	Process    string
	Instance   string
	Wait       time.Duration
	MaxBytes   int64
}

// Client는 전송 설정 스냅샷을 따라간다. Start(기동 복원) 뒤 Run(long-poll)을 고루틴 하나에서 돌린다.
// ingest의 설정 스냅샷 클라이언트(services/ingest/go/internal/confsync)와 같은 흐름이다(IC-D6 재사용, forwarding.md §4.9).
type Client struct {
	opt  Options
	log  *slog.Logger
	http *http.Client

	mu         sync.Mutex
	pending    *report
	appliedRev uint64
	hasApplied bool
	source     string
	failedRev  uint64
	failedErr  *Failure
}

type report struct {
	Reason            *string      `json:"reason"`
	Process           string       `json:"process"`
	Instance          string       `json:"instance,omitempty"`
	Result            string       `json:"result"`
	Source            string       `json:"source"`
	ReportedAt        string       `json:"reported_at"`
	Rules             []RuleResult `json:"rules"`
	OrphanConsumers   []string     `json:"orphan_consumers,omitempty"`
	AttemptedRevision uint64       `json:"attempted_revision"`
	AppliedRevision   uint64       `json:"applied_revision"`
}

// NewClient는 클라이언트를 만든다.
func NewClient(opt Options) *Client {
	if opt.Logger == nil {
		opt.Logger = slog.Default()
	}
	if opt.MaxBytes <= 0 {
		opt.MaxBytes = DefaultMaxBytes
	}
	hc := opt.HTTPClient
	if hc == nil {
		// long-poll 대기 + 여유. 응답이 오지 않는 server에 영원히 붙어 있지 않는다.
		hc = &http.Client{Timeout: opt.Wait + 30*time.Second}
	}
	return &Client{opt: opt, log: opt.Logger, http: hc, source: SourceNone}
}

// AppliedRevision은 지금 판의 리비전이다. 아직 없으면 ok가 false다.
func (c *Client) AppliedRevision() (rev uint64, ok bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.appliedRev, c.hasApplied
}

// Start는 기동 복원이다(forwarding.md §4.9): server 최신 → 로컬 마지막 스냅샷(digest가 맞을 때만) → 둘 다 없으면 **아무것도
// 보내지 않는다**(설정을 모르면 보내지 않는 쪽이 안전하다 — 데이터 외부 유출). 그 경우도 오류가 아니다(server를 계속 기다린다).
func (c *Client) Start(ctx context.Context) {
	if c.opt.ServerURL != "" {
		sctx, cancel := context.WithTimeout(ctx, startupTimeout)
		body, status, _, err := c.fetch(sctx, 0, false, 0)
		cancel()
		switch {
		case err != nil:
			c.log.Warn("기동 때 server에서 전송 설정을 받지 못했다. 로컬 스냅샷으로 시작한다", "err", err)
		case status == http.StatusOK:
			if c.applyBody(body, SourceServer, true) {
				return
			}
		default:
			c.log.Warn("기동 때 server가 전송 설정을 주지 않았다. 로컬 스냅샷으로 시작한다", "status", status)
		}
	}
	body, err := c.readLocal()
	switch {
	case err == nil:
		if c.applyBody(body, SourceLocal, true) {
			return
		}
		c.log.Warn("로컬 스냅샷을 적용하지 못했다. 설정을 받을 때까지 아무것도 보내지 않는다")
	case errors.Is(err, os.ErrNotExist):
		c.log.Info("전송 설정이 아직 없다. server에서 받을 때까지 아무것도 보내지 않는다")
	default:
		c.log.Warn("로컬 스냅샷을 읽지 못했다. 설정을 받을 때까지 아무것도 보내지 않는다", "err", err)
	}
	// 적용한 판이 없다(source none). 실패 이유 분류에 맞는 값이 없어 reason은 null로 둔다.
	c.queueReport(&report{Result: "failed", Source: SourceNone, Rules: []RuleResult{}})
}

// Run은 long-poll로 설정을 따라간다. ctx가 끝나면 돌아온다. server 주소가 없으면 바로 돌아온다.
func (c *Client) Run(ctx context.Context) {
	if c.opt.ServerURL == "" {
		return
	}
	backoff := backoffMin
	for ctx.Err() == nil {
		c.flushReport(ctx)
		since, has := c.AppliedRevision()
		asked := time.Now()
		body, status, reset, err := c.fetch(ctx, since, has, c.opt.Wait)
		if ctx.Err() != nil {
			return
		}
		if err != nil || (status != http.StatusOK && status != http.StatusNotModified) {
			if err != nil {
				c.log.Warn("전송 설정을 묻지 못했다. 지금 판으로 계속 보낸다", "err", err, "retry_in", backoff.String())
			} else {
				c.log.Warn("전송 설정 요청이 실패했다. 지금 판으로 계속 보낸다", "status", status, "retry_in", backoff.String())
			}
			if !sleep(ctx, backoff) {
				return
			}
			backoff = min(backoff*2, backoffMax)
			continue
		}
		if status == http.StatusNotModified {
			backoff = backoffMin
			if d := minPollInterval - time.Since(asked); d > 0 && !sleep(ctx, d) {
				return
			}
			continue
		}
		if !c.applyBody(body, SourceServer, reset) {
			// 고쳐진 다음 리비전이 올 때까지 같은 판이 바로 다시 온다(리비전 > since). 바쁜 고리를 막으려고 쉰다.
			if !sleep(ctx, backoff) {
				return
			}
			backoff = min(backoff*2, backoffMax)
			continue
		}
		backoff = backoffMin
	}
}

// applyBody는 본문 하나를 검증·적용한다. 성공이면 true. force면 같은 리비전도 받는다(기동·리비전 재설정).
func (c *Client) applyBody(body []byte, source string, force bool) bool {
	snap, f := Decode(body, c.opt.MaxBytes)
	var rev uint64
	if snap != nil {
		rev = snap.Revision
	}
	c.mu.Lock()
	cur, has, failedRev, failedErr := c.appliedRev, c.hasApplied, c.failedRev, c.failedErr
	c.mu.Unlock()
	if f == nil && has && !force && rev <= cur {
		c.log.Info("지금보다 작거나 같은 리비전을 버렸다", "applied", cur, "received", rev)
		return true
	}
	if f == nil && rev != 0 && rev == failedRev && failedErr != nil {
		return false // 이미 실패한 판이다. 같은 실패를 거듭 보고하지 않는다
	}
	if f != nil {
		c.log.Error("전송 설정 스냅샷을 적용하지 못해 앞 판을 유지한다", "revision", rev, "source", source, "reason", f.Reason)
		c.mu.Lock()
		c.failedRev, c.failedErr = rev, f
		applied, src := c.appliedRev, c.source
		c.mu.Unlock()
		reason := f.Reason
		c.queueReport(&report{Result: "failed", AttemptedRevision: rev, AppliedRevision: applied, Source: src, Reason: &reason,
			Rules: []RuleResult{}})
		return false
	}
	res := c.opt.Target.Apply(snap)
	if source == SourceServer {
		if err := c.writeLocal(body); err != nil {
			// 적용은 했다. 다음 기동 때 server에 닿지 못하면 더 옛 스냅샷으로 시작할 수 있다는 뜻이라 크게 남긴다.
			c.log.Error("로컬 스냅샷을 쓰지 못했다", "err", err)
		}
	}
	c.mu.Lock()
	c.appliedRev, c.hasApplied, c.source = rev, true, source
	c.failedRev, c.failedErr = 0, nil
	c.mu.Unlock()
	c.log.Info("전송 설정을 적용했다", "revision", rev, "source", source, "rules", len(snap.Rules))
	if res.Rules == nil {
		res.Rules = []RuleResult{}
	}
	c.queueReport(&report{Result: "applied", AttemptedRevision: rev, AppliedRevision: rev, Source: source, Rules: res.Rules,
		OrphanConsumers: res.OrphanConsumers})
	return true
}

func (c *Client) queueReport(r *report) {
	r.Process, r.Instance = c.opt.Process, c.opt.Instance
	r.ReportedAt = time.Now().UTC().Format(time.RFC3339Nano)
	for i := range r.Rules {
		if p := r.Rules[i].Reason; p != nil && len(*p) > maxReportReason {
			s := clipUTF8(*p, maxReportReason)
			r.Rules[i].Reason = &s
		}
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

// flushReport는 남은 보고를 보낸다. 실패하면 남겨 두고 다음 long-poll 때 다시 보낸다(멱등).
func (c *Client) flushReport(ctx context.Context) {
	c.mu.Lock()
	r := c.pending
	c.mu.Unlock()
	if r == nil || c.opt.ServerURL == "" {
		return
	}
	body, err := json.Marshal(r)
	if err != nil {
		c.log.Error("적용 보고를 만들지 못했다", "err", err)
		return
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.opt.ServerURL+AppliedPath, bytes.NewReader(body))
	if err != nil {
		c.log.Error("적용 보고 요청을 만들지 못했다", "err", err)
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
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 64<<10)) //nolint:errcheck // 본문은 쓰지 않는다(연결 재사용용)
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

// fetch는 스냅샷을 묻는다. withSince가 false면 since를 빼고 최신을 바로 받는다. 본문은 MaxBytes+1까지만 읽는다(넘으면 Decode가 거절).
func (c *Client) fetch(ctx context.Context, since uint64, withSince bool, wait time.Duration) (body []byte, status int, reset bool, err error) {
	q := url.Values{}
	if withSince {
		q.Set("since", strconv.FormatUint(since, 10))
	}
	q.Set("wait", strconv.Itoa(int(wait/time.Second)))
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

func clipUTF8(s string, n int) string {
	if len(s) <= n {
		return s
	}
	for n > 0 && s[n]&0xC0 == 0x80 {
		n--
	}
	return s[:n]
}

func newRequestID() string {
	var b [16]byte
	if _, err := rand.Read(b[:]); err != nil {
		return strconv.FormatInt(time.Now().UnixNano(), 36)
	}
	return hex.EncodeToString(b[:])
}
