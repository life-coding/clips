package parse

import (
	"bytes"
	"testing"
	"time"

	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
)

// TestEventTimeOutOfRangeUsesRecvTime: 장비가 보낸 발생 시각이 수신 시각보다 max_past 넘게 이전이거나 max_future 넘게 이후면
// 수신 시각으로 바꾸고, PARTIAL + raw.<시각 칸>으로 원래 값을 남긴다(spec/journal/README.md §2.2). 폭 안이면 그대로다.
// 예전에는 범위를 보지 않아 1970년·먼 미래로 찍힌 로그가 그 시각 그대로 저장됐다(받자마자 TTL로 지워지거나 엉뚱한 파티션).
func TestEventTimeOutOfRangeUsesRecvTime(t *testing.T) {
	cat, err := catalog.Build()
	if err != nil {
		t.Fatal(err)
	}
	mod := moduleByKey(t, cat, "dpxIps")
	date, _ := mod.ColumnIndex("date")
	line := goldenLine(t, "dpxIps")
	origDate := string(bytes.Split(line, []byte("`"))[date])
	base := New(cat, 1<<20)
	buf, out := base.AppendRecord(nil, line, sourceFor(t, cat, mod))
	if out.Failed || out.Flags&FlagParsePartial != 0 {
		t.Fatalf("골든 줄이 정상이 아니다: %+v", out)
	}
	ev := decode(t, buf).GetEventTimeUs()
	day := (24 * time.Hour).Microseconds()

	cases := []struct {
		name      string
		recv      int64
		past, fut time.Duration
		adjusted  bool
	}{
		{"과거 폭 밖", ev + 100*day, 90 * 24 * time.Hour, 24 * time.Hour, true},
		{"미래 폭 밖", ev - 2*day, 90 * 24 * time.Hour, 24 * time.Hour, true},
		{"폭 안(늦게 옴)", ev + 89*day, 90 * 24 * time.Hour, 24 * time.Hour, false},
		{"폭 안(조금 빠름)", ev - day/2, 90 * 24 * time.Hour, 24 * time.Hour, false},
		{"검사 끔", ev + 1000*day, 0, 0, false},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			p := New(cat, 1<<20)
			p.SetEventTimeBounds(c.past, c.fut)
			src := sourceFor(t, cat, mod)
			src.RecvTimeUS = c.recv
			buf, out := p.AppendRecord(nil, line, src)
			rec := decode(t, buf)
			if out.Failed || out.EventTimeOutOfRange != c.adjusted {
				t.Fatalf("바꿈 %v, 기대 %v (%+v)", out.EventTimeOutOfRange, c.adjusted, out)
			}
			raw := fieldByID(rec, uint32(mod.Columns[date].RawFieldID))
			if !c.adjusted {
				if rec.GetEventTimeUs() != ev || out.EventTimeUS != ev || out.Flags&FlagParsePartial != 0 || raw != nil {
					t.Fatalf("폭 안인데 바꿨다: event %d, 기대 %d, flags %#x", rec.GetEventTimeUs(), ev, out.Flags)
				}
				return
			}
			if rec.GetEventTimeUs() != c.recv || out.EventTimeUS != c.recv {
				t.Fatalf("event_time %d, 기대 수신 시각 %d", rec.GetEventTimeUs(), c.recv)
			}
			if out.Flags&FlagParsePartial == 0 || rec.GetFlags()&FlagParsePartial == 0 {
				t.Fatal("PARTIAL이어야 한다")
			}
			if raw.GetStr() != origDate {
				t.Fatalf("raw.date = %v, 기대 %q", raw, origDate)
			}
		})
	}
}
