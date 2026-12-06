package unmatched

import (
	"crypto/sha256"
	"encoding/hex"
	"strings"
	"sync"
	"testing"
)

func key(dev uint64, lt, tok string) Key {
	return MakeKey(0, dev, lt, []byte(tok))
}

// TestIDMatchesSpec는 후보 ID가 ops-metrics.yaml CandidateCounter.candidate_id 규칙과 같은지 본다:
// SHA-256("<tenant>\n<device>\n<log_type>\n<module_value>")의 앞 16바이트 16진수.
func TestIDMatchesSpec(t *testing.T) {
	sum := sha256.Sum256([]byte("3\n12\nacme-kv-v1\nnewlog"))
	k := MakeKey(3, 12, "acme-kv-v1", []byte("newlog"))
	if got, want := k.ID().String(), hex.EncodeToString(sum[:16]); got != want {
		t.Fatalf("ID %s, 기대 %s", got, want)
	}
	sum = sha256.Sum256([]byte("0\n12\n\n"))
	k = MakeKey(0, 12, "", nil)
	if got, want := k.ID().String(), hex.EncodeToString(sum[:16]); got != want {
		t.Fatalf("값 없는 ID %s, 기대 %s", got, want)
	}
	if _, ok := ParseID(strings.Repeat("A", 32)); ok {
		t.Fatal("대문자 ID를 받았다")
	}
	if _, ok := ParseID("../" + strings.Repeat("0", 29)); ok {
		t.Fatal("경로 조각을 받았다")
	}
}

// TestCountsAndEviction은 후보를 키별로 세고, 상한을 넘으면 가장 오래 안 보인 후보를 잊는지 본다.
func TestCountsAndEviction(t *testing.T) {
	tab := New(2)
	l := tab.NewLocal()
	a, b, c := key(1, "p", "a"), key(1, "p", "b"), key(2, "p", "a")
	for i := 0; i < 5; i++ {
		l.Observe(&a, "udp", 10)
	}
	l.Observe(&b, "udp", 20)
	tab.Flush(l)
	l.Observe(&a, "udp", 30) // a가 b보다 최근이 된다
	tab.Flush(l)
	l.Observe(&c, "tcp", 40) // 상한 2: 가장 오래 안 본 b를 잊는다
	tab.Flush(l)
	got := tab.Snapshot()
	tracked, _, evicted, _ := tab.Stats()
	if tracked != 2 || evicted != 1 || len(got) != 2 || got[0].DeviceID != 2 || got[1].Count != 6 {
		t.Fatalf("후보 %+v, 잊은 수 %d", got, evicted)
	}
	if got[1].FirstSeen.UnixMicro() != 10 || got[1].LastSeen.UnixMicro() != 30 || *got[1].ModuleValue != "a" {
		t.Fatalf("후보 a %+v", got[1])
	}
	long := MakeKey(0, 1, "p", []byte(strings.Repeat("x", MaxTokenBytes+10)))
	if len(long.Token()) != MaxTokenBytes {
		t.Fatalf("긴 모듈 칸 값을 자르지 않았다: %d", len(long.Token()))
	}
}

// TestObserveDoesNotAllocate는 후보를 셀 때 할당이 없음을 본다(데이터 경로에서 불린다).
func TestObserveDoesNotAllocate(t *testing.T) {
	tab := New(10)
	l := tab.NewLocal()
	tok := []byte("unknown-log")
	k := MakeKey(0, 1, "p", tok)
	l.Observe(&k, "udp", 1)
	tab.Flush(l)
	if n := testing.AllocsPerRun(100, func() {
		k := MakeKey(0, 1, "p", tok)
		l.Observe(&k, "udp", 1)
		tab.Flush(l)
	}); n != 0 {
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
			k := key(1, "p", "t")
			for i := 0; i < 1000; i++ {
				l.Observe(&k, "udp", int64(i))
				if i%100 == 0 {
					tab.Flush(l)
				}
			}
			tab.Flush(l)
		}()
	}
	wg.Wait()
	got := tab.Snapshot()
	if len(got) != 1 || got[0].Count != 8000 {
		t.Fatalf("%+v", got)
	}
}
