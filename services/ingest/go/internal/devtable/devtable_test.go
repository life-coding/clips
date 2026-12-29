package devtable

import (
	"crypto/sha256"
	"encoding/hex"
	"net/netip"
	"strings"
	"testing"

	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
)

type res struct{}

func (res) LogType(id string) (*catalog.Parser, bool) {
	if id == "known" || id == "default-ngfw" {
		return &catalog.Parser{}, true
	}
	return nil, false
}
func (res) DefaultLogType(code uint32) (string, *catalog.Parser) {
	if code == 1 {
		return "default-ngfw", &catalog.Parser{}
	}
	return "", nil
}


// Selector는 목록 ID를 그대로 로그 유형 ID로 쓴 고르기 표다(캐시 없음 — 시험용).
func (r res) Selector(ids []string) (*catalog.Selector, error) {
	list := make([]catalog.ListEntry, 0, len(ids))
	for _, id := range ids {
		p, _ := r.LogType(id)
		list = append(list, catalog.ListEntry{LogTypeID: id, Parser: p})
	}
	return catalog.NewSelector(list)
}

func hash(tok string) string {
	s := sha256.Sum256([]byte(tok))
	return hex.EncodeToString(s[:])
}

func build(t *testing.T, specs ...Spec) *Table {
	t.Helper()
	tab, probs := Build(specs, res{})
	if probs != nil {
		t.Fatal(probs)
	}
	return tab
}

var (
	relayIP = netip.MustParseAddr("10.0.0.5")
	outside = netip.MustParseAddr("198.51.100.7")
)

// TestIdentifyOrder: 호스트 이름 우선 장비 → 출발지 IP → 미등록(§4.2). 같은 IP(중계 서버) 뒤 두 장비를 호스트 이름으로
// 가르고, 허용 출발지 밖에서 온 같은 이름(위조)은 그 장비로 맞추지 않는다(IC-N5).
func TestIdentifyOrder(t *testing.T) {
	tab := build(t,
		Spec{ID: 1, DeviceTypeCode: 1, IdentMode: IdentHostnameFirst, Hostnames: []string{"FW-A"}, AllowedSources: []string{"10.0.0.0/24"}},
		Spec{ID: 2, DeviceTypeCode: 1, IdentMode: IdentHostnameFirst, Hostnames: []string{"fw-b"}, AllowedSources: []string{"10.0.0.5"}},
		Spec{ID: 3, DeviceTypeCode: 1, SourceIPs: []string{"10.0.0.5"}}, // 중계 서버 자체
		Spec{ID: 4, DeviceTypeCode: 1, SourceIPs: []string{"::ffff:192.0.2.4"}},
	)
	cases := []struct {
		name string
		addr netip.Addr
		line string
		want uint64
	}{
		{"3164 호스트 이름(대소문자 무시)", relayIP, "<13>Dec  6 10:00:00 fw-a app: x", 1},
		{"5424 호스트 이름", relayIP, "<13>1 2026-12-06T10:00:00Z FW-B app - - - x", 2},
		{"이름 없음 → IP", relayIP, "<13>Dec  6 10:00:00 other app: x", 3},
		{"봉투 없음 → IP", relayIP, "plain line", 3},
		{"허용 출발지 밖의 같은 이름(위조)", outside, "<13>Dec  6 10:00:00 fw-a app: x", 0},
		{"IPv4-mapped로 등록한 IPv4", netip.MustParseAddr("192.0.2.4"), "x", 4},
		{"미등록", outside, "x", 0},
	}
	for _, c := range cases {
		d := tab.Identify(c.addr, []byte(c.line))
		var got uint64
		if d != nil {
			got = d.ID
		}
		if got != c.want {
			t.Errorf("%s: 장비 %d, 기대 %d", c.name, got, c.want)
		}
	}
	if d := tab.ByID(1); len(d.LogTypeIDs) != 1 || d.LogTypeIDs[0] != "default-ngfw" || d.Selector == nil {
		t.Errorf("장비 유형 기본 로그 유형: %+v", d)
	}
}

// TestIdentifyDoesNotAllocate: 식별은 줄마다 할당하지 않는다(IC-N1).
func TestIdentifyDoesNotAllocate(t *testing.T) {
	tab := build(t,
		Spec{ID: 1, DeviceTypeCode: 1, IdentMode: IdentHostnameFirst, Hostnames: []string{"fw-a"}, AllowedSources: []string{"10.0.0.0/24"}},
		Spec{ID: 3, DeviceTypeCode: 1, SourceIPs: []string{"10.0.0.5"}},
		Spec{ID: 5, DeviceTypeCode: 1, TokenSHA256: []string{hash("tok")}},
	)
	line5424 := []byte("<13>1 2026-12-06T10:00:00Z fw-a app - - - x")
	line3164 := []byte("<13>Dec  6 10:00:00 nobody app: x")
	tok := []byte("tok")
	if n := testing.AllocsPerRun(200, func() {
		_ = tab.Identify(relayIP, line5424)
		_ = tab.Identify(relayIP, line3164)
		_ = tab.Identify(outside, line3164)
		_ = tab.ByToken(tok)
	}); n != 0 {
		t.Fatalf("할당 %.1f, 기대 0", n)
	}
}

