package confsync

import (
	"encoding/json"
	"errors"
	"fmt"
	"sort"
	"strings"

	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/config"
	"github.com/life-coding/clips/services/ingest/go/internal/devtable"
	"github.com/life-coding/clips/services/ingest/go/internal/live"
	"github.com/life-coding/clips/services/ingest/go/internal/mapcompile"
	"github.com/life-coding/clips/services/ingest/go/internal/metrics"
)

// Base는 콘텐츠 팩(빌드 내장, 설정의 바닥)이다.
type Base struct {
	Tables  catalog.Tables
	Catalog *catalog.Catalog
	// Ref는 사용자 로그 유형 컴파일러의 기준(콘텐츠 팩 디렉터리)이다. nil이면 사용자 로그 유형이 든 스냅샷을 적용하지 못한다.
	Ref *mapcompile.Reference
	// defaultParser는 내장 장비 유형 코드 → 그 유형을 다루는 콘텐츠 파서가 하나일 때 그 파서 id다(장비 유형의 기본 로그 유형).
	defaultParser map[uint32]string
}

// NewBase는 콘텐츠 팩 표로 바닥을 만든다.
func NewBase(t catalog.Tables, cat *catalog.Catalog, ref *mapcompile.Reference) *Base {
	b := &Base{Tables: t, Catalog: cat, Ref: ref, defaultParser: map[uint32]string{}}
	// 형식 묶음(S16)의 정의들은 한 단위로 센다 — 장비가 묶음의 어느 정의를 가리켜도 줄마다 묶음이 고르므로 같은 로그 유형이다.
	// server(data-ingest-config ContentPack)가 같은 규칙으로 기본을 보인다(S33 §5.2 #5: 둘이 달라 ATP 본문을 못 읽었다).
	units := map[uint32]map[string]*catalog.Parser{}
	for _, p := range cat.Parsers {
		for _, code := range p.DeviceTypeCodes {
			if units[code] == nil {
				units[code] = map[string]*catalog.Parser{}
			}
			units[code][unitKey(p)] = unitDefault(p)
		}
	}
	for code, u := range units {
		if len(u) != 1 {
			// 한 장비 유형을 서로 다른 단위 둘이 다루면 어느 것이 기본인지 추측하지 않는다 — 장비에 로그 유형을 직접 정해야 한다.
			continue
		}
		for _, p := range u {
			b.defaultParser[code] = p.ID
		}
	}
	return b
}

// unitKey는 기본을 셀 때의 단위다: 형식 묶음이면 묶음 이름, 아니면 정의 id. 둘은 글자 모양이 겹칠 수 있어 앞에 표시를 붙인다.
func unitKey(p *catalog.Parser) string {
	if p.Shape != nil {
		return "group:" + p.Shape.Name
	}
	return "parser:" + p.ID
}

// unitDefault는 단위의 대표 정의다: 묶음이면 묶음의 기본 정의(when 없음), 기본이 없으면 order가 가장 작은 정의(같으면 id 순).
func unitDefault(p *catalog.Parser) *catalog.Parser {
	if p.Shape == nil {
		return p
	}
	if p.Shape.Default != nil {
		return p.Shape.Default
	}
	return p.Shape.First()
}

// resolver는 한 판의 로그 유형 ID → 파서·고르기 표다(devtable.Resolver). 한 판을 만드는 동안만 쓰고 고루틴끼리 나누지 않는다.
type resolver struct {
	cat      *catalog.Catalog
	logTypes map[string]*catalog.Parser
	// userIDs는 사용자 로그 유형의 파서 id → log_type_id다(형식 칸 주인의 로그 유형 ID — 후보 키, §4.12 R2).
	userIDs  map[string]string
	defaults map[uint32]string
	// selectors는 유효 목록(ID 순서열) → 고르기 표다. 같은 목록의 장비는 표 하나를 함께 쓴다(§4.13). 실패한 목록도 이유를
	// 남겨 두어 같은 목록의 장비 1만 대가 표를 1만 번 만들지 않게 한다.
	selectors map[string]selectorResult
}

type selectorResult struct {
	sel *catalog.Selector
	err error
}

