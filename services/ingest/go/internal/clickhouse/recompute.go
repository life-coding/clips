package clickhouse

// 롤업 재계산 (작업 H39 할 일 2, mvp-gap/a-datapath.md PA-4 "원본에서 다시 계산 가능").
//
// 롤업 테이블(rollup_*)은 원본 INSERT 때 MV가 채운다. MV가 오류를 내 블록이 빠졌거나(RollupWatch) 롤업이 틀어졌으면, 기간을 정해
// 원본(log_*)에서 다시 만든다: 날마다, 롤업 테이블마다 ① 그 날 구간의 롤업 행을 지운다(lightweight DELETE) ② 그 롤업을 채우는
// MV의 SELECT를 원본의 그 구간에 다시 돌려 넣는다. 같은 날을 두 번 돌려도 결과가 같다(멱등) — 지우고 다시 넣기 때문이다.
//
// MV 정의는 create.sql에서 읽는다(생성기 산출물, schema/ddl/clickhouse/README.md) — 롤업마다 SQL을 따로 적지 않아 MV와 재계산이
// 어긋나지 않는다. 지킴:
//   - 범위 상한 MaxRecomputeDays. 원본이 없는 날(보관 기간 TTL·디스크 상한이 지운 날)은 거절한다 — 지우고 넣으면 롤업이 줄어든다.
//   - 아직 끝나지 않은 구간(지금 − recomputeSettle 이후가 걸친 버킷)은 건너뛴다. 지금 들어오는 MV 행과 겹쳐 두 번 세지 않게.
//   - 다시 넣는 INSERT는 insert_deduplicate=0이다. 롤업 테이블의 중복 거르기 창(non_replicated_deduplication_window)이 같은 블록의
//     두 번째 재계산을 "이미 넣은 블록"으로 버리면 지운 뒤 아무것도 안 들어간다.
// 남는 틈: 지우기와 다시 넣기 사이(초 단위)에 그 날로 늦게 도착한 로그는 두 번 셀 수 있다. 저장 지연이 작을 때 돌린다(운영 안내).

import (
	"context"
	"errors"
	"fmt"
	"net/url"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"
)

// MaxRecomputeDays는 한 번에 다시 만들 수 있는 날 수다. 롤업 1m 보관(30일)과 원본 최단 보관(metrics 30일)에 맞춘다 — 그보다
// 긴 기간은 원본이 남아 있지 않다(storage.properties retention_days).
const MaxRecomputeDays = 31

// recomputeSettle은 "끝난 구간"으로 볼 여유다. 저장 소비자는 보통 초 단위로 따라잡는다(store_lag 알람 60초) — 그보다 넉넉히.
const recomputeSettle = 5 * time.Minute

// RollupView는 롤업 테이블 하나를 채우는 MV 하나다.
type RollupView struct {
	Name   string // mv_<롤업>_<간격>_<원천>
	Target string // rollup_<롤업>_<간격>
	Source string // log_<카테고리>
	Select string // AS 뒤의 SELECT(… FROM 원천 GROUP BY …)
}

// RollupPlan은 create.sql에서 읽은 롤업 재계산 재료다.
type RollupPlan struct {
	Views     []RollupView
	Retention map[string]int // 원본 테이블 → 보관 일수(TTL)
}

var (
	mvHeader  = regexp.MustCompile("^CREATE MATERIALIZED VIEW IF NOT EXISTS `([a-z0-9_]+)` TO `(rollup_[a-z0-9_]+)` AS\\s+(SELECT[\\s\\S]+)$")
	mvSource  = regexp.MustCompile("\\nFROM `(log_[a-z0-9_]+)`\\n")
	tableHead = regexp.MustCompile("^CREATE TABLE IF NOT EXISTS `(log_[a-z0-9_]+)`")
	tableTTL  = regexp.MustCompile("\\nTTL toDateTime\\(`event_time`\\) \\+ INTERVAL ([0-9]+) DAY")
)

