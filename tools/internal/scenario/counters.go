package scenario

// 카운터·상태 로그(spec CounterPlan, B6): B5의 카운터 생성기를 시나리오 안에서 돌린다. 이벤트 부하와 따로 연결 하나로
// 보내므로 속도·건수 계산에 들지 않는다. 생략한 칸은 `loggen counters`의 기본값이고, 공격은 attacks가 있을 때만 만든다.

import (
	"fmt"
	"time"

	"github.com/life-coding/clips/tools/internal/gen"
	"github.com/life-coding/clips/tools/internal/logschema"
)

// CounterPlan은 시나리오의 카운터 설정이다 (spec CounterPlan).
type CounterPlan struct {
	TargetIndex     int         `json:"target_index,omitempty"`
	Modules         []string    `json:"modules,omitempty"`
	Devices         *int        `json:"devices,omitempty"`
	Zones           *int        `json:"zones,omitempty"`
	IntervalSeconds *int        `json:"interval_seconds,omitempty"`
	DeltaUnit       string      `json:"delta_unit,omitempty"`
	BaseBps         *int64      `json:"base_bps,omitempty"`
	Attacks         *AttackPlan `json:"attacks,omitempty"`
}

// AttackPlan은 공격 일정이다 (spec AttackPlan).
type AttackPlan struct {
	EverySeconds int      `json:"every_seconds"`
	MinSeconds   *int     `json:"min_seconds,omitempty"`
	MaxSeconds   *int     `json:"max_seconds,omitempty"`
	Factor       *float64 `json:"factor,omitempty"`
}

// CounterCatalog는 카운터 모듈을 찾는다(library.Library). 카운터를 모르는 환경이면 Env.Counters가 nil이다.
type CounterCatalog interface {
	// CounterModule은 카운터 모듈 키의 원천 모듈과 module_id(대장에 없으면 nil)다.
	CounterModule(key string) (*logschema.Module, *int64, bool)
	// CounterKeys는 쓸 수 있는 카운터 모듈 키다(gen.CounterModules 순서).
	CounterKeys() []string
}

// CounterSetup은 실행할 수 있게 풀어 둔 카운터 설정이다.
type CounterSetup struct {
	Modules     []*logschema.Module
	Config      gen.CounterConfig
	TargetIndex int
	// ModuleIDs는 카운터 모듈의 module_id다. 저장 건수 대조 질의에서 뺀다(카운터는 펼치기로 줄 ≠ 레코드).
	ModuleIDs    []int64
	LinesPerTick int
}

// 상한 (spec CounterPlan).
const maxCounterModules = 32

func planCounters(s *Scenario, env Env, p *Plan, v *Validation) {
	c := s.Counters
	if c == nil {
		return
	}
	if env.Counters == nil {
		v.fail("counters", "이 도구에는 카운터 모듈 목록이 없다(내장 log-schema를 읽지 못했다)")
		return
	}
	if c.TargetIndex < 0 || c.TargetIndex >= len(s.Targets) {
		v.fail("counters.target_index", "보낼 대상 번호 %d가 targets(%d개) 밖이다", c.TargetIndex, len(s.Targets))
	}
	keys := c.Modules
	if keys == nil {
		keys = env.Counters.CounterKeys()
	} else if len(keys) == 0 || len(keys) > maxCounterModules {
		v.fail("counters.modules", "카운터 모듈은 1~%d개다(생략하면 전부)", maxCounterModules)
		return
	}
	setup := &CounterSetup{TargetIndex: c.TargetIndex, Config: gen.DefaultCounterConfig()}
	seen := map[string]bool{}
	for i, k := range keys {
		if seen[k] {
			v.fail(fmt.Sprintf("counters.modules[%d]", i), "카운터 모듈 %q가 겹친다", k)
			continue
		}
		seen[k] = true
		m, id, ok := env.Counters.CounterModule(k)
		if !ok {
			v.fail(fmt.Sprintf("counters.modules[%d]", i), "카운터 모듈이 아니다: %q", k)
			continue
		}
		setup.Modules = append(setup.Modules, m)
		if id != nil {
			setup.ModuleIDs = append(setup.ModuleIDs, *id)
		}
	}
	cfg := &setup.Config
	if c.Devices != nil {
		cfg.Devices = *c.Devices
	}
	if c.Zones != nil {
		cfg.Zones = *c.Zones
	}
	if c.IntervalSeconds != nil {
		cfg.Interval = time.Duration(*c.IntervalSeconds) * time.Second
	}
	if c.DeltaUnit != "" {
		cfg.DeltaUnit = gen.DeltaUnit(c.DeltaUnit)
	}
	if c.BaseBps != nil {
		cfg.BaseBps = *c.BaseBps
	}
	cfg.AttackEvery = 0 // 시나리오에서는 attacks를 적어야 공격이 생긴다(B6 결정 3)
	if a := c.Attacks; a != nil {
		if a.EverySeconds < 1 {
			v.fail("counters.attacks.every_seconds", "공격 간격은 1초 이상이다")
		}
		cfg.AttackEvery = time.Duration(a.EverySeconds) * time.Second
		if a.MinSeconds != nil {
			cfg.AttackMin = time.Duration(*a.MinSeconds) * time.Second
		}
		if a.MaxSeconds != nil {
			cfg.AttackMax = time.Duration(*a.MaxSeconds) * time.Second
		}
		if a.Factor != nil {
			cfg.AttackFactor = *a.Factor
		}
	}
	if len(setup.Modules) == 0 || len(v.Errors) > 0 {
		return
	}
	// 설정 검사와 구간당 줄 수는 생성기가 정한다(CLI와 같은 규칙). 시드는 실행 때 계획의 시드로 다시 만든다.
	g, err := gen.NewCounter(setup.Modules, *cfg, gen.DefaultOptions())
	if err != nil {
		v.fail("counters", "%v", err)
		return
	}
	setup.LinesPerTick = g.MaxLinesPerTick()
	p.Counters = setup
	n := int64(setup.LinesPerTick)
	v.CounterLinesPerTick = &n
}