// Selector는 devtable.Resolver다. 목록 ID는 LogType으로 풀리는 것이어야 한다(devtable이 먼저 본다).
func (r *resolver) Selector(ids []string) (*catalog.Selector, error) {
	if len(ids) == 0 {
		return nil, nil
	}
	key := strings.Join(ids, "\x00")
	if got, ok := r.selectors[key]; ok {
		return got.sel, got.err
	}
	list := make([]catalog.ListEntry, 0, len(ids))
	for _, id := range ids {
		p := r.logTypes[id]
		lt := id
		if p != nil {
			if u, ok := r.userIDs[p.ID]; ok {
				lt = u
			} else {
				// 기본 제공은 파서 id가 로그 유형 ID다 — 옛 규칙의 콘텐츠 모듈 키(예전 log_type_id)도 파서 id로 모은다(§4.11).
				lt = p.ID
			}
		}
		list = append(list, catalog.ListEntry{LogTypeID: lt, Parser: p})
	}
	sel, err := catalog.NewSelector(list)
	r.selectors[key] = selectorResult{sel: sel, err: err}
	return sel, err
}

func (r *resolver) LogType(id string) (*catalog.Parser, bool) {
	p, ok := r.logTypes[id]
	return p, ok
}

func (r *resolver) DefaultLogType(code uint32) (string, *catalog.Parser) {
	id, ok := r.defaults[code]
	if !ok {
		return "", nil
	}
	return id, r.logTypes[id]
}

// newResolver는 표 cat의 로그 유형을 모은다: 콘텐츠 파서 id, 콘텐츠 모듈 키(log-onboarding.yaml LogTypeId "기본 콘텐츠는
// 모듈 이름"), 사용자 묶음의 log_type_id(그 묶음의 파서).
func (b *Base) newResolver(cat *catalog.Catalog, user map[string]string, userDefaults map[uint32]string) *resolver {
	r := &resolver{cat: cat, logTypes: map[string]*catalog.Parser{}, userIDs: map[string]string{}, defaults: map[uint32]string{},
		selectors: map[string]selectorResult{}}
	for _, p := range b.Catalog.Parsers {
		if np := cat.ParserByID(p.ID); np != nil {
			r.logTypes[p.ID] = np
		}
	}
	for _, m := range b.Catalog.Modules {
		if np := cat.ParserByID(m.Parser.ID); np != nil {
			if _, dup := r.logTypes[m.Key]; !dup {
				r.logTypes[m.Key] = np
			}
		}
	}
	for lt, parserID := range user {
		if np := cat.ParserByID(parserID); np != nil {
			r.logTypes[lt] = np
			r.userIDs[parserID] = lt
		}
	}
	for code, id := range b.defaultParser {
		r.defaults[code] = id
	}
	for code, id := range userDefaults {
		r.defaults[code] = id
	}
	return r
}

// Built는 적용할 준비가 끝난 한 판이다.
type Built struct {
	State     *live.State
	Listeners []config.Listener // 이 ingest가 열 것(enabled·target_instance로 거른 뒤)
	Modules   []metrics.ModuleInfo
	// ContentMismatch는 server가 아는 콘텐츠 판과 이 빌드의 판이 다르다(경고만, ConfigSnapshot.content_schema_version).
	ContentMismatch bool
}

