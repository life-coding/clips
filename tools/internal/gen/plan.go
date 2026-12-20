// 필드 하나를 어떻게 채울지 정하는 부분. 스키마의 내용만 보고 역할을 고른다.
//
// 관련 문서: ADR-0009(장비 중립성), docs/plan/tasks/B1.md §산출물,
// docs/coding-rules.md §3.5(개인정보).
package gen

import (
	"math/rand/v2"
	"strconv"
	"strings"
	"time"

	"github.com/life-coding/clips/tools/internal/logschema"
)

// evctx는 이벤트 하나를 만드는 동안의 상태다.
//
// 워커마다 Generator 안에 하나만 두고 재사용한다. 이벤트마다 구조체를 새로
// 만들면 초당 수십만 번 할당이 생긴다 (AGENTS.md §5.6).
type evctx struct {
	rng  *rand.Rand
	time time.Time
	// wall은 time을 장비 시간대(Options.DeviceTZ, 기본 UTC)로 옮긴 것이다. 시간대 없는 시각 칸이 쓴다.
	wall time.Time
	seq  uint64

	// 한 이벤트 안에서 장비·출발지·목적지를 고정하기 위한 색인이다.
	// 같은 줄의 source_ip_address와 source_ip_country_code가 서로 맞아야
	// 국가 × 공격 통계(Q9)가 의미 있는 값이 된다.
	devIdx int
	srcIdx int
	dstIdx int

	// NAT·공인 변환·peer 주소는 원래 주소와 달라야 한다. 같은 색인을 쓰면
	// source_ip_address와 source_nat_ip_address가 같은 값이 되어 NAT 추적
	// 질의(Q3, Q12)가 실제와 다르게 쉬워진다.
	altSrcIdx int
	altDstIdx int
}

// appendFunc는 필드 값 하나를 dst 뒤에 붙이고 늘어난 슬라이스를 돌려준다.
// 할당하지 않는다. c는 호출 중에만 유효하다.
type appendFunc func(dst []byte, c *evctx) []byte

// fieldPlan은 필드 하나를 만드는 방법이다. 시작할 때 한 번 정하고 생성 중에는
// 스키마를 다시 보지 않는다.
type fieldPlan struct {
	key    []byte // LEEF의 속성 이름. CSV에서는 쓰지 않는다
	append appendFunc
	// alwaysEmpty는 항상 빈 값인 필드다. LEEF에서는 속성을 아예 빼기 위해 쓴다.
	alwaysEmpty bool
}

type roleKind int

const (
	// roleLiteral은 example을 그대로 쓴다. 역할을 찾지 못한 필드의 기본값이다.
	roleLiteral roleKind = iota
	roleModuleID
	roleEpochSeconds
	roleDateYMD
	roleTimeHMS
	roleCompactDateTime
	roleSrcIP
	roleDstIP
	roleAltSrcIP
	roleAltDstIP
	roleSrcCountry
	roleDstCountry
	roleAnyCountry
	rolePort
	roleProto
	roleAction
	roleUserName
	roleNumericID
	roleDomain
	roleURIPath
	roleSession
	roleCounterInt
	roleCounterFloat
	roleDeviceID
	roleDeviceName
)

// classify는 필드 하나의 생성 역할을 정한다.
//
// 판정에 쓰는 것은 스키마의 내용(type, searchIndex, fieldName, example)뿐이다.
// 장비 이름으로 분기하지 않는다 (ADR-0009 §1). A1의 파서 정의가 병합되면 이
// 추론은 선언형 정의로 교체한다.
//
// 역할을 못 찾으면 roleLiteral, 즉 **example을 그대로 쓴다.** 코드 사전이 없는
// 값(action 코드, severity 코드)을 추측해서 흔들면 수신 측이 해석할 수 없는
// 데이터가 된다. 분포가 필요한 필드는 B1이 지정한 것(IP, 포트, 국가, action)뿐이다.
func classify(f field) roleKind {
	name := strings.ToLower(f.Name)
	idx := strings.ToLower(f.SearchIndex)

	switch {
	case idx == "module":
		return roleModuleID

	// DPX의 헤더는 날짜와 시각을 따로 둔다(date=20240607, time=09:34:12).
	case f.Header && name == "date":
		return roleDateYMD
	case f.Header && name == "time":
		return roleTimeHMS
	case f.Timestamp:
		return roleCompactDateTime
	case f.Integer && isEpochName(name, idx):
		return roleEpochSeconds

	case f.IP:
		switch {
		case isDstName(name) && isTranslatedName(name):
			return roleAltDstIP
		case isDstName(name):
			return roleDstIP
		case isTranslatedName(name):
			return roleAltSrcIP
		}
		return roleSrcIP
	case f.Country || isCountryName(name):
		if isDstName(name) {
			return roleDstCountry
		}
		if isSrcName(name) {
			return roleSrcCountry
		}
		return roleAnyCountry

	case idx == "uniqueid":
		return roleDeviceID
	case idx == "devicename" || name == "host_name" || name == "hostname":
		return roleDeviceName

	case strings.Contains(name, "port") && f.NumericExample:
		return rolePort
	case idx == "protocol":
		return roleProto
	case idx == "action":
		return roleAction

	// 사용자 이름·ID는 개인정보다. example의 실명 대신 userN을 쓴다
	// (docs/coding-rules.md §3.5).
	case isUserName(name, idx):
		return roleUserName
	// 도메인·URL도 마찬가지로 RFC 2606의 example.com 아래로 바꾼다.
	case isDomainName(name, idx):
		if f.NumericExample {
			return roleNumericID
		}
		return roleDomain
	case isURIName(name, idx):
		return roleURIPath

	case strings.Contains(name, "session") && strings.Contains(name, "id"):
		return roleSession

	case isCounterName(name) && f.Float:
		return roleCounterFloat
	case isCounterName(name) && f.Integer:
		return roleCounterInt
	}
	return roleLiteral
}

