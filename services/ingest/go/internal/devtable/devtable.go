// Package devtable은 장비 식별 표다(docs/spec/ingest-config.md §4.2 식별 순서, §4.3 파서 선택, IC-R4·R6·R8·R17).
//
// 표는 설정 스냅샷 하나에서 한 번 만들고 그 뒤로 바꾸지 않는다(불변). 실행 중 교체는 새 표를 다 만든 뒤 포인터 하나를
// 바꾸는 것이다(live.Active, §4.6). 그래서 데이터 경로는 잠금 없이 읽는다.
//
// 데이터 경로 규칙(IC-N1, AGENTS.md §5.6): 줄마다 할당하지 않는다. IP는 netip.Addr(비교 가능한 값) 키, 호스트 이름은
// 대소문자를 접은 FNV-1a 해시 키이고 문자열 비교는 해시가 같을 때만 한다. 토큰은 SHA-256 값 키다.
//
// 장비 중립(ADR-0009): 장비 유형별 분기가 없다. 장비의 로그 유형 목록(고르기 표)과 시간대는 표의 값이다.
package devtable

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"net/netip"
	"sort"
	"strings"
	"time"
	_ "time/tzdata" // 장비 시간대(IANA 이름)를 OS tz 데이터 없이도 읽는다(Windows·최소 컨테이너)

	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/parse/scan"
)

// 식별 방법 (device-registry.yaml IdentMode).
const (
	IdentIP            = "ip"
	IdentHostnameFirst = "hostname_first"
	IdentHeaderIDFirst = "header_id_first"
)

// 상한 (IC-N3, ingest-config.yaml "상한"). server가 저장할 때 강제하고 ingest가 스냅샷을 검증할 때 다시 본다.
const (
	MaxDevices       = 10_000
	MaxKeysPerDevice = 32
	MaxTokens        = 2
	maxHostnameBytes = 255
	maxHeaderIDBytes = 128
	maxNameBytes     = 64
	maxTZBytes       = 64
)

// Spec은 장비 하나의 입력이다(ingest-config.yaml SnapshotDevice와 같은 칸, 씨앗 장비도 이 모양으로 옮긴다).
type Spec struct {
	ID             uint64
	TenantID       uint32
	SiteID         uint32
	Name           string
	DeviceTypeCode uint32
	IdentMode      string
	SourceIPs      []string
	Hostnames      []string
	HeaderIDs      []string
	AllowedSources []string
	// LogTypeIDs는 장비의 유효 로그 유형 목록이다(S33, ingest-config.yaml SnapshotDevice.log_type_ids — server가 푼 것, 순서 그대로).
	// ListGiven이 true일 때만 쓴다 — 그때는 LogTypeID와 장비 유형 기본을 보지 않는다(§4.15).
	LogTypeIDs []string
	ListGiven  bool
	// LogTypeID는 장비에 직접 정한 로그 유형이다(이관 중 옛 칸). 비면 장비 유형의 기본(Resolver.DefaultLogType).
	// ListGiven이 false일 때만 쓴다(옛 규칙, §4.16).
	LogTypeID string
	// Timezone은 IANA 이름이다. 비면 UTC(파서 정의 default_timezone).
	Timezone string
	Enabled  bool
	// TokenSHA256은 활성 HTTP 토큰의 SHA-256 16진수다(원문은 없다, IC-N6).
	TokenSHA256 []string
}

// Resolver는 로그 유형 ID를 그 판의 파서·고르기 표로 푼다. 스냅샷 적용이 컴파일한 표로 만든다.
type Resolver interface {
	// LogType은 로그 유형 ID의 파서다. 모르면 ok=false.
	LogType(id string) (p *catalog.Parser, ok bool)
	// DefaultLogType은 장비 유형의 기본 로그 유형이다(옛 규칙). 없으면 id가 비고 p가 nil이다.
	DefaultLogType(deviceType uint32) (id string, p *catalog.Parser)
	// Selector는 유효 목록의 고르기 표다. 같은 목록이면 같은 표를 돌려준다(§4.13 "함께 쓰기"). 빈 목록이면 (nil, nil).
	// 모르는 ID·겹침(§4.12 R5)·상한이면 오류다.
	Selector(ids []string) (*catalog.Selector, error)
}