// Build는 스냅샷으로 한 판을 만든다. 아무것도 바꾸지 않는다. instance는 이 ingest의 이름이다(리스너 target_instance).
func (b *Base) Build(s *Snapshot, instance string) (*Built, *Failure) {
	rev := uint32(s.Revision) // validate가 범위를 봤다
	userTypes := map[string]uint32{}
	userDefaults := map[uint32]string{}
	for _, t := range s.DeviceTypes {
		userTypes[t.Name] = t.Code
		if t.DefaultLogTypeID != nil && !t.Retired {
			userDefaults[t.Code] = *t.DefaultLogTypeID
		}
	}
	bundles := make([]*mapcompile.Bundle, 0, len(s.LogTypes))
	userLogTypes := map[string]string{}
	var ps []Problem
	for i, lt := range s.LogTypes {
		name := lt.Name
		if name == "" {
			name = fmt.Sprintf("%s@v%d", lt.LogTypeID, lt.Version)
		}
		var head struct {
			ID string `json:"id"`
		}
		if err := json.Unmarshal(lt.Parser, &head); err != nil || head.ID == "" {
			ps = append(ps, Problem{Where: fmt.Sprintf("log_types[%d].parser", i), Reason: "파서 정의의 id를 읽을 수 없다"})
			continue
		}
		userLogTypes[lt.LogTypeID] = head.ID
		bundles = append(bundles, &mapcompile.Bundle{Name: name, LogTypeID: lt.LogTypeID, Parser: lt.Parser, LogSchema: lt.LogSchema,
			Mappings: lt.Mappings, Dictionaries: lt.Dictionaries, FieldIDs: lt.FieldIDs, ModuleIDs: lt.ModuleIDs})
	}
	if len(ps) > 0 {
		return nil, fail(ReasonInvalid, ps...)
	}
	cat, f := b.compile(rev, bundles, userTypes)
	if f != nil {
		return nil, f
	}
	res := b.newResolver(cat, userLogTypes, userDefaults)
	for code, id := range userDefaults {
		if _, ok := res.logTypes[id]; !ok {
			ps = append(ps, Problem{Where: fmt.Sprintf("device_types[code=%d]", code), Reason: fmt.Sprintf("기본 로그 유형 %q가 이 판에 없다", clip(id))})
		}
	}
	specs := make([]devtable.Spec, 0, len(s.Devices))
	for _, d := range s.Devices {
		sp := devtable.Spec{ID: d.ID, TenantID: d.TenantID, SiteID: d.SiteID, Name: d.Name, DeviceTypeCode: d.DeviceTypeCode,
			IdentMode: d.IdentMode, SourceIPs: d.Match.SourceIPs, Hostnames: d.Match.Hostnames, HeaderIDs: d.Match.HeaderIDs,
			AllowedSources: d.Match.AllowedSources, Enabled: d.Enabled}
		if d.LogTypeID != nil {
			sp.LogTypeID = *d.LogTypeID
		}
		if d.LogTypeIDs != nil {
			sp.LogTypeIDs, sp.ListGiven = *d.LogTypeIDs, true
		}
		if d.Timezone != nil {
			sp.Timezone = *d.Timezone
		}
		for _, t := range d.TokenHashes {
			sp.TokenSHA256 = append(sp.TokenSHA256, t.SHA256)
		}
		specs = append(specs, sp)
	}
	devs, probs := devtable.Build(specs, res)
	for _, p := range probs {
		ps = append(ps, Problem{Reason: p})
	}
	if len(ps) > 0 {
		return nil, fail(ReasonInvalid, ps...)
	}
	out := &Built{State: &live.State{Revision: s.Revision, Catalog: cat, Devices: devs},
		ContentMismatch: s.ContentSchemaVersion != uint64(b.Tables.SchemaVersion)}
	for _, l := range s.Listeners {
		if !l.Enabled || (l.TargetInstance != nil && *l.TargetInstance != instance) {
			continue
		}
		cl := config.Listener{ID: l.ID, Name: l.Name, Protocol: l.Protocol, Bind: l.Bind, Port: l.Port}
		if l.TLSProfile != nil {
			cl.TLSProfile = *l.TLSProfile
		}
		if l.RecvBufferBytes != nil {
			cl.RecvBufferBytes = int(*l.RecvBufferBytes)
		}
		out.Listeners = append(out.Listeners, cl)
	}
	out.Modules = moduleInfos(cat, b, userLogTypes)
	return out, nil
}

