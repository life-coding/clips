package unmatched

import (
	"crypto/sha256"
	"encoding/hex"
	"net/netip"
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
		l.Observe(&a, "udp", 10, netip.Addr{}, nil)
	}
	l.Observe(&b, "udp", 20, netip.Addr{}, nil)
	tab.Flush(l)
	l.Observe(&a, "udp", 30, netip.Addr{}, nil) // a가 b보다 최근이 된다
	tab.Flush(l)
	l.Observe(&c, "tcp", 40, netip.Addr{}, nil) // 상한 2: 가장 오래 안 본 b를 잊는다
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
	addr, raw := netip.MustParseAddr("192.0.2.1"), []byte("<134>Dec  7 10:00:00 gw a=1 b=2 c=3")
	l.Observe(&k, "udp", 1, addr, raw)
	tab.Flush(l)
	if n := testing.AllocsPerRun(100, func() {
		k := MakeKey(0, 1, "p", tok)
		l.Observe(&k, "udp", 1, addr, raw)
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
				l.Observe(&k, "udp", int64(i), netip.Addr{}, nil)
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

// TestDetectionAndSenders: 형식·서명은 후보가 처음 들어올 때 첫 줄로 한 번 정하고, 송신지는 많이 보낸 순으로 낸다(H13).
func TestDetectionAndSenders(t *testing.T) {
	tab := New(10)
	l := tab.NewLocal()
	k := key(1, "p", "")
	a, b := netip.MustParseAddr("192.0.2.1"), netip.MustParseAddr("192.0.2.2")
	l.Observe(&k, "udp", 1, a, []byte("<134>Dec  7 10:00:00 gw app: time=1 src=10.0.0.1 dst=10.0.0.2 act=ACCEPT"))
	l.Observe(&k, "udp", 2, b, []byte("CEF:0|X|Y|1|2|n|3|src=1"))
	l.Observe(&k, "udp", 3, b, nil)
	tab.Flush(l)
	l.Observe(&k, "udp", 4, a, []byte(`{"later":"json"}`))
	tab.Flush(l)
	c := tab.Snapshot()[0]
	if c.Detection.Format != "kv" || c.Detection.Signature != "act,dst,src,time" && c.Detection.Signature != "time,src,dst,act" {
		t.Fatalf("첫 줄의 형식·서명: %+v", c.Detection)
	}
	if c.SenderCount != 2 || len(c.Senders) != 2 || c.Senders[0].Addr != a && c.Senders[0].Count != 2 {
		t.Fatalf("송신지: %+v (%d)", c.Senders, c.SenderCount)
	}
	if c.Senders[0].Count != 2 || c.Senders[1].Count != 2 {
		t.Fatalf("건수: %+v", c.Senders)
	}
}

func TestSendersCapped(t *testing.T) {
	tab := New(10)
	l := tab.NewLocal()
	k := key(1, "p", "")
	for i := 0; i < MaxSenders+100; i++ {
		addr := netip.AddrFrom4([4]byte{10, byte(i >> 16), byte(i >> 8), byte(i)})
		l.Observe(&k, "udp", int64(i), addr, nil)
		tab.Flush(l) // 배치마다 송신지 하나 — 배치 안 상한(localSenders)과 따로 표 상한을 본다
	}
	c := tab.Snapshot()[0]
	if c.SenderCount != MaxSenders || len(c.Senders) != TopSenders {
		t.Fatalf("송신지 상한: %d, 내놓은 %d", c.SenderCount, len(c.Senders))
	}
}

func TestDetect(t *testing.T) {
	cases := []struct{ raw, format, sig string }{
		{"<134>Dec  7 10:00:00 fw CEF:0|Vendor|Prod|1.0|100|name|5|src=1.1.1.1", "cef", "CEF:0|Vendor|Prod|1.0"},
		{"LEEF:2.0|Vendor|Prod|1.0|ev|^|src=1", "leef", "LEEF:2.0|Vendor|Prod"},
		{`{"b":1,"a":{"x":2}}`, "json", "a,b"},
		{"<134>Dec  7 10:00:00 gw app: k1=v k2=v k3=v", "kv", "k1,k2,k3"},
		{"a,b,c,d", "csv", "csv:4 cols"},
		{"hello world", "unknown", ""},
		{"{not json", "unknown", ""},
		{"CEF:0|\x01bad\x00|p|v|", "cef", "CEF:0|?bad?|p|v"},
	}
	for _, c := range cases {
		d := Detect([]byte(c.raw))
		if d.Format != c.format || d.Signature != c.sig {
			t.Errorf("%q: %+v, 기대 %s %q", c.raw, d, c.format, c.sig)
		}
	}
	if d := Detect([]byte("CEF:0|\x00\x1b|" + strings.Repeat("x", 600) + "|v|")); len(d.Signature) > MaxSignatureBytes {
		t.Fatalf("서명 길이 %d", len(d.Signature))
	}
	if d := Detect([]byte("CEF:0|a\x00b|p|v|")); strings.ContainsRune(d.Signature, 0) {
		t.Fatal("제어 문자")
	}
}
