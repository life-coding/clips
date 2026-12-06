package unmatched

import (
	"fmt"
	"strings"
	"sync"
	"testing"
)

func TestCountsAndCapacity(t *testing.T) {
	tab := New(3)
	l := tab.NewLocal()
	for i := 0; i < 5; i++ {
		l.Observe(1, "p", []byte("a"))
	}
	l.Observe(1, "p", []byte("b"))
	l.Observe(2, "p", []byte("a")) // 장비 종류가 다르면 다른 후보다
	l.Observe(1, "p", []byte("c")) // 상한(3)을 넘는 새 후보 → 기타
	l.Observe(1, "p", []byte(strings.Repeat("x", MaxTokenBytes+1)))
	tab.Flush(l)
	got, other := tab.Snapshot()
	want := []Candidate{{1, "p", "a", 5}, {1, "p", "b", 1}, {2, "p", "a", 1}}
	if fmt.Sprint(got) != fmt.Sprint(want) || other != 2 {
		t.Fatalf("후보 %v 기타 %d, 기대 %v 기타 2", got, other, want)
	}
	// 표가 찬 뒤에는 이미 있는 후보만 더하고 새 후보는 기타다(일꾼마다 따로 센 것을 합쳐도).
	l2 := tab.NewLocal()
	l2.Observe(1, "p", []byte("a"))
	l2.Observe(9, "q", []byte("z"))
	tab.Flush(l2)
	got, other = tab.Snapshot()
	if got[0].Count != 6 || other != 3 || len(got) != 3 {
		t.Fatalf("후보 %v 기타 %d", got, other)
	}
}

// TestObserveDoesNotAllocate는 이미 본 후보를 셀 때 할당이 없음을 본다(데이터 경로에서 불린다).
func TestObserveDoesNotAllocate(t *testing.T) {
	l := New(10).NewLocal()
	tok := []byte("unknown-log")
	l.Observe(1, "p", tok)
	if n := testing.AllocsPerRun(100, func() { l.Observe(1, "p", tok) }); n != 0 {
		t.Fatalf("할당 %.1f, 기대 0", n)
	}
}

func TestConcurrentFlush(t *testing.T) {
	tab := New(DefaultCapacity)
	var wg sync.WaitGroup
	for w := 0; w < 8; w++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			l := tab.NewLocal()
			for i := 0; i < 1000; i++ {
				l.Observe(1, "p", []byte("t"))
				if i%100 == 0 {
					tab.Flush(l)
				}
			}
			tab.Flush(l)
		}()
	}
	wg.Wait()
	got, _ := tab.Snapshot()
	if len(got) != 1 || got[0].Count != 8000 {
		t.Fatalf("%v", got)
	}
}
