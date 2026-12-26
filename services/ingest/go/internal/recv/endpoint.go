// Package recv는 수신기(Syslog UDP·TCP, HTTP 수집 API)다.
//
// 입력은 적대적이다(docs/coding-rules.md §3.1): 메시지 길이, 연결 수, 줄 길이, 요청 크기에
// 상한을 두고, 넘으면 세고 버린다(조용히 버리지 않는다). 수신기는 메시지를 배치에 복사해
// pipeline에 넘기고, pipeline이 막히면 같이 멈춘다(역압).
package recv

import (
	"sync/atomic"

	"github.com/life-coding/clips/services/ingest/go/internal/config"
	"github.com/life-coding/clips/services/ingest/go/internal/live"
	"github.com/life-coding/clips/services/ingest/go/internal/metrics"
	"github.com/life-coding/clips/services/ingest/go/internal/pipeline"
)

// Endpoint는 리스너 하나의 공통 부분이다: 설정, 카운터, 파이프라인.
//
// 리스너는 문일 뿐이다 — 포트·프로토콜만 가지고 장비 유형·로그 유형을 모른다(docs/spec/ingest-config.md §4.1·IC-R1).
// 장비 식별(§4.2)과 파서 선택(§4.3)은 파싱 일꾼이 그 배치의 설정 판으로 한다. 수신기는 출발지 주소만 넘긴다.
// HTTP만 예외다: 토큰이 없거나 틀리면 줄을 받기 전에 401로 거절해야 하므로(IC-R17) 수신기가 지금 판의 장비 표에서
// 토큰을 찾는다(Live).
type Endpoint struct {
	Config   config.Listener
	Settings config.Settings
	Metrics  *metrics.Listener
	Pipeline *pipeline.Pipeline
	Registry *metrics.Registry
	// Live는 지금 설정 판이다(HTTP 토큰 조회). nil이면 파이프라인의 참조를 쓴다.
	Live *live.Active

	// acceptErr는 Accept가 실패하고 있는 동안의 이유다. 다시 받으면 nil이다. 리스너 목록이 status error로 보인다 —
	// 소켓은 열려 있어도 연결을 받지 못하면 수신이 멈춘 것이기 때문이다.
	acceptErr atomic.Pointer[string]
}

// maxAcceptErrorChars는 리스너 상태에 싣는 이유의 길이 상한이다(ops-metrics.yaml Listener.error maxLength 512 안쪽).
const maxAcceptErrorChars = 400

// AcceptError는 지금 연결을 받지 못하고 있으면 그 이유다. 받고 있으면 빈 문자열이다.
func (e *Endpoint) AcceptError() string {
	if p := e.acceptErr.Load(); p != nil {
		return *p
	}
	return ""
}

// setAcceptError는 이유를 건다. 받고 있던 상태에서 바뀌었으면 true다(로그를 한 번만 남기려고).
func (e *Endpoint) setAcceptError(err error) bool {
	msg := "연결을 받지 못하고 있다: " + err.Error()
	if len(msg) > maxAcceptErrorChars {
		msg = msg[:maxAcceptErrorChars]
	}
	return e.acceptErr.Swap(&msg) == nil
}

// clearAcceptError는 이유를 지운다. 오류 상태였으면 true다.
func (e *Endpoint) clearAcceptError() bool {
	if e.acceptErr.Load() == nil {
		return false
	}
	return e.acceptErr.Swap(nil) != nil
}

// NewEndpoint는 리스너 하나의 공통 부분을 만든다.
func NewEndpoint(l config.Listener, s config.Settings, reg *metrics.Registry, pipe *pipeline.Pipeline) *Endpoint {
	return &Endpoint{
		Config: l, Settings: s, Registry: reg, Pipeline: pipe, Live: pipe.Active(),
		Metrics: &metrics.Listener{ID: l.ID, Protocol: l.Protocol, Port: l.Port},
	}
}