// Device는 표의 장비 하나다. 읽기 전용이다.
type Device struct {
	ID         uint64
	TenantID   uint32
	SiteID     uint32
	DeviceType uint32
	Name       string
	// LogTypeIDs는 장비의 유효 목록이다(옛 스냅샷이면 옛 규칙으로 푼 것 — 장비 → 장비 유형 기본, 0~1개). 비면 로그 유형이 없다.
	LogTypeIDs []string
	// Selector는 그 목록의 고르기 표다. nil이면 로그 유형이 없다 — 봉투와 원문만 저장한다. 같은 목록의 장비는 같은 표를 가리킨다.
	Selector *catalog.Selector
	// TZ는 장비 시간대다. nil이면 UTC.
	TZ      *time.Location
	Enabled bool

	identMode string
	allowed   []netip.Prefix
}

// Allows는 출발지가 장비의 허용 출발지 안인가다(IC-N5). 호스트 이름·헤더 ID로 맞출 때만 본다.
func (d *Device) Allows(addr netip.Addr) bool {
	for _, p := range d.allowed {
		if p.Contains(addr) {
			return true
		}
	}
	return false
}

type hostEntry struct {
	name string // 소문자
	dev  *Device
}

// Table은 장비 식별 표다. 만든 뒤에는 읽기만 하므로 여러 고루틴이 함께 써도 안전하다.
type Table struct {
	devices []*Device // ID 오름차순
	byID    map[uint64]*Device
	byIP    map[netip.Addr]*Device
	byHost  map[uint64][]hostEntry
	byToken map[[sha256.Size]byte]*Device
	// IPConflicts는 테넌트가 다른 두 장비가 같은 출발지 IP를 가진 수다. 키 유일성은 테넌트 안에서만 강제된다
	// (device-registry.yaml) — 출발지 IP 하나로는 둘을 가를 수 없어 번호가 작은 장비로 정하고 센다.
	IPConflicts int
}

// Empty는 장비가 없는 표다(첫 기동 씨앗: 모든 출발지가 미등록).
func Empty() *Table {
	return &Table{byID: map[uint64]*Device{}, byIP: map[netip.Addr]*Device{}, byHost: map[uint64][]hostEntry{},
		byToken: map[[sha256.Size]byte]*Device{}}
}

// Build는 장비 목록으로 표를 만든다. 데이터 경로가 아니다(적용할 때 한 번).
//
// 검사(IC-N3·N5, device-registry.yaml 검사 규칙): 장비 수·키 수·토큰 수 상한, 번호 0 금지·중복, 식별 방법, 키 모양,
// 허용 출발지(호스트 이름 우선이면 필수), 로그 유형·시간대가 풀리는가. 하나라도 어긋나면 표를 만들지 않고 이유 목록을
// 돌려준다(스냅샷은 통째로 적용하거나 하지 않는다, IC-N9).
func Build(specs []Spec, res Resolver) (*Table, []string) {
	var probs []string
	add := func(format string, args ...any) {
		if len(probs) < 100 {
			probs = append(probs, fmt.Sprintf(format, args...))
		}
	}
	if len(specs) > MaxDevices {
		add("장비 %d대가 상한 %d를 넘는다", len(specs), MaxDevices)
		return nil, probs
	}
	t := Empty()
	tzCache := map[string]*time.Location{}
	sorted := append([]Spec(nil), specs...)
	sort.Slice(sorted, func(i, j int) bool { return sorted[i].ID < sorted[j].ID })
	for i := range sorted {
		s := &sorted[i]
		where := fmt.Sprintf("devices[id=%d]", s.ID)
		d, ok := buildDevice(s, res, tzCache, func(format string, args ...any) { add(where+": "+format, args...) })
		if !ok {
			continue
		}
		if _, dup := t.byID[d.ID]; dup {
			add("%s: 장비 번호가 겹친다", where)
			continue
		}
		t.byID[d.ID] = d
		t.devices = append(t.devices, d)
		for _, ip := range s.SourceIPs {
			a, _ := netip.ParseAddr(ip) //nolint:errcheck // buildDevice가 검사했다
			a = a.Unmap()
			if prev, dup := t.byIP[a]; dup {
				if prev.TenantID == d.TenantID {
					add("%s: 출발지 IP %s가 장비 %d와 겹친다(같은 테넌트)", where, ip, prev.ID)
					continue
				}
				t.IPConflicts++
				continue // 번호가 작은 장비가 먼저 들어갔다
			}
			t.byIP[a] = d
		}
		if d.identMode == IdentHostnameFirst {
			for _, h := range s.Hostnames {
				low := strings.ToLower(h)
				k := hashFold([]byte(low))
				t.byHost[k] = append(t.byHost[k], hostEntry{name: low, dev: d})
			}
		}
		for _, hx := range s.TokenSHA256 {
			var sum [sha256.Size]byte
			if _, err := hex.Decode(sum[:], []byte(hx)); err != nil || len(hx) != 2*sha256.Size {
				add("%s: 토큰 해시가 SHA-256 16진수 64자가 아니다", where)
				continue
			}
			if prev, dup := t.byToken[sum]; dup && prev != d {
				add("%s: 토큰 해시가 장비 %d와 겹친다", where, prev.ID)
				continue
			}
			t.byToken[sum] = d
		}
	}
	if len(probs) > 0 {
		return nil, probs
	}
	return t, nil
}