func isEpochName(name, idx string) bool {
	if idx == "devicetime" {
		return true
	}
	switch name {
	case "timestamp", "start_time", "end_time", "logtime", "recv_time":
		return true
	}
	return false
}

// 출발지·목적지 판정. 접두사가 아니라 포함으로 본다 — 장비마다 이름이
// source_ip_address, sip, snat_ip, public_sip처럼 다르다.
// 목적지를 먼저 보는 쪽이 중요하다: "dnat"에는 "nat"도 들어 있다.
func isSrcName(name string) bool {
	return containsAny(name, "source", "src", "sip", "snat")
}

func isDstName(name string) bool {
	return containsAny(name, "destination", "dst", "dip", "dnat")
}

// isTranslatedName은 NAT·공인 변환·peer처럼 **원래 주소와 다른** 주소를 담는
// 필드다. 같은 줄 안에서 원래 주소와 겹치지 않게 다른 색인을 쓴다.
func isTranslatedName(name string) bool {
	return containsAny(name, "nat", "floating", "public", "real", "peer", "tep")
}

// isUserName은 사용자 ID·이름 필드다. user_agent(브라우저 문자열)와
// user_sid(서명 코드)를 잡지 않도록 이름을 좁게 본다.
func isUserName(name, idx string) bool {
	if name == "user" || idx == "user" || idx == "userid" {
		return true
	}
	return containsAny(name, "user_id", "userid", "user_name", "username")
}

// isDomainName은 호스트 이름·FQDN 필드다.
func isDomainName(name, idx string) bool {
	return containsAny(name, "domain", "fqdn") || containsAny(idx, "fqdn", "httphost")
}

// isURIName은 URL 경로 필드다.
func isURIName(name, idx string) bool {
	return name == "path" || containsAny(name, "uri", "url") || containsAny(idx, "httppath")
}

func containsAny(s string, subs ...string) bool {
	for _, sub := range subs {
		if strings.Contains(s, sub) {
			return true
		}
	}
	return false
}

func isCountryName(name string) bool {
	return strings.Contains(name, "country_code") || strings.HasSuffix(name, "_cc") ||
		strings.HasSuffix(name, "_country")
}

// counterKeywords는 건수·바이트처럼 매 이벤트 달라지는 것이 자연스러운 필드의
// 이름 조각이다. 여기에 걸리는 필드만 난수로 흔든다.
var counterKeywords = []string{
	"bytes", "pkts", "count", "duration", "_cnt", "rate", "latency", "hits", "detects",
}

func isCounterName(name string) bool {
	for _, kw := range counterKeywords {
		if strings.Contains(name, kw) {
			return true
		}
	}
	return false
}

// field는 logschema.Field에서 역할 판정에 필요한 것만 뽑은 값이다.
//
// 판정은 모듈 하나당 필드 수(최대 117개)만큼만 돌지만, 문자열 비교를 미리
// bool로 접어 두면 아래 switch가 읽기 쉬워진다.
type field struct {
	Name        string
	SearchIndex string
	Example     string

	Header    bool // log-schema의 section == "header"
	Integer   bool
	Float     bool
	IP        bool
	Country   bool
	Timestamp bool

	// NumericExample은 example이 10진 정수인지다. example이 없으면 타입으로
	// 판단한다. 포트·ID 필드가 숫자 코드인지 이름인지를 가른다.
	NumericExample bool
}

