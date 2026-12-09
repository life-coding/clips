// 콘텐츠 팩(schema/)에서 컴파일러가 기준으로 쓰는 것: 표준 타입, 공통·카테고리 필드, 사전, OCSF, 빌드 번호 대장.

package mapcompile

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// Reference는 콘텐츠 팩 하나(schema/ 디렉터리)를 읽은 것이다. 등록 묶음은 이 위에서만 컴파일된다 — 사용자는 공통·
// 카테고리 필드, 표준 타입, OCSF 스냅샷, 기본 사전을 바꿀 수 없다(ADR-0011 §9-4).
//
// 만든 뒤 바뀌지 않으므로 여러 고루틴이 함께 읽어도 된다.
type Reference struct {
	dir string
	// SchemaVersion은 콘텐츠 팩 버전이다(registry.json). 전역 리비전의 바닥이다(ADR-0011 미결정 6의 결정).
	SchemaVersion uint32

	ocsfVersion      string
	pocModules       []string
	notations        map[string]schemagen.FieldType
	notationFormats  map[string]string
	overrides        map[string]schemagen.FieldType // "<모듈>.<칸>" → 타입. 콘텐츠 팩 모듈에만 쓴다
	collations       map[schemagen.FieldType]string
	normalizers      map[schemagen.FieldType]string
	common           []*modelField
	commonByName     map[string]*modelField
	categories       map[string]*categoryDef
	moduleCategories map[string]string
	reserved         map[string]bool   // 장비 칸이 질의 이름으로 그대로 쓸 수 없는 이름
	aliases          map[string]string // 별칭 → 대상(손으로 쓴 것 + 자동 별칭, field-index.json)
	timeFormats      map[string]schemagen.TimeFormat
	dicts            map[string]*dictTable
	actionCodes      map[string][2]int64 // action 라벨 → (action_id, disposition_id)
	deviceTypes      map[string]uint32
	retiredDevices   []uint32
	fieldLedger      *fieldLedger
	moduleLedger     *moduleLedger
	ocsf             *ocsfSchema
}

// modelField는 공통·카테고리 필드 하나다(Java ModelField).
type modelField struct {
	name     string
	typ      schemagen.FieldType
	inHeader bool // Journal 헤더 칸이다(event_time 등). 매핑으로 채울 수 있는 헤더 칸은 event_time뿐이다
	enum     []string
	ocsfPath string
	id       schemagen.FieldID
}

// categoryDef는 카테고리 하나다.
type categoryDef struct {
	name        string
	fields      map[string]*modelField
	ocsfClasses map[int]bool
}

// dictTable은 코드값 사전 표 하나다(Java Dictionaries.Table).
type dictTable struct {
	name            string
	targetField     string
	caseInsensitive bool
	values          map[string]string
}

func (d *dictTable) equal(o *dictTable) bool {
	if d.name != o.name || d.targetField != o.targetField || d.caseInsensitive != o.caseInsensitive || len(d.values) != len(o.values) {
		return false
	}
	for k, v := range d.values {
		if ov, ok := o.values[k]; !ok || ov != v {
			return false
		}
	}
	return true
}

// headerOnlyNames는 Journal 최상위 필드 중 공통 필드 이름과 다른 것이다(Java Registry.HEADER_ONLY_NAMES).
var headerOnlyNames = []string{"event_time_us", "recv_time_us", "schema_version", "flags", "raw", "fields"}

// classificationFields는 매핑의 common에 직접 쓰지 않고 ocsf 블록에서 만드는 분류 필드다(Java OcsfClassification).
var classificationFields = map[string]bool{
	"class_uid": true, "category_uid": true, "activity_id": true, "type_uid": true,
	"status_id": true, "action_id": true, "disposition_id": true,
}

// wireTypes는 표준 타입 이름 → 생성 코드의 타입이다(schema/types.json standard_types, spec/journal/README.md §2).
var wireTypes = map[string]schemagen.FieldType{
	"string": schemagen.TypeString, "int32": schemagen.TypeInt32, "int64": schemagen.TypeInt64,
	"double": schemagen.TypeDouble, "bool": schemagen.TypeBool, "ip": schemagen.TypeIP,
	"country": schemagen.TypeCountry, "timestamp": schemagen.TypeTimestamp,
	"string[]": schemagen.TypeStringList, "int64[]": schemagen.TypeInt64List,
}

