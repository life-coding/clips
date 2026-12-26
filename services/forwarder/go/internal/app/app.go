// Package app은 forwarder 프로세스다: 설정 스냅샷을 따라가며 규칙별 러너를 띄우고 멈추고(forwarding.md §4.9 "적용"),
// 내부 API(지표·미리 보기·테스트 전송, §4.10·§4.12)를 연다.
package app

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/services/forwarder/go/internal/hold"
	"github.com/life-coding/clips/services/forwarder/go/internal/internaltoken"
	"github.com/life-coding/clips/services/forwarder/go/internal/metrics"
	"github.com/life-coding/clips/services/forwarder/go/internal/msgfmt"
	"github.com/life-coding/clips/services/forwarder/go/internal/rule"
	"github.com/life-coding/clips/services/forwarder/go/internal/scope"
	"github.com/life-coding/clips/services/forwarder/go/internal/snapshot"
)

// streams는 전송 규칙이 읽을 수 있는 스트림이다(forwarding.yaml stream, streams.md §1).
var streams = []string{"received", "event"}

// Options는 앱 설정이다.
type Options struct {
	// JournalConfig는 스트림의 Journal 설정을 준다.
	JournalConfig func(stream string) (journal.Config, error)
	Logger        *slog.Logger
	// Hold는 보류 한도 사용률 원천이다. nil이면 New가 Journal 디스크 상태로 재는 hold.Source를 쓴다.
	Hold rule.HoldSource
	// Token은 내부 API(미리 보기·테스트)가 요구할 공유 토큰이다(FX10). 비면 개발 기본값이다.
	Token internaltoken.Token
}

// App은 규칙 러너들을 들고 있다.
//
// 동시성: Apply는 스냅샷 클라이언트 고루틴 하나에서만 불린다. 지표 수집·HTTP 처리기는 mu로 규칙 표를 읽는다.
type App struct {
	opt       Options
	log       *slog.Logger
	ctx       context.Context
	startedAt time.Time

	mu      sync.Mutex
	entries map[int64]*entry
	tables  *msgfmt.Tables
	names   *scope.Names
	rev     uint64
	hasRev  bool

	testBusy atomic.Bool
	metrics  atomic.Pointer[[]byte]
}

// entry는 규칙 하나의 적용 상태다.
type entry struct {
	runner   *rule.Runner
	applyErr *string
	stream   string // offset 파일이 있는 스트림(지울 때 쓴다)
	enabled  bool
}

// New는 앱을 만든다. ctx는 러너들의 수명이다(끝나면 모두 멈춘다).
func New(ctx context.Context, opt Options) *App {
	if opt.Logger == nil {
		opt.Logger = slog.Default()
	}
	if opt.Hold == nil && opt.JournalConfig != nil {
		opt.Hold = hold.New(opt.JournalConfig)
	}
	return &App{
		opt: opt, log: opt.Logger, ctx: ctx, startedAt: time.Now(), entries: map[int64]*entry{},
		tables: msgfmt.NewTables(nil),
	}
}

// Apply는 snapshot.Target을 구현한다(forwarding.md §4.9 "적용").
//
//   - 새 규칙: 러너 시작(offset 파일이 없으면 latest — FW-D6)
//   - 꺼진 규칙: 러너 멈춤, offset 파일은 지킨다(보류도 한다 — FW-R13)
//   - 바뀐 규칙: 다음 배치 경계에서 교체(위치 유지). 스트림이 바뀌면 그 스트림의 새 소비자로 다시 시작한다
//   - 지운 규칙(스냅샷에 없음): 러너 멈춤 + offset 파일 삭제 → 보류가 바로 풀린다(§4.5)
//   - 검증에 실패한 규칙: 그 규칙만 앞 판 유지(돌던 러너가 있으면 그대로), 이유를 보고한다
func (a *App) Apply(s *snapshot.Snapshot) snapshot.Applied {
	tables := msgfmt.NewTables(s)
	user := make(map[string]uint32, len(s.LogTypeFields))
	for _, f := range s.LogTypeFields {
		user[f.Name] = f.FieldID
	}
	names := scope.NewNames(user)

	a.mu.Lock()
	defer a.mu.Unlock()
	a.tables, a.names, a.rev, a.hasRev = tables, names, s.Revision, true

	results := make([]snapshot.RuleResult, 0, len(s.Rules))
	seen := make(map[int64]bool, len(s.Rules))
	for i := range s.Rules {
		r := s.Rules[i]
		seen[r.RuleID] = true
		results = append(results, a.applyRule(r, tables, names))
	}
	for id, e := range a.entries {
		if seen[id] {
			continue
		}
		if e.runner != nil {
			e.runner.Stop()
		}
		if e.stream != "" {
			a.deleteOffset(e.stream, id)
		}
		delete(a.entries, id)
		a.log.Info("지운 전송 규칙을 멈추고 위치 파일을 지웠다", "rule_id", id)
	}
	return snapshot.Applied{Rules: results, OrphanConsumers: a.orphans(seen)}
}