// compile은 로그 유형 표를 만든다. 사용자 로그 유형이 없으면 컴파일러 기준(Ref) 없이 콘텐츠 팩 표의 리비전만 바꾼다.
func (b *Base) compile(rev uint32, bundles []*mapcompile.Bundle, userTypes map[string]uint32) (*catalog.Catalog, *Failure) {
	if b.Ref == nil {
		if len(bundles) > 0 {
			return nil, fail(ReasonCompileFailed, Problem{Where: "log_types",
				Reason: "콘텐츠 팩 디렉터리(" + config.KeyContentDir + ")를 설정하지 않아 사용자 로그 유형을 컴파일할 수 없다"})
		}
		t := b.Tables
		t.SchemaVersion = rev
		if len(userTypes) > 0 {
			merged := make(map[string]uint32, len(t.DeviceTypes)+len(userTypes))
			for k, v := range t.DeviceTypes {
				merged[k] = v
			}
			for k, v := range userTypes {
				if _, dup := merged[k]; dup {
					return nil, fail(ReasonInvalid, Problem{Where: "device_types", Reason: fmt.Sprintf("이름 %q가 내장 장비 유형과 겹친다", clip(k))})
				}
				merged[k] = v
			}
			t.DeviceTypes = merged
		}
		cat, err := catalog.BuildFrom(t)
		if err != nil {
			return nil, fail(ReasonInternal, Problem{Reason: err.Error()})
		}
		return cat, nil
	}
	cat, err := mapcompile.Build(b.Ref, b.Tables, rev, bundles, userTypes)
	if err != nil {
		var me *mapcompile.Error
		if errors.As(err, &me) {
			ps := make([]Problem, 0, len(me.Problems))
			for _, p := range me.Problems {
				ps = append(ps, Problem{Where: p.Where, Reason: p.Reason})
			}
			return nil, fail(ReasonCompileFailed, ps...)
		}
		return nil, fail(ReasonCompileFailed, Problem{Reason: err.Error()})
	}
	return cat, nil
}

// moduleInfos는 by_module 행의 설명이다. 사용자 모듈의 로그 유형은 그 파서를 가진 묶음의 log_type_id다.
func moduleInfos(cat *catalog.Catalog, b *Base, userLogTypes map[string]string) []metrics.ModuleInfo {
	byParser := map[string]string{}
	for lt, pid := range userLogTypes {
		byParser[pid] = lt
	}
	out := make([]metrics.ModuleInfo, 0, len(cat.Modules))
	for _, m := range cat.Modules {
		mi := metrics.ModuleInfo{ID: m.ID, Label: m.Key, Origin: "content", LogTypeID: m.Parser.ID}
		if m.ID >= mapcompile.UserIDFrom {
			mi.Origin, mi.LogTypeID = "user", byParser[m.Parser.ID]
		}
		out = append(out, mi)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].ID < out[j].ID })
	return out
}

// Seed는 첫 기동 씨앗으로 한 판을 만든다(§4.7 5단계): 설정 파일의 씨앗 리스너와, 있으면 씨앗 장비. 리비전은 콘텐츠
// schema_version이다(ConfigApplyState.applied_revision).
//
// 씨앗 장비를 식별에 쓰는 것은 §4.7 5단계 문구("모든 출발지를 미등록으로")보다 넓다 — server 없이 띄우는 개발·벤치가
// 파일만으로 파싱하게 한다(IC-D10 "개발·벤치는 파일로 바로 뜨고"). 스냅샷을 하나라도 적용하면 씨앗은 무시된다.
func (b *Base) Seed(cfg *config.Config) (*Built, error) {
	cat := b.Catalog
	res := b.newResolver(cat, nil, nil)
	specs := make([]devtable.Spec, 0, len(cfg.Devices))
	for i, d := range cfg.Devices {
		code, ok := cat.DeviceTypeCode(d.DeviceType)
		if !ok {
			return nil, fmt.Errorf("씨앗 devices[%d]: 모르는 장비 유형 %q", i, d.DeviceType)
		}
		specs = append(specs, devtable.Spec{ID: d.ID, TenantID: d.TenantID, SiteID: d.SiteID, Name: d.Name, DeviceTypeCode: code,
			IdentMode: d.IdentMode, SourceIPs: d.SourceIPs, Hostnames: d.Hostnames, AllowedSources: d.AllowedSources,
			LogTypeID: d.LogTypeID, Timezone: d.Timezone, TokenSHA256: d.TokenSHA256, Enabled: true})
	}
	devs, probs := devtable.Build(specs, res)
	if len(probs) > 0 {
		return nil, fmt.Errorf("씨앗 장비: %v", probs)
	}
	out := &Built{State: &live.State{Revision: uint64(cat.SchemaVersion), Catalog: cat, Devices: devs},
		Modules: moduleInfos(cat, b, nil)}
	for _, l := range cfg.Listeners {
		if l.IsEnabled() {
			out.Listeners = append(out.Listeners, l)
		}
	}
	return out, nil
}