var timeFormatNames = map[string]schemagen.TimeFormat{
	"epoch_s": schemagen.TimeFormatEpochS, "epoch_ms": schemagen.TimeFormatEpochMs,
	"yyyymmdd_hhmmss": schemagen.TimeFormatYYYYMMDDHHMMSS, "basic_iso_ms": schemagen.TimeFormatBasicISOMs,
}

// 사전 디렉터리에서 모양이 달라 사전 표로 읽지 않는 파일(Java Dictionaries.OTHER_SHAPED_FILES).
var otherShapedDictFiles = map[string]bool{
	"device-type.json": true, "module-id.json": true, "display.json": true, "action-ocsf.json": true,
}

// LoadReference는 콘텐츠 팩 디렉터리(schema/)를 읽는다. 빌드 시 생성기가 이미 검사한 콘텐츠지만, 컴파일러가 기대는
// 모양(OCSF 경로, 사전, 대장)이 맞는지 다시 본다 — 어긋나면 실행 중 검사가 빌드와 다른 답을 낸다.
//
// 기동·적용 경로에서 한 번 부른다. 데이터 경로가 아니다.
func LoadReference(schemaDir string) (*Reference, error) {
	r := &Reference{dir: schemaDir}
	steps := []func() error{r.loadRegistry, r.loadTypes, r.loadModel, r.loadAliases, r.loadTransforms,
		r.loadDictionaries, r.loadDeviceTypes, r.loadLedgers, r.loadOcsf, r.checkModelPaths, r.loadActionTable}
	for _, step := range steps {
		if err := step(); err != nil {
			return nil, fmt.Errorf("콘텐츠 팩 %s: %w", schemaDir, err)
		}
	}
	return r, nil
}

// withDeviceTypes는 장비 유형 표만 바꾼 얕은 사본이다. 나머지 표는 읽기 전용이라 함께 쓴다.
func (r *Reference) withDeviceTypes(types map[string]uint32) *Reference {
	c := *r
	c.deviceTypes = types
	return &c
}

func (r *Reference) path(parts ...string) string {
	return filepath.Join(append([]string{r.dir}, parts...)...)
}

func (r *Reference) loadRegistry() error {
	var reg struct {
		SchemaVersion uint32   `json:"schema_version"`
		OcsfVersion   string   `json:"ocsf_version"`
		PocModules    []string `json:"poc_modules"`
	}
	if err := readFile(r.path("registry.json"), &reg, contentFileLimit); err != nil {
		return err
	}
	if reg.SchemaVersion == 0 || reg.OcsfVersion == "" || len(reg.PocModules) == 0 {
		return fmt.Errorf("registry.json에 schema_version·ocsf_version·poc_modules가 있어야 한다")
	}
	r.SchemaVersion, r.ocsfVersion, r.pocModules = reg.SchemaVersion, reg.OcsfVersion, reg.PocModules
	return nil
}

