package parse

import (
	"testing"

	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
)

// BenchmarkParse는 파싱 핫패스(프레이밍 → 칸 분할 → 정규화 → protobuf 인코딩)의 이벤트당
// 할당을 본다. 완료 기준: -benchmem의 allocs/op가 0이다 (AGENTS.md §5.6).
// 성능 판정은 I1이 정해진 환경에서 한다. 여기 수치는 기능 확인용이다.
func BenchmarkParse(b *testing.B) {
	cat, err := catalog.Build(mappingContent())
	if err != nil {
		b.Fatal(err)
	}
	for _, module := range []string{"traffic_allow", "dpxIps", "tgFirewallAllow", "Aips_Event"} {
		b.Run(module, func(b *testing.B) {
			mod := moduleByKey(b, cat, module)
			line := goldenLine(b, module)
			src := sourceFor(b, cat, mod)
			p := New(cat, 1<<20)
			dst := make([]byte, 0, 64<<10)
			b.SetBytes(int64(len(line)))
			b.ReportAllocs()
			b.ResetTimer()
			for b.Loop() {
				dst, _ = p.AppendRecord(dst[:0], line, src)
			}
		})
	}
}

// TestParseDoesNotAllocate는 벤치마크와 같은 것을 일반 테스트로 지킨다.
// 워밍업(작업 버퍼가 자라는 첫 호출) 뒤에는 이벤트당 할당이 0이어야 한다.
func TestParseDoesNotAllocate(t *testing.T) {
	cat, err := catalog.Build(mappingContent())
	if err != nil {
		t.Fatal(err)
	}
	for _, mod := range cat.Modules {
		line := goldenLine(t, mod.Key)
		src := sourceFor(t, cat, mod)
		p := New(cat, 1<<20)
		dst, _ := p.AppendRecord(nil, line, src)
		allocs := testing.AllocsPerRun(200, func() {
			dst, _ = p.AppendRecord(dst[:0], line, src)
		})
		if allocs != 0 {
			t.Errorf("%s: 이벤트당 할당 %.1f, 기대 0", mod.Key, allocs)
		}
	}
}