func buildDevice(s *Spec, res Resolver, tzCache map[string]*time.Location, add func(string, ...any)) (*Device, bool) {
	bad := false
	fail := func(format string, args ...any) { bad = true; add(format, args...) }
	if s.ID == 0 || s.ID > 1<<53-1 {
		fail("장비 번호는 1 이상 2^53-1 이하다(0은 미등록)")
	}
	if s.DeviceTypeCode == 0 {
		fail("device_type_code 0은 쓰지 않는다")
	}
	if len(s.Name) > maxNameBytes {
		fail("이름이 %d바이트를 넘는다", maxNameBytes)
	}
	nKeys := len(s.SourceIPs) + len(s.Hostnames) + len(s.HeaderIDs) + len(s.AllowedSources)
	if nKeys > MaxKeysPerDevice {
		fail("식별 키 + 허용 출발지 %d개가 상한 %d를 넘는다", nKeys, MaxKeysPerDevice)
	}
	if len(s.TokenSHA256) > MaxTokens {
		fail("토큰 %d개가 상한 %d를 넘는다", len(s.TokenSHA256), MaxTokens)
	}
	for _, ip := range s.SourceIPs {
		if a, err := netip.ParseAddr(ip); err != nil || a.Zone() != "" {
			fail("출발지 IP %q를 읽을 수 없다", clip(ip))
		}
	}
	for _, h := range s.Hostnames {
		if !printableASCII(h, maxHostnameBytes) {
			fail("호스트 이름 %q는 1~%d바이트의 출력 가능한 ASCII여야 한다", clip(h), maxHostnameBytes)
		}
	}
	for _, h := range s.HeaderIDs {
		if !printableASCII(h, maxHeaderIDBytes) {
			fail("헤더 장비 ID %q는 1~%d바이트의 출력 가능한 ASCII여야 한다", clip(h), maxHeaderIDBytes)
		}
	}
	d := &Device{ID: s.ID, TenantID: s.TenantID, SiteID: s.SiteID, DeviceType: s.DeviceTypeCode, Name: s.Name,
		Enabled: s.Enabled, identMode: s.IdentMode}
	for _, a := range s.AllowedSources {
		p, err := parsePrefix(a)
		if err != nil {
			fail("허용 출발지 %q를 읽을 수 없다", clip(a))
			continue
		}
		d.allowed = append(d.allowed, p)
	}
	switch s.IdentMode {
	case "", IdentIP:
		d.identMode = IdentIP
	case IdentHostnameFirst:
		if len(s.Hostnames) == 0 || len(d.allowed) == 0 {
			fail("hostname_first는 호스트 이름과 허용 출발지가 각각 하나 이상 있어야 한다(IC-N5)")
		}
	case IdentHeaderIDFirst:
		// 헤더 장비 ID 칸 형식(PN 문서, A 후속)이 생기기 전에는 출발지 IP로만 식별한다(§4.2 규칙 3). 자리만 둔다.
		if len(s.HeaderIDs) == 0 || len(d.allowed) == 0 {
			fail("header_id_first는 헤더 장비 ID와 허용 출발지가 각각 하나 이상 있어야 한다(IC-N5)")
		}
	default:
		fail("모르는 ident_mode %q", clip(s.IdentMode))
	}
	resolveList(s, d, res, fail)
	if s.Timezone != "" {
		loc, err := LoadTZ(s.Timezone, tzCache)
		if err != nil {
			fail("%v", err)
		}
		d.TZ = loc
	}
	return d, !bad
}