func (r *Reference) loadTypes() error {
	var types struct {
		Standard map[string]struct {
			Collation string `json:"default_collation"`
			Normalize string `json:"normalize"`
		} `json:"standard_types"`
		NotationMap     map[string]json.RawMessage `json:"notation_map"`
		NotationFormats map[string]json.RawMessage `json:"notation_formats"`
	}
	if err := readFile(r.path("types.json"), &types, contentFileLimit); err != nil {
		return err
	}
	r.collations, r.normalizers = map[schemagen.FieldType]string{}, map[schemagen.FieldType]string{}
	for name, st := range types.Standard {
		t, ok := wireTypes[name]
		if !ok {
			return fmt.Errorf("types.json: 모르는 표준 타입 %s", quote(name))
		}
		r.collations[t] = st.Collation
		if r.collations[t] == "" {
			r.collations[t] = "n/a"
		}
		r.normalizers[t] = st.Normalize
	}
	if len(r.collations) != len(wireTypes) {
		return fmt.Errorf("types.json의 standard_types가 표준 타입 전체를 덮지 않는다")
	}
	r.notations = map[string]schemagen.FieldType{}
	for _, notation := range dataKeys(types.NotationMap) {
		wire, err := textOf(types.NotationMap[notation])
		if err != nil {
			return fmt.Errorf("types.json notation_map %s: %w", notation, err)
		}
		t, ok := wireTypes[wire]
		if !ok {
			return fmt.Errorf("types.json notation_map %s: 표준 타입이 아니다 %s", notation, quote(wire))
		}
		r.notations[notation] = t
	}
	r.notationFormats = map[string]string{}
	for _, notation := range dataKeys(types.NotationFormats) {
		f, err := textOf(types.NotationFormats[notation])
		if err != nil {
			return err
		}
		r.notationFormats[notation] = f
	}

	var overrides struct {
		Overrides []struct {
			Module string `json:"module"`
			Field  string `json:"field"`
			Type   string `json:"type"`
		} `json:"overrides"`
	}
	if err := readFile(r.path("type-overrides.json"), &overrides, contentFileLimit); err != nil {
		return err
	}
	r.overrides = map[string]schemagen.FieldType{}
	for _, o := range overrides.Overrides {
		t, ok := wireTypes[o.Type]
		if !ok {
			return fmt.Errorf("type-overrides.json %s.%s: 표준 타입이 아니다", o.Module, o.Field)
		}
		r.overrides[o.Module+"."+o.Field] = t
	}
	return nil
}

type fieldJSON struct {
	Name     string          `json:"name"`
	Type     string          `json:"type"`
	Journal  string          `json:"journal"`
	OcsfPath string          `json:"ocsf_path"`
	Enum     json.RawMessage `json:"enum"`
}

func (f *fieldJSON) model(where string) (*modelField, error) {
	t, ok := wireTypes[f.Type]
	if !ok || f.Name == "" {
		return nil, fmt.Errorf("%s: 필드 %s의 이름·타입이 틀렸다", where, quote(f.Name))
	}
	enum, err := textList(f.Enum)
	if err != nil {
		return nil, fmt.Errorf("%s: 필드 %s의 enum: %w", where, f.Name, err)
	}
	journal := f.Journal
	if journal == "" {
		journal = "field"
	}
	return &modelField{name: f.Name, typ: t, inHeader: strings.HasPrefix(journal, "header:"), enum: enum, ocsfPath: f.OcsfPath}, nil
}

func (r *Reference) loadModel() error {
	var common struct {
		Fields []fieldJSON `json:"fields"`
	}
	if err := readFile(r.path("model", "common-fields.json"), &common, contentFileLimit); err != nil {
		return err
	}
	r.commonByName = map[string]*modelField{}
	r.reserved = map[string]bool{}
	for i := range common.Fields {
		f, err := common.Fields[i].model("common-fields.json")
		if err != nil {
			return err
		}
		r.common = append(r.common, f)
		r.commonByName[f.name] = f
		r.reserved[f.name] = true
	}
	var cats struct {
		Categories []struct {
			Name        string      `json:"name"`
			OcsfClasses []int       `json:"ocsf_classes"`
			Fields      []fieldJSON `json:"fields"`
		} `json:"categories"`
		ModuleCategories map[string]json.RawMessage `json:"module_categories"`
	}
	if err := readFile(r.path("model", "categories.json"), &cats, contentFileLimit); err != nil {
		return err
	}
	r.categories = map[string]*categoryDef{}
	for _, c := range cats.Categories {
		def := &categoryDef{name: c.Name, fields: map[string]*modelField{}, ocsfClasses: map[int]bool{}}
		for _, uid := range c.OcsfClasses {
			def.ocsfClasses[uid] = true
		}
		for i := range c.Fields {
			f, err := c.Fields[i].model("categories.json / " + c.Name)
			if err != nil {
				return err
			}
			def.fields[f.name] = f
			r.reserved[f.name] = true
		}
		r.categories[c.Name] = def
	}
	r.moduleCategories = map[string]string{}
	for _, m := range dataKeys(cats.ModuleCategories) {
		v, err := textOf(cats.ModuleCategories[m])
		if err != nil {
			return err
		}
		r.moduleCategories[m] = v
	}
	for _, n := range headerOnlyNames {
		r.reserved[n] = true
	}
	return nil
}

