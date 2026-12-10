package verify

// S15 계약 검사: 끝 일치·와일드카드·정규식(spec/ir/README.md §3.7, §4 4.5·4.18·4.19).
// 스키마 모양, 무늬 문법(3.44 이스케이프·3.45 정규식 부분 문법)·상한(4.19)을 Go로 옮긴 검사기, 그 검사기가 받는 정규식이
// RE2(Go regexp — ClickHouse match와 같은 문법)로 컴파일되는지, 와일드카드·대소문자 뜻(3.43·3.46·3.47)을 예로 못 박는다.
// Lucene RegExp와의 일치는 여기서 볼 수 없다 — G가 대조 시험으로 본다(S15.md).

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
	"unicode/utf8"
)

// 무늬 상한(README §3.7 "상한", 4.19).
const (
	s15MaxRepeat     = 100
	s15MaxDepth      = 8
	s15MaxBars       = 31 // 가지 최대 32
	s15MaxQuantifier = 32
	s15MaxStars      = 16
	s15MaxPatterns   = 8
)

// 정규식 메타 글자(3.45): 글자 그대로 쓰려면 앞에 `\`.
const s15RegexMeta = `.*+?()[]{}|\^$@&~<>#"`

type s15Error struct {
	pos  int // 코드 포인트 번호(0부터)
	kind string
	msg  string
}

func (e *s15Error) Error() string { return fmt.Sprintf("%s@%d: %s", e.kind, e.pos, e.msg) }

func s15Syntax(pos int, msg string) error     { return &s15Error{pos, "invalid-pattern", msg} }
func s15TooComplex(pos int, msg string) error { return &s15Error{pos, "query-too-complex", msg} }

