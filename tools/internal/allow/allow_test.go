package allow

import (
	"context"
	"errors"
	"net/netip"
	"testing"
)

func TestResolve(t *testing.T) {
	l, err := Parse("10.0.0.0/24, 192.0.2.10:5514, ingest.lab:6514, [2001:db8::/32]:514")
	if err != nil {
		t.Fatal(err)
	}
	l.SetResolver(func(_ context.Context, host string) ([]netip.Addr, error) {
		switch host {
		case "ingest.lab":
			return []netip.Addr{netip.MustParseAddr("203.0.113.5")}, nil
		case "evil.example":
			return []netip.Addr{netip.MustParseAddr("10.0.0.7"), netip.MustParseAddr("198.51.100.1")}, nil
		}
		return nil, errors.New("없음")
	})
	cases := []struct {
		host string
		port int
		ok   bool
		addr string
	}{
		{"10.0.0.9", 1, true, "10.0.0.9"},
		{"10.0.1.9", 1, false, ""},
		{"192.0.2.10", 5514, true, "192.0.2.10"},
		{"192.0.2.10", 5515, false, ""},
		{"ingest.lab", 6514, true, "203.0.113.5"},
		{"INGEST.lab.", 6514, true, "203.0.113.5"},
		{"ingest.lab", 514, false, ""},
		{"2001:db8::1", 514, true, "2001:db8::1"},
		{"evil.example", 9, true, "10.0.0.7"}, // 푼 주소 중 허용된 것으로만 연결한다
		{"127.0.0.1", 1, false, ""},           // 목록이 있으면 루프백도 목록대로
	}
	for _, c := range cases {
		a, _, err := l.Resolve(context.Background(), c.host, c.port)
		if (err == nil) != c.ok || (c.ok && a.String() != c.addr) {
			t.Errorf("%s:%d → %v %v", c.host, c.port, a, err)
		}
		if err != nil && c.host != "nope" && !errors.Is(err, ErrNotAllowed) {
			t.Errorf("%s: ErrNotAllowed가 아니다: %v", c.host, err)
		}
	}
	if _, _, err := l.Resolve(context.Background(), "nope.example", 1); err == nil || errors.Is(err, ErrNotAllowed) {
		t.Errorf("이름 풀기 실패는 허용 실패와 달라야 한다: %v", err)
	}
}

func TestEmptyMeansLoopbackOnly(t *testing.T) {
	l, _ := Parse("")
	if _, _, err := l.Resolve(context.Background(), "127.0.0.2", 1); err != nil {
		t.Fatal(err)
	}
	if _, _, err := l.Resolve(context.Background(), "::1", 1); err != nil {
		t.Fatal(err)
	}
	if _, _, err := l.Resolve(context.Background(), "192.0.2.1", 1); !errors.Is(err, ErrNotAllowed) {
		t.Fatalf("루프백 밖: %v", err)
	}
}

func TestParseErrors(t *testing.T) {
	for _, bad := range []string{"10.0.0.0/33", "host:99999", "bad host", "[2001:db8::/32", "a:b:c"} {
		if _, err := Parse(bad); err == nil {
			t.Errorf("%q를 받았다", bad)
		}
	}
}