// loadAliases는 별칭 전체(손으로 쓴 것 + OCSF 자동 별칭)를 생성물 field-index.json에서 읽는다. 자동 별칭 규칙을 여기서
// 다시 계산하지 않는다 — 콘텐츠 팩이 바뀌지 않는 동안 별칭 집합은 고정이고, 생성물이 그 결과다.
func (r *Reference) loadAliases() error {
	var index struct {
		Names []struct {
			Name    string `json:"name"`
			Kind    string `json:"kind"`
			AliasOf string `json:"alias_of"`
		} `json:"names"`
	}
	if err := readFile(r.path("model", "field-index.json"), &index, contentFileLimit); err != nil {
		return err
	}
	r.aliases = map[string]string{}
	for _, n := range index.Names {
		if n.Kind == "alias" {
			r.aliases[n.Name] = n.AliasOf
		}
	}
	return nil
}

func (r *Reference) loadTransforms() error {
	var t struct {
		Transforms struct {
			Time struct {
				Formats map[string]json.RawMessage `json:"formats"`
			} `json:"time"`
		} `json:"transforms"`
	}
	if err := readFile(r.path("model", "transforms.json"), &t, contentFileLimit); err != nil {
		return err
	}
	r.timeFormats = map[string]schemagen.TimeFormat{}
	for _, name := range dataKeys(t.Transforms.Time.Formats) {
		tf, ok := timeFormatNames[name]
		if !ok {
			// 엔진이 읽지 못하는 형식이 콘텐츠에 생겼다. 컴파일러가 받아 주면 실행 중에 조용히 실패한다.
			return fmt.Errorf("transforms.json의 time 형식 %s를 이 ingest가 읽지 못한다", quote(name))
		}
		r.timeFormats[name] = tf
	}
	return nil
}

// dictFileJSON은 schema/dictionaries/<이름>.json 모양이다. 등록 묶음의 사전도 같은 모양이다.
type dictFileJSON struct {
	TargetField string                     `json:"target_field"`
	Tables      map[string]json.RawMessage `json:"tables"`
}

type dictTableJSON struct {
	KeyType         string                     `json:"key_type"`
	CaseInsensitive bool                       `json:"case_insensitive"`
	Values          map[string]json.RawMessage `json:"values"`
}

func (r *Reference) loadDictionaries() error {
	entries, err := os.ReadDir(r.path("dictionaries"))
	if err != nil {
		return fmt.Errorf("사전 디렉터리 읽기 실패: %w", err)
	}
	r.dicts = map[string]*dictTable{}
	for _, e := range entries {
		if e.IsDir() || !strings.HasSuffix(e.Name(), ".json") || otherShapedDictFiles[e.Name()] {
			continue
		}
		var file dictFileJSON
		if err := readFile(r.path("dictionaries", e.Name()), &file, contentFileLimit); err != nil {
			return err
		}
		var ps problems
		tables := dictTablesOf(&file, e.Name(), -1, &ps)
		if err := ps.err(); err != nil {
			return err
		}
		for _, t := range tables {
			if _, dup := r.dicts[t.name]; dup {
				return fmt.Errorf("사전 표 이름이 겹친다: %s", t.name)
			}
			r.dicts[t.name] = t
		}
	}
	return nil
}