// s15CheckWildcard는 3.44(이스케이프 \* \? \\만)와 `*` 상한을 본다.
func s15CheckWildcard(p string) error {
	r := []rune(p)
	stars := 0
	for i := 0; i < len(r); i++ {
		switch r[i] {
		case '\\':
			if i+1 >= len(r) || !strings.ContainsRune(`*?\`, r[i+1]) {
				return s15Syntax(i, `와일드카드 이스케이프는 \* \? \\ 뿐이다`)
			}
			i++
		case '*':
			stars++
			if stars > s15MaxStars {
				return s15TooComplex(i, "`*`가 16개를 넘는다")
			}
		}
	}
	return nil
}

type s15Parser struct {
	r      []rune
	i      int
	depth  int
	bars   int
	quants int
}

// s15CheckRegex는 3.45 부분 문법과 4.19 상한을 본다.
func s15CheckRegex(p string) error {
	ps := &s15Parser{r: []rune(p)}
	if err := ps.alt(); err != nil {
		return err
	}
	if ps.i != len(ps.r) {
		return s15Syntax(ps.i, "짝 없는 `)`")
	}
	return nil
}

func (ps *s15Parser) peek() (rune, bool) {
	if ps.i >= len(ps.r) {
		return 0, false
	}
	return ps.r[ps.i], true
}

func (ps *s15Parser) alt() error {
	for {
		if err := ps.concat(); err != nil {
			return err
		}
		c, ok := ps.peek()
		if !ok || c != '|' {
			return nil
		}
		ps.bars++
		if ps.bars > s15MaxBars {
			return s15TooComplex(ps.i, "가지가 32개를 넘는다")
		}
		ps.i++
	}
}

func (ps *s15Parser) concat() error {
	pieces := 0
	for {
		c, ok := ps.peek()
		if !ok || c == '|' || c == ')' {
			if pieces == 0 {
				return s15Syntax(ps.i, "빈 가지")
			}
			return nil
		}
		if err := ps.atom(); err != nil {
			return err
		}
		if err := ps.quantifier(); err != nil {
			return err
		}
		pieces++
	}
}

func (ps *s15Parser) atom() error {
	start := ps.i
	c := ps.r[ps.i]
	switch {
	case c == '(':
		if ps.i+1 < len(ps.r) && ps.r[ps.i+1] == '?' {
			return s15Syntax(start, "`(?` 묶음(플래그·이름·둘러보기)은 받지 않는다")
		}
		ps.depth++
		if ps.depth > s15MaxDepth {
			return s15TooComplex(start, "묶음 깊이가 8을 넘는다")
		}
		ps.i++
		if err := ps.alt(); err != nil {
			return err
		}
		if c2, ok := ps.peek(); !ok || c2 != ')' {
			return s15Syntax(ps.i, "닫히지 않은 `(`")
		}
		ps.i++
		ps.depth--
		return nil
	case c == '[':
		return ps.class()
	case c == '.':
		ps.i++
		return nil
	case c == '\\':
		if ps.i+1 >= len(ps.r) || !strings.ContainsRune(s15RegexMeta, ps.r[ps.i+1]) {
			return s15Syntax(start, `\ 뒤에는 메타 글자만(줄임 클래스 \d \w \s \b 등은 받지 않는다)`)
		}
		ps.i += 2
		return nil
	case strings.ContainsRune(s15RegexMeta, c):
		return s15Syntax(start, fmt.Sprintf("이스케이프하지 않은 메타 글자 %q", c))
	default:
		ps.i++
		return nil
	}
}

func (ps *s15Parser) classChar() (rune, error) {
	c := ps.r[ps.i]
	switch c {
	case '\\':
		if ps.i+1 >= len(ps.r) || !strings.ContainsRune(`\][^-`, ps.r[ps.i+1]) {
			return 0, s15Syntax(ps.i, `클래스 안 이스케이프는 \\ \] \[ \^ \- 뿐이다`)
		}
		ps.i += 2
		return ps.r[ps.i-1], nil
	case '[', ']', '-':
		return 0, s15Syntax(ps.i, fmt.Sprintf("클래스 안의 %q는 이스케이프한다", c))
	}
	ps.i++
	return c, nil
}

func (ps *s15Parser) class() error {
	start := ps.i
	ps.i++ // [
	if c, ok := ps.peek(); ok && c == '^' {
		ps.i++
	}
	items := 0
	for {
		c, ok := ps.peek()
		if !ok {
			return s15Syntax(start, "닫히지 않은 `[`")
		}
		if c == ']' {
			if items == 0 {
				return s15Syntax(start, "빈 클래스")
			}
			ps.i++
			return nil
		}
		lo, err := ps.classChar()
		if err != nil {
			return err
		}
		if c2, ok := ps.peek(); ok && c2 == '-' {
			ps.i++
			if _, ok := ps.peek(); !ok {
				return s15Syntax(start, "닫히지 않은 `[`")
			}
			hi, err := ps.classChar()
			if err != nil {
				return err
			}
			if lo > hi {
				return s15Syntax(ps.i, "범위의 앞이 뒤보다 크다")
			}
		}
		items++
	}
}

func (ps *s15Parser) quantifier() error {
	c, ok := ps.peek()
	if !ok {
		return nil
	}
	start := ps.i
	switch c {
	case '*', '+', '?':
		ps.i++
	case '{':
		ps.i++
		n, okN := ps.number()
		if !okN {
			return s15Syntax(start, "`{` 뒤에 수가 없다(`{,m}`은 받지 않는다)")
		}
		m := n
		if c2, _ := ps.peek(); c2 == ',' {
			ps.i++
			if c3, _ := ps.peek(); c3 == '}' {
				m = s15MaxRepeat // {n,} — 상한 검사는 n만
			} else if v, okM := ps.number(); okM {
				m = v
			} else {
				return s15Syntax(ps.i, "`{n,m}`의 m이 수가 아니다")
			}
		}
		if c4, _ := ps.peek(); c4 != '}' {
			return s15Syntax(ps.i, "닫히지 않은 `{`")
		}
		ps.i++
		if n > m {
			return s15Syntax(start, "`{n,m}`에서 n > m")
		}
		if n > s15MaxRepeat || m > s15MaxRepeat {
			return s15TooComplex(start, "반복 상한 100을 넘는다")
		}
	default:
		return nil
	}
	ps.quants++
	if ps.quants > s15MaxQuantifier {
		return s15TooComplex(start, "수량자가 32개를 넘는다")
	}
	if c5, ok := ps.peek(); ok && strings.ContainsRune(`*+?{`, c5) {
		return s15Syntax(ps.i, "겹친 수량자(게으른·소유 수량자 포함)는 받지 않는다")
	}
	return nil
}

func (ps *s15Parser) number() (int, bool) {
	start := ps.i
	v := 0
	for ps.i < len(ps.r) && ps.r[ps.i] >= '0' && ps.r[ps.i] <= '9' {
		v = v*10 + int(ps.r[ps.i]-'0')
		if v > 100000 {
			v = 100000
		}
		ps.i++
	}
	return v, ps.i > start
}

// s15ASCIIFold는 3.47 대소문자 무시를 RE2 무늬로 옮긴다: ASCII 글자 하나를 [xX]로. 클래스 안은 범위 양쪽을 더한다.
// 검사기를 통과한 무늬만 받는다.
func s15ASCIIFold(p string) string {
	var b strings.Builder
	r := []rune(p)
	inClass := false
	for i := 0; i < len(r); i++ {
		c := r[i]
		if c == '\\' && i+1 < len(r) {
			b.WriteRune(c)
			b.WriteRune(r[i+1])
			i++
			continue
		}
		if c == '[' && !inClass {
			inClass = true
			b.WriteRune(c)
			continue
		}
		if c == ']' && inClass {
			inClass = false
			b.WriteRune(c)
			continue
		}
		lower, upper := c >= 'a' && c <= 'z', c >= 'A' && c <= 'Z'
		switch {
		case inClass && i+2 < len(r) && r[i+1] == '-' && (lower || upper) && ((r[i+2] >= 'a' && r[i+2] <= 'z') || (r[i+2] >= 'A' && r[i+2] <= 'Z')):
			lo, hi := c, r[i+2]
			fmt.Fprintf(&b, "%c-%c%c-%c", s15Lower(lo), s15Lower(hi), s15Upper(lo), s15Upper(hi))
			i += 2
		case inClass && (lower || upper):
			b.WriteRune(s15Lower(c))
			b.WriteRune(s15Upper(c))
		case lower || upper:
			fmt.Fprintf(&b, "[%c%c]", s15Lower(c), s15Upper(c))
		default:
			b.WriteRune(c)
		}
	}
	return b.String()
}

func s15Lower(c rune) rune {
	if c >= 'A' && c <= 'Z' {
		return c + 32
	}
	return c
}

func s15Upper(c rune) rune {
	if c >= 'a' && c <= 'z' {
		return c - 32
	}
	return c
}

// s15RE2는 IR 정규식을 ClickHouse가 쓸 RE2 무늬로 옮긴다(3.43 앞뒤 고정, 3.46 `.`은 줄바꿈 포함, 3.47 ASCII 접기).
func s15RE2(p string, caseSensitive bool) string {
	if !caseSensitive {
		p = s15ASCIIFold(p)
	}
	return `(?s)^(?:` + p + `)$`
}

// s15WildcardRE2는 와일드카드를 RE2로 옮긴다(* → .*, ? → ., 나머지 글자 그대로).
func s15WildcardRE2(p string, caseSensitive bool) string {
	var b strings.Builder
	r := []rune(p)
	for i := 0; i < len(r); i++ {
		switch r[i] {
		case '\\':
			i++
			b.WriteString(regexp.QuoteMeta(string(r[i])))
		case '*':
			b.WriteString(".*")
		case '?':
			b.WriteString(".")
		default:
			b.WriteString(regexp.QuoteMeta(string(r[i])))
		}
	}
	inner := b.String()
	if !caseSensitive {
		inner = s15ASCIIFold(inner)
	}
	return `(?s)^(?:` + inner + `)$`
}

func TestS15SchemaShapes(t *testing.T) {
	c := newIRCompiler(t)
	query, err := c.Compile(schemaID(t, "query.schema.json"))
	if err != nil {
		t.Fatal(err)
	}
	doc := func(filter string) string {
		return `{"version":"v0","time_range":{"from":"2026-12-08T00:00:00Z","to":"2026-12-09T00:00:00Z"},"filter":` + filter + `,"limit":10}`
	}
	cases := []struct {
		name string
		f    string
		ok   bool
	}{
		{"ends_with", `{"op":"ends_with","field":"signature","value":"RCE"}`, true},
		{"ends_with 대소문자 구분", `{"op":"ends_with","field":"signature","value":"RCE","case_sensitive":true}`, true},
		{"ends_with 빈 값", `{"op":"ends_with","field":"signature","value":""}`, false},
		{"ends_with에 pattern은 없다", `{"op":"ends_with","field":"signature","pattern":"RCE"}`, false},
		{"wildcard", `{"op":"wildcard","field":"signature","pattern":"EXPLOIT*SMB*"}`, true},
		{"regex", `{"op":"regex","field":"signature","pattern":"ET (SCAN|POLICY) .*","case_sensitive":true}`, true},
		{"regex에 value는 없다", `{"op":"regex","field":"signature","value":"x"}`, false},
		{"wildcard 빈 무늬", `{"op":"wildcard","field":"signature","pattern":""}`, false},
		{"무늬 256 코드 포인트까지", `{"op":"wildcard","field":"signature","pattern":"` + strings.Repeat("가", 256) + `"}`, true},
		{"무늬 257 코드 포인트", `{"op":"wildcard","field":"signature","pattern":"` + strings.Repeat("가", 257) + `"}`, false},
		{"무늬 노드에 모르는 속성", `{"op":"regex","field":"signature","pattern":"a","flags":"i"}`, false},
		{"옛 contains 그대로", `{"op":"contains","field":"url","value":"login","case_sensitive":false}`, true},
		{"and 안에서", `{"op":"and","nodes":[{"op":"ends_with","field":"signature","value":"RCE"},{"op":"not","node":{"op":"regex","field":"src_country","pattern":"K."}}]}`, true},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var d any
			if err := json.Unmarshal([]byte(doc(tc.f)), &d); err != nil {
				t.Fatalf("JSON: %v", err)
			}
			err := query.Validate(d)
			if tc.ok != (err == nil) {
				t.Errorf("기대 %v, 결과 %v", tc.ok, err)
			}
		})
	}
}

func TestS15RegexGrammar(t *testing.T) {
	cases := []struct {
		pattern string
		want    string // "" = 받음, 아니면 오류 종류
	}{
		{`ET (SCAN|POLICY) .*`, ""},
		{`(Trojan|Win32)/[A-Za-z0-9_.\-]+`, ""},
		{`a{2}b{1,}c{0,100}`, ""},
		{`[^0-9]+`, ""},
		{`\.\*\@\&\~\<\>\#\"\^\$`, ""},
		{`[\]\[\\\^\-]`, ""},
		{`(((((((a)))))))`, ""}, // 깊이 7
		{`가.나`, ""},
		{`^abc`, "invalid-pattern"}, // 앞뒤 고정은 이미 있다
		{`abc$`, "invalid-pattern"},
		{`\d+`, "invalid-pattern"}, // 줄임 클래스
		{`\w`, "invalid-pattern"},
		{`(?i)abc`, "invalid-pattern"}, // 플래그
		{`(?=a)`, "invalid-pattern"},
		{`a*?`, "invalid-pattern"}, // 게으른
		{`a**`, "invalid-pattern"},
		{`a{,3}`, "invalid-pattern"},
		{`a{3,2}`, "invalid-pattern"},
		{`a|`, "invalid-pattern"},
		{`|a`, "invalid-pattern"},
		{`()`, "invalid-pattern"},
		{`[]`, "invalid-pattern"},
		{`[a-]`, "invalid-pattern"},
		{`[z-a]`, "invalid-pattern"},
		{`a@b`, "invalid-pattern"}, // Lucene 전용 연산 글자는 이스케이프
		{`<1-5>`, "invalid-pattern"},
		{`"x"`, "invalid-pattern"},
		{`(a`, "invalid-pattern"},
		{`a)`, "invalid-pattern"},
		{`\1`, "invalid-pattern"}, // 역참조
		{`a{101}`, "query-too-complex"},
		{strings.Repeat("(", 9) + "a" + strings.Repeat(")", 9), "query-too-complex"}, // 깊이 9
		{strings.Repeat("(", 8) + "a" + strings.Repeat(")", 8), ""},                  // 깊이 8까지
		{strings.Repeat("a|", 32) + "a", "query-too-complex"},
		{strings.Repeat("a?", 33), "query-too-complex"},
	}
	for _, tc := range cases {
		t.Run(tc.pattern, func(t *testing.T) {
			err := s15CheckRegex(tc.pattern)
			got := ""
			if e, ok := err.(*s15Error); ok {
				got = e.kind
			} else if err != nil {
				got = err.Error()
			}
			if got != tc.want {
				t.Fatalf("기대 %q, 결과 %q (%v)", tc.want, got, err)
			}
			// 받는 무늬는 RE2(ClickHouse match, Go regexp)가 같은 문법으로 읽는다 — 대소문자 두 경우 모두.
			if tc.want == "" {
				for _, cs := range []bool{true, false} {
					if _, err := regexp.Compile(s15RE2(tc.pattern, cs)); err != nil {
						t.Errorf("RE2가 읽지 못한다(case_sensitive=%v): %v", cs, err)
					}
				}
			}
		})
	}
}

func TestS15WildcardGrammar(t *testing.T) {
	cases := []struct {
		pattern string
		want    string
	}{
		{`EXPLOIT*SMB*`, ""},
		{`a?c`, ""},
		{`\*\?\\`, ""},
		{`100%_x.[y]`, ""}, // 와일드카드에서 %·_·.·[ 는 글자 그대로
		{`a\b`, "invalid-pattern"},
		{`a\`, "invalid-pattern"},
		{strings.Repeat("*a", 16), ""},
		{strings.Repeat("*a", 17), "query-too-complex"},
	}
	for _, tc := range cases {
		t.Run(tc.pattern, func(t *testing.T) {
			err := s15CheckWildcard(tc.pattern)
			got := ""
			if e, ok := err.(*s15Error); ok {
				got = e.kind
			}
			if got != tc.want {
				t.Fatalf("기대 %q, 결과 %q", tc.want, got)
			}
		})
	}
}

// TestS15Semantics는 3.43(앞뒤 고정)·3.44·3.46(코드 포인트·줄바꿈)·3.47(ASCII만 접기)을 예로 못 박는다.
func TestS15Semantics(t *testing.T) {
	cases := []struct {
		kind, pattern, value string
		caseSensitive        bool
		want                 bool
	}{
		{"wildcard", "EXPLOIT*SMB*", "EXPLOIT SMB RCE", true, true},
		{"wildcard", "EXPLOIT*SMB*", "ET EXPLOIT SMB", true, false}, // 앞뒤 고정
		{"wildcard", "exploit*", "EXPLOIT SMB", false, true},        // ASCII 접기
		{"wildcard", "a?c", "a가c", true, true},                      // ? = 코드 포인트 하나
		{"wildcard", "a?c", "a가나c", true, false},
		{"wildcard", `100\*`, "100*", true, true},
		{"wildcard", `100\*`, "1000", true, false},
		{"wildcard", "a_c", "abc", true, false}, // _는 글자 그대로
		{"wildcard", "a*", "a\nb", true, true},  // * 는 줄바꿈도
		{"regex", "ET (SCAN|POLICY) .*", "ET SCAN Possible SSH Scan", true, true},
		{"regex", "ET (SCAN|POLICY) .*", "x ET SCAN y", true, false}, // 앞뒤 고정
		{"regex", "et scan.*", "ET SCAN x", false, true},
		{"regex", "et scan.*", "ET SCAN x", true, false},
		{"regex", "a.c", "a\nc", true, true}, // . 은 줄바꿈 포함
		{"regex", "a.c", "a가c", true, true},
		{"regex", "é", "É", false, false}, // ASCII 밖은 접지 않는다
		{"regex", "[a-c]+", "ABC", false, true},
		{"regex", "(Trojan|Win32)/[A-Za-z0-9_.\\-]+", "Trojan/Win32.SmartFortress2012", true, true},
		{"regex", "(Trojan|Win32)/[A-Za-z0-9_.\\-]+", "Win32/Bagz.worm.155140-zip-MIME-AHN", true, true},
		{"regex", "(Trojan|Win32)/[A-Za-z0-9_.\\-]+", "Trojan/Win32 Fortress", true, false},
	}
	for _, tc := range cases {
		t.Run(tc.kind+" "+tc.pattern+" "+tc.value, func(t *testing.T) {
			var expr string
			if tc.kind == "wildcard" {
				if err := s15CheckWildcard(tc.pattern); err != nil {
					t.Fatal(err)
				}
				expr = s15WildcardRE2(tc.pattern, tc.caseSensitive)
			} else {
				if err := s15CheckRegex(tc.pattern); err != nil {
					t.Fatal(err)
				}
				expr = s15RE2(tc.pattern, tc.caseSensitive)
			}
			got := regexp.MustCompile(expr).MatchString(tc.value)
			if got != tc.want {
				t.Errorf("%s: 기대 %v, 결과 %v", expr, tc.want, got)
			}
		})
	}
}

// s15Patterns는 필터 트리에서 무늬 노드를 모은다.
func s15Patterns(node any, out *[]map[string]any) {
	switch v := node.(type) {
	case map[string]any:
		if op, _ := v["op"].(string); op == "wildcard" || op == "regex" {
			*out = append(*out, v)
		}
		for _, child := range v {
			s15Patterns(child, out)
		}
	case []any:
		for _, child := range v {
			s15Patterns(child, out)
		}
	}
}

// TestS15Examples: 예제 q24~q27의 무늬가 문법·상한을 지키고, README·엔진 계약·문제 유형에 이어져 있다.
func TestS15Examples(t *testing.T) {
	root := irDir()
	files := map[string]string{
		"q24-ends-with.json":   "pending-search",
		"q25-wildcard.json":    "pending-search",
		"q26-regex.json":       "pending-search",
		"q27-regex-top-n.json": "pending",
	}
	readme, err := os.ReadFile(filepath.Join(root, "README.md"))
	if err != nil {
		t.Fatal(err)
	}
	ops := map[string]bool{}
	for name, dir := range files {
		doc := loadJSON(t, filepath.Join(root, "examples", dir, name))
		if !strings.Contains(string(readme), dir+"/"+name) {
			t.Errorf("README가 예제 %s/%s를 가리키지 않는다", dir, name)
		}
		obj := doc.(map[string]any)
		var patterns []map[string]any
		s15Patterns(obj["filter"], &patterns)
		if len(patterns) > s15MaxPatterns {
			t.Errorf("%s: 무늬 노드가 %d개(상한 %d)", name, len(patterns), s15MaxPatterns)
		}
		for _, p := range patterns {
			op := p["op"].(string)
			ops[op] = true
			pattern, _ := p["pattern"].(string)
			if utf8.RuneCountInString(pattern) > 256 {
				t.Errorf("%s: 무늬가 256 코드 포인트를 넘는다", name)
			}
			check := s15CheckRegex
			if op == "wildcard" {
				check = s15CheckWildcard
			}
			if perr := check(pattern); perr != nil {
				t.Errorf("%s: %s 무늬 %q: %v", name, op, pattern, perr)
			}
		}
		if strings.Contains(fmt.Sprint(obj["filter"]), "ends_with") {
			ops["ends_with"] = true
		}
	}
	for _, op := range []string{"ends_with", "wildcard", "regex"} {
		if !ops[op] {
			t.Errorf("예제가 %s를 쓰지 않는다", op)
		}
	}
	engine, err := os.ReadFile(filepath.Join(specRoot(), "interfaces", "query-engine.md"))
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(engine), "| 5.12 | **끝 일치·와일드카드·정규식 (S15).**") {
		t.Error("query-engine.md에 §5.12(능력 알림)가 없다")
	}
	common, err := os.ReadFile(filepath.Join(specRoot(), "openapi", "common.yaml"))
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(common), "urn:problem:data.query.invalid-pattern") {
		t.Error("common.yaml에 invalid-pattern 문제 유형이 없다")
	}
}