// ParseRollupPlan은 create.sql에서 rollup_* 를 채우는 MV와 원본 테이블의 보관 일수를 읽는다. 문 나누기는 EnsureSchema와 같다.
//
// 오류: 롤업 MV가 하나도 없거나, MV의 원천에 보관 일수가 없거나, MV에 WHERE가 있으면(구간 조건을 붙이는 자리가 모호하다) 오류다.
func ParseRollupPlan(ddl string) (RollupPlan, error) {
	plan := RollupPlan{Retention: map[string]int{}}
	for _, stmt := range splitStatements(ddl) {
		stmt = strings.TrimSpace(stmt)
		if m := tableHead.FindStringSubmatch(stmt); m != nil {
			if ttl := tableTTL.FindStringSubmatch(stmt); ttl != nil {
				days, err := strconv.Atoi(ttl[1])
				if err != nil {
					return RollupPlan{}, fmt.Errorf("%s 보관 일수: %w", m[1], err)
				}
				plan.Retention[m[1]] = days
			}
			continue
		}
		m := mvHeader.FindStringSubmatch(stmt)
		if m == nil {
			continue
		}
		src := mvSource.FindStringSubmatch(m[3])
		if src == nil {
			return RollupPlan{}, fmt.Errorf("%s: 원천(FROM `log_…`)을 찾지 못했다", m[1])
		}
		if strings.Contains(m[3], "\nWHERE ") {
			return RollupPlan{}, fmt.Errorf("%s: WHERE가 있는 롤업 MV는 재계산이 다루지 않는다", m[1])
		}
		if !strings.Contains(m[3], "\nGROUP BY ") {
			return RollupPlan{}, fmt.Errorf("%s: GROUP BY가 없다", m[1])
		}
		plan.Views = append(plan.Views, RollupView{Name: m[1], Target: m[2], Source: src[1], Select: m[3]})
	}
	if len(plan.Views) == 0 {
		return RollupPlan{}, errors.New("create.sql에 롤업 MV(TO `rollup_…`)가 없다")
	}
	for _, v := range plan.Views {
		if _, ok := plan.Retention[v.Source]; !ok {
			return RollupPlan{}, fmt.Errorf("%s의 원천 %s에 보관 기간(TTL)이 없다", v.Name, v.Source)
		}
	}
	return plan, nil
}

// splitStatements는 EnsureSchema와 같은 규칙으로 문을 나눈다('--' 줄을 버리고 ";\n"으로 가른다).
func splitStatements(ddl string) []string {
	var kept []string
	for _, line := range strings.Split(strings.ReplaceAll(ddl, "\r\n", "\n"), "\n") {
		if !strings.HasPrefix(strings.TrimSpace(line), "--") {
			kept = append(kept, line)
		}
	}
	return strings.Split(strings.Join(kept, "\n"), ";\n")
}

// Targets는 롤업 테이블 이름을 정렬해 돌려준다.
func (p RollupPlan) Targets() []string {
	var out []string
	for _, v := range p.Views {
		if !slices.Contains(out, v.Target) {
			out = append(out, v.Target)
		}
	}
	slices.Sort(out)
	return out
}

// interval은 롤업 테이블 이름 끝(_1m·_1h·_1d)의 버킷 길이다(storage.properties rollup.intervals).
func interval(target string) (time.Duration, error) {
	switch {
	case strings.HasSuffix(target, "_1m"):
		return time.Minute, nil
	case strings.HasSuffix(target, "_1h"):
		return time.Hour, nil
	case strings.HasSuffix(target, "_1d"):
		return 24 * time.Hour, nil
	}
	return 0, fmt.Errorf("%s: 간격(_1m·_1h·_1d)을 알 수 없다", target)
}

// RecomputeRequest는 재계산 한 번이다. From·To는 UTC 날짜 경계여야 한다([From, To)).
type RecomputeRequest struct {
	From, To time.Time
	// Targets가 비면 모든 롤업 테이블이다.
	Targets []string
	// Now는 지금 시각이다(시험이 바꿔 끼운다). 0이면 time.Now().
	Now time.Time
	// Progress는 날·테이블 하나를 끝낼 때마다 불린다. nil이면 부르지 않는다.
	Progress func(RecomputeStep)
}

// RecomputeStep은 진행 표시 한 줄이다.
type RecomputeStep struct {
	Target   string
	Day      time.Time
	Done     int // 끝낸 (날, 테이블) 수
	Total    int
	Rows     uint64 // 다시 넣은 롤업 행
	Skipped  bool   // 끝나지 않은 구간이라 건너뜀
	Duration time.Duration
}