// dictTablesOf는 사전 파일 하나의 표들을 읽는다. maxEntries < 0이면 상한을 보지 않는다(콘텐츠 팩).
func dictTablesOf(file *dictFileJSON, where string, maxEntries int, ps *problems) []*dictTable {
	if file.TargetField == "" {
		ps.add(where, "target_field가 없다")
		return nil
	}
	var out []*dictTable
	for _, name := range dataKeys(file.Tables) {
		w := where + " / " + name
		var tj dictTableJSON
		if err := json.Unmarshal(file.Tables[name], &tj); err != nil {
			ps.add(w, "사전 표를 읽지 못했다: %v", err)
			continue
		}
		if tj.KeyType != "int64" && tj.KeyType != "string" {
			ps.add(w, "key_type은 int64 또는 string이다: %s", quote(tj.KeyType))
			continue
		}
		if tj.Values == nil {
			ps.add(w, "values가 없다")
			continue
		}
		if maxEntries >= 0 && len(tj.Values) > maxEntries {
			ps.add(w, "사전 항목 %d개가 상한 %d를 넘는다", len(tj.Values), maxEntries)
			continue
		}
		t := &dictTable{name: name, targetField: file.TargetField, caseInsensitive: tj.CaseInsensitive, values: map[string]string{}}
		for _, k := range dataKeys(tj.Values) {
			v, err := textOf(tj.Values[k])
			if err != nil {
				ps.add(w, "키 %s의 값: %v", quote(k), err)
				continue
			}
			if maxEntries >= 0 && (len(k) > MaxDictValueBytes || len(v) > MaxDictValueBytes) {
				ps.add(w, "키 %s: 키·값 길이 상한 %d를 넘는다", quote(k), MaxDictValueBytes)
				continue
			}
			if tj.CaseInsensitive && k != asciiUpper(k) {
				// 엔진은 입력을 ASCII 대문자로 올려 찾는다. 소문자가 섞인 키는 어떤 줄과도 맞지 않아 그 코드가 늘 raw.<칸>으로
				// 떨어진다(A12 aips_pkt_dir 'Inbound' 사례, Java Dictionaries와 같은 검사).
				ps.add(w, "case_insensitive 사전의 키 %s는 대문자로 적어야 한다(찾을 때 입력을 대문자로 올린다)", quote(k))
				continue
			}
			t.values[k] = v
		}
		out = append(out, t)
	}
	return out
}

func (r *Reference) loadDeviceTypes() error {
	var dt struct {
		DeviceTypes []struct {
			Code uint32 `json:"code"`
			Name string `json:"name"`
		} `json:"device_types"`
		Retired []struct {
			Code uint32 `json:"code"`
		} `json:"retired_codes"`
	}
	if err := readFile(r.path("dictionaries", "device-type.json"), &dt, contentFileLimit); err != nil {
		return err
	}
	r.deviceTypes = map[string]uint32{}
	for _, d := range dt.DeviceTypes {
		r.deviceTypes[d.Name] = d.Code
	}
	for _, d := range dt.Retired {
		r.retiredDevices = append(r.retiredDevices, d.Code)
	}
	return nil
}

func (r *Reference) loadLedgers() error {
	raw, err := os.ReadFile(r.path("model", "field-ids.json"))
	if err != nil {
		return fmt.Errorf("field-ids.json 읽기 실패: %w", err)
	}
	var ps problems
	r.fieldLedger = parseFieldLedger(raw, "field-ids.json", contentFileLimit, &ps)
	raw, err = os.ReadFile(r.path("dictionaries", "module-id.json"))
	if err != nil {
		return fmt.Errorf("module-id.json 읽기 실패: %w", err)
	}
	r.moduleLedger = parseModuleLedger(raw, "module-id.json", contentFileLimit, &ps)
	if err := ps.err(); err != nil {
		return err
	}
	for _, f := range r.common {
		id, ok := r.fieldLedger.ids[f.name]
		if !ok {
			return fmt.Errorf("공통 필드 %s에 field_id가 없다(field-ids.json)", f.name)
		}
		f.id = id
	}
	for _, c := range r.categories {
		for _, f := range c.fields {
			id, ok := r.fieldLedger.ids[c.name+"."+f.name]
			if !ok {
				return fmt.Errorf("카테고리 필드 %s.%s에 field_id가 없다(field-ids.json)", c.name, f.name)
			}
			f.id = id
		}
	}
	for id := range r.fieldLedger.byID {
		if uint32(id) >= UserIDFrom {
			return fmt.Errorf("빌드 대장 field_id %d가 사용자 범위(%d 이상)에 있다", id, UserIDFrom)
		}
	}
	for id := range r.moduleLedger.byID {
		if id >= UserIDFrom {
			return fmt.Errorf("빌드 대장 module_id %d가 사용자 범위(%d 이상)에 있다", id, UserIDFrom)
		}
	}
	return nil
}