func newField(f logschema.Field) field {
	out := field{
		Name:        f.Name,
		SearchIndex: f.SearchIndex,
		Example:     f.Example,
		Header:      f.Section == "header",
		Integer:     f.Type == logschema.TypeInt,
		Float:       f.Type == logschema.TypeFloat,
		IP:          f.Type == logschema.TypeIP,
		Country:     f.Type == logschema.TypeCountry,
		Timestamp:   f.Type == logschema.TypeTimestamp,
	}
	if f.Example != "" {
		_, err := strconv.ParseUint(f.Example, 10, 64)
		out.NumericExample = err == nil
	} else {
		out.NumericExample = out.Integer
	}
	return out
}

// 생성 시각 포맷. log-schema.json의 example 표기를 그대로 따른다.
const (
	layoutDateYMD       = "20060102"            // DPX 헤더의 date
	layoutTimeHMS       = "15:04:05"            // DPX 헤더의 time
	layoutCompactMillis = "20060102T150405.000" // Aips_Event의 stime/etime
	layoutSyslogRFC3339 = "2006-01-02T15:04:05.000000Z"
)

// buildFieldPlan은 역할을 실제 append 함수로 바꾼다.
//
// devNames는 이 모듈의 장비 이름 풀이다(장비 종류가 모듈마다 다르므로 공유
// 풀에 둘 수 없다). pools와 devNames는 생성 중 읽기 전용이다.
func (b *builder) buildFieldPlan(logID string, f logschema.Field, delim byte, devNames [][]byte) fieldPlan {
	fl := newField(f)
	p := fieldPlan{key: []byte(f.Name)}
	literal := sanitizeValue(f.Example, delim)
	pools := b.pools

	switch classify(fl) {
	case roleModuleID:
		// 모듈 코드는 고정이다. 수신 측 파서 선택 키의 일부다 (ADR-0009 §4).
		id := sanitizeValue(logID, delim)
		p.append = func(dst []byte, _ *evctx) []byte { return append(dst, id...) }

	case roleEpochSeconds:
		p.append = func(dst []byte, c *evctx) []byte { return strconv.AppendInt(dst, c.time.Unix(), 10) }
	// 시간대가 없는 시각 칸(날짜·시각·압축 시각)은 장비 시간대(Options.DeviceTZ, 기본 UTC)의 벽시계로 쓴다(B7·B8).
	// 이벤트 시각의 Location을 그대로 쓰면 실시간(time.Now — 현지 시간대)과 과거 구간(--start — UTC)이 다른 벽시계로
	// 써져, 장비 시간대가 UTC인 ingest가 실시간 IPS·DDOS 로그를 9시간 미래(KST PC)로 저장했다(B7).
	case roleDateYMD:
		p.append = func(dst []byte, c *evctx) []byte { return c.wall.AppendFormat(dst, layoutDateYMD) }
	case roleTimeHMS:
		p.append = func(dst []byte, c *evctx) []byte { return c.wall.AppendFormat(dst, layoutTimeHMS) }
	case roleCompactDateTime:
		p.append = func(dst []byte, c *evctx) []byte { return c.wall.AppendFormat(dst, layoutCompactMillis) }

	case roleSrcIP:
		p.append = func(dst []byte, c *evctx) []byte { return append(dst, pools.srcIP.values[c.srcIdx]...) }
	case roleDstIP:
		p.append = func(dst []byte, c *evctx) []byte { return append(dst, pools.dstIP.values[c.dstIdx]...) }
	case roleAltSrcIP:
		p.append = func(dst []byte, c *evctx) []byte { return append(dst, pools.srcIP.values[c.altSrcIdx]...) }
	case roleAltDstIP:
		p.append = func(dst []byte, c *evctx) []byte { return append(dst, pools.dstIP.values[c.altDstIdx]...) }
	case roleSrcCountry:
		p.append = func(dst []byte, c *evctx) []byte { return append(dst, pools.srcCC[c.srcIdx]...) }
	case roleDstCountry:
		p.append = func(dst []byte, c *evctx) []byte { return append(dst, pools.dstCC[c.dstIdx]...) }
	case roleAnyCountry:
		p.append = func(dst []byte, c *evctx) []byte { return append(dst, pools.anyCC.pick(c.rng)...) }

	case rolePort:
		p.append = func(dst []byte, c *evctx) []byte {
			// 상용 포트에 몰린 분포 + 임의 고위 포트. 고위 포트 쪽이 고유값
			// 수를 늘려 저장소 비교의 카디널리티를 실제에 가깝게 만든다.
			if c.rng.Float64() < pools.portRandom {
				return appendUint(dst, uint64(firstEphemeralPort+c.rng.IntN(ephemeralPortCount)))
			}
			return append(dst, pools.ports.pick(c.rng)...)
		}

	case roleProto:
		set := pools.protoName
		if fl.NumericExample {
			set = pools.protoNum
		}
		p.append = func(dst []byte, c *evctx) []byte { return append(dst, set.pick(c.rng)...) }

	case roleAction:
		// action 코드 사전의 주인은 흐름 A다. --actions를 주지 않으면 흔들지
		// 않는다 (없는 코드를 만들어내면 수신 측이 해석할 수 없다).
		if pools.actions.empty() {
			p.append = func(dst []byte, _ *evctx) []byte { return append(dst, literal...) }
		} else {
			p.append = func(dst []byte, c *evctx) []byte { return append(dst, pools.actions.pick(c.rng)...) }
		}

	case roleUserName:
		p.append = func(dst []byte, c *evctx) []byte { return append(dst, pools.users.pick(c.rng)...) }
	case roleDomain:
		p.append = func(dst []byte, c *evctx) []byte { return append(dst, pools.domains.pick(c.rng)...) }
	case roleURIPath:
		p.append = func(dst []byte, c *evctx) []byte {
			// 부분 일치 검색(Q4: URL에 "login" 포함)이 걸릴 경로가 섞여야 한다.
			dst = append(dst, uriPrefixes[c.rng.IntN(len(uriPrefixes))]...)
			return appendUint(dst, c.rng.Uint64N(uriPathSpace))
		}
	case roleNumericID:
		max := valueRange(fl.Example)
		p.append = func(dst []byte, c *evctx) []byte { return appendUint(dst, c.rng.Uint64N(max)) }

	case roleSession:
		p.append = func(dst []byte, c *evctx) []byte {
			return appendUint(dst, c.rng.Uint64()%pools.sessionSpace)
		}

	case roleCounterInt:
		max := valueRange(fl.Example)
		p.append = func(dst []byte, c *evctx) []byte { return appendUint(dst, c.rng.Uint64N(max)) }
	case roleCounterFloat:
		max := float64(valueRange(fl.Example))
		p.append = func(dst []byte, c *evctx) []byte {
			return strconv.AppendFloat(dst, c.rng.Float64()*max, 'f', 2, 64)
		}

	case roleDeviceID:
		p.append = func(dst []byte, c *evctx) []byte { return append(dst, pools.devIDs[c.devIdx]...) }
	case roleDeviceName:
		p.append = func(dst []byte, c *evctx) []byte { return append(dst, devNames[c.devIdx]...) }

	default:
		p.alwaysEmpty = len(literal) == 0
		p.append = func(dst []byte, _ *evctx) []byte { return append(dst, literal...) }
	}
	return p
}