// Recompute는 기간의 롤업을 원본에서 다시 만든다. 결과로 단계 목록을 돌려준다.
//
// 오류: 범위가 날 경계가 아니거나, 비었거나, MaxRecomputeDays를 넘거나, 원본이 남아 있지 않은 날을 포함하면 아무것도 하지 않고
// 오류다. 중간에 실패하면 그때까지 끝낸 날은 다시 만든 상태이고, 실패한 날의 그 테이블은 지워진 채일 수 있다 — 같은 명령을 다시
// 돌리면 된다(멱등).
func (w *Writer) Recompute(ctx context.Context, plan RollupPlan, req RecomputeRequest) ([]RecomputeStep, error) {
	now := req.Now
	if now.IsZero() {
		now = time.Now()
	}
	from, to := req.From.UTC(), req.To.UTC()
	if !from.Equal(from.Truncate(24*time.Hour)) || !to.Equal(to.Truncate(24*time.Hour)) {
		return nil, errors.New("기간은 UTC 날짜 경계여야 한다(예: 2026-12-20)")
	}
	if !from.Before(to) {
		return nil, errors.New("기간이 비었다(시작 < 끝)")
	}
	days := int(to.Sub(from) / (24 * time.Hour))
	if days > MaxRecomputeDays {
		return nil, fmt.Errorf("한 번에 %d일까지다(요청 %d일). 나눠서 돌린다", MaxRecomputeDays, days)
	}
	if from.After(now) {
		return nil, errors.New("시작이 미래다")
	}
	targets, err := pickTargets(plan, req.Targets)
	if err != nil {
		return nil, err
	}
	if err := w.checkRawCovers(ctx, plan, targets, from, now); err != nil {
		return nil, err
	}
	var steps []RecomputeStep
	total := days * len(targets)
	done := 0
	for day := from; day.Before(to); day = day.Add(24 * time.Hour) {
		for _, target := range targets {
			step, err := w.recomputeDay(ctx, plan, target, day, now)
			if err != nil {
				return steps, fmt.Errorf("%s %s: %w", target, day.Format(time.DateOnly), err)
			}
			done++
			step.Done, step.Total = done, total
			steps = append(steps, step)
			if req.Progress != nil {
				req.Progress(step)
			}
		}
	}
	return steps, nil
}

func pickTargets(plan RollupPlan, want []string) ([]string, error) {
	all := plan.Targets()
	if len(want) == 0 {
		return all, nil
	}
	for _, t := range want {
		if !slices.Contains(all, t) {
			return nil, fmt.Errorf("모르는 롤업 테이블 %q (있는 것: %s)", t, strings.Join(all, ", "))
		}
	}
	out := slices.Clone(want)
	slices.Sort(out)
	return slices.Compact(out), nil
}

// checkRawCovers는 from부터 원본이 남아 있는지 본다. 두 가지가 지운다: 보관 기간(TTL — 원천마다 다르다)과 디스크 상한(가장
// 오래된 날을 모든 원본 테이블에서 함께 지운다, diskguard.go). 후자는 원본 테이블 전체의 가장 이른 활성 파티션으로 안다.
func (w *Writer) checkRawCovers(ctx context.Context, plan RollupPlan, targets []string, from, now time.Time) error {
	today := now.UTC().Truncate(24 * time.Hour)
	for _, v := range plan.Views {
		if !slices.Contains(targets, v.Target) {
			continue
		}
		// TTL은 event_time + N일이 지난 행을 지운다 — 오늘부터 N−1일 전까지가 온전한 날이다.
		floor := today.Add(-time.Duration(plan.Retention[v.Source]-1) * 24 * time.Hour)
		if from.Before(floor) {
			return fmt.Errorf("%s(%s의 원천 %s)는 보관 %d일이라 %s 앞의 원본이 없다 — 시작을 그 날 이후로 한다",
				v.Target, v.Name, v.Source, plan.Retention[v.Source], floor.Format(time.DateOnly))
		}
	}
	q := url.Values{}
	q.Set("query", "SELECT min(partition) FROM system.parts WHERE database = currentDatabase() AND active "+
		"AND startsWith(table, 'log_') FORMAT TSV")
	out, err := w.do(ctx, q, nil)
	if err != nil {
		return fmt.Errorf("원본 파티션 확인: %w", err)
	}
	earliest := strings.TrimSpace(string(out))
	if len(earliest) != partitionIDLen {
		return errors.New("원본 테이블에 데이터가 없다 — 다시 만들 것이 없다")
	}
	first, err := time.Parse("20060102", earliest)
	if err != nil {
		return fmt.Errorf("원본 파티션 %q: %w", earliest, err)
	}
	if from.Before(first) {
		return fmt.Errorf("원본은 %s부터 남아 있다(그 앞은 보관 기간·디스크 상한으로 지워졌다) — 시작을 그 날 이후로 한다",
			first.Format(time.DateOnly))
	}
	return nil
}