func (a *App) applyRule(r snapshot.Rule, tables *msgfmt.Tables, names *scope.Names) snapshot.RuleResult {
	res := snapshot.RuleResult{RuleID: r.RuleID, Result: "applied"}
	e := a.entries[r.RuleID]
	if e == nil {
		e = &entry{}
		a.entries[r.RuleID] = e
	}
	c, err := rule.Compile(r, tables, names)
	if err != nil {
		reason := err.Error()
		res.Result, res.Reason = "failed", &reason
		e.applyErr = &reason
		if e.stream == "" {
			// 기동 직후처럼 앞 판이 없어도 지난 실행이 남긴 위치 파일이 그 스트림에 있을 수 있다. 어디인지 적어 둬야 규칙을
			// 지울 때 위치 파일도 지워 보류가 풀린다.
			e.stream = r.Stream
		}
		a.log.Warn("전송 규칙을 적용하지 못해 앞 판을 유지한다", "rule_id", r.RuleID, "reason", reason)
		return res
	}
	e.applyErr = nil
	e.enabled = r.Enabled
	if !r.Enabled {
		if e.runner != nil {
			e.runner.Stop()
			e.runner = nil
		}
		if e.stream != r.Stream {
			// 꺼 둔 채 스트림을 바꿨다: 옛 스트림의 위치는 새 스트림에서 뜻이 없다(켜 있을 때 바꾼 것과 같다). 옛 위치 파일을
			// 남기면 아무도 읽지 않는 소비자가 옛 스트림의 보류를 잡는다.
			if e.stream != "" {
				a.deleteOffset(e.stream, r.RuleID)
			}
			e.stream = r.Stream
		}
		return res
	}
	if e.runner != nil && e.runner.Stream() == r.Stream {
		e.runner.Update(c)
		return res
	}
	if e.runner != nil {
		// 스트림이 바뀌었다: 옛 스트림의 위치는 새 스트림에서 뜻이 없다. 옛 소비자를 지우고 새 스트림에서 latest로 시작한다.
		e.runner.Stop()
		a.deleteOffset(e.stream, r.RuleID)
	}
	e.stream = r.Stream
	e.runner = rule.Start(a.ctx, c, rule.Options{JournalConfig: a.opt.JournalConfig, Logger: a.log, Hold: a.opt.Hold})
	return res
}

// deleteOffset은 규칙 소비자의 offset 파일을 지운다(§4.5 "지운 규칙"). journal.DeleteConsumerOffset은 performance 모드의 사본
// (segment-format.md §9.1)까지 지운다 — 원본만 지우면 전원 장애 뒤 writer가 사본에서 소비자를 되살려 보류가 다시 잡힌다(§9.2).
// 러너를 멈춘 뒤에 부른다(돌고 있는 reader의 다음 확정이 파일을 다시 만든다). 파일이 없으면 오류가 아니다.
func (a *App) deleteOffset(stream string, id int64) {
	cfg, err := a.opt.JournalConfig(stream)
	if err != nil {
		a.log.Error("Journal 설정을 읽지 못해 위치 파일을 지우지 못했다", "rule_id", id, "err", err)
		return
	}
	if err := journal.DeleteConsumerOffset(cfg, snapshot.ConsumerName(id)); err != nil {
		a.log.Error("위치 파일을 지우지 못했다. 보류가 풀리지 않는다(남은 소비자로 보고한다)", "rule_id", id, "err", err)
	}
}