// TestToken: 토큰 해시로 장비를 찾는다. 다른 토큰·빈 토큰은 없다.
func TestToken(t *testing.T) {
	tab := build(t, Spec{ID: 5, DeviceTypeCode: 1, TokenSHA256: []string{hash("a"), hash("b")}})
	if d := tab.ByToken([]byte("b")); d == nil || d.ID != 5 {
		t.Fatal("두 번째 토큰으로 찾지 못했다")
	}
	if tab.ByToken([]byte("c")) != nil || tab.ByToken(nil) != nil {
		t.Fatal("모르는 토큰으로 장비를 찾았다")
	}
}

// TestBuildRejects: 상한·모양·참조를 어긴 장비는 표를 만들지 않는다(스냅샷은 통째로 실패, IC-N9).
func TestBuildRejects(t *testing.T) {
	keys := make([]string, 33)
	for i := range keys {
		keys[i] = netip.AddrFrom4([4]byte{10, 1, 0, byte(i)}).String()
	}
	cases := map[string][]Spec{
		"번호 0":            {{ID: 0, DeviceTypeCode: 1}},
		"번호 겹침":           {{ID: 1, DeviceTypeCode: 1}, {ID: 1, DeviceTypeCode: 1}},
		"키 32개 초과":        {{ID: 1, DeviceTypeCode: 1, SourceIPs: keys}},
		"같은 테넌트 IP 겹침":    {{ID: 1, DeviceTypeCode: 1, SourceIPs: []string{"10.0.0.1"}}, {ID: 2, DeviceTypeCode: 1, SourceIPs: []string{"10.0.0.1"}}},
		"IP 모양":           {{ID: 1, DeviceTypeCode: 1, SourceIPs: []string{"10.0.0.300"}}},
		"존 ID":            {{ID: 1, DeviceTypeCode: 1, SourceIPs: []string{"fe80::1%eth0"}}},
		"허용 출발지 없는 이름 식별": {{ID: 1, DeviceTypeCode: 1, IdentMode: IdentHostnameFirst, Hostnames: []string{"a"}}},
		"모르는 식별 방법":       {{ID: 1, DeviceTypeCode: 1, IdentMode: "magic"}},
		"제어문자 호스트 이름":     {{ID: 1, DeviceTypeCode: 1, IdentMode: IdentHostnameFirst, Hostnames: []string{"a\nb"}, AllowedSources: []string{"10.0.0.1"}}},
		"모르는 로그 유형":       {{ID: 1, DeviceTypeCode: 1, LogTypeID: "nope"}},
		"경로 조작 시간대":       {{ID: 1, DeviceTypeCode: 1, Timezone: "../../etc/passwd"}},
		"모르는 시간대":         {{ID: 1, DeviceTypeCode: 1, Timezone: "Mars/Olympus"}},
		"토큰 해시 모양":        {{ID: 1, DeviceTypeCode: 1, TokenSHA256: []string{"xyz"}}},
		"토큰 3개":           {{ID: 1, DeviceTypeCode: 1, TokenSHA256: []string{hash("a"), hash("b"), hash("c")}}},
	}
	for name, specs := range cases {
		if tab, probs := Build(specs, res{}); tab != nil || len(probs) == 0 {
			t.Errorf("%s: 거절하지 않았다", name)
		}
	}
	// 테넌트가 다른 두 장비의 같은 IP는 거절하지 않고 번호가 작은 장비로 정하고 센다.
	tab := build(t, Spec{ID: 9, TenantID: 2, DeviceTypeCode: 1, SourceIPs: []string{"10.0.0.1"}},
		Spec{ID: 3, TenantID: 1, DeviceTypeCode: 1, SourceIPs: []string{"10.0.0.1"}})
	if d := tab.Identify(netip.MustParseAddr("10.0.0.1"), nil); d.ID != 3 || tab.IPConflicts != 1 {
		t.Fatalf("테넌트 사이 IP 겹침: 장비 %d, 겹침 %d", d.ID, tab.IPConflicts)
	}
	if tab, _ := Build(make([]Spec, MaxDevices+1), res{}); tab != nil {
		t.Fatal("장비 수 상한을 넘었는데 표를 만들었다")
	}
}

func TestTimezone(t *testing.T) {
	tab := build(t, Spec{ID: 1, DeviceTypeCode: 1, Timezone: "Asia/Seoul"})
	if tz := tab.ByID(1).TZ; tz == nil || !strings.Contains(tz.String(), "Seoul") {
		t.Fatalf("시간대 %v", tz)
	}
}