// recomputeDay는 하루·롤업 테이블 하나를 다시 만든다. 1d 테이블의 오늘처럼 끝나지 않은 구간은 건너뛴다.
func (w *Writer) recomputeDay(ctx context.Context, plan RollupPlan, target string, day, now time.Time) (RecomputeStep, error) {
	started := time.Now()
	step := RecomputeStep{Target: target, Day: day}
	iv, err := interval(target)
	if err != nil {
		return step, err
	}
	lo := day
	hi := day.Add(24 * time.Hour)
	// 끝나지 않은 버킷을 뺀다: hi를 (지금 − 여유)가 든 버킷의 시작으로 당긴다.
	open := now.UTC().Add(-recomputeSettle).Truncate(iv)
	if hi.After(open) {
		hi = open
	}
	if !lo.Before(hi) {
		step.Skipped = true
		return step, nil
	}
	params := url.Values{}
	params.Set("param_lo", lo.Format(time.DateTime))
	params.Set("param_hi", hi.Format(time.DateTime))
	del := cloneValues(params)
	del.Set("query", "DELETE FROM `"+target+"` WHERE `bucket` >= {lo:DateTime('UTC')} AND `bucket` < {hi:DateTime('UTC')}")
	if _, derr := w.do(ctx, del, nil); derr != nil {
		return step, fmt.Errorf("지우기: %w", derr)
	}
	for _, v := range plan.Views {
		if v.Target != target {
			continue
		}
		sel := strings.Replace(v.Select, "\nGROUP BY ",
			"\nWHERE `event_time` >= toDateTime64({lo:DateTime('UTC')}, 6, 'UTC') "+
				"AND `event_time` < toDateTime64({hi:DateTime('UTC')}, 6, 'UTC')\nGROUP BY ", 1)
		cols, cerr := w.selectColumns(ctx, sel, params)
		if cerr != nil {
			return step, fmt.Errorf("%s 칸 이름: %w", v.Name, cerr)
		}
		ins := cloneValues(params)
		// INSERT … SELECT는 위치로 칸을 맞춘다. MV는 이름으로 맞추므로 SELECT 결과 칸 이름을 목록으로 적는다.
		ins.Set("query", "INSERT INTO `"+target+"` ("+cols+") "+sel)
		ins.Set("insert_deduplicate", "0")
		if _, ierr := w.do(ctx, ins, nil); ierr != nil {
			return step, fmt.Errorf("%s 다시 넣기: %w", v.Name, ierr)
		}
	}
	cnt := cloneValues(params)
	cnt.Set("query", "SELECT count() FROM `"+target+"` WHERE `bucket` >= {lo:DateTime('UTC')} AND `bucket` < {hi:DateTime('UTC')} FORMAT TSV")
	out, err := w.do(ctx, cnt, nil)
	if err != nil {
		return step, fmt.Errorf("행 수 확인: %w", err)
	}
	step.Rows, _ = strconv.ParseUint(strings.TrimSpace(string(out)), 10, 64) //nolint:errcheck // 진행 표시용. 못 읽으면 0
	step.Duration = time.Since(started)
	return step, nil
}

// selectColumns는 SELECT 결과 칸 이름을 ` 로 감싸 쉼표로 이어 돌려준다(DESCRIBE로 묻는다 — SELECT 목록을 직접 파싱하지 않는다).
func (w *Writer) selectColumns(ctx context.Context, sel string, params url.Values) (string, error) {
	q := cloneValues(params)
	q.Set("query", "DESCRIBE ("+sel+") FORMAT TSV")
	out, err := w.do(ctx, q, nil)
	if err != nil {
		return "", err
	}
	var cols []string
	for _, line := range strings.Split(strings.TrimSpace(string(out)), "\n") {
		name, _, _ := strings.Cut(line, "\t")
		if name == "" || strings.ContainsAny(name, "`\\") {
			return "", fmt.Errorf("칸 이름 %q를 쓸 수 없다", name)
		}
		cols = append(cols, "`"+name+"`")
	}
	if len(cols) == 0 {
		return "", errors.New("칸이 없다")
	}
	return strings.Join(cols, ", "), nil
}

func cloneValues(v url.Values) url.Values {
	out := url.Values{}
	for k, vs := range v {
		out[k] = slices.Clone(vs)
	}
	return out
}
