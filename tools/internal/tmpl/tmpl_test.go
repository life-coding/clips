package tmpl

import (
	"encoding/json"
	"errors"
	"net/netip"
	"regexp"
	"strconv"
	"strings"
	"testing"
	"testing/fstest"
	"time"
)

var fixedNow = time.Date(2026, 12, 6, 9, 30, 5, 123456000, time.UTC)

func mustCompile(t *testing.T, tp *Template, opt Options) *Program {
	t.Helper()
	p, err := Compile([]MixEntry{{Template: tp, Weight: 1}}, opt)
	if err != nil {
		t.Fatalf("컴파일: %v", err)
	}
	return p
}

func line(p *Program, seq uint64) string { return string(p.Append(nil, seq, fixedNow)) }

// sampleTemplate은 형식 시험용 템플릿이다. 값에 구분자·따옴표·공백이 섞인 고정값을 일부러 넣는다.
func sampleTemplate(kind, header string) *Template {
	return &Template{
		ID: "user:sample", Name: "sample",
		Format: LineFormat{Kind: kind},
		Header: &SyslogHeader{Kind: header, AppName: "fw", MsgID: "100", HostnameField: Ptr("host")},
		Fields: []Field{
			{Name: "host", Generator: Generator{Kind: KindEnum, Enum: &GenEnum{Values: []Weighted{{"fw-01", 1}, {"fw-02", 1}}}}},
			{Name: "src", Generator: Generator{Kind: KindIP, IP: &GenIP{Cardinality: Ptr(10), Group: Ptr("s")}}},
			{Name: "cc", Generator: Generator{Kind: KindEnum, Enum: &GenEnum{Values: []Weighted{{"KR", 1}, {"US", 1}}, Group: Ptr("s")}}},
			{Name: "port", ValueType: ValueNumber, Generator: Generator{Kind: KindPort, Port: &GenPort{Values: []PortWeight{{443, 1}}, RandomRatio: 0.5}}},
			{Name: "msg", Generator: Fixed(`a,b "c" d=e	f`)},
			{Name: "src_copy", Generator: Generator{Kind: KindRef, Ref: &GenRef{Field: "src"}}},
			{Name: "empty", Generator: Fixed("")},
		},
	}
}

// 형식 × 헤더마다 줄 모양(골든 규칙)을 본다. 값이 무작위라 바이트 비교 대신 구조를 검사한다.
func TestFormatsAndHeaders(t *testing.T) {
	headerRE := map[string]*regexp.Regexp{
		HeaderNone:    regexp.MustCompile(`^`),
		HeaderRFC5424: regexp.MustCompile(`^<134>1 2026-12-06T09:30:05\.123456Z fw-0[12] fw - 100 - `),
		HeaderRFC3164: regexp.MustCompile(`^<134>Dec  6 09:30:05 fw-0[12] fw: `),
	}
	for _, kind := range []string{FormatCSV, FormatLEEF, FormatKV, FormatJSON} {
		for _, h := range []string{HeaderNone, HeaderRFC5424, HeaderRFC3164} {
			t.Run(kind+"/"+h, func(t *testing.T) {
				p := mustCompile(t, sampleTemplate(kind, h), Options{Seed: 7})
				for i := 0; i < 50; i++ {
					l := line(p, uint64(i))
					loc := headerRE[h].FindStringIndex(l)
					if loc == nil {
						t.Fatalf("헤더가 틀렸다: %q", l)
					}
					body := l[loc[1]:]
					if strings.ContainsAny(body, "\n\r") {
						t.Fatalf("줄바꿈이 섞였다: %q", l)
					}
					checkBody(t, kind, body)
				}
			})
		}
	}
}