func (r *Reference) loadOcsf() error {
	o, err := loadOcsf(r.path("ocsf"), r.ocsfVersion)
	if err != nil {
		return err
	}
	r.ocsf = o
	return nil
}

// checkModelPaths는 공통·카테고리 필드의 ocsf_path를 스냅샷으로 검사하고 카테고리의 ocsf_classes가 쓸 수 있는
// 클래스인지 본다(Java OcsfNames.checkAndBuildAliases의 경로 검사 부분).
func (r *Reference) checkModelPaths() error {
	all := r.ocsf.allUsable()
	for _, f := range r.common {
		if f.ocsfPath == "" {
			continue
		}
		if reason := r.ocsf.checkPath(f.ocsfPath, all); reason != "" {
			return fmt.Errorf("공통 필드 %s: %s", f.name, reason)
		}
	}
	for _, c := range r.categories {
		var scope []*ocsfClass
		for uid := range c.ocsfClasses {
			cls, reason := r.ocsf.usableClass(uid)
			if cls == nil {
				return fmt.Errorf("카테고리 %s: %s", c.name, reason)
			}
			scope = append(scope, cls)
		}
		for _, f := range c.fields {
			if f.ocsfPath == "" {
				continue
			}
			if reason := r.ocsf.checkPath(f.ocsfPath, scope); reason != "" {
				return fmt.Errorf("카테고리 필드 %s.%s: %s", c.name, f.name, reason)
			}
		}
	}
	return nil
}

// loadActionTable은 dictionaries/action-ocsf.json을 읽는다. 모든 action 라벨이 있어야 하고 값은 OCSF enum 안이어야
// 한다(Java OcsfClassification.loadActionTable).
func (r *Reference) loadActionTable() error {
	var file struct {
		SourceField string                     `json:"source_field"`
		Labels      map[string]json.RawMessage `json:"labels"`
	}
	if err := readFile(r.path("dictionaries", "action-ocsf.json"), &file, contentFileLimit); err != nil {
		return err
	}
	if file.SourceField != "action" {
		return fmt.Errorf("action-ocsf.json: source_field는 action이다")
	}
	action := r.commonByName["action"]
	if action == nil {
		return fmt.Errorf("공통 필드 action이 없다")
	}
	actionEnum, dispEnum := r.ocsf.base.enumOf("action_id"), r.ocsf.base.enumOf("disposition_id")
	r.actionCodes = map[string][2]int64{}
	for _, label := range dataKeys(file.Labels) {
		var codes struct {
			ActionID      *int64 `json:"action_id"`
			DispositionID *int64 `json:"disposition_id"`
		}
		if err := json.Unmarshal(file.Labels[label], &codes); err != nil || codes.ActionID == nil || codes.DispositionID == nil {
			return fmt.Errorf("action-ocsf.json %s: action_id·disposition_id가 있어야 한다", label)
		}
		if !contains(action.enum, label) {
			return fmt.Errorf("action-ocsf.json %s: action의 닫힌 목록에 없는 라벨이다", label)
		}
		if _, ok := actionEnum[*codes.ActionID]; !ok {
			return fmt.Errorf("action-ocsf.json %s: action_id %d가 OCSF enum에 없다", label, *codes.ActionID)
		}
		if _, ok := dispEnum[*codes.DispositionID]; !ok {
			return fmt.Errorf("action-ocsf.json %s: disposition_id %d가 OCSF enum에 없다", label, *codes.DispositionID)
		}
		r.actionCodes[label] = [2]int64{*codes.ActionID, *codes.DispositionID}
	}
	for _, label := range action.enum {
		if _, ok := r.actionCodes[label]; !ok {
			return fmt.Errorf("action-ocsf.json: action 라벨 %s의 대응이 없다", label)
		}
	}
	return nil
}

func contains(list []string, s string) bool {
	for _, v := range list {
		if v == s {
			return true
		}
	}
	return false
}

