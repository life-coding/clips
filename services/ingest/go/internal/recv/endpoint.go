// Package recv는 수신기(Syslog UDP·TCP, HTTP 수집 API)다.
//
// 입력은 적대적이다(docs/coding-rules.md §3.1): 메시지 길이, 연결 수, 줄 길이, 요청 크기에
// 상한을 두고, 넘으면 세고 버린다(조용히 버리지 않는다). 수신기는 메시지를 배치에 복사해
// pipeline에 넘기고, pipeline이 막히면 같이 멈춘다(역압).
package recv

import (
	"fmt"
	"net/netip"

	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/config"
	"github.com/life-coding/clips/services/ingest/go/internal/metrics"
	"github.com/life-coding/clips/services/ingest/go/internal/parse"
	"github.com/life-coding/clips/services/ingest/go/internal/pipeline"
)

// Endpoint는 리스너 하나의 공통 부분이다: 설정, 카운터, 장비 식별 표.
//
// 장비 식별 v0(docs/architecture.md §4.1, spec/openapi/ingest.yaml "장비 식별과 테넌트"):
// 송신 주소가 등록 장비면 그 장비의 tenant·site·device_id를, 아니면 리스너의 장비 종류로
// 파싱하되 device_id = 0과 FLAG_DEVICE_UNKNOWN을 세워 보존한다(격리). 로그 본문이나
// HTTP 본문의 장비·테넌트 값은 위조할 수 있으므로 쓰지 않는다.
type Endpoint struct {
	Config   config.Listener
	Settings config.Settings
	Metrics  *metrics.Listener
	Pipeline *pipeline.Pipeline
	Registry *metrics.Registry

	known   map[netip.Addr]*parse.Source
	unknown *parse.Source
}

// NewEndpoint는 장비 식별 표를 만든다. 등록 장비마다 Source를 한 번 만들어 두고 줄마다
// 포인터만 넘긴다.
func NewEndpoint(cat *catalog.Catalog, l config.Listener, s config.Settings, devices []config.Device,
	reg *metrics.Registry, pipe *pipeline.Pipeline) (*Endpoint, error) {
	sourceFor := func(deviceTypeName string) (*parse.Source, error) {
		code, ok := cat.DeviceTypeCode(deviceTypeName)
		if !ok {
			return nil, errorf("리스너 %s: 모르는 장비 종류 %q", l.ID, deviceTypeName)
		}
		p, err := cat.ParserFor(code, l.FormatVersion)
		if err != nil {
			return nil, errorf("리스너 %s: %v", l.ID, err)
		}
		return &parse.Source{Parser: p, DeviceType: code}, nil
	}
	unknown, err := sourceFor(l.DeviceType)
	if err != nil {
		return nil, err
	}
	unknown.Flags = parse.FlagDeviceUnknown
	e := &Endpoint{
		Config: l, Settings: s, Registry: reg, Pipeline: pipe,
		Metrics: &metrics.Listener{ID: l.ID, Protocol: l.Protocol, Port: l.Port},
		known:   map[netip.Addr]*parse.Source{},
		unknown: unknown,
	}
	for _, d := range devices {
		typ := d.DeviceType
		if typ == "" {
			typ = l.DeviceType
		}
		src, err := sourceFor(typ)
		if err != nil {
			return nil, err
		}
		src.TenantID, src.SiteID, src.DeviceID = d.TenantID, d.SiteID, d.DeviceID
		addr, err := netip.ParseAddr(d.Addr) // config.Parse가 이미 검사했다
		if err != nil {
			return nil, err
		}
		e.known[addr.Unmap()] = src
	}
	return e, nil
}

// Source는 송신 주소의 장비 식별 결과다. 여러 고루틴에서 불러도 안전하다(표는 읽기 전용).
func (e *Endpoint) Source(addr netip.Addr) *parse.Source {
	addr = addr.Unmap()
	if src, ok := e.known[addr]; ok {
		return src
	}
	e.Registry.NoteUnregistered(addr)
	return e.unknown
}

func errorf(format string, args ...any) error { return fmt.Errorf(format, args...) }