func checkBody(t *testing.T, kind, body string) {
	t.Helper()
	switch kind {
	case FormatCSV:
		parts := strings.Split(body, ",")
		if len(parts) != 7 {
			t.Fatalf("CSV 필드 수 %d (7이어야 한다): %q", len(parts), body)
		}
		if parts[1] != parts[5] {
			t.Fatalf("ref 값이 원본과 다르다: %q vs %q", parts[1], parts[5])
		}
		if _, err := netip.ParseAddr(parts[1]); err != nil {
			t.Fatalf("IP가 아니다: %q", parts[1])
		}
	case FormatLEEF:
		if !strings.HasPrefix(body, "LEEF:2.0||||") || !strings.Contains(body, "|x09|") {
			t.Fatalf("LEEF 머리가 틀렸다: %q", body)
		}
		attrs := strings.Split(body[strings.Index(body, "|x09|")+5:], "\t")
		if len(attrs) != 6 { // empty는 항상 빈 값이라 뺀다
			t.Fatalf("LEEF 속성 수 %d: %q", len(attrs), body)
		}
		for _, a := range attrs {
			if !strings.Contains(a, "=") {
				t.Fatalf("key=value가 아니다: %q", a)
			}
		}
	case FormatKV:
		pairs := strings.Split(body, " ")
		if len(pairs) != 6 {
			t.Fatalf("kv 쌍 수 %d: %q", len(pairs), body)
		}
	case FormatJSON:
		var m map[string]any
		if err := json.Unmarshal([]byte(body), &m); err != nil {
			t.Fatalf("JSON이 아니다: %v: %q", err, body)
		}
		if m["msg"] != "a,b \"c\" d=e\tf" {
			t.Fatalf("JSON 이스케이프가 틀렸다: %q", m["msg"])
		}
		if _, ok := m["port"].(float64); !ok {
			t.Fatalf("number 필드가 숫자가 아니다: %#v", m["port"])
		}
		if m["src"] != m["src_copy"] {
			t.Fatalf("ref 값이 다르다")
		}
	}
}

// 무리: 같은 출발지 IP에는 늘 같은 국가가 붙는다.
func TestGroupKeepsValuesTogether(t *testing.T) {
	p := mustCompile(t, sampleTemplate(FormatCSV, HeaderNone), Options{Seed: 1})
	seen := map[string]string{}
	for i := 0; i < 2000; i++ {
		parts := strings.Split(line(p, uint64(i)), ",")
		if cc, ok := seen[parts[1]]; ok && cc != parts[2] {
			t.Fatalf("IP %s의 국가가 %s와 %s로 바뀌었다", parts[1], cc, parts[2])
		}
		seen[parts[1]] = parts[2]
	}
	if len(seen) > 10 {
		t.Fatalf("카디널리티 10을 넘었다: %d", len(seen))
	}
}

// 같은 seed·같은 워커 번호면 같은 바이트, 워커 번호가 다르면 다른 수열.
func TestSeedReproducible(t *testing.T) {
	tp := sampleTemplate(FormatJSON, HeaderRFC5424)
	a := mustCompile(t, tp, Options{Seed: 42})
	b := mustCompile(t, tp, Options{Seed: 42})
	c := a.Clone(1)
	same, diff := true, false
	for i := 0; i < 100; i++ {
		la, lb, lc := line(a, uint64(i)), line(b, uint64(i)), line(c, uint64(i))
		same = same && la == lb
		diff = diff || la != lc
	}
	if !same {
		t.Fatal("같은 seed인데 출력이 다르다")
	}
	if !diff {
		t.Fatal("워커 스트림이 같은 수열을 낸다")
	}
}

func gen1(t *testing.T, g Generator, opt Options) *Program {
	t.Helper()
	return mustCompile(t, &Template{ID: "user:g", Name: "g", Format: LineFormat{Kind: FormatCSV}, Fields: []Field{{Name: "v", Generator: g}}}, opt)
}

