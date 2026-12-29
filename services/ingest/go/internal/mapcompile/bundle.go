package mapcompile

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// Bundle은 사용자 등록 묶음 하나다(로그 유형 하나의 활성 버전). 문서마다 schema/의 같은 파일과 같은 JSON 형식이다
// (ADR-0011 §9-1: 등록 매핑은 콘텐츠와 같은 형식).
//
// 번호(module_id, field_id)는 server 메타데이터 저장소의 대장이 발급해 함께 보낸다(ADR-0011 §9-5). ingest는 번호를
// 만들지 않고 범위·겹침만 검사한다.
//
// 이 구조체는 ingest 안의 입력 모양이다. server → ingest 전달 형식(끌어오기·밀어넣기, 묶는 봉투)은 아직 정해지지 않았다
// (docs/plan/tasks/D3.md 결과 절 남은 문제).
type Bundle struct {
	// Name은 진단용 이름이다(로그 유형 id·버전 등). 이유 목록의 위치 앞에 붙는다.
	Name string
	// LogTypeID는 이 묶음의 로그 유형 ID다(스냅샷 LogTypeBundle.log_type_id). 다른 묶음의 parser.format_of가 이 값으로 주인을
	// 가리킨다(S33). 비면 주인이 될 수 없다.
	LogTypeID string
	// Parser는 파서 정의 하나다(schema/parsers/<id>.json 형식). 등록 묶음의 모든 모듈이 이 파서를 쓴다.
	Parser json.RawMessage
	// LogSchema는 원천 칸 목록이다(schema/log-schema.json 형식: {모듈 키: {logId, fields[...]}}). 모듈 순서가 출력 순서다.
	LogSchema json.RawMessage
	// Mappings는 모듈마다 하나인 매핑이다(schema/model/mappings/<모듈>.json 형식, ocsf 블록 포함).
	Mappings []json.RawMessage
	// Dictionaries는 묶음이 더하는 코드값 사전이다(schema/dictionaries/<이름>.json 형식). 콘텐츠 팩 사전도 쓸 수 있다.
	Dictionaries []json.RawMessage
	// FieldIDs는 field_id 대장이다(schema/model/field-ids.json 형식: module_device_blocks + entries).
	// 키는 '<모듈>.<칸>'과 '<모듈>.raw.<칸>'이다.
	FieldIDs json.RawMessage
	// ModuleIDs는 module_id 대장이다(schema/dictionaries/module-id.json 형식: modules[]).
	ModuleIDs json.RawMessage

	// owner는 parser.format_of의 주인 정의다. Build가 풀어 둔다(CompileBundle만 부르면 nil — format_of 묶음은 실패한다).
	owner *schemagen.Parser
}

func (b *Bundle) size() int {
	n := len(b.Parser) + len(b.LogSchema) + len(b.FieldIDs) + len(b.ModuleIDs)
	for _, d := range b.Mappings {
		n += len(d)
	}
	for _, d := range b.Dictionaries {
		n += len(d)
	}
	return n
}

// CompileBundle은 등록 묶음 하나를 표로 컴파일한다. 실패하면 *Error(이유 목록)다.
//
// 데이터 경로가 아니다(적용할 때 한 번). Reference는 읽기만 하므로 여러 고루틴이 함께 불러도 된다.
func (r *Reference) CompileBundle(b *Bundle) (*Compiled, error) {
	var ps problems
	name := b.Name
	if name == "" {
		name = "등록 묶음"
	}
	if n := b.size(); n > MaxBundleBytes {
		ps.add(name, "묶음 크기 %d바이트가 상한 %d를 넘는다", n, MaxBundleBytes)
		return nil, ps.err()
	}
	u := &unit{name: name, origin: originUser, parsers: map[string]*schemagen.Parser{}, source: map[string]*sourceModule{},
		mappings: map[string]*mappingDoc{}, dicts: map[string]*dictTable{}}
	if p := readParser(b.Parser, name+" / parser", MaxDocumentBytes, true, b.owner, &ps); p != nil {
		u.parsers[p.ID] = p
		u.parserIDs = []string{p.ID}
		if b.owner != nil {
			u.formatOf = map[string]string{p.ID: b.owner.ID}
		}
	}
	r.readBundleSource(b, u, &ps)
	r.readBundleMappings(b, u, &ps)
	r.readBundleDicts(b, u, &ps)
	u.fieldIDs = parseFieldLedger(b.FieldIDs, name+" / field_ids", MaxDocumentBytes, &ps)
	u.moduleIDs = parseModuleLedger(b.ModuleIDs, name+" / module_ids", MaxDocumentBytes, &ps)
	if !ps.empty() {
		return nil, ps.err()
	}
	out := r.compile(u, &ps)
	if err := ps.err(); err != nil {
		return nil, err
	}
	return out, nil
}

