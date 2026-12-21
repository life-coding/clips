package recv

import (
	"testing"
	"time"
)

// fakeConn은 마지막으로 걸린 읽기 시한을 기억한다.
type fakeConn struct{ deadline time.Time }

func (c *fakeConn) SetReadDeadline(t time.Time) error { c.deadline = t; return nil }

func TestDrainerDeadlines(t *testing.T) {
	var d drainer
	c := &fakeConn{}
	idle := time.Now().Add(time.Hour)
	if err := d.apply(c, idle); err != nil || !c.deadline.Equal(idle) {
		t.Fatalf("비우기 전에는 평소 시한이다: %v", c.deadline)
	}
	start := time.Now()
	d.start(start)
	if !d.active() {
		t.Fatal("start 뒤 비우는 중이 아니다")
	}
	if err := d.apply(c, idle); err != nil || c.deadline.After(time.Now().Add(drainQuiet)) {
		t.Fatalf("비우는 중에는 drainQuiet 안쪽 시한이다: %v", c.deadline)
	}
	// 끝 시각이 지나면 시한은 끝 시각(과거)이다 — 읽기가 바로 끝난다.
	late := start.Add(drainMax + time.Second)
	if got := d.next(late); !got.Equal(start.Add(drainMax)) {
		t.Fatalf("상한 뒤 시한 %v, 기대 %v", got, start.Add(drainMax))
	}
	// 두 번째 start는 끝 시각을 늦추지 않는다.
	d.start(start.Add(time.Minute))
	if got := d.next(late); !got.Equal(start.Add(drainMax)) {
		t.Fatalf("두 번째 start가 끝 시각을 바꿨다: %v", got)
	}
}
