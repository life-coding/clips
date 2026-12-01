// Package queryset은 저장소 비교 쿼리 세트 Q1~Q12의 **자리**다.
//
// 쿼리 목록과 인터페이스만 둔다. 실제 실행은 흐름 I가 채운다
// (docs/plan/tasks/B1.md §범위 밖: "Q1~Q12 쿼리 실행과 비교 리포트 -> I 흐름").
// 목록의 출처는 docs/architecture.md §13.1이다.
package queryset

import (
	"context"
	"errors"
	"time"
)

// ID는 쿼리 식별자다. docs/architecture.md §13.1의 ID를 그대로 쓴다.
type ID string

// Kind는 쿼리 유형이다. 검색(spec/ir의 search)과 통계(stats)로 갈린다.
type Kind string

const (
	KindSearch Kind = "search"
	KindStats  Kind = "stats"
)

// Spec은 쿼리 하나의 정의다.
//
// IRExample은 spec/ir/examples 아래의 파일 이름이다. 흐름 I가 그 파일을 읽어
// 질의를 만든다. 비어 있으면 아직 예제가 없는 쿼리다.
type Spec struct {
	ID          ID     `json:"id"`
	Kind        Kind   `json:"kind"`
	Description string `json:"description"`
	IRExample   string `json:"ir_example"`
}

// Set은 Q1~Q12다. 순서를 바꾸지 않는다(리포트 비교가 순서를 쓴다).
//
// IRExample은 spec/ir/examples에 실제로 있는 파일로 맞췄다. 한 ID에 예제가
// 여러 개인 경우(Q1의 페이지 이동, Q7의 두 가지 Top-N) 대표 하나를 적었다.
var Set = []Spec{
	{"Q1", KindSearch, "최근 1시간, 최신순 100건, 페이지 이동", "search/q01-recent-logs.json"},
	{"Q2", KindSearch, "24시간, action=차단 AND dport=445", "search/q02-field-match.json"},
	{"Q3", KindSearch, "출발지 또는 목적지 IP = x, 30일", "search/q03-ip-history.json"},
	{"Q4", KindSearch, "URL에 \"login\" 포함, 7일", "search/q04-partial-match.json"},
	{"Q5", KindSearch, "장비 + 정책 + 국가 + 시간", "search/q05-composite.json"},
	{"Q6", KindSearch, "1일 조건 결과 10만 건 내보내기", "search/q06-export.json"},
	{"Q7", KindStats, "1일 출발지 IP Top 10, 공격명 Top 10", "stats/q07-top-n-src-ip.json"},
	{"Q8", KindStats, "30일 일별 차단 건수, 1일 5분 단위 추이", "stats/q08-time-series-5m.json"},
	{"Q9", KindStats, "국가 × 공격 유형 × 장비 (7일)", "stats/q09-group-by.json"},
	{"Q10", KindStats, "1일 고유 출발지 IP 수", "stats/q10-distinct-count.json"},
	{"Q11", KindStats, "위젯 10개 × 사용자 5명 동시 부하", "stats/q11-dashboard-widget.json"},
	{"Q12", KindSearch, "session_id로 여러 장비 로그 결합", "search/q12-session-trace.json"},
}

// Result는 쿼리 하나의 측정 결과다.
//
// Samples가 0이면 측정하지 못했다는 뜻이고 분위수 값은 의미가 없다
// (spec/openapi/common.yaml §6: 0과 "모른다"를 섞지 않는다).
type Result struct {
	ID      ID
	Samples int
	P50     time.Duration
	P95     time.Duration
	P99     time.Duration
	Rows    int64
}

// ErrNotImplemented는 쿼리 실행이 아직 없다는 뜻이다. 흐름 I가 Runner를
// 구현하면 사라진다.
var ErrNotImplemented = errors.New("쿼리 실행이 아직 구현되지 않았다 (흐름 I)")

// Runner는 쿼리 세트를 실행한다.
//
// 구현은 iterations번 실행해 분위수를 돌려준다. ctx가 끝나면 중단하고
// ctx.Err()를 돌려준다. 구현체는 스레드 안전해야 한다(bench가 동시 부하
// 시나리오에서 여러 goroutine에서 부른다).
type Runner interface {
	Run(ctx context.Context, spec Spec, iterations int) (Result, error)
}

// notImplemented는 Set의 모든 쿼리에 ErrNotImplemented를 돌려준다.
type notImplemented struct{}

// NotImplemented는 아직 아무것도 실행하지 않는 Runner다. bench v0의 기본값이다.
func NotImplemented() Runner { return notImplemented{} }

func (notImplemented) Run(_ context.Context, spec Spec, _ int) (Result, error) {
	return Result{ID: spec.ID}, ErrNotImplemented
}
