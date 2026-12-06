package scan

// 형식 골든과 Go/Java 대조 (작업 A10, docs/plan/tasks/A10.md §6).
//
//   - schema/golden/formats/specs.txt: 형식 정의, input.txt: 사례, expected.txt: 기대 결과.
//   - parity.txt: input.txt의 사례를 같은 의사난수(xorshift64)로 변형한 줄들의 결과 해시. ingest-java의
//     FormatGoldenTest가 같은 파일과 바이트 단위로 같아야 한다 — 두 언어 구현이 같은 결과를 낸다는 증명이다.
//
// 기대값 다시 만들기(사람이 diff를 읽고 커밋한다):
//
//	go test ./internal/parse/scan/ -run TestFormatGolden -update

import (
	"bufio"
	"errors"
	"flag"
	"fmt"
	"hash/fnv"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

var update = flag.Bool("update", false, "형식 골든 기대값(expected.txt, parity.txt)을 다시 쓴다")

// 변형 말뭉치: 사례마다 이만큼 변형한다. Java FormatGoldenTest와 같은 값이어야 한다.
const (
	parityPerCase = 24
	paritySeed    = 0x9E3779B97F4A7C15
)

// paritySpecial은 변형에 끼워 넣는 바이트다. 형식마다 의미 있는 바이트를 고른다.
var paritySpecial = []byte{'"', '\'', '\\', '=', '|', ' ', '{', '}', '[', ']', ':', ',', '\t', 0x00, '<', '>', '`', '^', 'u', '-'}

func formatsDir(t testing.TB) string {
	t.Helper()
	dir, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	for {
		if _, err := os.Stat(filepath.Join(dir, "go.work")); err == nil {
			return filepath.Join(dir, "schema", "golden", "formats")
		}
		parent := filepath.Dir(dir)
		if parent == dir {
			t.Fatal("저장소 루트(go.work)를 찾지 못했다")
		}
		dir = parent
	}
}

type goldenSpec struct {
	spec  Spec
	names []string // 정적 이름: 봉투 + 헤더
}

// unescape는 \xHH만 푼다(input.txt·specs.txt 규칙).
func unescape(s string) []byte {
	out := make([]byte, 0, len(s))
	for i := 0; i < len(s); i++ {
		if s[i] == '\\' && i+4 <= len(s) && s[i+1] == 'x' {
			if v, err := strconv.ParseUint(s[i+2:i+4], 16, 8); err == nil {
				out = append(out, byte(v))
				i += 3
				continue
			}
		}
		out = append(out, s[i])
	}
	return out
}

func loadSpecs(t testing.TB, dir string) map[string]*goldenSpec {
	t.Helper()
	f, err := os.Open(filepath.Join(dir, "specs.txt"))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = f.Close() }() // 읽기 전용 파일이다
	specs := map[string]*goldenSpec{}
	var cur map[string]string
	var name string
	finish := func() {
		if cur != nil {
			specs[name] = buildSpec(t, name, cur)
		}
	}
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		switch {
		case line == "" || strings.HasPrefix(line, "#"):
		case strings.HasPrefix(line, "["):
			finish()
			name = strings.Trim(line, "[]")
			cur = map[string]string{}
		default:
			k, v, ok := strings.Cut(line, "=")
			if !ok {
				t.Fatalf("specs.txt: 줄 모양이 아니다: %q", line)
			}
			cur[strings.TrimSpace(k)] = string(unescape(strings.TrimSpace(v)))
		}
	}
	finish()
	return specs
}