func TestGenerators(t *testing.T) {
	cases := []struct {
		name  string
		g     Generator
		check func(string) bool
	}{
		{"int_range", Generator{Kind: KindIntRange, IntRange: &GenIntRange{Min: -5, Max: 5}}, func(s string) bool {
			v, err := strconv.Atoi(s)
			return err == nil && v >= -5 && v <= 5
		}},
		{"int_range zipf", Generator{Kind: KindIntRange, IntRange: &GenIntRange{Min: 100, Max: 199, Distribution: DistZipf}}, func(s string) bool {
			v, err := strconv.Atoi(s)
			return err == nil && v >= 100 && v <= 199
		}},
		{"float_range", Generator{Kind: KindFloatRange, FloatRange: &GenFloatRange{Min: 1, Max: 2, Decimals: Ptr(3)}}, func(s string) bool {
			v, err := strconv.ParseFloat(s, 64)
			return err == nil && v >= 1 && v <= 2 && len(s) == 5
		}},
		{"ipv6", Generator{Kind: KindIP, IP: &GenIP{CIDR: []string{"2001:db8::/64"}, Cardinality: Ptr(50)}}, func(s string) bool {
			a, err := netip.ParseAddr(s)
			return err == nil && a.Is6() && netip.MustParsePrefix("2001:db8::/64").Contains(a)
		}},
		{"ipv4 small cidr", Generator{Kind: KindIP, IP: &GenIP{CIDR: []string{"10.1.2.0/30"}, Cardinality: Ptr(100)}}, func(s string) bool {
			return s == "10.1.2.1" || s == "10.1.2.2"
		}},
		{"uuid", Generator{Kind: KindUUID, UUID: &GenUUID{}}, regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$`).MatchString},
		{"pattern", Generator{Kind: KindPattern, Pattern: &GenPattern{Pattern: `host-##^?.ex\#`}}, regexp.MustCompile(`^host-[0-9]{2}[A-Z][a-z]\.ex#$`).MatchString},
		{"charset", Generator{Kind: KindCharset, Charset: &GenCharset{Charset: "hex", MinLength: 2, MaxLength: 4}}, regexp.MustCompile(`^[0-9a-f]{2,4}$`).MatchString},
		{"charset custom drops delimiter", Generator{Kind: KindCharset, Charset: &GenCharset{Charset: "custom", Chars: ",x", MinLength: 3, MaxLength: 3}}, func(s string) bool { return s == "xxx" }},
		{"timestamp epoch_ms", Generator{Kind: KindTimestamp, Timestamp: &GenTimestamp{Layout: "epoch_ms"}}, func(s string) bool { return s == strconv.FormatInt(fixedNow.UnixMilli(), 10) }},
		{"timestamp custom tz", Generator{Kind: KindTimestamp, Timestamp: &GenTimestamp{Layout: "custom", Pattern: "yyyy/MM/dd HH:mm:ss.SSS", UTCOffsetMinutes: 540}}, func(s string) bool { return s == "2026/12/06 18:30:05.123" }},
		{"timestamp jitter", Generator{Kind: KindTimestamp, Timestamp: &GenTimestamp{Layout: "epoch_s", JitterMS: 2000}}, func(s string) bool {
			v, _ := strconv.ParseInt(s, 10, 64)
			return v >= fixedNow.Unix()-2 && v <= fixedNow.Unix()+2
		}},
		{"timestamp range", Generator{Kind: KindTimestamp, Timestamp: &GenTimestamp{Source: "range", Start: Ptr("2026-01-01T00:00:00Z"), End: Ptr("2026-01-02T00:00:00Z"), Layout: "rfc3339"}}, func(s string) bool {
			v, err := time.Parse(time.RFC3339, s)
			return err == nil && v.Year() == 2026 && v.YearDay() == 1
		}},
		{"port", Generator{Kind: KindPort, Port: &GenPort{RandomMin: Ptr(5000), RandomMax: Ptr(5001)}}, func(s string) bool { return s == "5000" || s == "5001" }},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			p := gen1(t, tc.g, Options{Seed: 9})
			for i := 0; i < 300; i++ {
				if v := line(p, uint64(i)); !tc.check(v) {
					t.Fatalf("값이 틀렸다: %q", v)
				}
			}
		})
	}
}

func TestSequencePerWorker(t *testing.T) {
	p := gen1(t, Generator{Kind: KindSequence, Sequence: &GenSequence{Start: Ptr(int64(1)), Stride: Ptr(int64(1000)), Pad: 6}}, Options{})
	w := gen1(t, Generator{Kind: KindSequence, Sequence: &GenSequence{WrapAt: Ptr(int64(3))}}, Options{})
	if s := line(w, 0) + line(w, 0) + line(w, 0) + line(w, 0); s != "1231" {
		t.Fatalf("wrap_at: %s", s)
	}
	var got []string
	for i := 0; i < 4; i++ {
		got = append(got, line(p, 0))
	}
	if strings.Join(got, ",") != "000001,000002,000003,000004" {
		t.Fatalf("순번: %v", got)
	}
	if v := line(p.Clone(2), 0); v != "002001" {
		t.Fatalf("워커 2의 첫 값: %s", v)
	}
}

func TestDictionaryGenerator(t *testing.T) {
	fsys := fstest.MapFS{
		"d/proto.json":       {Data: []byte(`{"tables":{"labels":{"values":{"TCP":6,"UDP":17}}}}`)},
		"d/device-type.json": {Data: []byte(`{"device_types":[{"code":5,"name":"IPS"},{"code":1,"name":"NGFW"}]}`)},
	}
	d, err := LoadDictionaries(fsys, "d")
	if err != nil {
		t.Fatal(err)
	}
	if dt := d.DeviceTypes(); len(dt) != 2 || dt[0].Name != "NGFW" {
		t.Fatalf("장비 유형: %+v", dt)
	}
	p := gen1(t, Generator{Kind: KindDictionary, Dictionary: &GenDictionary{Name: "proto.labels", Weights: []Weighted{{"UDP", 1}}}}, Options{Dicts: d})
	if v := line(p, 0); v != "UDP" {
		t.Fatalf("사전 값: %q", v)
	}
	p = gen1(t, Generator{Kind: KindDictionary, Dictionary: &GenDictionary{Name: "proto.labels", Emit: "label", Weights: []Weighted{{"TCP", 1}}}}, Options{Dicts: d})
	if v := line(p, 0); v != "6" {
		t.Fatalf("사전 라벨: %q", v)
	}
}

