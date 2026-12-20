package scan

import (
	"fmt"
	"strings"
	"testing"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// TestAdversarial은 적대적 입력이 panic 없이 정해진 이유로 거절되는지 본다(docs/coding-rules.md §3.1).
// 크기는 상한보다 훨씬 크게 잡는다 — 루프 횟수·깊이·할당이 입력에 끌려가지 않아야 한다.
func TestAdversarial(t *testing.T) {
	specs := loadSpecs(t, formatsDir(t))
	rep := func(s string, n int) string { return strings.Repeat(s, n) }
	cases := []struct {
		name, spec, line string
		reason           schemagen.RejectReason
	}{
		{"JSON 깊이 폭탄", "json", rep(`{"a":`, 10000) + "1" + rep("}", 10000), schemagen.RejectNestingTooDeep},
		{"JSON 배열 폭탄(건너뛰기도 깊이를 센다)", "json-skip", `{"a":` + rep("[", 60000), schemagen.RejectNestingTooDeep},
		{"JSON 잎이 많다", "json", "{" + strings.TrimSuffix(rep(`"a":1,`, 1000), ",") + "}", schemagen.RejectTooManyFields},
		{"JSON 키가 길다", "json", `{"` + rep("k", 300) + `":1}`, schemagen.RejectFieldTooLong},
		{"JSON 경로가 길다", "json", `{"` + rep("k", 200) + `":{"` + rep("k", 100) + `":1}}`, schemagen.RejectFieldTooLong},
		{"JSON 값이 길다", "json", `{"a":"` + rep("v", 9000) + `"}`, schemagen.RejectFieldTooLong},
		{"JSON 숫자가 길다", "json", `{"a":` + rep("9", 9000) + `}`, schemagen.RejectFieldTooLong},
		{"JSON 잘린 이스케이프", "json", `{"a":"\`, schemagen.RejectSyntaxInvalid},
		{"JSON 잘린 유니코드", "json", `{"a":"\u00`, schemagen.RejectSyntaxInvalid},
		{"kv 쌍이 많다", "kv", rep("a=1 ", 1000), schemagen.RejectTooManyFields},
		{"kv 키가 길다", "kv", rep("k", 300) + "=1", schemagen.RejectFieldTooLong},
		{"kv 따옴표 값이 길다", "kv", `a="` + rep("v", 9000) + `"`, schemagen.RejectFieldTooLong},
		{"kv 닫히지 않은 따옴표 + 이스케이프 끝", "kv", `a="x\`, schemagen.RejectSyntaxInvalid},
		{"CEF 확장 쌍이 많다", "cef", "CEF:0|Clips|X|1|1|N|1|" + rep("a=1 ", 1000), schemagen.RejectTooManyFields},
		{"CEF 확장 값이 길다", "cef", "CEF:0|Clips|X|1|1|N|1|a=" + rep("v ", 5000), schemagen.RejectFieldTooLong},
		{"CEF 헤더 칸이 길다", "cef", "CEF:0|" + rep("v", 9000) + "|X|1|1|N|1|", schemagen.RejectFieldTooLong},
		{"CEF 이스케이프만", "cef", "CEF:0|" + rep(`\`, 5000), schemagen.RejectTooFewFields},
		{"LEEF 속성이 많다", "leef", "LEEF:2.0|Clips|IPS|1.0|event||" + rep("a=1\t", 1000), schemagen.RejectTooManyFields},
		{"CSV 칸이 많다", "csv", rep("a,", 1000), schemagen.RejectTooManyFields},
		{"CSV 따옴표 칸이 길다", "csv-quoted", `"` + rep("v", 9000) + `"`, schemagen.RejectFieldTooLong},
		{"SD 파라미터가 많다(봉투 필수)", "kv-5424", "<13>1 - - - - - [x" + rep(` a="1"`, 1000) + "] a=1", schemagen.RejectFramingInvalid},
		{"SD 이름이 길다", "kv-5424", "<13>1 - - - - - [" + rep("x", 40) + "] a=1", schemagen.RejectFramingInvalid},
		{"5424 호스트가 길다", "kv-5424", "<13>1 - " + rep("h", 300) + " - - - - a=1", schemagen.RejectFramingInvalid},
		{"5424 SD 닫힘 없음", "kv-5424", "<13>1 - - - - - [x a=\"" + rep(`\"`, 3000), schemagen.RejectFramingInvalid},
		{"PRI 자릿수 초과", "kv-3164", "<0134>Dec  6 10:00:00 h a: b=1", schemagen.RejectFramingInvalid},
		{"줄 상한", "kv-small", rep("a", 65), schemagen.RejectLineTooLong},
	}
	s := New()
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			gs := specs[tc.spec]
			reason, ok := s.Scan([]byte(tc.line), &gs.spec)
			if ok || reason != tc.reason {
				t.Fatalf("ok=%v 이유 %s, 기대 %s", ok, schemagen.RejectReasonNames[reason], schemagen.RejectReasonNames[tc.reason])
			}
		})
	}
}

// TestTruncationNeverPanics는 골든 사례를 모든 위치에서 자르고, 모든 바이트를 하나씩 바꿔도 panic하지 않고
// 결과 위치가 버퍼 안에 있는지 본다(잘린 줄은 수신에서 흔하다).
func TestTruncationNeverPanics(t *testing.T) {
	dir := formatsDir(t)
	specs := loadSpecs(t, dir)
	s := New()
	for _, c := range loadCases(t, dir) {
		gs := specs[c.spec]
		for cut := 0; cut <= len(c.line); cut++ {
			line := c.line[:cut]
			if _, ok := s.Scan(line, &gs.spec); ok {
				checkSpans(t, s, c.spec, line)
			}
		}
		for _, b := range []byte{0, '"', '\\', '|', '=', '{', '[', ' ', 0xFF} {
			for at := 0; at < len(c.line); at++ {
				line := append([]byte{}, c.line...)
				line[at] = b
				if _, ok := s.Scan(line, &gs.spec); ok {
					checkSpans(t, s, c.spec, line)
				}
			}
		}
	}
}

func checkSpans(t *testing.T, s *Scanner, spec string, line []byte) {
	t.Helper()
	limit := int32(len(line)) + int32(len(s.work))
	ok := func(v Span) bool { return v.Start < 0 || (v.Start <= v.End && v.End <= limit) }
	for _, v := range s.Pos {
		if !ok(v) {
			t.Fatalf("%s %q: 자리 칸 위치 %v가 버퍼 밖", spec, line, v)
		}
	}
	for _, n := range s.Named {
		if !ok(n.Val) || !ok(n.Key) {
			t.Fatalf("%s %q: 이름 칸 위치 %v가 버퍼 밖", spec, line, n)
		}
		_ = s.Bytes(n.Val) // 가상 버퍼 경계(줄|작업 버퍼)를 넘는 위치면 여기서 panic한다
	}
}

// benchLines는 형식별 대표 줄이다. 길이는 PoC 장비 로그(400~900바이트)와 비슷하게 맞췄다.
var benchLines = []struct{ name, spec, line string }{
	{"csv-5424", "csv-5424", "<134>1 2026-12-06T10:00:00.123Z fw01.example.com clipsfw 1234 TRAFFIC - " +
		strings.Repeat("1740734285`336ec3`NGFW`0``2101`192.0.2.10`198.51.100.5`40000`443`TCP`allow`", 6)},
	{"leef", "leef", "LEEF:2.0|Clips|IPS|1.0|event||" + strings.Repeat("src=192.0.2.1\tdst=198.51.100.2\tproto=TCP\tsev=3\tname=Port scan\t", 6)},
	{"cef", "cef", "<134>Dec  6 10:00:00 fw01 CEF:0|Clips|Firewall|1.0|100|Port scan detected|7|" +
		strings.Repeat("src=192.0.2.10 dst=198.51.100.5 spt=40000 dpt=22 msg=Port scan from host with spaces act=blocked ", 4)},
	{"kv", "kv", "<134>Dec  6 10:00:00 vpn01 vpnd[77]: " +
		strings.Repeat(`user=alice action=login src=192.0.2.7 result="ok done" note='single quoted' level=notice `, 5)},
	{"json", "json", `{"user":{"name":"alice","id":42},"src":{"ip":"192.0.2.1","port":443},"dst":{"ip":"198.51.100.5","port":22},` +
		`"event":{"action":"login","outcome":"success","reason":"password accepted for user alice"},"tags":["a","b","c"],` +
		`"cloud":{"region":"kr-central-1","account":"000000000000"},"http":{"method":"GET","url":"https://example.com/a?b=c","status":200},` +
		`"msg":"line with \"escaped\" quotes and unicode é","score":-1.5e3,"ok":true}`},
}

// TestScanDoesNotAllocate는 이벤트마다 할당이 없는지 본다(AGENTS.md §5.6). 작업 버퍼가 자라는 첫 호출 뒤에는 0이어야 한다.
func TestScanDoesNotAllocate(t *testing.T) {
	dir := formatsDir(t)
	specs := loadSpecs(t, dir)
	s := New()
	check := func(name string, gs *goldenSpec, line []byte) {
		s.Scan(line, &gs.spec) // 예열: 작업 버퍼가 자란다
		if n := testing.AllocsPerRun(200, func() { s.Scan(line, &gs.spec) }); n != 0 {
			t.Errorf("%s: 이벤트당 할당 %.1f회", name, n)
		}
	}
	for _, b := range benchLines {
		check(b.name, specs[b.spec], []byte(b.line))
	}
	for i, c := range loadCases(t, dir) {
		check(fmt.Sprintf("%s#%d", c.spec, i), specs[c.spec], c.line)
	}
}

// BenchmarkScan은 형식별 처리량이다. 결과는 docs/plan/tasks/A10.md 결과 절에 적는다.
//
//	go test ./internal/parse/scan/ -run '^$' -bench BenchmarkScan -benchmem
func BenchmarkScan(b *testing.B) {
	specs := loadSpecs(b, formatsDir(b))
	for _, bl := range benchLines {
		gs := specs[bl.spec]
		line := []byte(bl.line)
		b.Run(bl.name, func(b *testing.B) {
			s := New()
			if _, ok := s.Scan(line, &gs.spec); !ok {
				b.Fatal("대표 줄이 거절됐다")
			}
			b.SetBytes(int64(len(line)))
			b.ReportAllocs()
			b.ResetTimer()
			for i := 0; i < b.N; i++ {
				s.Scan(line, &gs.spec)
			}
			b.ReportMetric(float64(len(s.Named)+len(s.Pos)), "fields/op")
		})
	}
}

// 대표 줄이 정말 그 형식으로 읽히는지(벤치마크가 거절 경로를 재지 않는지) 본다.
func TestBenchLinesParse(t *testing.T) {
	specs := loadSpecs(t, formatsDir(t))
	s := New()
	for _, bl := range benchLines {
		reason, ok := s.Scan([]byte(bl.line), &specs[bl.spec].spec)
		if !ok || s.Malformed || len(s.Named)+len(s.Pos) < 10 {
			t.Errorf("%s: ok=%v 이유=%d malformed=%v 칸=%d", bl.name, ok, reason, s.Malformed, len(s.Named)+len(s.Pos))
		}
	}
}
