// Package recv는 수신기(Syslog UDP·TCP, HTTP 수집 API)다.
//
// 입력은 적대적이다(docs/coding-rules.md §3.1): 메시지 길이, 연결 수, 줄 길이, 요청 크기에
// 상한을 두고, 넘으면 세고 버린다(조용히 버리지 않는다). 수신기는 메시지를 배치에 복사해
// pipeline에 넘기고, pipeline이 막히면 같이 멈춘다(역압).
package recv

import (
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
}

// NewEndpoint는 리스너 하나의 공통 부분을 만든다.
func NewEndpoint(l config.Listener, s config.Settings, reg *metrics.Registry, pipe *pipeline.Pipeline) *Endpoint {
	return &Endpoint{
		Config: l, Settings: s, Registry: reg, Pipeline: pipe, Live: pipe.Active(),
		Metrics: &metrics.Listener{ID: l.ID, Protocol: l.Protocol, Port: l.Port},
	}
}
