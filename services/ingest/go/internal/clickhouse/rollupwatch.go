package clickhouse

// 롤업(MV) 오류 감시 (작업 H39 PA-4, ops-metrics.yaml IoMetrics.store_rollup_errors_total).
//
// writer는 materialized_views_ignore_errors=1로 INSERT한다 — MV 오류가 원본 저장을 멈추지 않게(writer.go insert). 그 대신 오류가
// 난 MV의 그 블록은 롤업에 빠진다. INSERT 응답은 이를 알려 주지 않으므로 ClickHouse가 MV 실행마다 남기는 system.query_views_log에서
// 이 DB의 오류 행을 센다. 늘면 판정 store.rollup_error(server 상태 평가기)가 알람을 내고, 운영자는 롤업 재계산으로 고친다.
//
// 그 표는 서버 설정 log_query_views(기본 1)가 켜져 있어야 채워진다. 읽을 수 없으면(권한·설정) 지표를 "모른다"(null)로 둔다 —
// 0으로 내면 오류가 없는 것처럼 보인다.

import (
	"context"
	"fmt"
	"log/slog"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"
)

// RollupWatchInterval은 확인 주기다. ClickHouse는 시스템 로그를 7.5초마다 내려 쓰므로 그보다 잦게 볼 까닭이 없고, 롤업 오류는
// 재계산으로 고치는 일이라 분 단위로 알아도 된다.
const RollupWatchInterval = time.Minute

// RollupWatch는 이 DB의 MV 오류를 센다. Run은 고루틴 하나에서 돈다. Total·LastView는 여러 고루틴이 불러도 된다.
type RollupWatch struct {
	w   *Writer
	log *slog.Logger

	mu       sync.Mutex
	since    time.Time // 이 시각보다 뒤의 오류만 센다(마지막으로 센 오류 시각)
	total    uint64
	known    bool
	lastView string
}

// NewRollupWatch는 start(보통 기동 시각) 뒤의 오류를 세는 감시를 만든다. 기동 전 오류는 세지 않는다 — 지표는 "이 프로세스 기동
// 뒤 누적"이다(ops-metrics.yaml).
func NewRollupWatch(w *Writer, start time.Time, log *slog.Logger) *RollupWatch {
	if log == nil {
		log = slog.Default()
	}
	return &RollupWatch{w: w, log: log, since: start.UTC()}
}

// Run은 ctx가 끝날 때까지 RollupWatchInterval마다 Check를 부른다. 확인 실패는 로그에 남기고 다음 주기에 다시 본다.
func (r *RollupWatch) Run(ctx context.Context) {
	t := time.NewTicker(RollupWatchInterval)
	defer t.Stop()
	for {
		if err := r.Check(ctx); err != nil && ctx.Err() == nil {
			r.log.Warn("롤업(MV) 오류 수를 확인하지 못했다. 지표 store_rollup_errors_total을 모른다로 둔다", "err", err)
		}
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
	}
}

// Check는 한 번 센다. 새 오류가 있으면 누적에 더하고 경고 로그를 남긴다. 읽지 못하면 오류를 돌려주고 지표를 "모른다"로 바꾼다
// (다음 확인이 성공하면 누적은 그대로 이어진다).
func (r *RollupWatch) Check(ctx context.Context) error {
	r.mu.Lock()
	since := r.since
	r.mu.Unlock()
	q := url.Values{}
	// event_date 조건은 파티션(날짜)을 좁힌다 — 표가 서버 전체의 MV 실행 기록이라 크다.
	q.Set("query", "SELECT count(), argMax(view_name, event_time_microseconds), "+
		"toUnixTimestamp64Micro(max(event_time_microseconds)) FROM system.query_views_log "+
		"WHERE event_date >= toDate({since:DateTime64(6, 'UTC')}) AND event_time_microseconds > {since:DateTime64(6, 'UTC')} "+
		"AND startsWith(view_name, {prefix:String}) AND status IN ('ExceptionBeforeStart', 'ExceptionWhileProcessing') FORMAT TSV")
	q.Set("param_since", since.Format("2006-01-02 15:04:05.000000"))
	q.Set("param_prefix", r.w.cfg.Database+".")
	out, err := r.w.do(ctx, q, nil)
	if err != nil {
		r.setUnknown()
		return fmt.Errorf("system.query_views_log 읽기: %w", err)
	}
	n, view, last, err := parseRollupErrors(string(out))
	if err != nil {
		r.setUnknown()
		return err
	}
	r.mu.Lock()
	r.known = true
	if n > 0 {
		r.total += n
		r.lastView = strings.TrimPrefix(view, r.w.cfg.Database+".")
		r.since = last
	}
	total, lastView := r.total, r.lastView
	r.mu.Unlock()
	if n > 0 {
		r.log.Warn("롤업(MV)이 오류를 내 일부 블록이 롤업에 빠졌다. 원본은 저장됐다 — 그 무렵 기간을 clips-ctl rollup recompute로 다시 만든다",
			"new_errors", n, "errors_total", total, "last_view", lastView, "last_error_at", last.Format(time.RFC3339))
	}
	return nil
}

func (r *RollupWatch) setUnknown() {
	r.mu.Lock()
	r.known = false
	r.mu.Unlock()
}

// Total은 기동 뒤 센 MV 오류 수다. 아직 확인하지 못했거나 마지막 확인이 실패했으면 ok = false.
func (r *RollupWatch) Total() (total uint64, ok bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.total, r.known
}

// LastView는 마지막으로 오류를 낸 MV 이름(DB 접두어 없이)이다. 없으면 "".
func (r *RollupWatch) LastView() string {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.lastView
}

// parseRollupErrors는 "건수\tMV 이름\t마지막 시각(µs)" 한 줄을 읽는다. 건수 0이면 이름·시각은 뜻이 없다.
func parseRollupErrors(out string) (n uint64, view string, last time.Time, err error) {
	parts := strings.Split(strings.TrimRight(out, "\n"), "\t")
	if len(parts) != 3 {
		return 0, "", time.Time{}, fmt.Errorf("롤업 오류 응답 모양이 다르다: 칸 %d개", len(parts))
	}
	if n, err = strconv.ParseUint(parts[0], 10, 64); err != nil {
		return 0, "", time.Time{}, fmt.Errorf("롤업 오류 건수: %w", err)
	}
	if n == 0 {
		return 0, "", time.Time{}, nil
	}
	us, err := strconv.ParseInt(parts[2], 10, 64)
	if err != nil {
		return 0, "", time.Time{}, fmt.Errorf("롤업 오류 시각: %w", err)
	}
	return n, parts[1], time.UnixMicro(us).UTC(), nil
}