func TestCompileErrors(t *testing.T) {
	bad := &Template{ID: "user:bad", Name: "bad", Format: LineFormat{Kind: FormatJSON, Delimiter: "a"}, Fields: []Field{
		{Name: "a", Generator: Generator{Kind: KindRef, Ref: &GenRef{Field: "b"}}},
		{Name: "b", Generator: Generator{Kind: KindIntRange, IntRange: &GenIntRange{Min: 5, Max: 1}}},
		{Name: "b", Generator: Generator{Kind: KindDictionary, Dictionary: &GenDictionary{Name: "nope"}}},
		{Name: "bad name!", Generator: Generator{Kind: KindPattern, Pattern: &GenPattern{Pattern: "x", Group: Ptr("g")}}},
	}}
	err := Check(bad, Options{})
	var ce *CompileError
	if !errors.As(err, &ce) {
		t.Fatalf("CompileError가 아니다: %v", err)
	}
	want := []string{"format.delimiter", "fields[0].generator.field", "fields[1].generator.max", "fields[2].name", "fields[2].generator.name", "fields[3].name", "fields[3].generator.group"}
	got := map[string]bool{}
	for _, is := range ce.Issues {
		got[is.Path] = true
	}
	for _, w := range want {
		if !got[w] {
			t.Errorf("문제 %s가 없다. 받은 것: %+v", w, ce.Issues)
		}
	}
}

func TestGeneratorJSONStrict(t *testing.T) {
	var g Generator
	if err := json.Unmarshal([]byte(`{"kind":"ip","cidr":["10.0.0.0/8"],"cardinality":5}`), &g); err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal([]byte(`{"kind":"ip","pattern":"x"}`), &g); err == nil {
		t.Fatal("ip에 없는 키(pattern)를 받았다")
	}
	if err := json.Unmarshal([]byte(`{"kind":"regex"}`), &g); err == nil {
		t.Fatal("모르는 종류를 받았다")
	}
	out, err := json.Marshal(Generator{Kind: KindUUID, UUID: &GenUUID{}})
	if err != nil || string(out) != `{"kind":"uuid"}` {
		t.Fatalf("쓰기: %s %v", out, err)
	}
}

// 생성 경로에 할당이 없어야 한다 (AGENTS.md §5.6). 사용자 템플릿 경로 전체를 덮는다.
func TestAppendDoesNotAllocate(t *testing.T) {
	for _, kind := range []string{FormatCSV, FormatLEEF, FormatKV, FormatJSON} {
		tp := sampleTemplate(kind, HeaderRFC5424)
		tp.Fields = append(tp.Fields,
			Field{Name: "u", Generator: Generator{Kind: KindUUID, UUID: &GenUUID{}}},
			Field{Name: "ts", Generator: Generator{Kind: KindTimestamp, Timestamp: &GenTimestamp{Layout: "custom", Pattern: "yyyyMMdd HH:mm:ss", UTCOffsetMinutes: 540, JitterMS: 10}}},
			Field{Name: "seq", Generator: Generator{Kind: KindSequence, Sequence: &GenSequence{}}},
			Field{Name: "pat", Generator: Generator{Kind: KindPattern, Pattern: &GenPattern{Pattern: "u###"}}},
			Field{Name: "cs", Generator: Generator{Kind: KindCharset, Charset: &GenCharset{MinLength: 4, MaxLength: 8}}},
			Field{Name: "f", Generator: Generator{Kind: KindFloatRange, FloatRange: &GenFloatRange{Min: 0, Max: 9}}},
		)
		p := mustCompile(t, tp, Options{Seed: 1, ProbeTrailer: true})
		buf := make([]byte, 0, 64<<10)
		allocs := testing.AllocsPerRun(1000, func() {
			buf = p.Append(buf[:0], 1, fixedNow)
		})
		if allocs != 0 {
			t.Errorf("%s: 이벤트당 할당 %.1f회", kind, allocs)
		}
	}
}

func BenchmarkAppendUserTemplate(b *testing.B) {
	p, err := Compile([]MixEntry{{Template: sampleTemplate(FormatCSV, HeaderRFC5424), Weight: 1}}, Options{Seed: 1})
	if err != nil {
		b.Fatal(err)
	}
	buf := make([]byte, 0, 64<<10)
	b.ReportAllocs()
	for i := 0; i < b.N; i++ {
		buf = p.Append(buf[:0], uint64(i), fixedNow)
	}
}