// uriPrefixes는 생성할 URL 경로의 앞부분이다. Q4(부분 일치: URL에 "login"
// 포함, docs/architecture.md §13.1)가 의미 있는 결과를 내도록 "login"을 섞는다.
var uriPrefixes = []string{"/login?id=", "/index.html?page=", "/api/v1/items/", "/static/img/"}

// uriPathSpace는 경로 뒤에 붙는 숫자의 범위다. URL 고유값 수를 정한다.
const uriPathSpace = 10000

// 난수 포트 범위. IANA는 49152~65535를 동적 포트로 두지만 실제 리눅스
// ip_local_port_range 기본값이 32768~60999이고, 로그에는 1024 이상이 모두
// 나타난다. 고유값 수를 넓게 잡기 위해 1024~65535를 쓴다.
const (
	firstEphemeralPort = 1024
	ephemeralPortCount = 65536 - firstEphemeralPort
)

// valueRange는 example의 자릿수에서 난수 값의 상한을 정한다.
//
// example이 "152"면 10^4, "1"이면 10^2다. 자릿수를 한 자리 늘려 잡아서 실제
// 로그와 비슷한 크기를 유지한다. example이 없으면 10^4다.
func valueRange(example string) uint64 {
	const (
		defaultDigits = 3 // example이 없을 때
		maxDigits     = 9 // uint64로 안전하게 10^(d+1)을 만들 수 있는 상한
	)
	digits := len(example)
	if digits == 0 {
		digits = defaultDigits
	}
	if digits > maxDigits {
		digits = maxDigits
	}
	limit := uint64(1)
	for i := 0; i <= digits; i++ {
		limit *= 10
	}
	return limit
}
