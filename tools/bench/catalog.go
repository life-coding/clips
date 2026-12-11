// catalog.go — 검색·통계 질의 목록(catalog/queries.json)을 읽고 검사하고, 셸용 목록(queries.tsv)으로 펼친다.
//
// 목록은 bench와 사람(catalog/run-catalog.sh)이 같이 쓰는 단일 출처다. 사람용 설명은
// docs/poc/query-catalog.md, 하위 명령은 catalog_cmd.go, 결과 표는 catalog_report.go에 있다.
package main

import (
	"bytes"
	_ "embed"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"regexp"
	"strconv"
	"strings"
)

// embeddedCatalog는 저장소의 목록이다. -catalog로 다른 파일을 줄 수 있다.
//
//go:embed catalog/queries.json
var embeddedCatalog []byte

// 상한과 모양. 목록은 사람이 고치는 파일이라 실수를 일찍 잡으려고 좁게 둔다.
const (
	catalogVersion = 1
	// 화면 목록 한 페이지는 기본 100건, 최대 1000건이다(사용자 요구, web poc-console PAGE_SIZE).
	maxScreenPageSize = 1000
	// 깊은 페이지 시나리오의 상한. 앞 페이지를 시간에 넣지 않고 따라가므로 너무 깊으면 측정이 길어진다.
	maxPageNumber = 100
	// 한 화면을 같은 때에 여는 사용자 수 상한(Q11은 5명). 셸이 사용자 × 호출만큼 curl을 동시에 띄운다.
	maxUsers = 50
	maxCalls = 32
)

