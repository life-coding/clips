package verify

// J42 검색 편의 계약(docs/plan/tasks/J42.md):
//   - 맨 값(spec/dsl/README.md §11) — 값 모양 → 후보 필드. Java DslParser·web 목 서버와 같은 판정이어야 해서 골든
//     (spec/dsl/examples/bare-values.golden.json)의 classify 표를 여기서도 돌린다. 여기 구현은 세 번째 독립 구현이다.
//   - 규칙 표(spec/dsl/bare-values.json)의 필드가 공통·카테고리 계층에 있고 모양에 맞는 타입인지(ADR-0009 — 장비 고유 칸 금지)
//   - 값 자동완성·저장된 검색·내보내기 크기 어림 경로의 권한 표기와 상한

import (
	"encoding/json"
	"net/netip"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"testing"

	v3 "github.com/pb33f/libopenapi/datamodel/high/v3"
)

type j42Rule struct {
	Shape  string `json:"shape"`
	Label  string `json:"label"`
	Reason string `json:"reason"`
	Fields []struct {
		Field string `json:"field"`
		Match string `json:"match"`
	} `json:"fields"`
}

type j42Table struct {
	Version        int       `json:"version"`
	MaxValueLength int       `json:"max_value_length"`
	Shapes         []j42Rule `json:"shapes"`
}

func j42Load(t *testing.T, name string, out any) {
	t.Helper()
	raw, err := os.ReadFile(filepath.Join(specRoot(), "dsl", name))
	if err != nil {
		t.Fatalf("%s 읽기: %v", name, err)
	}
	if err := json.Unmarshal(raw, out); err != nil {
		t.Fatalf("%s 해석: %v", name, err)
	}
}

// j42Classify는 §11.2 표를 그대로 옮긴 판정이다. 표 순서가 우선순위다.
func j42Classify(v string) string {
	switch {
	case j42IsCidr(v):
		return "cidr"
	case j42IsIPv4(v):
		return "ipv4"
	case j42IsIPv6(v):
		return "ipv6"
	case len(v) == 32 && j42IsHex(v):
		return "md5"
	case len(v) == 64 && j42IsHex(v):
		return "sha256"
	case j42IsEmail(v):
		return "email"
	case j42IsDomain(v):
		return "domain"
	case j42IsNumber(v):
		return "number"
	default:
		return "word"
	}
}

func j42IsHex(v string) bool {
	for _, c := range v {
		if !strings.ContainsRune("0123456789abcdefABCDEF", c) {
			return false
		}
	}
	return true
}

// j42Decimal은 앞 0 없는 10진수(`0`은 허용)다. ipv4 칸·대역 길이가 같이 쓴다.
func j42Decimal(v string, maxDigits, maxValue int) bool {
	if v == "" || len(v) > maxDigits || (len(v) > 1 && v[0] == '0') {
		return false
	}
	for _, c := range v {
		if c < '0' || c > '9' {
			return false
		}
	}
	n, err := strconv.Atoi(v)
	return err == nil && n <= maxValue
}

func j42IsIPv4(v string) bool {
	parts := strings.Split(v, ".")
	if len(parts) != 4 {
		return false
	}
	for _, p := range parts {
		if !j42Decimal(p, 3, 255) {
			return false
		}
	}
	return true
}

// j42IsIPv6는 netip에 맡기되 zone과 IPv4 점 표기만의 글을 막는다(§11.2 — IPv4는 앞 모양이 먼저 잡는다).
func j42IsIPv6(v string) bool {
	if !strings.Contains(v, ":") || strings.Contains(v, "%") {
		return false
	}
	addr, err := netip.ParseAddr(v)
	return err == nil && addr.Is6()
}

func j42IsCidr(v string) bool {
	addr, bits, ok := strings.Cut(v, "/")
	if !ok {
		return false
	}
	switch {
	case j42IsIPv4(addr):
		return j42Decimal(bits, 2, 32)
	case j42IsIPv6(addr):
		return j42Decimal(bits, 3, 128)
	default:
		return false
	}
}