func (r *Reference) readBundleSource(b *Bundle, u *unit, ps *problems) {
	where := u.name + " / log_schema"
	if len(b.LogSchema) > MaxDocumentBytes {
		ps.add(where, "문서 크기가 상한 %d를 넘는다", MaxDocumentBytes)
		return
	}
	keys, err := orderedKeys(b.LogSchema)
	if err != nil {
		ps.add(where, "JSON 객체가 아니다: %v", err)
		return
	}
	var modules map[string]json.RawMessage
	if err := decodeDoc(b.LogSchema, &modules, MaxDocumentBytes); err != nil {
		ps.add(where, "%v", err)
		return
	}
	if len(keys) == 0 || len(keys) > MaxModulesPerBundle {
		ps.add(where, "모듈 수 %d는 1~%d여야 한다", len(keys), MaxModulesPerBundle)
		return
	}
	for _, key := range keys {
		if !validID(key) {
			ps.add(where, "모듈 키 %s는 1~%d바이트 [A-Za-z0-9_-]다", quote(key), MaxIDBytes)
			continue
		}
		if _, dup := u.source[key]; dup {
			ps.add(where, "모듈 키 %s가 두 번 있다", key)
			continue
		}
		if m := readSourceModule(key, modules[key], where+" / "+key, true, ps); m != nil {
			u.source[key] = m
			u.moduleKeys = append(u.moduleKeys, key)
		}
	}
}

func (r *Reference) readBundleMappings(b *Bundle, u *unit, ps *problems) {
	where := u.name + " / mappings"
	if len(b.Mappings) == 0 || len(b.Mappings) > MaxModulesPerBundle {
		ps.add(where, "매핑 수 %d는 1~%d여야 한다", len(b.Mappings), MaxModulesPerBundle)
		return
	}
	for i, raw := range b.Mappings {
		m := readMapping(raw, fmt.Sprintf("%s[%d]", where, i), MaxDocumentBytes, true, ps)
		if m == nil {
			continue
		}
		if _, dup := u.mappings[m.module]; dup {
			ps.add(where, "모듈 %s의 매핑이 둘이다", quote(m.module))
			continue
		}
		if _, ok := u.source[m.module]; !ok {
			ps.add(where, "매핑의 모듈 %s가 log_schema에 없다", quote(m.module))
			continue
		}
		u.mappings[m.module] = m
	}
}

func (r *Reference) readBundleDicts(b *Bundle, u *unit, ps *problems) {
	where := u.name + " / dictionaries"
	for name, t := range r.dicts {
		u.dicts[name] = t
	}
	count := 0
	for i, raw := range b.Dictionaries {
		w := fmt.Sprintf("%s[%d]", where, i)
		var file dictFileJSON
		if err := decodeDoc(raw, &file, MaxDocumentBytes); err != nil {
			ps.add(w, "%v", err)
			continue
		}
		for _, t := range dictTablesOf(&file, w, MaxDictEntries, ps) {
			count++
			switch {
			case count > MaxDictTables:
				ps.add(w, "사전 표 수가 상한 %d를 넘는다", MaxDictTables)
				return
			case !validID(t.name):
				// 점은 쓰지 않는다 — 파생 사전 이름(<사전>.<대상>)과 겹치지 않게 한다.
				ps.add(w, "사전 이름 %s는 1~%d바이트 [A-Za-z0-9_-]다", quote(t.name), MaxIDBytes)
			case u.dicts[t.name] != nil:
				ps.add(w, "사전 이름 %s가 콘텐츠 팩 사전 또는 묶음의 다른 사전과 겹친다", t.name)
			default:
				u.dicts[t.name] = t
				u.ownDicts = append(u.ownDicts, t.name)
			}
		}
	}
}

