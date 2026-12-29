// tally_test는 장비별 수신의 "바뀐 장비만" 커서(ops-metrics.yaml S24)를 본다.
package tally

import (
	"strings"
	"sync"
	"testing"
	"time"
)

// sec는 기준 시각에서 s초 뒤의 수신 시각(µs)이다.
func sec(s int64) int64 {
	return time.Date(2026, 12, 22, 0, 0, 0, 0, time.UTC).UnixMicro() + s*usPerSecond
}

func note(d *Devices, recvUS int64, ids ...uint64) {
	l := NewLocal()
	for _, id := range ids {
		l.NoteDevice(id, recvUS, false, false)
	}
	l.Flush(NewUnregistered(1), d)
}

func ids(rows []DeviceCount) []uint64 {
	out := make([]uint64, 0, len(rows))
	for _, r := range rows {
		out = append(out, r.DeviceID)
	}
	return out
}

func equalIDs(a []uint64, b ...uint64) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}

// TestSinceCursorFlow는 커서 흐름을 본다: 전체 → 바뀐 장비만 → 같은 초는 바뀜이 아님 → 새 장비.
func TestSinceCursorFlow(t *testing.T) {
	d := NewDevices(10)
	note(d, sec(0), 1, 2, 3)

	rows, changed, cur := d.Since("")
	if changed || !equalIDs(ids(rows), 1, 2, 3) || cur == "" || len(cur) > maxCursorLen {
		t.Fatalf("첫 요청: changed=%v ids=%v cur=%q", changed, ids(rows), cur)
	}
	// 아무것도 안 바뀌면 빈 바뀜이고 커서는 그대로다.
	rows, changed, cur2 := d.Since(cur)
	if !changed || len(rows) != 0 || cur2 != cur {
		t.Fatalf("바뀜 없음: changed=%v ids=%v cur=%q→%q", changed, ids(rows), cur, cur2)
	}
	// 같은 초 안에 다시 받은 장비는 바뀐 행이 아니다(초 단위 내림 비교).
	note(d, sec(0)+500_000, 1)
	if rows, changed, _ = d.Since(cur); !changed || len(rows) != 0 {
		t.Fatalf("같은 초: ids=%v", ids(rows))
	}
	// 다음 초에 받은 장비만 나온다. 행은 지금 값(누적 수)을 담는다.
	note(d, sec(1), 2)
	rows, changed, cur3 := d.Since(cur)
	if !changed || !equalIDs(ids(rows), 2) || rows[0].Count != 2 || cur3 == cur {
		t.Fatalf("다음 초: changed=%v rows=%+v cur=%q", changed, rows, cur3)
	}
	// 새 장비는 바뀐 행이다. 앞 커서(cur)로 물으면 2도 함께 나온다 — 커서는 상태를 갖지 않는다.
	note(d, sec(1), 9)
	if rows, _, _ = d.Since(cur3); !equalIDs(ids(rows), 9) {
		t.Fatalf("새 장비: %v", ids(rows))
	}
	if rows, _, _ = d.Since(cur); !equalIDs(ids(rows), 2, 9) {
		t.Fatalf("앞 커서: %v", ids(rows))
	}
	// 과거 시각(늦게 온 줄)은 마지막 수신 시각을 되돌리지 않고 바뀜도 아니다.
	_, _, cur4 := d.Since(cur3)
	note(d, sec(0), 2)
	if rows, _, _ = d.Since(cur4); len(rows) != 0 {
		t.Fatalf("과거 시각: %v", ids(rows))
	}
}

// TestSinceUnknownCursor는 모르는 커서면 표 전체(changed=false)를 주는지 본다.
func TestSinceUnknownCursor(t *testing.T) {
	d := NewDevices(10)
	note(d, sec(0), 4, 5)
	_, _, cur := d.Since("")
	other := NewDevices(10) // 재시작 또는 다른 instance
	note(other, sec(0), 4)
	_, _, otherCur := other.Since("")
	boot, gen, _ := strings.Cut(cur, "-")
	for _, c := range []string{
		otherCur,
		boot + "-99",                   // 앞으로의 세대
		boot + "-x",                    // 깨진 세대
		boot,                           // 구분자 없음
		"-" + gen,                      // 기동 식별자 없음
		strings.Repeat("A", 129),       // 길이 상한 초과
		cur + strings.Repeat("0", 120), // 상한 안이지만 세대를 넘는다
	} {
		rows, changed, next := d.Since(c)
		if changed || !equalIDs(ids(rows), 4, 5) || next != cur {
			t.Fatalf("커서 %q: changed=%v ids=%v next=%q", c, changed, ids(rows), next)
		}
	}
}

