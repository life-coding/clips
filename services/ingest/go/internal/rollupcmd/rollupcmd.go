// Package rollupcmd는 ingest-go의 하위 명령 rollup-recompute다(작업 H39 할 일 2). 기간의 롤업을 원본에서 다시 만든다.
//
//	ingest-go rollup-recompute -config /etc/clips/ingest.json -from 2026-12-20 -to 2026-12-22 [-table rollup_stats_1m,...] [-yes]
//
// 저장 소비자와 같은 설정(data.store.clickhouse.*)과 같은 create.sql로 ClickHouse에 붙는다 — 롤업 정의(MV)를 create.sql에서
// 읽으므로 재계산과 MV가 어긋나지 않는다. 운영자는 clips-ctl rollup recompute로 부른다(deploy/install/clips-ctl).
package rollupcmd

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"strings"
	"time"

	"github.com/life-coding/clips/services/ingest/go/internal/clickhouse"
	"github.com/life-coding/clips/services/ingest/go/internal/config"
)

// Name은 하위 명령 이름이다.
const Name = "rollup-recompute"

// Run은 하위 명령을 실행하고 종료 코드를 돌려준다: 0 성공, 1 실행 실패, 2 인자·설정 오류. args는 하위 명령 뒤의 인자다.
// out에는 진행 표시를, errOut에는 오류를 쓴다.
func Run(ctx context.Context, args []string, out, errOut io.Writer) int {
	fs := flag.NewFlagSet(Name, flag.ContinueOnError)
	fs.SetOutput(errOut)
	configPath := fs.String("config", "", "ingest 설정 파일(JSON). data.store.clickhouse.*와 create_ddl을 쓴다")
	fromArg := fs.String("from", "", "시작 날짜(UTC, 포함) YYYY-MM-DD")
	toArg := fs.String("to", "", "끝 날짜(UTC, 제외) YYYY-MM-DD")
	tables := fs.String("table", "", "다시 만들 롤업 테이블(쉼표로 여럿). 비면 모두")
	yes := fs.Bool("yes", false, "묻지 않고 실행한다. 없으면 계획만 보이고 끝낸다")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	say, warn := &printer{w: out}, &printer{w: errOut}
	req, w, plan, err := prepare(*configPath, *fromArg, *toArg, *tables)
	if err != nil {
		warn.f("rollup-recompute: %v\n", err)
		return 2
	}
	defer func() { _ = w.Close() }() //nolint:errcheck // 유휴 연결만 닫는다. 결과에 영향이 없다
	targets := req.Targets
	if len(targets) == 0 {
		targets = plan.Targets()
	}
	say.f("기간 [%s, %s) UTC, 롤업 테이블 %d개: %s\n", req.From.Format(time.DateOnly), req.To.Format(time.DateOnly),
		len(targets), strings.Join(targets, ", "))
	if !*yes {
		say.f("계획만 보였다. 실행하려면 -yes를 붙인다(그 구간의 롤업 행을 지우고 원본에서 다시 넣는다)\n")
		return 0
	}
	req.Progress = func(s clickhouse.RecomputeStep) {
		if s.Skipped {
			say.f("[%d/%d] %s %s 건너뜀(끝나지 않은 구간 — 다음 날 다시 돌린다)\n", s.Done, s.Total, s.Target, s.Day.Format(time.DateOnly))
			return
		}
		say.f("[%d/%d] %s %s 행 %d (%s)\n", s.Done, s.Total, s.Target, s.Day.Format(time.DateOnly), s.Rows,
			s.Duration.Round(time.Millisecond))
	}
	if _, err := w.Recompute(ctx, plan, req); err != nil {
		warn.f("rollup-recompute: %v\n", err)
		warn.f("같은 명령을 다시 돌리면 이어서 고친다(날마다 지우고 다시 넣으므로 멱등이다)\n")
		return 1
	}
	say.f("끝났다\n")
	return 0
}

// printer는 쓰기 실패를 기억한다 — 진행 표시를 못 써도 재계산은 끝까지 한다(끊으면 지운 날이 비게 된다).
type printer struct {
	w   io.Writer
	err error
}

func (p *printer) f(format string, args ...any) {
	if p.err == nil {
		_, p.err = fmt.Fprintf(p.w, format, args...)
	}
}

func prepare(configPath, fromArg, toArg, tables string) (clickhouse.RecomputeRequest, *clickhouse.Writer, clickhouse.RollupPlan, error) {
	var req clickhouse.RecomputeRequest
	if configPath == "" || fromArg == "" || toArg == "" {
		return req, nil, clickhouse.RollupPlan{}, errors.New("-config, -from, -to가 필요하다")
	}
	from, err := time.Parse(time.DateOnly, fromArg)
	if err != nil {
		return req, nil, clickhouse.RollupPlan{}, fmt.Errorf("-from: %w", err)
	}
	to, err := time.Parse(time.DateOnly, toArg)
	if err != nil {
		return req, nil, clickhouse.RollupPlan{}, fmt.Errorf("-to: %w", err)
	}
	req.From, req.To = from, to
	for _, t := range strings.Split(tables, ",") {
		if t = strings.TrimSpace(t); t != "" {
			req.Targets = append(req.Targets, t)
		}
	}
	cfg, err := config.Load(configPath)
	if err != nil {
		return req, nil, clickhouse.RollupPlan{}, err
	}
	chCfg, enabled, err := clickhouse.LoadConfig(cfg.Raw)
	if err != nil {
		return req, nil, clickhouse.RollupPlan{}, err
	}
	if !enabled || chCfg.CreateDDL == "" {
		return req, nil, clickhouse.RollupPlan{}, errors.New("설정에 data.store.clickhouse.url과 create_ddl이 있어야 한다")
	}
	ddl, err := os.ReadFile(chCfg.CreateDDL) // #nosec G304 -- 운영자가 설정으로 준 DDL 파일이다
	if err != nil {
		return req, nil, clickhouse.RollupPlan{}, fmt.Errorf("DDL 파일: %w", err)
	}
	plan, err := clickhouse.ParseRollupPlan(string(ddl))
	if err != nil {
		return req, nil, clickhouse.RollupPlan{}, err
	}
	// 재계산은 날 하나 × 롤업 테이블 하나가 INSERT … SELECT 한 번이다. 저장 소비자의 요청 상한(기본 30초)은 하루치 원본을
	// 훑기에 짧을 수 있어 넉넉히 둔다.
	chCfg.Timeout = max(chCfg.Timeout, 10*time.Minute)
	w, err := clickhouse.New(chCfg)
	if err != nil {
		return req, nil, clickhouse.RollupPlan{}, err
	}
	return req, w, plan, nil
}
