// 원문 토막([]byte) → 표준 타입 변환. 할당하지 않는다.
//
// 규칙의 원천은 types.json과 기준 구현(schema/generator의 ReferenceMapper)이다. 변환에
// 실패하면 ok=false를 돌려주고, 호출자가 원래 값을 raw.<칸>으로 보존한다.
// 입력은 적대적이다 — 길이를 먼저 보고, 오버플로를 검사한다 (docs/coding-rules.md §3.1).
package parse

import (
	"math"
	"net/netip"
	"strconv"
	"time"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// maxIPTextBytes는 IP 문자열의 상한이다. IPv6 최대 표기(IPv4 꼬리 포함)가 45바이트다.
const maxIPTextBytes = 45

// parseInt64는 부호(+/-)가 붙을 수 있는 10진 정수를 읽는다. 공백·소수점·범위 초과는 실패다.
func parseInt64(b []byte) (int64, bool) {
	if len(b) == 0 {
		return 0, false
	}
	neg := false
	i := 0
	switch b[0] {
	case '-':
		neg = true
		i = 1
	case '+':
		i = 1
	}
	if i == len(b) {
		return 0, false
	}
	// 음수 쪽 범위가 하나 더 넓으므로 음수로 누적한다(MinInt64를 읽을 수 있게).
	var n int64
	for ; i < len(b); i++ {
		c := b[i]
		if c < '0' || c > '9' {
			return 0, false
		}
		d := int64(c - '0')
		if n < (math.MinInt64+d)/10 {
			return 0, false
		}
		n = n*10 - d
	}
	if !neg {
		if n == math.MinInt64 {
			return 0, false
		}
		n = -n
	}
	return n, true
}

func parseInt32(b []byte) (int64, bool) {
	n, ok := parseInt64(b)
	if !ok || n < math.MinInt32 || n > math.MaxInt32 {
		return 0, false
	}
	return n, true
}

// parseCountry는 ISO 3166-1 alpha-2 두 글자를 대문자로 돌려준다.
func parseCountry(b []byte) ([2]byte, bool) {
	if len(b) != 2 {
		return [2]byte{}, false
	}
	var out [2]byte
	for i := 0; i < 2; i++ {
		c := b[i]
		if c >= 'a' && c <= 'z' {
			c -= 'a' - 'A'
		}
		if c < 'A' || c > 'Z' {
			return [2]byte{}, false
		}
		out[i] = c
	}
	return out, true
}

// parseBool은 "1"/"0"/"true"/"false"(대소문자 무시)를 읽는다.
func parseBool(b []byte) (bool, bool) {
	switch {
	case len(b) == 1 && b[0] == '1':
		return true, true
	case len(b) == 1 && b[0] == '0':
		return false, true
	case equalFoldASCII(b, "true"):
		return true, true
	case equalFoldASCII(b, "false"):
		return false, true
	}
	return false, false
}

func equalFoldASCII(b []byte, s string) bool {
	if len(b) != len(s) {
		return false
	}
	for i := 0; i < len(b); i++ {
		c := b[i]
		if c >= 'A' && c <= 'Z' {
			c += 'a' - 'A'
		}
		if c != s[i] {
			return false
		}
	}
	return true
}

// parseDouble은 실수를 읽는다. string 변환은 짧은 토막이면 스택에 잡혀 할당이 없다.
func parseDouble(b []byte) (float64, bool) {
	if len(b) == 0 || len(b) > 64 {
		return 0, false
	}
	f, err := strconv.ParseFloat(string(b), 64)
	if err != nil {
		return 0, false
	}
	return f, true
}

// parseIP는 숫자 주소만 받는다. 이름 조회를 하지 않는다(적대적 입력으로 DNS를 때리지 않는다).
// IPv4는 4바이트, IPv6은 16바이트이고, IPv4-mapped IPv6은 4바이트로 내린다(기준 구현과 같다).
func parseIP(b []byte, out *[16]byte) (int, bool) {
	if len(b) == 0 || len(b) > maxIPTextBytes {
		return 0, false
	}
	if v4, ok := parseIPv4(b); ok {
		copy(out[:4], v4[:])
		return 4, true
	}
	for _, c := range b {
		if !isIPTextByte(c) {
			return 0, false
		}
	}
	// IPv6은 드물어서 표준 라이브러리에 맡긴다. 45바이트 이하의 string 변환이라 비용이 작다.
	addr, err := netip.ParseAddr(string(b))
	if err != nil || addr.Zone() != "" {
		return 0, false
	}
	addr = addr.Unmap()
	if addr.Is4() {
		v4 := addr.As4()
		copy(out[:4], v4[:])
		return 4, true
	}
	v6 := addr.As16()
	copy(out[:], v6[:])
	return 16, true
}

// isIPTextByte는 숫자 주소 표기에 나올 수 있는 바이트다(10진·16진 숫자, '.', ':').
func isIPTextByte(c byte) bool {
	return c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F' || c == '.' || c == ':'
}

// parseIPv4는 점 네 개로 가른 10진수 표기만 받는다. 앞자리 0(8진수로 읽힐 수 있는 꼴)은
// 거절한다 — 같은 문자열을 소비자마다 다르게 해석하는 일을 막는다.
func parseIPv4(b []byte) ([4]byte, bool) {
	var out [4]byte
	part, digits, val := 0, 0, 0
	for i := 0; i <= len(b); i++ {
		if i == len(b) || b[i] == '.' {
			if digits == 0 || part > 3 {
				return out, false
			}
			out[part] = byte(val)
			part++
			digits, val = 0, 0
			continue
		}
		c := b[i]
		if c < '0' || c > '9' {
			return out, false
		}
		if digits > 0 && val == 0 {
			return out, false
		}
		val = val*10 + int(c-'0')
		digits++
		if val > 255 {
			return out, false
		}
	}
	return out, part == 4
}

// convertTime은 형식에 따라 시각을 epoch 마이크로초(UTC)로 바꾼다.
// yyyymmdd_hhmmss는 칸이 둘 필요해서 여기서 다루지 않는다(매핑의 time 변환만 쓴다).
//
// 시간대가 없는 형식(basic_iso_ms)은 tz의 지역 시각으로 읽는다(장비 시간대, docs/spec/ingest-config.md §4.3·IC-R8).
// tz가 nil이면 UTC다(파서 정의 default_timezone — 지금 콘텐츠는 모두 UTC이고 catalog가 UTC만 받는다). epoch 형식은
// 이미 절대 시각이라 tz를 보지 않는다.
func convertTime(b []byte, f schemagen.TimeFormat, tz *time.Location) (int64, bool) {
	switch f {
	case schemagen.TimeFormatEpochS:
		return epochMul(b, 1_000_000)
	case schemagen.TimeFormatEpochMs:
		return epochMul(b, 1_000)
	case schemagen.TimeFormatBasicISOMs:
		us, ok := parseBasicISOMs(b)
		if !ok {
			return 0, false
		}
		return localize(us, tz)
	}
	return 0, false
}

// localize는 "UTC로 읽은 지역 시각" us를 tz의 실제 순간으로 바꾼다. tz가 nil이거나 UTC면 그대로다.
//
// 오프셋은 그 순간의 것을 쓴다(일광 절약 시간 포함). 지역 시각으로 오프셋을 한 번 구하고, 옮긴 순간의 오프셋으로 다시
// 맞춘다 — 전환 시각 근처에서 한 번 더 보는 것이다. 없는 지역 시각(봄 전환의 빈 시간)은 전환 뒤 오프셋으로 읽는다.
// time.Location 조회는 할당하지 않는다(데이터 경로, AGENTS.md §5.6).
func localize(us int64, tz *time.Location) (int64, bool) {
	if tz == nil || tz == time.UTC {
		return us, true
	}
	sec := us / 1_000_000
	_, off := time.Unix(sec, 0).In(tz).Zone()
	_, off2 := time.Unix(sec-int64(off), 0).In(tz).Zone()
	delta := int64(off2) * 1_000_000
	if (delta > 0 && us < math.MinInt64+delta) || (delta < 0 && us > math.MaxInt64+delta) {
		return 0, false
	}
	return us - delta, true
}

func epochMul(b []byte, mul int64) (int64, bool) {
	n, ok := parseInt64(b)
	if !ok || n > math.MaxInt64/mul || n < math.MinInt64/mul {
		return 0, false
	}
	return n * mul, true
}

// parseBasicISOMs는 'YYYYMMDDThhmmss.SSS'를 읽는다. 소수부는 밀리초 정수로 읽는다
// (기준 구현과 같다. ".5"는 5밀리초다).
func parseBasicISOMs(b []byte) (int64, bool) {
	if len(b) < 15 {
		return 0, false
	}
	year, ok1 := fixedInt(b[0:4])
	month, ok2 := fixedInt(b[4:6])
	day, ok3 := fixedInt(b[6:8])
	hour, ok4 := fixedInt(b[9:11])
	minute, ok5 := fixedInt(b[11:13])
	sec, ok6 := fixedInt(b[13:15])
	if !ok1 || !ok2 || !ok3 || !ok4 || !ok5 || !ok6 {
		return 0, false
	}
	us, ok := civilMicros(year, month, day, hour, minute, sec)
	if !ok {
		return 0, false
	}
	if len(b) > 16 && b[15] == '.' {
		return addMillis(us, b[16:])
	}
	return us, true
}

// parseYMDHMS는 'YYYYMMDD' 칸과 'HH:MM[:SS[.f]]' 칸(+ 선택 밀리초 칸)을 합친다.
func parseYMDHMS(date, clock, millis []byte) (int64, bool) {
	if len(date) < 8 {
		return 0, false
	}
	year, ok1 := fixedInt(date[0:4])
	month, ok2 := fixedInt(date[4:6])
	day, ok3 := fixedInt(date[6:8])
	if !ok1 || !ok2 || !ok3 {
		return 0, false
	}
	hour, minute, sec, ok := parseClock(clock)
	if !ok {
		return 0, false
	}
	us, ok := civilMicros(year, month, day, hour, minute, sec)
	if !ok {
		return 0, false
	}
	if millis != nil {
		return addMillis(us, millis)
	}
	return us, true
}

// parseClock은 ISO 지역 시각 'HH:MM', 'HH:MM:SS', 'HH:MM:SS.f{1,9}'를 읽는다.
// 소수 초는 형식만 검사하고 버린다 — 기준 구현이 초 단위(getEpochSecond)로 맞추고
// 밀리초는 별도 칸에서 더하기 때문이다.
func parseClock(clock []byte) (hour, minute, sec int, ok bool) {
	if len(clock) < 5 || clock[2] != ':' {
		return 0, 0, 0, false
	}
	h, ok1 := fixedInt(clock[0:2])
	m, ok2 := fixedInt(clock[3:5])
	if !ok1 || !ok2 {
		return 0, 0, 0, false
	}
	if len(clock) == 5 {
		return h, m, 0, true
	}
	if len(clock) < 8 || clock[5] != ':' {
		return 0, 0, 0, false
	}
	s, ok3 := fixedInt(clock[6:8])
	if !ok3 {
		return 0, 0, 0, false
	}
	if len(clock) > 8 {
		frac := clock[9:]
		if clock[8] != '.' || len(frac) == 0 || len(frac) > 9 {
			return 0, 0, 0, false
		}
		if _, okF := fixedInt(frac); !okF {
			return 0, 0, 0, false
		}
	}
	return h, m, s, true
}

// fixedInt는 고정 자리 10진수를 읽는다. 부호를 받지 않는다.
func fixedInt(b []byte) (int, bool) {
	n := 0
	for _, c := range b {
		if c < '0' || c > '9' {
			return 0, false
		}
		n = n*10 + int(c-'0')
	}
	return n, len(b) > 0
}

// civilMicros는 UTC 달력 시각을 epoch 마이크로초로 바꾼다. 없는 날짜(2월 30일 등)는 실패다.
// time.Date는 범위를 넘는 값을 다음 달로 넘겨 버리므로 직접 검사한다.
func civilMicros(year, month, day, hour, minute, sec int) (int64, bool) {
	if month < 1 || month > 12 || day < 1 || day > daysIn(year, month) ||
		hour > 23 || minute > 59 || sec > 59 {
		return 0, false
	}
	// Howard Hinnant의 days_from_civil. 그레고리력 전체에서 정확하고 분기가 적다.
	y := int64(year)
	if month <= 2 {
		y--
	}
	era := y / 400
	if y < 0 && y%400 != 0 {
		era--
	}
	yoe := y - era*400
	mp := int64(month+9) % 12
	doy := (153*mp+2)/5 + int64(day) - 1
	doe := yoe*365 + yoe/4 - yoe/100 + doy
	days := era*146097 + doe - 719468
	secs := days*86400 + int64(hour)*3600 + int64(minute)*60 + int64(sec)
	return secs * 1_000_000, true
}

func daysIn(year, month int) int {
	switch month {
	case 2:
		if year%4 == 0 && (year%100 != 0 || year%400 == 0) {
			return 29
		}
		return 28
	case 4, 6, 9, 11:
		return 30
	}
	return 31
}

// addMillis는 밀리초 정수 토막을 마이크로초로 바꿔 더한다. 넘치면 실패다.
func addMillis(us int64, millis []byte) (int64, bool) {
	ms, ok := parseInt64(millis)
	if !ok || ms > math.MaxInt64/1000 || ms < math.MinInt64/1000 {
		return 0, false
	}
	delta := ms * 1000
	if (delta > 0 && us > math.MaxInt64-delta) || (delta < 0 && us < math.MinInt64-delta) {
		return 0, false
	}
	return us + delta, true
}