// TestSinceLimit는 장비 수 상한을 넘는 장비가 표에도 바뀜에도 들어오지 않는지 본다.
func TestSinceLimit(t *testing.T) {
	d := NewDevices(2)
	_, _, cur := d.Since("")
	note(d, sec(0), 1, 2, 3)
	rows, changed, _ := d.Since(cur)
	if !changed || len(rows) != 2 {
		t.Fatalf("상한 2: %v", ids(rows))
	}
}

// TestSinceConcurrent는 여러 일꾼이 Flush하는 동안 1초 조회만으로 표를 유지해도 마지막 수신 초를 놓치지 않는지 본다.
// 조회 쪽은 server처럼 앞서 받은 표에 바뀐 행을 덮어 쓴다. -race로 돌린다.
func TestSinceConcurrent(t *testing.T) {
	const workers, devices, rounds = 4, 50, 200
	d := NewDevices(devices)
	view := map[uint64]time.Time{}
	rows, _, cur := d.Since("")
	for _, r := range rows {
		view[r.DeviceID] = r.LastSeen
	}
	var wg sync.WaitGroup
	for w := range workers {
		wg.Add(1)
		go func() {
			defer wg.Done()
			l := NewLocal()
			u := NewUnregistered(1)
			for i := range rounds {
				for id := uint64(w); id < devices; id += workers {
					l.NoteDevice(id+1, sec(int64(i)), false, false)
				}
				l.Flush(u, d)
			}
		}()
	}
	done := make(chan struct{})
	go func() { wg.Wait(); close(done) }()
	poll := func() {
		var changed bool
		rows, changed, cur = d.Since(cur)
		if !changed {
			t.Errorf("자기 커서가 모르는 커서로 판정됐다: %q", cur)
		}
		for _, r := range rows {
			view[r.DeviceID] = r.LastSeen
		}
	}
	// 상한 있는 조건 대기: 일꾼이 끝날 때까지 조회하되 10초를 넘기지 않는다.
	deadline := time.After(10 * time.Second)
loop:
	for {
		select {
		case <-done:
			break loop
		case <-deadline:
			t.Fatal("일꾼이 10초 안에 끝나지 않았다")
		default:
			poll()
		}
	}
	poll() // 끝난 뒤 마지막 바뀜
	full, _, _ := d.Since("")
	if len(full) != devices || len(view) != devices {
		t.Fatalf("장비 수: 표 %d, 조회로 유지한 표 %d", len(full), len(view))
	}
	for _, r := range full {
		if got := view[r.DeviceID]; got.Unix() != r.LastSeen.Unix() {
			t.Fatalf("장비 %d: 조회로 유지한 %v, 실제 %v", r.DeviceID, got, r.LastSeen)
		}
	}
}

// TestDeviceParseFailures: 장비별 파싱 실패·일부 매핑 수를 누적한다(ops-metrics.yaml DeviceCounter.parse_failed_total, S33).
func TestDeviceParseFailures(t *testing.T) {
	d := NewDevices(10)
	for round := 0; round < 2; round++ {
		l := NewLocal()
		l.NoteDevice(5, sec(int64(round)), true, false)
		l.NoteDevice(5, sec(int64(round)), false, true)
		l.NoteDevice(5, sec(int64(round)), false, false)
		l.NoteDevice(6, sec(int64(round)), false, false)
		l.Flush(NewUnregistered(1), d)
	}
	rows, _, _ := d.Since("")
	if len(rows) != 2 || rows[0].Count != 6 || rows[0].Failed != 2 || rows[0].Partial != 2 || rows[1].Failed != 0 {
		t.Fatalf("%+v", rows)
	}
}