// resolveList는 장비의 유효 목록을 정하고 고르기 표를 붙인다.
//
// 새 스냅샷(ListGiven)은 server가 푼 목록 그대로다. 옛 스냅샷은 옛 규칙(§4.3 표, 이관 기간 §4.16): 장비에 직접 정한 로그 유형,
// 없으면 장비 유형 기본 — 둘 다 목록 하나짜리로 바꿔 같은 고르기 표 경로를 지난다. 그래서 옛 스냅샷도 결과가 예전과 같다
// (정의 하나는 형식 칸 하나, 형식 묶음은 멤버마다 칸 — 예전 ShapeGroup.Select와 같은 순서).
func resolveList(s *Spec, d *Device, res Resolver, fail func(string, ...any)) {
	var ids []string
	switch {
	case s.ListGiven:
		ids = s.LogTypeIDs
	case s.LogTypeID != "":
		ids = []string{s.LogTypeID}
	default:
		if id, _ := res.DefaultLogType(s.DeviceTypeCode); id != "" {
			ids = []string{id}
		}
	}
	ok := true
	for _, id := range ids {
		if _, known := res.LogType(id); !known {
			fail("로그 유형 %q가 이 판에 없다", clip(id))
			ok = false
		}
	}
	if !ok {
		return
	}
	sel, err := res.Selector(ids)
	if err != nil {
		fail("유효 로그 유형 목록 %v: %v", clipList(ids), err)
		return
	}
	d.LogTypeIDs, d.Selector = ids, sel
}

// clipList는 오류 문구에 넣는 목록을 자른다.
func clipList(ids []string) []string {
	out := make([]string, 0, min(len(ids), 8))
	for i, id := range ids {
		if i == 8 {
			out = append(out, "…")
			break
		}
		out = append(out, clip(id))
	}
	return out
}

// LoadTZ는 IANA 시간대 이름을 읽는다. 이름은 device-registry.yaml DeviceSpec.timezone 패턴만 받는다 — 경로 조작
// ('..', 절대 경로)을 막으려고 time.LoadLocation에 넘기기 전에 글자를 본다.
func LoadTZ(name string, cache map[string]*time.Location) (*time.Location, error) {
	if loc, ok := cache[name]; ok {
		return loc, nil
	}
	if !validTZName(name) {
		return nil, fmt.Errorf("시간대 이름 %q의 모양이 맞지 않다", clip(name))
	}
	loc, err := time.LoadLocation(name)
	if err != nil {
		return nil, fmt.Errorf("시간대 %q를 모른다", clip(name))
	}
	if cache != nil {
		cache[name] = loc
	}
	return loc, nil
}

// validTZName은 ^[A-Za-z][A-Za-z0-9_+-]*(/[A-Za-z0-9_+-]+)*$ 이고 64바이트 이하인가다.
func validTZName(s string) bool {
	if len(s) == 0 || len(s) > maxTZBytes || !isAlpha(s[0]) {
		return false
	}
	prevSlash := false
	for i := 1; i < len(s); i++ {
		c := s[i]
		switch {
		case c == '/':
			if prevSlash {
				return false
			}
			prevSlash = true
			continue
		case isAlpha(c) || c >= '0' && c <= '9' || c == '_' || c == '+' || c == '-':
		default:
			return false
		}
		prevSlash = false
	}
	return !prevSlash
}

