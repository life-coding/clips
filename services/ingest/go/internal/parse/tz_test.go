package parse

import (
	"testing"
	"time"
	_ "time/tzdata" // CI에 OS tz 데이터가 없어도 돈다

	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
)

// TestDeviceTimezone: 시간대가 없는 시각 형식(basic_iso_ms)은 장비 시간대로 읽는다(ingest-config.md §4.3·IC-R8). 시간대를
// 정하지 않으면 UTC(파서 정의 default_timezone)다. 일광 절약 시간도 그 순간의 오프셋으로 맞춘다. 할당하지 않는다.
func TestDeviceTimezone(t *testing.T) {
	cat, err := catalog.Build()
	if err != nil {
		t.Fatal(err)
	}
	pd := cat.ParserByID("aips-leef2-v1")
	line := []byte("LEEF:2.0|Clips|AIPS|1|event||stime=20190528T111400.671\tsrc_ip=192.0.2.1")
	p := New(cat, 1<<20)
	eventTime := func(tz *time.Location) int64 {
		_, oc := p.AppendRecord(nil, line, &Source{Selector: selectorOf(t, pd), DeviceType: 5, RecvTimeUS: 1, TZ: tz})
		if oc.Failed {
			t.Fatalf("파싱 실패 %+v", oc)
		}
		return oc.EventTimeUS
	}
	utc := eventTime(nil)
	seoul, _ := time.LoadLocation("Asia/Seoul")
	if got := utc - eventTime(seoul); got != 9*3600*1_000_000 {
		t.Fatalf("Asia/Seoul 차이 %dµs, 기대 9시간", got)
	}
	ny, _ := time.LoadLocation("America/New_York") // 5월은 일광 절약 시간(UTC-4)
	if got := eventTime(ny) - utc; got != 4*3600*1_000_000 {
		t.Fatalf("America/New_York 차이 %dµs, 기대 4시간", got)
	}
	dst := make([]byte, 0, 4096)
	src := &Source{Selector: selectorOf(t, pd), DeviceType: 5, RecvTimeUS: 1, TZ: seoul}
	if n := testing.AllocsPerRun(100, func() { dst, _ = p.AppendRecord(dst[:0], line, src) }); n != 0 {
		t.Fatalf("시간대 적용 할당 %.1f", n)
	}
}
