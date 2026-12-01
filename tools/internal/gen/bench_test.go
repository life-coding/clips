// 포맷별 생성 비용 측정.
//
// 완료 기준(docs/plan/tasks/B1.md): "로컬에서 달성한 최대 EPS를 측정해
// 결과 절에 적는다 (단일 프로세스, 포맷별)". 전송을 뺀 **생성만의 상한**이
// 여기서 나온다. 전송까지 포함한 값은 loggen -> logsink 왕복으로 잰다.
//
// 돌리는 방법:
//
//	go test -run '^$' -bench . -benchmem ./tools/internal/gen/
//
// 측정값은 머신마다 다르다. 회귀 감시가 목적이 아니라 **포맷 사이의 상대
// 비용과 할당 여부**를 보는 것이 목적이다 — allocs/op가 0이 아니면
// AGENTS.md §5.6을 어긴 것이다.
package gen

import (
	"testing"

	"github.com/life-coding/clips/tools/internal/logschema"
)

// benchModules는 포맷이 서로 다른 대표 모듈이다.
var benchModules = []struct {
	key  string
	note string
}{
	{"traffic_allow", "CSV(백틱) + RFC 5424 헤더, 필드가 가장 많다"},
	{"dpxIps", "CSV(백틱), 헤더 없음"},
	{"Aips_Event", "LEEF 2.0 (Tab, key=value)"},
}

func benchGenerator(b *testing.B, keys ...string) *Generator {
	b.Helper()
	path, err := logschema.FindPath(".")
	if err != nil {
		b.Fatalf("원천 스키마를 찾지 못했다: %v", err)
	}
	reg, err := logschema.Load(path)
	if err != nil {
		b.Fatalf("원천 스키마를 읽지 못했다: %v", err)
	}
	mix := make([]ModuleWeight, 0, len(keys))
	for _, key := range keys {
		m, modErr := reg.Module(key)
		if modErr != nil {
			b.Fatal(modErr)
		}
		mix = append(mix, ModuleWeight{Module: m, Weight: 1})
	}
	g, err := New(mix, DefaultOptions())
	if err != nil {
		b.Fatalf("생성기를 만들지 못했다: %v", err)
	}
	return g
}

// BenchmarkAppendPerModule은 모듈 하나를 이어 붙이는 비용을 잰다.
//
// loggen의 배치 경로와 같게 **버퍼를 재사용한다.** 버퍼를 매번 새로 만들면
// 할당 비용이 포맷 비용을 덮는다.
func BenchmarkAppendPerModule(b *testing.B) {
	for _, m := range benchModules {
		b.Run(m.key, func(b *testing.B) {
			g := benchGenerator(b, m.key)
			buf := make([]byte, 0, 4096)
			bytesPerEvent := 0
			b.ReportAllocs()
			b.ResetTimer()
			for i := 0; i < b.N; i++ {
				buf = g.Append(buf[:0], uint64(i), fixedTime)
				bytesPerEvent = len(buf)
			}
			b.StopTimer()
			b.SetBytes(int64(bytesPerEvent))
			// EPS로 읽으려면 1e9 / (ns/op)다. 리포트에 적을 때 쓴다.
			b.ReportMetric(1e9/float64(b.Elapsed().Nanoseconds())*float64(b.N), "events/s")
		})
	}
}

// BenchmarkAppendPoCMix는 PoC 10개 모듈 혼합의 비용을 잰다.
//
// loggen의 기본 구성이다. 모듈마다 계획이 달라 분기 예측과 캐시가 불리해지는
// 효과까지 포함한 값이다.
func BenchmarkAppendPoCMix(b *testing.B) {
	g := benchGenerator(b, logschema.PoCModules...)
	buf := make([]byte, 0, 4096)
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		buf = g.Append(buf[:0], uint64(i), fixedTime)
	}
	b.StopTimer()
	b.ReportMetric(1e9/float64(b.Elapsed().Nanoseconds())*float64(b.N), "events/s")
}

// BenchmarkAppendBatch는 배치 하나(256건)를 만드는 비용을 잰다.
//
// 워커가 실제로 하는 일이다. 한 버퍼에 이어 담으므로 줄 사이에 쓰기 지역성이
// 생긴다 — 줄 단위 측정보다 이 값이 loggen의 상한에 가깝다.
func BenchmarkAppendBatch(b *testing.B) {
	const batchSize = 256
	g := benchGenerator(b, logschema.PoCModules...)
	buf := make([]byte, 0, batchSize*bytesPerLineGuessBench)
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		buf = buf[:0]
		for j := 0; j < batchSize; j++ {
			buf = g.Append(buf, uint64(i*batchSize+j), fixedTime)
		}
	}
	b.StopTimer()
	b.ReportMetric(1e9/float64(b.Elapsed().Nanoseconds())*float64(b.N)*batchSize, "events/s")
}

// bytesPerLineGuessBench는 배치 버퍼의 초기 크기다. loadgen의 같은 값과
// 맞춘다(그 패키지의 상수는 내보내지 않는다).
const bytesPerLineGuessBench = 768