func isAlpha(c byte) bool { return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' }

func printableASCII(s string, maxLen int) bool {
	if len(s) == 0 || len(s) > maxLen {
		return false
	}
	for i := 0; i < len(s); i++ {
		if s[i] < '!' || s[i] > '~' {
			return false
		}
	}
	return true
}

func parsePrefix(s string) (netip.Prefix, error) {
	if strings.Contains(s, "/") {
		p, err := netip.ParsePrefix(s)
		if err != nil {
			return netip.Prefix{}, err
		}
		if p.Addr().Is4In6() {
			p = netip.PrefixFrom(p.Addr().Unmap(), max(p.Bits()-96, 0))
		}
		return p.Masked(), nil
	}
	a, err := netip.ParseAddr(s)
	if err != nil || a.Zone() != "" {
		return netip.Prefix{}, fmt.Errorf("주소가 아니다")
	}
	a = a.Unmap()
	return netip.PrefixFrom(a, a.BitLen()), nil
}

// clip은 오류 문구에 넣는 입력을 자른다(적대적 입력을 그대로 길게 보고하지 않는다).
func clip(s string) string {
	if len(s) > 64 {
		return s[:64] + "…"
	}
	return s
}

// Devices는 표의 장비다(번호 오름차순). 돌려준 슬라이스를 바꾸지 않는다.
func (t *Table) Devices() []*Device { return t.devices }

// Len은 장비 수다.
func (t *Table) Len() int { return len(t.devices) }

// ByID는 번호로 장비를 찾는다. 없으면 nil.
func (t *Table) ByID(id uint64) *Device { return t.byID[id] }

// Identify는 §4.2 순서로 줄의 장비를 정한다. 미등록이면 nil이다.
//
//  1. 호스트 이름 우선 장비가 있으면 syslog 봉투의 HOSTNAME을 읽어 맞춘다. 맞은 장비의 허용 출발지 밖이면 맞추지 않는다
//     (IC-N5: 이름은 위조할 수 있다).
//  2. 출발지 IP.
//
// addr은 Unmap한 값이어야 한다. 할당하지 않는다.
func (t *Table) Identify(addr netip.Addr, line []byte) *Device {
	if len(t.byHost) > 0 {
		if s, e := scan.SyslogHostname(line); s >= 0 {
			name := line[s:e]
			for _, he := range t.byHost[hashFold(name)] {
				if equalFold(he.name, name) && he.dev.Allows(addr) {
					return he.dev
				}
			}
		}
	}
	return t.byIP[addr]
}

// ByToken은 HTTP 장비 토큰(원문)으로 장비를 찾는다. 없으면 nil.
//
// 비교는 원문이 아니라 SHA-256 값으로 한다(스냅샷에는 해시만 있다, IC-N6). 표 조회의 시간은 해시 값에만 달려 있고
// 공격자는 원하는 해시를 만들 수 없으므로 원문 비교의 시간 차 공격이 생기지 않는다(ingest.yaml "상수 시간"의 뜻).
// 할당하지 않는다.
func (t *Table) ByToken(token []byte) *Device {
	return t.byToken[sha256.Sum256(token)]
}

// HasTokens는 토큰이 하나라도 있는가다(진단용).
func (t *Table) HasTokens() bool { return len(t.byToken) > 0 }

const (
	fnvOffset = 14695981039346656037
	fnvPrime  = 1099511628211
)

// hashFold는 ASCII 대소문자를 접은 FNV-1a 64다.
func hashFold(b []byte) uint64 {
	h := uint64(fnvOffset)
	for _, c := range b {
		if c >= 'A' && c <= 'Z' {
			c += 'a' - 'A'
		}
		h ^= uint64(c)
		h *= fnvPrime
	}
	return h
}

// equalFold는 소문자 low와 b가 ASCII 대소문자를 무시하고 같은가다.
func equalFold(low string, b []byte) bool {
	if len(low) != len(b) {
		return false
	}
	for i := range b {
		c := b[i]
		if c >= 'A' && c <= 'Z' {
			c += 'a' - 'A'
		}
		if c != low[i] {
			return false
		}
	}
	return true
}
