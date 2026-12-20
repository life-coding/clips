package gen

import "testing"

// TestSanitizeValue는 example의 공인 IP와 실제 도메인이 바뀌는지 본다
// (docs/coding-rules.md §3.5).
func TestSanitizeValue(t *testing.T) {
	cases := []struct {
		name  string
		in    string
		delim byte
		want  string
	}{
		{"빈 값", "", '`', ""},
		{"그대로", "PBNAT", '`', "PBNAT"},
		{"구분자 제거", "a`b", '`', "a_b"},
		{"개행 제거", "a\nb", '`', "a_b"},
		{"탭 제거", "a\tb", '`', "a_b"},
		{"사설 IP 유지", "172.16.108.152", '`', "172.16.108.152"},
		{"루프백 유지", "127.0.0.1", '`', "127.0.0.1"},
		{"TEST-NET 유지", "192.0.2.5", '`', "192.0.2.5"},
		{"공유 대역 유지", "100.64.1.2", '`', "100.64.1.2"},
		{"MAC 유지", "00:0C:29:BA:B1:ED", '`', "00:0C:29:BA:B1:ED"},
		{"소수 유지", "Mozilla/5.0", '`', "Mozilla/5.0"},
		{"파일 확장자 유지", "168296.exe", '`', "168296.exe"},
		{"datetime 유지", "20190528T111400.671", '`', "20190528T111400.671"},
		{"CVE 유지", "CVE-2017-12490", '`', "CVE-2017-12490"},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			got := string(sanitizeValue(c.in, c.delim))
			if got != c.want {
				t.Errorf("%q -> %q. %q를 기대했다", c.in, got, c.want)
			}
		})
	}
}

// TestSanitizeReplacesPublicAddresses는 공인 주소·실제 도메인이 바뀌는지 본다.
func TestSanitizeReplacesPublicAddresses(t *testing.T) {
	cases := []struct {
		in       string
		contains string
		absent   string
	}{
		{"8.8.8.8", "192.0.2.", "8.8.8.8"},
		{"210.1.2.3", "192.0.2.", "210.1.2.3"},
		{"http: / 20.20.20.1/168296.exe", "192.0.2.", "20.20.20.1"},
		{"01.cafe.clipsdemo.com", replacementHost, "clipsdemo"},
		{"google.co.jp", replacementHost, "google"},
		{"src.com", replacementHost, "src.com"},
	}
	for _, c := range cases {
		got := string(sanitizeValue(c.in, '`'))
		if !contains(got, c.contains) {
			t.Errorf("%q -> %q: %q를 담고 있어야 한다", c.in, got, c.contains)
		}
		if contains(got, c.absent) {
			t.Errorf("%q -> %q: %q가 남아 있다", c.in, got, c.absent)
		}
	}
}

// TestIsPublicIPv4Text는 예약 대역 판정을 본다.
func TestIsPublicIPv4Text(t *testing.T) {
	public := []string{"8.8.8.8", "1.1.1.1", "210.16.108.194", "70.70.70.10"}
	reserved := []string{
		"10.0.0.1", "172.16.0.1", "192.168.1.1", "127.0.0.1", "0.0.0.0",
		"169.254.1.1", "100.64.0.1", "192.0.2.1", "198.51.100.1", "203.0.113.1",
		"224.0.0.1",
	}
	notAnIP := []string{"1.2", "1.2.3", "1.2.3.4.5", "256.1.1.1", "01.2.3.4", "a.b.c.d", "5.0"}

	for _, s := range public {
		if !isPublicIPv4Text(s) {
			t.Errorf("%q는 공인 주소다", s)
		}
	}
	for _, s := range reserved {
		if isPublicIPv4Text(s) {
			t.Errorf("%q는 예약 대역이다", s)
		}
	}
	for _, s := range notAnIP {
		if isPublicIPv4Text(s) {
			t.Errorf("%q는 IPv4가 아니다", s)
		}
	}
}

func contains(haystack, needle string) bool {
	if needle == "" {
		return false
	}
	for i := 0; i+len(needle) <= len(haystack); i++ {
		if haystack[i:i+len(needle)] == needle {
			return true
		}
	}
	return false
}