func buildSpec(t testing.TB, name string, kv map[string]string) *goldenSpec {
	t.Helper()
	num := func(key string, def int) int {
		if v, ok := kv[key]; ok {
			n, err := strconv.Atoi(v)
			if err != nil {
				t.Fatalf("%s: %s=%q", name, key, v)
			}
			return n
		}
		return def
	}
	one := func(key string, def byte) byte {
		if v, ok := kv[key]; ok {
			if len(v) != 1 {
				t.Fatalf("%s: %s는 1바이트", name, key)
			}
			return v[0]
		}
		return def
	}
	sp := Spec{
		MinFields: num("min_fields", 0),
		Limits: schemagen.Limits{MaxLineBytes: num("max_line_bytes", 65536), MaxFields: num("max_fields", 512),
			MaxFieldBytes: num("max_field_bytes", 8192)},
		PairSepHeader: -1,
		MaxDepth:      num("max_depth", 8),
	}
	sp.Framing = map[string]schemagen.Framing{"none": schemagen.FramingNone, "syslog_rfc5424": schemagen.FramingSyslogRFC5424,
		"syslog_rfc3164": schemagen.FramingSyslogRFC3164, "syslog": schemagen.FramingSyslog}[kv["framing"]]
	sp.FramingRequired = kv["framing_required"] == "true"
	body, ok := map[string]schemagen.BodyKind{"delimited": schemagen.BodyDelimited, "leef": schemagen.BodyLEEF,
		"cef": schemagen.BodyCEF, "kv": schemagen.BodyKV, "json": schemagen.BodyJSON}[kv["body"]]
	if !ok {
		t.Fatalf("%s: body=%q", name, kv["body"])
	}
	sp.Body = body
	gs := &goldenSpec{names: append([]string{}, schemagen.EnvelopeFields...)}
	switch body {
	case schemagen.BodyDelimited:
		sp.Delimiter = one("delimiter", ',')
		sp.Quote = one("quote", 0)
	case schemagen.BodyLEEF, schemagen.BodyCEF:
		cols := strings.Split(kv["header_columns"], ",")
		gs.names = append(gs.names, cols...)
		sp.HeaderCount = len(cols)
		sp.HeaderSep = one("header_delimiter", '|')
		if src, ok := kv["pair_delimiter_source"]; ok {
			col := strings.TrimPrefix(src, "header:")
			for i, c := range cols {
				if c == col {
					sp.PairSepHeader = i
				}
			}
		}
		sp.PairSep = one("pair_delimiter", '\t')
		sp.KVSep = one("kv_separator", '=')
	case schemagen.BodyKV:
		sp.PairSep = one("pair_delimiter", ' ')
		sp.KVSep = one("kv_separator", '=')
		quotes, ok := kv["kv_quote"]
		if !ok {
			quotes = "\"'"
		}
		if quotes != "none" && len(quotes) > 0 {
			sp.Quote1 = quotes[0]
			sp.Quote2 = quotes[len(quotes)-1]
		}
		sp.Backslash = kv["escape"] != "none"
	case schemagen.BodyJSON:
		sp.ArraysSkip = kv["arrays"] == "skip"
	}
	gs.spec = sp
	return gs
}

type goldenCase struct {
	spec string
	line []byte
}

func loadCases(t testing.TB, dir string) []goldenCase {
	t.Helper()
	b, err := os.ReadFile(filepath.Join(dir, "input.txt"))
	if err != nil {
		t.Fatal(err)
	}
	var cases []goldenCase
	for _, raw := range strings.Split(strings.ReplaceAll(string(b), "\r\n", "\n"), "\n") {
		if raw == "" || strings.HasPrefix(raw, "#") {
			continue
		}
		name, line, ok := strings.Cut(raw, " ")
		if !ok {
			line = ""
		}
		cases = append(cases, goldenCase{spec: name, line: unescape(line)})
	}
	return cases
}

// quoteBytes는 기대값 파일에 쓰는 표기다: 0x20~0x7E는 그대로, 그 밖과 '\'는 \xHH. Java와 같다.
func quoteBytes(b []byte) string {
	var sb strings.Builder
	for _, c := range b {
		if c < 0x20 || c > 0x7E || c == '\\' {
			fmt.Fprintf(&sb, "\\x%02X", c)
		} else {
			sb.WriteByte(c)
		}
	}
	return sb.String()
}

func spanText(s *Scanner, v Span) string {
	if v.Start < 0 {
		return "<absent>"
	}
	return quoteBytes(s.Bytes(v))
}

// render는 한 사례의 결과를 기대값 파일의 모양으로 쓴다. Java FormatGoldenTest.render와 같다.
func render(s *Scanner, gs *goldenSpec, reason schemagen.RejectReason, ok bool) string {
	var sb strings.Builder
	if !ok {
		sb.WriteString("reject\t" + schemagen.RejectReasonNames[reason] + "\n")
		return sb.String()
	}
	fmt.Fprintf(&sb, "ok\tbody=%d\tsanitized=%d\tmalformed=%t\n", s.BodyStart, s.Sanitized, s.Malformed)
	for i, v := range s.Pos {
		fmt.Fprintf(&sb, "pos\t%d\t%s\n", i, spanText(s, v))
	}
	for i := range s.Named {
		n := &s.Named[i]
		if n.Static >= 0 {
			fmt.Fprintf(&sb, "static\t%s\t%s\n", gs.names[n.Static], spanText(s, n.Val))
		} else {
			fmt.Fprintf(&sb, "key\t%s\t%s\n", spanText(s, n.Key), spanText(s, n.Val))
		}
	}
	return sb.String()
}

// xorshift64는 Java와 같은 결정적 의사난수다(암호용이 아니다 — 변형 위치를 고를 뿐이다).
type xorshift64 uint64