var (
	catalogIDPattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9.-]{0,31}$`)
	partPattern      = regexp.MustCompile(`^[a-z][a-z0-9_]{0,31}$`)
	// 본문의 채울 자리. 따옴표까지 한 덩어리다 — 숫자 자리("{{page_size}}", int64 고르기)는 따옴표째 바뀐다.
	placeholderPattern = regexp.MustCompile(`"\{\{([a-z_]+)(?::([a-z0-9_]+)\.([a-z0-9_]+))?\}\}"`)
)

// 실행할 때 채우는 자리. pick:<고르기>.<필드>는 따로 검사한다.
var runtimePlaceholders = map[string]bool{
	"from": true, "to": true, "recv_from": true, "recv_to": true, "interval": true, "page_size": true,
}

// Catalog는 queries.json이다. 새 칸을 더하면 DisallowUnknownFields 때문에 여기에도 더해야 한다 —
// 모르는 칸을 조용히 무시하면 측정 조건이 빠진 줄 모르고 돈다.
type Catalog struct {
	Comment string          `json:"$comment"`
	Version int             `json:"version"`
	Periods []CatalogPeriod `json:"periods"`
	Volumes []CatalogVolume `json:"volumes"`
	Picks   []CatalogPick   `json:"picks"`
	// SearchTypes는 검색 종류 행렬의 줄이다(I3, 사용자 요청 "검색 종류마다 엔진 비교"). 시나리오가 types로 가리킨다.
	// status가 gap이면 IR v0으로 쓸 수 없는 종류다 — 시나리오 없이 리포트 행렬에 "IR에 없음"으로 남는다.
	SearchTypes []CatalogSearchType `json:"search_types"`
	Scenarios   []CatalogScenario   `json:"scenarios"`
}

// CatalogSearchType은 검색 종류 하나다(행렬의 줄). Meaning·Reads는 리포트의 뜻·읽는 법 칸이다.
type CatalogSearchType struct {
	ID      string `json:"id"`
	Name    string `json:"name"`
	Meaning string `json:"meaning"`
	Reads   string `json:"reads"`
	Status  string `json:"status"` // supported: 시나리오가 잰다, gap: IR v0에 없다
	Gap     string `json:"gap,omitempty"`
}

// CatalogExpect는 결과 확인이다(I3). 측정한 시간만 보면 빈 결과로 빠르게 끝난 엔진이 이겨 보인다 — 결과가 맞는지도 본다.
type CatalogExpect struct {
	// Part의 rows(목록·표 행 수) 또는 count(건수)가 Min 이상이어야 한다. Field가 count면 건수, 아니면 rows.
	Part  string `json:"part"`
	Field string `json:"field"`
	Min   int64  `json:"min"`
	// Unsupported는 이 시나리오를 할 수 없다고 알리는 엔진이다(예: 원천 attacks를 알리지 않는 lucene).
	// 그 엔진의 unsupported-capability 오류는 실패가 아니라 "미지원(예상)"으로 적는다.
	Unsupported []string `json:"unsupported,omitempty"`
}

// CatalogPeriod는 기간 축의 값이다. Seconds가 0이면 적재한 전체 구간이다.
type CatalogPeriod struct {
	ID      string `json:"id"`
	Seconds int64  `json:"seconds"`
	Name    string `json:"name"`
}

// CatalogVolume은 결과량 축(흔한 값·드문 값)의 값이다. Order는 값 고르기의 건수 정렬 방향이다.
type CatalogVolume struct {
	ID    string `json:"id"`
	Order string `json:"order"`
	Name  string `json:"name"`
}

// CatalogPick은 적재 데이터에서 값을 고르는 방법이다. 필드들로 묶어 건수 순으로 첫 줄을 고른다.
type CatalogPick struct {
	ID      string             `json:"id"`
	Purpose string             `json:"purpose"`
	Fields  []CatalogPickField `json:"fields"`
	// Filter는 고를 때 함께 거는 조건(spec/ir filter). 시나리오의 나머지 조건과 맞춰야 결과가 0건이 안 된다.
	Filter json.RawMessage `json:"filter,omitempty"`
}

// CatalogPickField는 고를 필드 하나다. Default는 고르지 못했을 때 쓰는 JSON 값이다.
type CatalogPickField struct {
	Name    string          `json:"name"`
	Type    string          `json:"type"`
	Default json.RawMessage `json:"default"`
	// Transform이 middle이면 고른 문자열의 가운데 일부(앞 1글자를 빼고 최대 8글자)를 쓴다(부분 일치용).
	// prefix면 앞에서 최대 6글자다(시작 일치용, I3). suffix면 뒤에서 최대 6글자(끝 일치용, I4), wildcard·regex는 가운데 조각을
	// `*조각*`·`.*조각.*` 무늬로 감싼다(I4 — 조각은 값에서 가장 긴 영문·숫자 덩어리, 없으면 기본값).
	Transform string `json:"transform,omitempty"`
}

// CatalogScenario는 화면 시나리오 하나다.
type CatalogScenario struct {
	ID       string      `json:"id"`
	QueryRef string      `json:"query_ref"`
	Name     string      `json:"name"`
	Purpose  string      `json:"purpose"`
	Reads    string      `json:"reads"`
	Screen   string      `json:"screen"` // single: 호출 하나, concurrent: 호출들을 같은 때에 보낸다
	Users    int         `json:"users,omitempty"`
	Axes     CatalogAxes `json:"axes"`
	// Types는 이 시나리오가 재는 검색 종류(search_types의 id)다. 하나 이상.
	Types  []string       `json:"types"`
	Expect *CatalogExpect `json:"expect,omitempty"`
	Calls  []CatalogCall  `json:"calls"`
}

// CatalogAxes는 변형 축이다. 빈 축은 펼치지 않는다.
type CatalogAxes struct {
	Period   []string `json:"period"`
	Volume   []string `json:"volume,omitempty"`
	PageSize []int    `json:"page_size,omitempty"`
}

// CatalogCall은 화면이 보내는 API 호출 하나다. Page가 2 이상이면 그 페이지까지 커서를 따라가
// 마지막 요청만 잰다.
type CatalogCall struct {
	Part string          `json:"part"`
	API  string          `json:"api"` // search: /api/v1/logs/search, stats: /api/v1/stats/query
	Page int             `json:"page,omitempty"`
	Body json.RawMessage `json:"body"`
}

// CatalogVariant는 시나리오 하나를 축 값 하나씩으로 펼친 것이다. Volume이 비면 결과량 축이 없다.
type CatalogVariant struct {
	Scenario *CatalogScenario
	Name     string
	Period   string
	Volume   string
	PageSize int
}

// ParseCatalog는 목록을 읽고 Validate까지 한다.
func ParseCatalog(raw []byte) (*Catalog, error) {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	var c Catalog
	if err := dec.Decode(&c); err != nil {
		return nil, fmt.Errorf("질의 목록 JSON: %w", err)
	}
	if dec.More() {
		return nil, errors.New("질의 목록 JSON 뒤에 다른 값이 있다")
	}
	if err := c.Validate(); err != nil {
		return nil, err
	}
	return &c, nil
}

// Validate는 ID 중복, 축·자리 참조, 상한을 검사한다. 요청 본문이 spec 스키마에 맞는지는
// 테스트(catalog_test.go)가 spec/ 파일로 검사한다 — bench 실행 파일이 spec 스키마를 들고 다니지 않게.
func (c *Catalog) Validate() error {
	if c.Version != catalogVersion {
		return fmt.Errorf("질의 목록 version %d를 모른다(%d만 안다)", c.Version, catalogVersion)
	}
	periods, err := uniqueIDs("기간", len(c.Periods), func(i int) string { return c.Periods[i].ID })
	if err != nil {
		return err
	}
	for _, p := range c.Periods {
		if p.Seconds < 0 || p.Name == "" {
			return fmt.Errorf("기간 %s: seconds는 0 이상, name은 필수다", p.ID)
		}
	}
	volumes, err := uniqueIDs("결과량", len(c.Volumes), func(i int) string { return c.Volumes[i].ID })
	if err != nil {
		return err
	}
	for _, v := range c.Volumes {
		if v.Order != "asc" && v.Order != "desc" {
			return fmt.Errorf("결과량 %s: order는 asc 또는 desc다", v.ID)
		}
	}
	picks, err := c.validatePicks()
	if err != nil {
		return err
	}
	types, err := c.validateSearchTypes()
	if err != nil {
		return err
	}
	if _, err := uniqueIDs("시나리오", len(c.Scenarios), func(i int) string { return c.Scenarios[i].ID }); err != nil {
		return err
	}
	used := map[string]bool{}
	for i := range c.Scenarios {
		s := &c.Scenarios[i]
		if err := s.validate(periods, volumes, picks); err != nil {
			return fmt.Errorf("시나리오 %s: %w", s.ID, err)
		}
		if err := s.validateTypes(types); err != nil {
			return fmt.Errorf("시나리오 %s: %w", s.ID, err)
		}
		for _, t := range s.Types {
			used[t] = true
		}
	}
	// 행렬에 잴 수 있다고 적은 종류는 시나리오가 있어야 한다 — 빈 줄이 "쟀다"로 읽히지 않게.
	for _, t := range c.SearchTypes {
		if t.Status == "supported" && !used[t.ID] {
			return fmt.Errorf("검색 종류 %s: supported인데 재는 시나리오가 없다", t.ID)
		}
	}
	return nil
}

// validateSearchTypes는 행렬 줄을 본다. 돌려주는 값은 id → status다.
func (c *Catalog) validateSearchTypes() (map[string]string, error) {
	out := map[string]string{}
	for _, t := range c.SearchTypes {
		// id는 리포트 표의 칸에 쓰는 짧은 이름이다(소문자·숫자·_ — 시나리오 ID와 모양이 달라 따로 본다).
		if !partPattern.MatchString(t.ID) || t.Name == "" || t.Meaning == "" || t.Reads == "" {
			return nil, fmt.Errorf("검색 종류 %q: id는 소문자·숫자·_, name·meaning·reads는 필수다", t.ID)
		}
		if _, dup := out[t.ID]; dup {
			return nil, fmt.Errorf("검색 종류 %s가 겹친다", t.ID)
		}
		switch t.Status {
		case "supported":
		case "gap":
			if t.Gap == "" {
				return nil, fmt.Errorf("검색 종류 %s: gap이면 이유(gap)를 적는다", t.ID)
			}
		default:
			return nil, fmt.Errorf("검색 종류 %s: status %q를 모른다(supported, gap)", t.ID, t.Status)
		}
		out[t.ID] = t.Status
	}
	return out, nil
}

// validateTypes는 시나리오의 types·expect를 본다.
func (s *CatalogScenario) validateTypes(types map[string]string) error {
	if len(s.Types) == 0 {
		return errors.New("types(검색 종류)가 하나 이상 있어야 한다")
	}
	for _, t := range s.Types {
		switch types[t] {
		case "supported":
		case "gap":
			return fmt.Errorf("검색 종류 %s는 gap이다 — 시나리오가 잴 수 없다", t)
		default:
			return fmt.Errorf("모르는 검색 종류 %q", t)
		}
	}
	if s.Expect == nil {
		return nil
	}
	if s.Expect.Field != "rows" && s.Expect.Field != "count" {
		return fmt.Errorf("expect.field %q를 모른다(rows, count)", s.Expect.Field)
	}
	if s.Expect.Min < 0 {
		return errors.New("expect.min은 0 이상이다")
	}
	for _, call := range s.Calls {
		if call.Part == s.Expect.Part {
			return nil
		}
	}
	return fmt.Errorf("expect.part %q가 호출에 없다", s.Expect.Part)
}

func uniqueIDs(what string, n int, id func(int) string) (map[string]bool, error) {
	seen := make(map[string]bool, n)
	if n == 0 {
		return nil, fmt.Errorf("%s 목록이 비었다", what)
	}
	for i := 0; i < n; i++ {
		s := id(i)
		if !catalogIDPattern.MatchString(s) {
			return nil, fmt.Errorf("%s ID 모양이 이상하다: %q", what, s)
		}
		if seen[s] {
			return nil, fmt.Errorf("%s ID가 겹친다: %s", what, s)
		}
		seen[s] = true
	}
	return seen, nil
}

// validatePicks는 고르기 정의를 검사하고 "고르기.필드" 집합을 돌려준다.
func (c *Catalog) validatePicks() (map[string]bool, error) {
	out := map[string]bool{}
	ids := map[string]bool{}
	for _, p := range c.Picks {
		if !partPattern.MatchString(p.ID) || ids[p.ID] {
			return nil, fmt.Errorf("고르기 ID가 이상하거나 겹친다: %q", p.ID)
		}
		ids[p.ID] = true
		if len(p.Fields) == 0 || len(p.Fields) > 4 { // group_by 차원 상한 4 (spec/ir aggregation GroupBy)
			return nil, fmt.Errorf("고르기 %s: 필드는 1~4개다", p.ID)
		}
		for _, f := range p.Fields {
			if !partPattern.MatchString(f.Name) || out[p.ID+"."+f.Name] {
				return nil, fmt.Errorf("고르기 %s: 필드 이름이 이상하거나 겹친다: %q", p.ID, f.Name)
			}
			switch f.Type {
			case "string", "int64", "ip", "country":
			default:
				return nil, fmt.Errorf("고르기 %s.%s: 타입 %q를 모른다", p.ID, f.Name, f.Type)
			}
			if f.Transform != "" && (!knownTransforms[f.Transform] || f.Type != "string") {
				return nil, fmt.Errorf("고르기 %s.%s: transform은 문자열의 middle·prefix·suffix·wildcard·regex만 된다", p.ID, f.Name)
			}
			if err := checkDefault(f); err != nil {
				return nil, fmt.Errorf("고르기 %s.%s: %w", p.ID, f.Name, err)
			}
			out[p.ID+"."+f.Name] = true
		}
	}
	return out, nil
}

func checkDefault(f CatalogPickField) error {
	var v any
	if err := json.Unmarshal(f.Default, &v); err != nil {
		return fmt.Errorf("default가 JSON 값이 아니다: %w", err)
	}
	switch v.(type) {
	case float64:
		if f.Type != "int64" {
			return errors.New("default가 숫자인데 타입이 int64가 아니다")
		}
	case string:
		if f.Type == "int64" {
			return errors.New("int64 default는 숫자여야 한다")
		}
	default:
		return errors.New("default는 문자열 또는 숫자다")
	}
	return nil
}

func (s *CatalogScenario) validate(periods, volumes, picks map[string]bool) error {
	if s.QueryRef == "" || s.Name == "" || s.Purpose == "" || s.Reads == "" {
		return errors.New("query_ref·name·purpose·reads는 필수다")
	}
	for _, t := range []string{s.Name, s.QueryRef} {
		if strings.ContainsAny(t, "\t\n\r|") {
			return errors.New("name·query_ref에 탭·줄바꿈·|를 쓰지 않는다(셸 목록이 깨진다)")
		}
	}
	if s.Users == 0 {
		s.Users = 1
	}
	if s.Users < 1 || s.Users > maxUsers {
		return fmt.Errorf("users는 1~%d다", maxUsers)
	}
	switch s.Screen {
	case "single":
		if len(s.Calls) != 1 {
			return errors.New("screen single은 호출이 하나다")
		}
	case "concurrent":
		if len(s.Calls) < 2 || len(s.Calls) > maxCalls {
			return fmt.Errorf("screen concurrent는 호출이 2~%d개다", maxCalls)
		}
	default:
		return fmt.Errorf("screen %q를 모른다(single, concurrent)", s.Screen)
	}
	if err := s.validateAxes(periods, volumes); err != nil {
		return err
	}
	parts := map[string]bool{}
	for _, call := range s.Calls {
		if !partPattern.MatchString(call.Part) || call.Part == "screen" || parts[call.Part] {
			return fmt.Errorf("호출 part가 이상하거나 겹친다(screen은 예약): %q", call.Part)
		}
		parts[call.Part] = true
		if call.API != "search" && call.API != "stats" {
			return fmt.Errorf("%s: api %q를 모른다(search, stats)", call.Part, call.API)
		}
		if call.Page < 0 || call.Page > maxPageNumber {
			return fmt.Errorf("%s: page는 0~%d다", call.Part, maxPageNumber)
		}
		if call.Page > 1 && (call.API != "search" || s.Screen != "single") {
			return fmt.Errorf("%s: page 2 이상은 search 한 호출 화면에서만 된다", call.Part)
		}
		if err := s.validateBody(call, picks); err != nil {
			return fmt.Errorf("%s: %w", call.Part, err)
		}
	}
	return nil
}

func (s *CatalogScenario) validateAxes(periods, volumes map[string]bool) error {
	if len(s.Axes.Period) == 0 {
		return errors.New("기간 축이 비었다")
	}
	if err := checkAxis("기간", s.Axes.Period, periods); err != nil {
		return err
	}
	if err := checkAxis("결과량", s.Axes.Volume, volumes); err != nil {
		return err
	}
	seen := map[int]bool{}
	for _, n := range s.Axes.PageSize {
		if n < 1 || n > maxScreenPageSize || seen[n] {
			return fmt.Errorf("page_size %d: 1~%d, 겹치지 않게", n, maxScreenPageSize)
		}
		seen[n] = true
	}
	return nil
}

func checkAxis(what string, vals []string, known map[string]bool) error {
	seen := map[string]bool{}
	for _, v := range vals {
		if !known[v] || seen[v] {
			return fmt.Errorf("%s 축 값 %q가 정의에 없거나 겹친다", what, v)
		}
		seen[v] = true
	}
	return nil
}

// validateBody는 본문이 JSON 객체이고, 자리가 모두 아는 것이며, 축이 있어야 하는 자리(page_size·pick)에
// 축이 있는지 본다.
func (s *CatalogScenario) validateBody(call CatalogCall, picks map[string]bool) error {
	var obj map[string]json.RawMessage
	if err := json.Unmarshal(call.Body, &obj); err != nil {
		return fmt.Errorf("body가 JSON 객체가 아니다: %w", err)
	}
	if _, ok := obj["page"]; ok {
		return errors.New("body에 page를 넣지 않는다(커서는 실행할 때 붙인다)")
	}
	for _, m := range placeholderPattern.FindAllStringSubmatch(string(call.Body), -1) {
		name, pick, field := m[1], m[2], m[3]
		switch {
		case name == "pick":
			if !picks[pick+"."+field] {
				return fmt.Errorf("고르기 %s.%s가 정의에 없다", pick, field)
			}
			if len(s.Axes.Volume) == 0 {
				return errors.New("고른 값을 쓰는데 결과량(volume) 축이 없다")
			}
		case !runtimePlaceholders[name] || pick != "":
			return fmt.Errorf("모르는 자리 {{%s}}", m[0][3:len(m[0])-3])
		case name == "page_size" && len(s.Axes.PageSize) == 0:
			return errors.New("{{page_size}}를 쓰는데 page_size 축이 없다")
		}
	}
	if strings.Contains(placeholderPattern.ReplaceAllString(string(call.Body), `""`), "{{") {
		return errors.New("따옴표로 감싸지 않은 {{자리}}가 있다(자리는 JSON 문자열 하나 전체여야 한다)")
	}
	return nil
}

// Variants는 목록의 모든 변형을 시나리오 순서, 기간·결과량·페이지 크기 순서로 펼친다.
// 변형 이름: <기간>[.<결과량>][.p<페이지 크기>] — 페이지 크기는 축 값이 둘 이상일 때만 붙인다.
func (c *Catalog) Variants() []CatalogVariant {
	var out []CatalogVariant
	for i := range c.Scenarios {
		s := &c.Scenarios[i]
		vols := s.Axes.Volume
		if len(vols) == 0 {
			vols = []string{""}
		}
		sizes := s.Axes.PageSize
		if len(sizes) == 0 {
			sizes = []int{0}
		}
		for _, p := range s.Axes.Period {
			for _, v := range vols {
				for _, n := range sizes {
					name := p
					if v != "" {
						name += "." + v
					}
					if len(s.Axes.PageSize) > 1 {
						name += ".p" + strconv.Itoa(n)
					}
					out = append(out, CatalogVariant{Scenario: s, Name: name, Period: p, Volume: v, PageSize: n})
				}
			}
		}
	}
	return out
}

// RenderBody는 호출 본문을 한 줄 JSON으로 만들고 변형에서 정해지는 자리(page_size)를 채운다.
// 나머지 자리(기간·간격·고른 값)는 실행할 때 채운다.
func (v CatalogVariant) RenderBody(call CatalogCall) (string, error) {
	var buf bytes.Buffer
	if err := json.Compact(&buf, call.Body); err != nil {
		return "", err
	}
	s := buf.String()
	if v.PageSize > 0 {
		s = strings.ReplaceAll(s, `"{{page_size}}"`, strconv.Itoa(v.PageSize))
	}
	return s, nil
}

// PickQuery는 고르기 하나의 통계 질의다. 고를 필드로 묶어 건수 순으로 첫 줄 하나만 받는다.
// 필드가 없는 행이 null 묶음으로 1등이 되지 않게 필드마다 exists를 건다(bench query pickParams와 같은 이유).
// {{from}}·{{to}}·{{order}}는 실행할 때 채운다.
func (p CatalogPick) PickQuery() (string, error) {
	nodes := make([]json.RawMessage, 0, len(p.Fields)+1)
	fields := make([]string, 0, len(p.Fields))
	for _, f := range p.Fields {
		b, err := json.Marshal(map[string]string{"op": "exists", "field": f.Name})
		if err != nil {
			return "", err
		}
		nodes = append(nodes, b)
		fields = append(fields, f.Name)
	}
	if len(p.Filter) > 0 {
		nodes = append(nodes, p.Filter)
	}
	filter := nodes[0]
	if len(nodes) > 1 {
		b, err := json.Marshal(struct {
			Op    string            `json:"op"`
			Nodes []json.RawMessage `json:"nodes"`
		}{"and", nodes})
		if err != nil {
			return "", err
		}
		filter = b
	}
	type metric struct {
		Op    string `json:"op"`
		Alias string `json:"alias"`
	}
	type sortKey struct {
		Key   string `json:"key"`
		Order string `json:"order"`
	}
	q := struct {
		Version   string            `json:"version"`
		TimeRange map[string]string `json:"time_range"`
		Filter    json.RawMessage   `json:"filter"`
		Agg       struct {
			Kind    string    `json:"kind"`
			Fields  []string  `json:"fields"`
			Metrics []metric  `json:"metrics"`
			Sort    []sortKey `json:"sort"`
			Limit   int       `json:"limit"`
		} `json:"aggregation"`
	}{Version: "v0", TimeRange: map[string]string{"field": "event_time", "from": "{{from}}", "to": "{{to}}"}, Filter: filter}
	q.Agg.Kind, q.Agg.Fields, q.Agg.Limit = "group_by", fields, 1
	q.Agg.Metrics = []metric{{"count", "n"}}
	q.Agg.Sort = []sortKey{{"n", "{{order}}"}}
	b, err := json.Marshal(q)
	if err != nil {
		return "", err
	}
	var buf bytes.Buffer
	if err := json.Compact(&buf, b); err != nil {
		return "", err
	}
	return buf.String(), nil
}

// tsvCell은 빈 칸을 '-'로 바꾼다. bash read가 이어진 탭을 하나로 합쳐 빈 칸을 잃기 때문이다.
func tsvCell(s string) string {
	if s == "" {
		return "-"
	}
	return s
}

// WriteTSV는 셸(run-catalog.sh)이 읽는 펼친 목록을 쓴다. 줄 종류는 run-catalog.sh 머리의 설명과 같다.
// 같은 목록이면 같은 바이트가 나온다(저장소의 queries.tsv와 비교하는 테스트가 있다).
func (c *Catalog) WriteTSV(w io.Writer) error {
	var b strings.Builder
	b.WriteString("# 자동 생성 — 손으로 고치지 않는다. 원본: tools/bench/catalog/queries.json\n")
	b.WriteString("# 다시 만들기: bench catalog export -out tools/bench/catalog/queries.tsv\n")
	line := func(cells ...string) {
		for i, c := range cells {
			if i > 0 {
				b.WriteByte('\t')
			}
			b.WriteString(tsvCell(c))
		}
		b.WriteByte('\n')
	}
	for _, p := range c.Periods {
		line("T", p.ID, strconv.FormatInt(p.Seconds, 10))
	}
	for _, v := range c.Volumes {
		line("V", v.ID, v.Order)
	}
	for _, p := range c.Picks {
		for _, f := range p.Fields {
			var d bytes.Buffer
			if err := json.Compact(&d, f.Default); err != nil {
				return err
			}
			line("P", p.ID, f.Name, f.Type, f.Transform, d.String())
		}
		q, err := p.PickQuery()
		if err != nil {
			return err
		}
		line("Q", p.ID, q)
	}
	for i := range c.Scenarios {
		s := &c.Scenarios[i]
		line("S", s.ID, s.QueryRef, s.Screen, strconv.Itoa(max(s.Users, 1)), s.Name)
	}
	for _, v := range c.Variants() {
		for _, call := range v.Scenario.Calls {
			body, err := v.RenderBody(call)
			if err != nil {
				return fmt.Errorf("%s %s %s: %w", v.Scenario.ID, v.Name, call.Part, err)
			}
			page := ""
			if call.Page > 0 {
				page = strconv.Itoa(call.Page)
			}
			line("C", v.Scenario.ID, v.Name, v.Period, v.Volume, call.Part, call.API, page, body)
		}
	}
	_, err := io.WriteString(w, b.String())
	return err
}

// knownTransforms는 고르기 값 변환 이름이다. run-catalog.sh의 같은 case와 맞춘다.
var knownTransforms = map[string]bool{"middle": true, "prefix": true, "suffix": true, "wildcard": true, "regex": true}
