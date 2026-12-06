package gen

import (
	"testing"
	"time"

	"github.com/life-coding/clips/tools/internal/tmpl"
)

// 내장 템플릿(tmpl 경로)과 원본 gen 경로의 생성 비용을 같은 구성으로 비교한다(B3 성능 확인).
func BenchmarkBuiltinTemplateMix(b *testing.B) {
	reg := loadRegistry(&testing.T{})
	var mix []tmpl.MixEntry
	for _, k := range []string{"traffic_allow", "security_ips", "dpxIps"} {
		m, err := reg.Module(k)
		if err != nil {
			b.Fatal(err)
		}
		t, err := BuiltinTemplate(m, nil)
		if err != nil {
			b.Fatal(err)
		}
		mix = append(mix, tmpl.MixEntry{Template: t, Weight: 1})
	}
	p, err := tmpl.Compile(mix, tmpl.Options{Seed: 1, ProbeTrailer: true})
	if err != nil {
		b.Fatal(err)
	}
	buf := make([]byte, 0, 1<<16)
	now := time.Now()
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		buf = p.Append(buf[:0], uint64(i), now)
	}
}