func (x *xorshift64) next() uint64 {
	v := uint64(*x)
	v ^= v << 13
	v ^= v >> 7
	v ^= v << 17
	*x = xorshift64(v)
	return v
}

// mutate는 줄 하나를 1~3번 바꾼다: 자르기, 바이트 바꾸기, 특수 바이트 끼워 넣기, 지우기.
func mutate(line []byte, rnd *xorshift64) []byte {
	out := append([]byte{}, line...)
	ops := 1 + int(rnd.next()%3)
	for k := 0; k < ops; k++ {
		if len(out) == 0 {
			out = append(out, paritySpecial[rnd.next()%uint64(len(paritySpecial))])
			continue
		}
		at := int(rnd.next() % uint64(len(out)))
		switch rnd.next() % 4 {
		case 0:
			out = out[:at]
		case 1:
			out[at] = byte(rnd.next())
		case 2:
			c := paritySpecial[rnd.next()%uint64(len(paritySpecial))]
			out = append(out[:at], append([]byte{c}, out[at:]...)...)
		default:
			out = append(out[:at], out[at+1:]...)
		}
	}
	return out
}

func TestFormatGolden(t *testing.T) {
	dir := formatsDir(t)
	specs := loadSpecs(t, dir)
	cases := loadCases(t, dir)
	s := New()

	var expected strings.Builder
	for i, c := range cases {
		gs, ok := specs[c.spec]
		if !ok {
			t.Fatalf("사례 %d: 형식 정의 %q가 없다", i, c.spec)
		}
		reason, ok := s.Scan(c.line, &gs.spec)
		fmt.Fprintf(&expected, "== %d %s %s\n", i, c.spec, quoteBytes(c.line))
		expected.WriteString(render(s, gs, reason, ok))
	}

	var parity strings.Builder
	rnd := xorshift64(paritySeed)
	n := 0
	for _, c := range cases {
		gs := specs[c.spec]
		for k := 0; k < parityPerCase; k++ {
			line := mutate(c.line, &rnd)
			reason, ok := s.Scan(line, &gs.spec)
			h := fnv.New64a()
			_, _ = h.Write([]byte(render(s, gs, reason, ok))) // hash.Hash.Write는 실패하지 않는다
			fmt.Fprintf(&parity, "%d %s %016x\n", n, c.spec, h.Sum64())
			n++
		}
	}

	check := func(file, got string) {
		path := filepath.Join(dir, file)
		if *update {
			if err := os.WriteFile(path, []byte(got), 0o600); err != nil {
				t.Fatal(err)
			}
			return
		}
		want, err := os.ReadFile(path)
		if errors.Is(err, os.ErrNotExist) {
			t.Fatalf("%s가 없다. -update로 만든다", file)
		}
		if err != nil {
			t.Fatal(err)
		}
		if w := strings.ReplaceAll(string(want), "\r\n", "\n"); w != got {
			t.Errorf("%s와 다르다. 첫 차이: %s", file, firstDiff(w, got))
		}
	}
	check("expected.txt", expected.String())
	check("parity.txt", parity.String())
}

func firstDiff(want, got string) string {
	wl := strings.Split(want, "\n")
	gl := strings.Split(got, "\n")
	for i := 0; i < len(wl) && i < len(gl); i++ {
		if wl[i] != gl[i] {
			return fmt.Sprintf("줄 %d\n  기대 %q\n  실제 %q", i+1, wl[i], gl[i])
		}
	}
	return fmt.Sprintf("줄 수 기대 %d, 실제 %d", len(wl), len(gl))
}

// TestEnvelopeNumbering은 스캐너의 봉투 칸 번호가 생성물(schemagen.EnvelopeFields)과 같은지 본다.
func TestEnvelopeNumbering(t *testing.T) {
	want := map[int]string{EnvPri: "syslog.pri", EnvFacility: "syslog.facility", EnvSeverity: "syslog.severity",
		EnvVersion: "syslog.version", EnvTimestamp: "syslog.timestamp", EnvHostname: "syslog.hostname",
		EnvAppName: "syslog.app_name", EnvProcID: "syslog.procid", EnvMsgID: "syslog.msgid"}
	if len(schemagen.EnvelopeFields) != NumEnvelope {
		t.Fatalf("봉투 칸 %d개, 스캐너 %d개", len(schemagen.EnvelopeFields), NumEnvelope)
	}
	for i, name := range want {
		if schemagen.EnvelopeFields[i] != name {
			t.Errorf("번호 %d: 생성물 %q, 스캐너 %q", i, schemagen.EnvelopeFields[i], name)
		}
	}
}