// orphans는 규칙 표에 없는데 offset 파일이 남은 forward-* 소비자다(forwarding.yaml orphan_consumers).
func (a *App) orphans(seen map[int64]bool) []string {
	var out []string
	for _, stream := range streams {
		cfg, err := a.opt.JournalConfig(stream)
		if err != nil {
			continue
		}
		_, lags, err := journal.Stat(cfg)
		if err != nil {
			if !errors.Is(err, os.ErrNotExist) {
				a.log.Debug("남은 소비자를 셀 수 없다", "stream", stream, "err", err)
			}
			continue
		}
		for _, l := range lags {
			idStr, ok := strings.CutPrefix(l.Consumer, "forward-")
			if !ok {
				continue
			}
			id, err := strconv.ParseInt(idStr, 10, 64)
			if err != nil || id < 1 || seen[id] {
				continue
			}
			if len(out) < 256 {
				out = append(out, l.Consumer)
			}
		}
	}
	return out
}

// Stop은 모든 러너를 멈춘다.
func (a *App) Stop() {
	a.mu.Lock()
	defer a.mu.Unlock()
	for _, e := range a.entries {
		if e.runner != nil {
			e.runner.Stop()
			e.runner = nil
		}
	}
}

// Ready는 설정을 하나라도 적용했는지 알려 준다(/ready).
func (a *App) Ready() bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.hasRev
}

// currentTables는 지금 적용한 이름 표다(미리 보기·테스트가 쓴다 — forwarding.yaml ForwardDraftCommand "이름 표는 적용한 스냅샷의 것").
func (a *App) currentTables() (*msgfmt.Tables, *scope.Names) {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.tables, a.names
}

// collect는 지표를 모아 JSON 응답을 만들어 둔다. window는 비율 계산 창이다.
func (a *App) collect(window time.Duration) metrics.Process {
	now := time.Now().UTC()
	started := a.startedAt.UTC().Format(time.RFC3339Nano)
	p := metrics.Process{Process: metrics.ProcessName, CollectedAt: now.Format(time.RFC3339Nano), StartedAt: &started,
		WindowSeconds: window.Seconds()}
	fw := &metrics.Forwarder{Rules: []metrics.RuleView{}}
	a.mu.Lock()
	if a.hasRev {
		rev := a.rev
		fw.AppliedRevision = &rev
	}
	ids := make([]int64, 0, len(a.entries))
	for id := range a.entries {
		ids = append(ids, id)
	}
	slices.Sort(ids)
	for _, id := range ids {
		e := a.entries[id]
		var v metrics.RuleView
		switch {
		case e.runner != nil:
			var lag metrics.ConsumerLag
			v, lag = e.runner.View(window)
			p.Consumers = append(p.Consumers, lag)
		case !e.enabled && e.applyErr == nil:
			v = metrics.RuleView{RuleID: id, State: metrics.StatePaused, Gaps: []metrics.Gap{}}
		default:
			v = metrics.RuleView{RuleID: id, State: metrics.StateError, Gaps: []metrics.Gap{}}
		}
		if e.applyErr != nil {
			// 앞 판으로 돌고 있어도 이 판은 적용하지 못했다 — 화면은 적용 보고의 이유로 보인다. 러너가 없으면 상태가 error다.
			if e.runner == nil {
				v.State = metrics.StateError
			}
		}
		fw.Rules = append(fw.Rules, v)
	}
	a.mu.Unlock()
	if len(fw.Rules) > 64 {
		fw.Rules = fw.Rules[:64] // ForwarderMetrics.rules maxItems
	}
	p.Forwarding = fw
	return p
}

// errNoJournal은 미리 보기가 Journal을 열 수 없다는 뜻이다(503).
var errNoJournal = errors.New("journal을 열 수 없다")

func wrapJournal(err error) error { return fmt.Errorf("%w: %v", errNoJournal, err) }
