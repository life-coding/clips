// 적용: 활성 등록 묶음 전체를 컴파일해 콘텐츠 팩 표와 합치고, 다 만든 뒤 참조 하나를 바꾼다(ADR-0011 §9-3).

package mapcompile

import (
	"encoding/json"
	"errors"
	"fmt"
	"reflect"
	"sync"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
)

// Merge는 기본 표(콘텐츠 팩)에 컴파일 결과들을 더한 새 표를 만든다. base는 바꾸지 않는다. revision은 새 표의
// schema_version이다(전역 리비전, ADR-0011 미결정 6의 결정).
//
// 겹침은 거절한다: 파서 id, 선택 키(장비 종류, 포맷 버전), module_id, 모듈 키, field_id, 이름은 같은데 내용이 다른 사전.
func Merge(base catalog.Tables, revision uint32, compiled []*Compiled) (catalog.Tables, error) {
	var ps problems
	t := catalog.Tables{
		SchemaVersion: revision,
		DeviceTypes:   base.DeviceTypes,
		Parsers:       append([]schemagen.Parser{}, base.Parsers...),
		Modules:       append([]schemagen.Module{}, base.Modules...),
		Columns:       make(map[schemagen.ModuleID][]schemagen.Column, len(base.Columns)),
		Mappings:      make(map[schemagen.ModuleID][]schemagen.Mapping, len(base.Mappings)),
		IntDicts:      make(map[string]schemagen.IntDict, len(base.IntDicts)),
		StringDicts:   make(map[string]schemagen.StringDict, len(base.StringDicts)),
		Expands:       make(map[schemagen.ModuleID]schemagen.Expand, len(base.Expands)),
	}
	for k, v := range base.Expands {
		t.Expands[k] = v
	}
	for k, v := range base.Columns {
		t.Columns[k] = v
	}
	for k, v := range base.Mappings {
		t.Mappings[k] = v
	}
	for k, v := range base.IntDicts {
		t.IntDicts[k] = v
	}
	for k, v := range base.StringDicts {
		t.StringDicts[k] = v
	}
	moduleIDs, moduleKeys := map[schemagen.ModuleID]string{}, map[string]bool{}
	for _, m := range base.Modules {
		moduleIDs[m.ID], moduleKeys[m.Key] = m.Key, true
	}
	fieldOwners := map[schemagen.FieldID]string{}
	for _, c := range compiled {
		for _, p := range c.Parsers {
			_, borrowed := c.FormatOf[p.ID]
			mergeParser(&t, p, c.Name, borrowed, &ps)
		}
		for id, owner := range c.FormatOf {
			if t.FormatOf == nil {
				t.FormatOf = map[string]string{}
			}
			t.FormatOf[id] = owner
		}
		for _, m := range c.Modules {
			if owner, dup := moduleIDs[m.ID]; dup {
				ps.add(c.Name+" / "+m.Key, "module_id %d가 모듈 %s와 겹친다", m.ID, quote(owner))
				continue
			}
			if moduleKeys[m.Key] {
				ps.add(c.Name+" / "+m.Key, "모듈 키가 다른 모듈과 겹친다")
				continue
			}
			moduleIDs[m.ID], moduleKeys[m.Key] = m.Key, true
			t.Modules = append(t.Modules, m)
			t.Columns[m.ID], t.Mappings[m.ID] = c.Columns[m.ID], c.Mappings[m.ID]
			if e, ok := c.Expands[m.ID]; ok {
				t.Expands[m.ID] = e
			}
		}
		for id, key := range c.fieldIDs {
			if owner, dup := fieldOwners[id]; dup {
				ps.add(c.Name, "field_id %d가 %s와 %s에 겹친다", id, quote(owner), quote(key))
			}
			fieldOwners[id] = c.Name + " / " + key
		}
		for name, d := range c.IntDicts {
			if prev, dup := t.IntDicts[name]; dup && !reflect.DeepEqual(prev, d) {
				ps.add(c.Name, "사전 %s가 이미 있고 내용이 다르다", name)
				continue
			}
			t.IntDicts[name] = d
		}
		for name, d := range c.StringDicts {
			if prev, dup := t.StringDicts[name]; dup && !reflect.DeepEqual(prev, d) {
				ps.add(c.Name, "사전 %s가 이미 있고 내용이 다르다", name)
				continue
			}
			t.StringDicts[name] = d
		}
	}
	if err := ps.err(); err != nil {
		return catalog.Tables{}, err
	}
	return t, nil
}