// fieldLedger는 field_id 대장(field-ids.json 모양)이다.
type fieldLedger struct {
	blocks map[string]uint32 // 모듈 키 → 장비 고유 필드 블록 시작
	ids    map[string]schemagen.FieldID
	types  map[string]string
	byID   map[schemagen.FieldID]string
}

func parseFieldLedger(raw []byte, where string, limit int, ps *problems) *fieldLedger {
	var doc struct {
		Blocks  map[string]json.RawMessage `json:"module_device_blocks"`
		Entries []struct {
			FieldID int64  `json:"field_id"`
			Key     string `json:"key"`
			Type    string `json:"type"`
		} `json:"entries"`
	}
	l := &fieldLedger{blocks: map[string]uint32{}, ids: map[string]schemagen.FieldID{}, types: map[string]string{},
		byID: map[schemagen.FieldID]string{}}
	if err := decodeDoc(raw, &doc, limit); err != nil {
		ps.add(where, "%v", err)
		return l
	}
	for _, m := range dataKeys(doc.Blocks) {
		s, err := textOf(doc.Blocks[m])
		n, perr := strconv.ParseUint(s, 10, 32)
		if err != nil || perr != nil {
			ps.add(where+" / module_device_blocks / "+m, "블록 시작이 정수가 아니다")
			continue
		}
		l.blocks[m] = uint32(n)
	}
	for _, e := range doc.Entries {
		if e.FieldID <= 0 || e.FieldID > int64(^uint32(0)) || e.Key == "" {
			ps.add(where, "field_id %d, 키 %s: 0 이하이거나 uint32 밖이거나 키가 없다", e.FieldID, quote(e.Key))
			continue
		}
		id := schemagen.FieldID(e.FieldID)
		if owner, dup := l.byID[id]; dup && owner != e.Key {
			ps.add(where, "field_id %d가 키 %s와 %s에 겹친다", id, quote(owner), quote(e.Key))
			continue
		}
		if _, dup := l.ids[e.Key]; dup {
			ps.add(where, "키 %s가 두 번 있다", quote(e.Key))
			continue
		}
		l.ids[e.Key], l.types[e.Key], l.byID[id] = id, e.Type, e.Key
	}
	return l
}

// moduleLedger는 module_id 대장(module-id.json 모양)이다. 폐기된 모듈의 번호도 묶어 둔다.
type moduleLedger struct {
	ids  map[string]uint32
	byID map[uint32]string
}

func parseModuleLedger(raw []byte, where string, limit int, ps *problems) *moduleLedger {
	var doc struct {
		Modules []struct {
			ModuleID int64  `json:"module_id"`
			Module   string `json:"module"`
		} `json:"modules"`
	}
	l := &moduleLedger{ids: map[string]uint32{}, byID: map[uint32]string{}}
	if err := decodeDoc(raw, &doc, limit); err != nil {
		ps.add(where, "%v", err)
		return l
	}
	for _, m := range doc.Modules {
		if m.ModuleID <= 0 || m.ModuleID > int64(^uint32(0)) || m.Module == "" {
			ps.add(where, "module_id %d, 모듈 %s: 0 이하이거나 uint32 밖이거나 모듈 키가 없다", m.ModuleID, quote(m.Module))
			continue
		}
		id := uint32(m.ModuleID)
		if owner, dup := l.byID[id]; dup {
			ps.add(where, "module_id %d가 모듈 %s와 %s에 겹친다", id, quote(owner), quote(m.Module))
			continue
		}
		if _, dup := l.ids[m.Module]; dup {
			ps.add(where, "모듈 %s가 두 번 있다", quote(m.Module))
			continue
		}
		l.ids[m.Module], l.byID[id] = id, m.Module
	}
	return l
}

// asciiUpper는 ASCII 소문자만 대문자로 올린다. 엔진의 사전 조회(parse.lookup)와 같은 규칙이다 — strings.ToUpper는
// 유니코드 규칙이라 엔진과 결과가 다를 수 있다.
func asciiUpper(s string) string {
	b := []byte(s)
	for i, c := range b {
		if c >= 'a' && c <= 'z' {
			b[i] = c - ('a' - 'A')
		}
	}
	return string(b)
}