// CompileContent는 콘텐츠 팩(schema/) 자체를 같은 컴파일러로 표로 만든다. 결과는 생성물(schemagen)과 같아야 한다
// (TestContentMatchesGenerated) — 실행 중 표와 생성 코드가 같은 규칙에서 나온다는 증거다(ADR-0011 §9-2).
func (r *Reference) CompileContent() (*Compiled, error) {
	var ps problems
	u := &unit{name: "콘텐츠 팩", origin: originContent, parsers: map[string]*schemagen.Parser{},
		source: map[string]*sourceModule{}, mappings: map[string]*mappingDoc{}, dicts: r.dicts,
		fieldIDs: r.fieldLedger, moduleIDs: r.moduleLedger}
	u.ownDicts = dataKeys(r.dicts)
	r.readContentParsers(u, &ps)
	r.readContentSource(u, &ps)
	r.readContentMappings(u, &ps)
	if !ps.empty() {
		return nil, ps.err()
	}
	out := r.compile(u, &ps)
	if err := ps.err(); err != nil {
		return nil, err
	}
	return out, nil
}

func (r *Reference) readContentParsers(u *unit, ps *problems) {
	entries, err := os.ReadDir(r.path("parsers"))
	if err != nil {
		ps.add("parsers", "%v", err)
		return
	}
	names := make([]string, 0, len(entries))
	for _, e := range entries {
		if strings.HasSuffix(e.Name(), ".json") && e.Name() != "parse-rules.json" {
			names = append(names, e.Name())
		}
	}
	sort.Strings(names)
	for _, name := range names {
		raw, err := os.ReadFile(r.path("parsers", name))
		if err != nil {
			ps.add(name, "%v", err)
			continue
		}
		if p := readParser(raw, name, contentFileLimit, false, nil, ps); p != nil {
			u.parsers[p.ID] = p
			u.parserIDs = append(u.parserIDs, p.ID)
		}
	}
}

func (r *Reference) readContentSource(u *unit, ps *problems) {
	var modules map[string]json.RawMessage
	if err := readFile(r.path("log-schema.json"), &modules, contentFileLimit); err != nil {
		ps.add("log-schema.json", "%v", err)
		return
	}
	for _, key := range r.pocModules {
		raw, ok := modules[key]
		if !ok {
			ps.add("log-schema.json", "PoC 모듈 %s가 없다", key)
			continue
		}
		if m := readSourceModule(key, raw, "log-schema.json / "+key, false, ps); m != nil {
			u.source[key] = m
			u.moduleKeys = append(u.moduleKeys, key)
		}
	}
}

func (r *Reference) readContentMappings(u *unit, ps *problems) {
	dir := r.path("model", "mappings")
	entries, err := os.ReadDir(dir)
	if err != nil {
		ps.add("model/mappings", "%v", err)
		return
	}
	for _, e := range entries {
		if !strings.HasSuffix(e.Name(), ".json") {
			continue
		}
		raw, err := os.ReadFile(filepath.Join(dir, e.Name())) // #nosec G304 -- 콘텐츠 디렉터리의 파일 목록이다
		if err != nil {
			ps.add(e.Name(), "%v", err)
			continue
		}
		if m := readMapping(raw, e.Name(), contentFileLimit, false, ps); m != nil {
			u.mappings[m.module] = m
		}
	}
}