// mergeParser는 파서 하나를 표에 더한다. borrowed(format_of 정의)면 선택 키 겹침을 보지 않는다 — 장비 유형·포맷 버전으로
// 고르는 정의가 아니라 장비 목록이 붙이는 정의이고, 주인과 같은 포맷 버전을 그대로 갖는 것이 정상이다(S33 §4.12).
func mergeParser(t *catalog.Tables, p schemagen.Parser, name string, borrowed bool, ps *problems) {
	for i := range t.Parsers {
		q := &t.Parsers[i]
		if q.ID == p.ID {
			ps.add(name, "파서 id %s가 이미 있다", quote(p.ID))
			return
		}
		if borrowed || q.FormatVersion != p.FormatVersion {
			continue
		}
		if p.ShapeGroup != "" && q.ShapeGroup == p.ShapeGroup {
			// 같은 형식 묶음의 정의는 선택 키가 같아도 된다 — 줄마다 묶음이 고른다(S16). 묶음 규칙은 catalog가 본다.
			continue
		}
		for _, a := range q.DeviceTypes {
			if contains(p.DeviceTypes, a) {
				// 선택 키(장비 종류, 포맷 버전)가 같으면 수신기가 파서를 하나로 고를 수 없다(catalog.ParserFor).
				ps.add(name, "파서 %s의 선택 키(%s, %s)가 파서 %s와 겹친다", p.ID, a, quote(p.FormatVersion), q.ID)
				return
			}
		}
	}
	t.Parsers = append(t.Parsers, p)
}

// ErrStaleRevision은 지금보다 오래된(같은) 리비전을 적용하려 한 것이다.
var ErrStaleRevision = errors.New("적용하려는 리비전이 지금 리비전보다 크지 않다")

// Applier는 server가 보낸 활성 매핑 집합을 컴파일해 바꿔 끼운다.
//
// 스레드 안전: Apply는 잠금 하나로 줄 세운다(리비전이 거꾸로 적용되지 않게). 파싱 일꾼은 Applier를 보지 않고
// catalog.Active만 Load한다.
type Applier struct {
	mu       sync.Mutex
	ref      *Reference
	base     catalog.Tables
	active   *catalog.Active
	revision uint32
}

// NewApplier는 적용기를 만든다. base는 콘텐츠 팩 표(보통 catalog.Generated()), active는 파이프라인이 읽는 참조다.
// 지금 리비전은 active가 가리키는 표의 SchemaVersion이다.
func NewApplier(ref *Reference, base catalog.Tables, active *catalog.Active) *Applier {
	return &Applier{ref: ref, base: base, active: active, revision: active.Load().SchemaVersion}
}

// Revision은 지금 적용된 전역 리비전이다.
func (a *Applier) Revision() uint32 {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.revision
}

// Apply는 활성 등록 묶음 **전체**를 컴파일해 새 표를 만들고, 다 만든 뒤에 active를 바꾼다(copy-on-write). 실패하면
// 이유 목록(*Error) 또는 ErrStaleRevision을 돌려주고 앞 표를 그대로 둔다.
//
// revision은 server가 매긴 전역 리비전이다(ADR-0011 미결정 6의 결정: 적용할 때마다 1 오른다). 지금보다 커야 한다 —
// 늦게 도착한 앞 리비전이 새 표를 덮지 않게 한다. 새 표 뒤에 만든 레코드의 schema_version이 이 값이다.
//
// 되돌리기는 앞 버전의 묶음을 새 리비전으로 다시 Apply하는 것이다. 이미 저장된 레코드는 다시 처리하지 않는다
// (ADR-0011 §9-6). 이미 Load한 배치는 앞 표로 끝까지 간다.
func (a *Applier) Apply(revision uint32, bundles []*Bundle) (*catalog.Catalog, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if revision <= a.revision {
		return nil, fmt.Errorf("%w: 지금 %d, 받은 %d", ErrStaleRevision, a.revision, revision)
	}
	cat, err := Build(a.ref, a.base, revision, bundles, nil)
	if err != nil {
		return nil, err
	}
	a.active.Store(cat)
	a.revision = revision
	return cat, nil
}

