package store

import (
	"bytes"
	"encoding/json"
	"net"
	"os"
	"path/filepath"
	"runtime"
	"testing"

	"google.golang.org/protobuf/encoding/protowire"

	"github.com/life-coding/clips/journal/go/format"
)

// goldenTrafficAllow는 schema/golden/traffic_allow(필드 104개, 원문 643바이트)를 Journal 레코드
// protobuf로 만든다. 실제 ingest가 쓰는 가장 큰 축의 레코드라 런너 메모리의 대표값으로 쓴다(C6, Java
// BatchMemoryTest와 같은 레코드).
func goldenTrafficAllow(t testing.TB) []byte {
	t.Helper()
	dir := filepath.Join("..", "..", "..", "schema", "golden", "traffic_allow")
	raw, err := os.ReadFile(filepath.Join(dir, "input.txt"))
	if err != nil {
		t.Fatal(err)
	}
	raw = bytes.TrimRight(raw, "\r\n")
	expectedJSON, err := os.ReadFile(filepath.Join(dir, "expected.json"))
	if err != nil {
		t.Fatal(err)
	}
	var expected struct {
		Header struct {
			EventTimeUS   int64  `json:"event_time_us"`
			DeviceType    uint32 `json:"device_type"`
			ModuleID      uint32 `json:"module_id"`
			SchemaVersion uint32 `json:"schema_version"`
		} `json:"journal_header"`
		Fields []struct {
			ID    uint32          `json:"field_id"`
			Type  string          `json:"type"`
			Value json.RawMessage `json:"value"`
		} `json:"fields"`
	}
	if err := json.Unmarshal(expectedJSON, &expected); err != nil {
		t.Fatal(err)
	}
	var b []byte
	appendVarint := func(num protowire.Number, v uint64) {
		b = protowire.AppendTag(b, num, protowire.VarintType)
		b = protowire.AppendVarint(b, v)
	}
	appendVarint(recordEventTimeUS, uint64(expected.Header.EventTimeUS))
	appendVarint(recordRecvTimeUS, uint64(expected.Header.EventTimeUS+1000))
	appendVarint(recordDeviceType, uint64(expected.Header.DeviceType))
	appendVarint(recordModuleID, uint64(expected.Header.ModuleID))
	appendVarint(recordSchemaVersion, uint64(expected.Header.SchemaVersion))
	b = protowire.AppendTag(b, recordRaw, protowire.BytesType)
	b = protowire.AppendBytes(b, raw)
	for _, f := range expected.Fields {
		var fb []byte
		fb = protowire.AppendTag(fb, fieldFieldID, protowire.VarintType)
		fb = protowire.AppendVarint(fb, uint64(f.ID))
		switch f.Type {
		case "string", "country":
			var s string
			if err := json.Unmarshal(f.Value, &s); err != nil {
				t.Fatal(err)
			}
			fb = protowire.AppendTag(fb, fieldStr, protowire.BytesType)
			fb = protowire.AppendString(fb, s)
		case "int32", "int64":
			var v int64
			if err := json.Unmarshal(f.Value, &v); err != nil {
				t.Fatal(err)
			}
			fb = protowire.AppendTag(fb, fieldI64, protowire.VarintType)
			fb = protowire.AppendVarint(fb, uint64(v))
		case "ip":
			var s string
			if err := json.Unmarshal(f.Value, &s); err != nil {
				t.Fatal(err)
			}
			ip := net.ParseIP(s)
			if v4 := ip.To4(); v4 != nil {
				ip = v4
			}
			fb = protowire.AppendTag(fb, fieldIP, protowire.BytesType)
			fb = protowire.AppendBytes(fb, ip)
		default:
			t.Fatalf("골든에 예상하지 못한 타입 %q", f.Type)
		}
		b = protowire.AppendTag(b, recordFields, protowire.BytesType)
		b = protowire.AppendBytes(b, fb)
	}
	if len(expected.Fields) != 104 {
		t.Fatalf("골든 traffic_allow 필드 수 %d, 기대 104(골든이 바뀌었으면 C6 측정값도 다시 잰다)", len(expected.Fields))
	}
	return b
}

// heapInUse는 GC 뒤 살아 있는 힙 바이트다.
func heapInUse() uint64 {
	var ms runtime.MemStats
	runtime.GC()
	runtime.GC()
	runtime.ReadMemStats(&ms)
	return ms.HeapAlloc
}