func j42IsDomain(v string) bool {
	if len(v) > 253 {
		return false
	}
	labels := strings.Split(v, ".")
	if len(labels) < 2 {
		return false
	}
	for _, l := range labels {
		if l == "" || len(l) > 63 || l[0] == '-' || l[len(l)-1] == '-' {
			return false
		}
		for _, c := range l {
			if !j42Letter(c) && !j42Digit(c) && c != '-' {
				return false
			}
		}
	}
	tld := labels[len(labels)-1]
	if len(tld) < 2 {
		return false
	}
	for _, c := range tld {
		if !j42Letter(c) {
			return false
		}
	}
	return true
}

func j42IsEmail(v string) bool {
	if strings.Count(v, "@") != 1 {
		return false
	}
	local, domain, _ := strings.Cut(v, "@")
	if local == "" || len(local) > 64 {
		return false
	}
	for _, c := range local {
		if !j42Letter(c) && !j42Digit(c) && !strings.ContainsRune("._%+-", c) {
			return false
		}
	}
	return j42IsDomain(domain)
}

func j42Letter(c rune) bool { return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' }

func j42Digit(c rune) bool { return c >= '0' && c <= '9' }

func j42IsNumber(v string) bool {
	v = strings.TrimPrefix(v, "-")
	parts := strings.Split(v, ".")
	for _, p := range parts {
		if p == "" {
			return false
		}
		for _, c := range p {
			if c < '0' || c > '9' {
				return false
			}
		}
	}
	return true
}

// j42Format6는 RFC 5952 §4 표기다(IPv4-mapped도 16진 묶음 — §11.3). netip.String()은 mapped를 점 표기로 써서 쓰지 않는다.
func j42Format6(a [16]byte) string {
	var groups [8]uint16
	for i := range groups {
		groups[i] = uint16(a[2*i])<<8 | uint16(a[2*i+1])
	}
	bestStart, bestLen := -1, 0
	for i := 0; i < 8; {
		if groups[i] != 0 {
			i++
			continue
		}
		j := i
		for j < 8 && groups[j] == 0 {
			j++
		}
		if j-i > bestLen && j-i >= 2 {
			bestStart, bestLen = i, j-i
		}
		i = j
	}
	var b strings.Builder
	for i := 0; i < 8; i++ {
		if i == bestStart {
			b.WriteString("::")
			i += bestLen - 1
			continue
		}
		if i > 0 && i != bestStart+bestLen {
			b.WriteByte(':')
		}
		b.WriteString(strconv.FormatUint(uint64(groups[i]), 16))
	}
	return b.String()
}

// j42Range는 대역의 첫·끝 주소 글이다(§11.3 cidr_range).
func j42Range(cidr string) (string, string) {
	p := netip.MustParsePrefix(cidr).Masked()
	first := p.Addr()
	if first.Is4() {
		b := first.As4()
		for i := p.Bits(); i < 32; i++ {
			b[i/8] |= 1 << (7 - uint(i%8))
		}
		return first.String(), netip.AddrFrom4(b).String()
	}
	lo, hi := first.As16(), first.As16()
	for i := p.Bits(); i < 128; i++ {
		hi[i/8] |= 1 << (7 - uint(i%8))
	}
	return j42Format6(lo), j42Format6(hi)
}

// TestJ42BareValueClassify는 골든의 값 → 모양 표를 이 구현으로 돌린다.
func TestJ42BareValueClassify(t *testing.T) {
	var golden struct {
		Classify []struct{ Value, Shape string } `json:"classify"`
	}
	j42Load(t, "examples/bare-values.golden.json", &golden)
	if len(golden.Classify) < 20 {
		t.Fatalf("classify 사례가 %d개뿐이다", len(golden.Classify))
	}
	for _, c := range golden.Classify {
		if got := j42Classify(c.Value); got != c.Shape {
			t.Errorf("%q: 모양 %s, 골든은 %s", c.Value, got, c.Shape)
		}
	}
}

// TestJ42BareValueRules는 규칙 표가 판정 순서·필드 계층·타입 규칙을 지키는지 본다.
func TestJ42BareValueRules(t *testing.T) {
	var table j42Table
	j42Load(t, "bare-values.json", &table)
	want := []string{"cidr", "ipv4", "ipv6", "md5", "sha256", "email", "domain", "number", "word"}
	var got []string
	for _, r := range table.Shapes {
		got = append(got, r.Shape)
	}
	if !slices.Equal(got, want) {
		t.Fatalf("모양 순서 = %v, §11.2 표는 %v", got, want)
	}
	if table.MaxValueLength != 1024 {
		t.Errorf("max_value_length = %d, IR 문자열 리터럴 상한 1024여야 한다", table.MaxValueLength)
	}
	index := j42FieldIndex(t)
	for _, r := range table.Shapes {
		if r.Label == "" {
			t.Errorf("%s: label이 없다(알약 문구)", r.Shape)
		}
		if len(r.Fields) == 0 {
			if r.Reason == "" {
				t.Errorf("%s: 필드가 없는 모양은 거절 문구(reason)가 있어야 한다", r.Shape)
			}
			continue
		}
		if len(r.Fields) > 16 {
			t.Errorf("%s: 필드 %d개 — BareValue.fields maxItems 16을 넘는다", r.Shape, len(r.Fields))
		}
		for _, f := range r.Fields {
			entry, ok := index[f.Field]
			if !ok {
				t.Errorf("%s: %s가 field-index.json에 없다", r.Shape, f.Field)
				continue
			}
			if entry.Kind != "common" && entry.Kind != "category" {
				t.Errorf("%s: %s는 %s 계층이다 — 공통·카테고리만(ADR-0009)", r.Shape, f.Field, entry.Kind)
			}
			wantType := "string"
			if strings.HasPrefix(r.Shape, "ip") || r.Shape == "cidr" {
				wantType = "ip"
			}
			if !slices.Equal(entry.Types, []string{wantType}) {
				t.Errorf("%s: %s 타입 %v, %s여야 한다", r.Shape, f.Field, entry.Types, wantType)
			}
			okMatch := map[string]bool{"eq": true, "contains": r.Shape == "domain", "cidr_range": r.Shape == "cidr"}
			if !okMatch[f.Match] || (r.Shape == "cidr") != (f.Match == "cidr_range") {
				t.Errorf("%s: %s의 match %q가 모양과 맞지 않는다", r.Shape, f.Field, f.Match)
			}
		}
	}
}

// TestJ42BareValueGoldenRanges는 골든 parse의 대역 끝 주소가 이 구현의 계산과 같은지 본다(RFC 5952 표기 포함).
func TestJ42BareValueGoldenRanges(t *testing.T) {
	var golden struct {
		Parse []struct {
			DSL        string `json:"dsl"`
			Filter     any    `json:"filter"`
			BareValues []struct {
				Value, Shape string
				Column       int `json:"column"`
				Length       int `json:"length"`
			} `json:"bare_values"`
		} `json:"parse"`
	}
	j42Load(t, "examples/bare-values.golden.json", &golden)
	ranges := 0
	for _, c := range golden.Parse {
		for _, b := range c.BareValues {
			if got := j42Classify(b.Value); got != b.Shape {
				t.Errorf("%q: bare_values 모양 %s, 판정은 %s", c.DSL, b.Shape, got)
			}
			// column·length는 따옴표 포함 원문 자리다 — 그 자리를 잘라 따옴표를 벗기면 값이어야 한다(ASCII 사례만 둔다).
			if b.Column < 1 || b.Column-1+b.Length > len(c.DSL) {
				t.Errorf("%q: column %d length %d가 입력 밖이다", c.DSL, b.Column, b.Length)
				continue
			}
			src := c.DSL[b.Column-1 : b.Column-1+b.Length]
			if strings.Trim(src, `"'`) != b.Value {
				t.Errorf("%q: 자리 %q가 값 %q가 아니다", c.DSL, src, b.Value)
			}
			if b.Shape != "cidr" {
				continue
			}
			ranges++
			lo, hi := j42Range(b.Value)
			raw, _ := json.Marshal(c.Filter)
			for _, want := range []string{`"value":"` + lo + `"`, `"value":"` + hi + `"`} {
				if !strings.Contains(string(raw), want) {
					t.Errorf("%q: 필터에 %s가 없다", c.DSL, want)
				}
			}
		}
	}
	if ranges < 2 {
		t.Errorf("대역 사례가 %d개 — IPv4·IPv6 하나씩은 있어야 한다", ranges)
	}
}

// TestJ42Endpoints는 새 경로의 권한 표기와 상한을 본다. 빠지면 운영에서 기본 거부(403)이거나 읽기 관리자가 막힌다.
func TestJ42Endpoints(t *testing.T) {
	doc := s19doc(t, "data-query.yaml")
	paths := doc.Paths.PathItems
	type want struct {
		path, method, perm, class string
	}
	for _, w := range []want{
		{"/api/v1/logs/suggest", "post", "logs:event:read", ""},
		{"/api/v1/logs/export/estimate", "post", "logs:event:export", ""},
		{"/api/v1/logs/saved-searches", "get", "logs:saved-search:read", ""},
		// 읽기 관리자도 개인 검색을 만든다 — 분류는 view, 공유는 처리기가 change를 본다(createSavedSearch 설명).
		{"/api/v1/logs/saved-searches", "post", "logs:saved-search:write", "view"},
		{"/api/v1/logs/saved-searches/{savedSearchId}", "put", "logs:saved-search:write", "view"},
		{"/api/v1/logs/saved-searches/{savedSearchId}", "delete", "logs:saved-search:write", "view"},
	} {
		item := paths.GetOrZero(w.path)
		if item == nil {
			t.Errorf("%s가 없다", w.path)
			continue
		}
		op := map[string]*v3.Operation{"get": item.Get, "post": item.Post, "put": item.Put, "delete": item.Delete}[w.method]
		if op == nil {
			t.Errorf("%s %s가 없다", strings.ToUpper(w.method), w.path)
			continue
		}
		j42CheckExt(t, w.method+" "+w.path, op, w.perm, w.class)
	}

	schemas := doc.Components.Schemas
	limit := schemas.GetOrZero("ValueSuggestRequest").Schema().Properties.GetOrZero("limit").Schema()
	if limit.Maximum == nil || *limit.Maximum != 20 {
		t.Error("ValueSuggestRequest.limit maximum은 20이어야 한다(비용 상한)")
	}
	res := schemas.GetOrZero("ValueSuggestResponse").Schema()
	for _, name := range []string{"complete", "reason", "covered"} {
		if !slices.Contains(res.Required, name) {
			t.Errorf("ValueSuggestResponse.%s가 필수가 아니다 — 상한에 닿은 것을 화면이 알아야 한다", name)
		}
	}
	parse := schemas.GetOrZero("QueryParseResponse").Schema()
	if parse.Properties.GetOrZero("bare_values") == nil {
		t.Error("QueryParseResponse.bare_values가 없다")
	}
	input := schemas.GetOrZero("SavedSearchInput").Schema()
	if dsl := input.Properties.GetOrZero("dsl").Schema(); dsl.MaxLength == nil || *dsl.MaxLength != 8192 {
		t.Error("SavedSearchInput.dsl maxLength는 검색과 같은 8192여야 한다")
	}
	if input.Properties.GetOrZero("tenant_id") != nil || input.Properties.GetOrZero("owner") != nil {
		t.Error("저장 본문은 테넌트·주인을 받지 않는다 — 세션의 주체에서 온다(ADR-0002)")
	}
}

func j42CheckExt(t *testing.T, where string, op *v3.Operation, perm, class string) {
	t.Helper()
	if got, ok := s28Ext(t, op, "x-permission"); !ok || got != perm {
		t.Errorf("%s: x-permission = %q, %q여야 한다", where, got, perm)
	}
	got, has := s28Ext(t, op, "x-access-class")
	if class == "" && has {
		t.Errorf("%s: x-access-class %q가 있으면 안 된다", where, got)
	}
	if class != "" && got != class {
		t.Errorf("%s: x-access-class = %q, %q여야 한다", where, got, class)
	}
}

type j42Field struct {
	Kind  string   `json:"kind"`
	Types []string `json:"types"`
}

// j42FieldIndex는 schema/model/field-index.json의 이름 → 계층·타입이다(별칭은 alias 계층으로 온다).
func j42FieldIndex(t *testing.T) map[string]j42Field {
	t.Helper()
	var index struct {
		Names []struct {
			Name string `json:"name"`
			j42Field
		} `json:"names"`
	}
	if err := json.Unmarshal(readFileT(t, filepath.Join(schemaRoot(), "model", "field-index.json")), &index); err != nil {
		t.Fatal(err)
	}
	out := map[string]j42Field{}
	for _, n := range index.Names {
		out[n.Name] = n.j42Field
	}
	return out
}