// Build는 활성 등록 묶음 **전체**를 컴파일해 콘텐츠 팩 표(base)와 합친 새 표를 만든다. 아무것도 바꾸지 않는다 — 참조 교체와
// 리비전 순서는 호출자 몫이다(설정 스냅샷 적용은 로그 유형 표와 장비 표를 한 번에 바꾼다, docs/spec/ingest-config.md §4.6).
//
// userDeviceTypes는 사용자 정의 장비 유형(이름 → 코드 1000+)이다(D3 남은 문제 5). 묶음의 파서 정의가 이 이름을 쓸 수 있고, 표의
// 장비 유형 이름·코드에도 더해진다. 콘텐츠 팩 이름과 겹치면 거절한다. 실패하면 *Error(이유 목록)다.
func Build(ref *Reference, base catalog.Tables, revision uint32, bundles []*Bundle, userDeviceTypes map[string]uint32) (*catalog.Catalog, error) {
	if len(bundles) > MaxActiveBundles {
		return nil, &Error{Problems: []Problem{{Where: "적용", Reason: fmt.Sprintf("활성 묶음 %d개가 상한 %d를 넘는다", len(bundles), MaxActiveBundles)}}}
	}
	if len(userDeviceTypes) > 0 {
		var ps problems
		merged := make(map[string]uint32, len(base.DeviceTypes)+len(userDeviceTypes))
		codes := map[uint32]string{}
		for name, code := range base.DeviceTypes {
			merged[name], codes[code] = code, name
		}
		for name, code := range userDeviceTypes {
			if prev, dup := merged[name]; dup {
				ps.add("device_types", "장비 유형 이름 %s가 코드 %d와 겹친다", quote(name), prev)
				continue
			}
			if prev, dup := codes[code]; dup {
				ps.add("device_types", "장비 유형 코드 %d가 %s와 겹친다", code, quote(prev))
				continue
			}
			merged[name], codes[code] = code, name
		}
		if err := ps.err(); err != nil {
			return nil, err
		}
		base.DeviceTypes = merged
		ref = ref.withDeviceTypes(merged)
	}
	compiled := make([]*Compiled, 0, len(bundles))
	var all problems
	compileOne := func(b *Bundle) (*Compiled, error) {
		c, err := ref.CompileBundle(b)
		if err != nil {
			var ce *Error
			if errors.As(err, &ce) {
				for _, p := range ce.Problems {
					all.add(p.Where, "%s", p.Reason)
				}
				return nil, nil
			}
			return nil, err
		}
		compiled = append(compiled, c)
		return c, nil
	}
	// format_of(S33)는 주인의 형식을 옮겨 적으므로 주인을 먼저 컴파일한다: 1단계는 자기 형식을 가진 묶음, 2단계는 format_of 묶음.
	// 주인이 format_of면(사슬) 주인을 찾지 못한 것으로 본다 — 형식의 원본은 하나다.
	formatOf := make([]string, len(bundles))
	owners := map[string]*schemagen.Parser{} // 로그 유형 ID → 컴파일한 주인 정의
	for i, b := range bundles {
		formatOf[i] = peekFormatOf(b.Parser)
		if formatOf[i] != "" {
			continue
		}
		c, err := compileOne(b)
		if err != nil {
			return nil, err
		}
		if c != nil && b.LogTypeID != "" && len(c.Parsers) == 1 {
			owners[b.LogTypeID] = &c.Parsers[0]
		}
	}
	for i, b := range bundles {
		if formatOf[i] == "" {
			continue
		}
		owner := owners[formatOf[i]]
		if owner == nil {
			owner = baseParser(base, formatOf[i])
		}
		nb := *b
		nb.owner = owner
		if _, err := compileOne(&nb); err != nil {
			return nil, err
		}
	}
	if err := all.err(); err != nil {
		return nil, err
	}
	tables, err := Merge(base, revision, compiled)
	if err != nil {
		return nil, err
	}
	cat, err := catalog.BuildFrom(tables)
	if err != nil {
		// 컴파일러 검사를 지나고도 표끼리 어긋난다면 컴파일러의 빈틈이다. 그래도 적용하지 않는다.
		return nil, &Error{Problems: []Problem{{Where: "표 조립", Reason: err.Error()}}}
	}
	return cat, nil
}

// peekFormatOf는 파서 정의의 format_of 값만 미리 읽는다. 읽을 수 없거나 크면 빈 값 — 그 묶음은 CompileBundle이 이유와 함께 거절한다.
func peekFormatOf(raw []byte) string {
	if len(raw) == 0 || len(raw) > MaxDocumentBytes {
		return ""
	}
	var head struct {
		FormatOf *string `json:"format_of"`
	}
	if err := json.Unmarshal(raw, &head); err != nil || head.FormatOf == nil {
		return ""
	}
	if *head.FormatOf == "" {
		// 빈 주인은 "주인이 이 판에 없다"로 거절되게 표시만 남긴다.
		return "\x00"
	}
	return *head.FormatOf
}

// baseParser는 콘텐츠 팩 파서를 id로 찾는다(기본 제공 주인은 파서 id다). 없으면 nil.
func baseParser(base catalog.Tables, id string) *schemagen.Parser {
	for i := range base.Parsers {
		if base.Parsers[i].ID == id {
			return &base.Parsers[i]
		}
	}
	return nil
}