// fillDefault는 런너 fillBatch와 같은 조건(기본 MaxBatchRecords·MaxBatchBytes)으로 배치를 채우고,
// 저장소처럼 모든 레코드의 필드를 Cursor()로 읽는다.
func fillDefault(t testing.TB, b *batchBuilder, rec []byte, base uint64) uint64 {
	t.Helper()
	b.reset(format.StreamReceived, base)
	for off := base; b.recordCount() < DefaultMaxBatchRecords && b.bytes() < DefaultMaxBatchBytes; off++ {
		b.passed(off, 0)
		if _, err := b.add(off, rec); err != nil {
			t.Fatal(err)
		}
	}
	b.seal()
	var sum uint64
	for i := range b.batch.Records {
		for c := b.batch.Records[i].Cursor(); c.Next(); {
			f := c.Field()
			sum += uint64(f.ID) + uint64(len(f.Str)) + uint64(f.Int)
		}
	}
	return sum
}

// TestBatchMemoryDefault는 기본 설정의 배치 하나가 붙잡는 힙이 바이트 상한의 두 배(arena·슬라이스가 두
// 배씩 자라므로 생기는 여유) 안에 있는지 두 모드 모두 본다(C6 후속, store-writer.md §3.1.5).
// 이전 구현(Fields 모드, 상한이 arena만 셈)은 같은 상황에서 약 216MiB였다.
func TestBatchMemoryDefault(t *testing.T) {
	rec := goldenTrafficAllow(t)
	for _, cursor := range []bool{true, false} {
		name := "fields"
		if cursor {
			name = "cursor"
		}
		t.Run(name, func(t *testing.T) {
			before := heapInUse()
			b := &batchBuilder{cursorMode: cursor}
			sum := fillDefault(t, b, rec, 0)
			after := heapInUse()
			retained := int64(after) - int64(before)
			n := b.recordCount()
			t.Logf("C6 Go %s 모드: 레코드 %d건(%d바이트/건, 필드 104개), bytes() %d, 붙잡은 힙 %.1f MiB (%d 바이트/건), 확인값 %d",
				name, n, len(rec), b.bytes(), float64(retained)/(1<<20), retained/int64(n), sum)
			if cursor && n != DefaultMaxBatchRecords {
				t.Errorf("커서 모드에서 traffic 레코드 %d건은 기본 바이트 상한 안에 들어야 한다: %d건에서 끊겼다",
					DefaultMaxBatchRecords, n)
			}
			if retained > 2*DefaultMaxBatchBytes {
				t.Errorf("배치가 붙잡은 힙 %d바이트가 상한의 두 배(%d)를 넘는다", retained, 2*DefaultMaxBatchBytes)
			}
			runtime.KeepAlive(b)
		})
	}
}

// TestCursorModeNoAllocDefaultBatch는 기본 크기 배치에서도 예열 뒤 레코드마다 할당이 없는지 본다.
func TestCursorModeNoAllocDefaultBatch(t *testing.T) {
	rec := goldenTrafficAllow(t)
	b := &batchBuilder{cursorMode: true}
	fillDefault(t, b, rec, 0)
	allocs := testing.AllocsPerRun(3, func() { fillDefault(t, b, rec, 0) })
	t.Logf("C6 Go 커서 모드: 배치 하나(%d건) 채우기 + 필드 전부 읽기 할당 %.1f번", b.recordCount(), allocs)
	if allocs != 0 {
		t.Errorf("배치 하나에 할당 %.1f번, 기대 0", allocs)
	}
}

// BenchmarkCursorModeBatch는 커서 모드에서 레코드 하나를 배치에 넣고 필드를 전부 읽는 비용이다.
func BenchmarkCursorModeBatch(b *testing.B) {
	benchmarkBatch(b, true)
}

// BenchmarkFieldsModeBatch는 Fields 모드의 같은 비용이다(비교용).
func BenchmarkFieldsModeBatch(b *testing.B) {
	benchmarkBatch(b, false)
}

func benchmarkBatch(b *testing.B, cursor bool) {
	rec := goldenTrafficAllow(b)
	bb := &batchBuilder{cursorMode: cursor}
	fillDefault(b, bb, rec, 0)
	n := bb.recordCount()
	b.ReportAllocs()
	b.ResetTimer()
	for b.Loop() {
		fillDefault(b, bb, rec, 0)
	}
	b.ReportMetric(float64(b.Elapsed().Nanoseconds())/float64(b.N*n), "ns/record")
}
