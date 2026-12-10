// 생성한 줄이 모듈별 포맷 규칙에 맞는지 보는 테스트.
//
// 완료 기준(docs/plan/tasks/B1.md): "10개 PoC 모듈 각각에 대해 생성된 샘플이
// 포맷 규칙에 맞는지 검증하는 테스트가 있다(필드 수, 구분자, 타입)".
package gen

import (
	"bytes"
	"net"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/life-coding/clips/tools/internal/logschema"
)

// sampleCount는 모듈마다 검사할 줄 수다. 분포에서 뽑는 값이 있으므로 한 줄만
// 보면 빈 값·사설 주소 같은 갈림길을 지나치게 된다.
const sampleCount = 200

func loadRegistry(t *testing.T) *logschema.Registry {
	t.Helper()
	path, err := logschema.FindPath(".")
	if err != nil {
		t.Fatalf("원천 스키마를 찾지 못했다: %v", err)
	}
	reg, err := logschema.Load(path)
	if err != nil {
		t.Fatalf("원천 스키마를 읽지 못했다: %v", err)
	}
	return reg
}

// fixedTime은 테스트에서 쓰는 고정 시각이다. 시계에 따라 결과가 달라지면
// 실패 원인을 찾을 수 없다.
var fixedTime = time.Date(2026, 12, 1, 9, 34, 12, 123456000, time.UTC)

func newGenerator(t *testing.T, m *logschema.Module, mutate func(*Options)) *Generator {
	t.Helper()
	opts := DefaultOptions()
	if mutate != nil {
		mutate(&opts)
	}
	g, err := New([]ModuleWeight{{Module: m, Weight: 1}}, opts)
	if err != nil {
		t.Fatalf("%s: 생성기를 만들지 못했다: %v", m.Key, err)
	}
	return g
}

// TestFormatPerModule은 PoC 10개 모듈의 줄 모양을 검사한다.
func TestFormatPerModule(t *testing.T) {
	reg := loadRegistry(t)
	for _, key := range logschema.PoCModules {
		t.Run(key, func(t *testing.T) {
			m, err := reg.Module(key)
			if err != nil {
				t.Fatal(err)
			}
			g := newGenerator(t, m, nil)
			for i := 0; i < sampleCount; i++ {
				line := g.Append(nil, uint64(i), fixedTime)
				if len(line) == 0 {
					t.Fatalf("%d번째 줄이 비었다", i)
				}
				if bytes.ContainsAny(line, "\n\r") {
					t.Fatalf("%d번째 줄에 개행이 있다: %q", i, line)
				}
				body := line
				if m.Format.Syslog5424 {
					body = checkSyslogHeader(t, m, line)
				}
				switch m.Format.Kind {
				case logschema.FormatCSV:
					checkCSV(t, m, body)
				case logschema.FormatLEEF2:
					checkLEEF(t, m, body)
				default:
					t.Fatalf("포맷 %q를 검사할 수 없다", m.Format.Kind)
				}
			}
		})
	}
}

// checkSyslogHeader는 RFC 5424 헤더를 검사하고 MSG 부분을 돌려준다.
//
//	<PRI>VERSION SP TIMESTAMP SP HOSTNAME SP APP-NAME SP PROCID SP MSGID SP SD SP MSG
func checkSyslogHeader(t *testing.T, m *logschema.Module, line []byte) []byte {
	t.Helper()
	if line[0] != '<' {
		t.Fatalf("%s: PRI가 '<'로 시작하지 않는다: %q", m.Key, head(line))
	}
	close := bytes.IndexByte(line, '>')
	if close < 2 {
		t.Fatalf("%s: PRI를 닫는 '>'가 없다: %q", m.Key, head(line))
	}
	pri, err := strconv.Atoi(string(line[1:close]))
	if err != nil || pri < 0 || pri > 191 {
		t.Fatalf("%s: PRIVAL이 0~191이 아니다: %q", m.Key, line[1:close])
	}

	// 헤더는 공백 7개로 나뉜다. MSG 안에도 공백이 있을 수 있으므로 7번까지만 자른다.
	const headerFields = 7
	rest := line[close+1:]
	parts := bytes.SplitN(rest, []byte{' '}, headerFields+1)
	if len(parts) < headerFields+1 {
		t.Fatalf("%s: 헤더 조각이 %d개다: %q", m.Key, len(parts), head(line))
	}
	if string(parts[0]) != "1" {
		t.Errorf("%s: VERSION이 %q다. \"1\"을 기대했다", m.Key, parts[0])
	}
	if _, err := time.Parse(time.RFC3339, string(parts[1])); err != nil {
		t.Errorf("%s: TIMESTAMP를 RFC 3339로 읽을 수 없다: %q", m.Key, parts[1])
	}
	for i, name := range []string{"HOSTNAME", "APP-NAME", "PROCID", "MSGID", "STRUCTURED-DATA"} {
		field := parts[2+i]
		if len(field) == 0 {
			t.Errorf("%s: %s가 비었다", m.Key, name)
		}
		if bytes.ContainsAny(field, " ") {
			t.Errorf("%s: %s에 공백이 있다: %q", m.Key, name, field)
		}
	}
	if string(parts[5]) != m.LogID {
		t.Errorf("%s: MSGID가 %q다. %q를 기대했다", m.Key, parts[5], m.LogID)
	}
	return parts[headerFields]
}

// checkCSV는 필드 수와 구분자, 타입을 검사한다.
func checkCSV(t *testing.T, m *logschema.Module, body []byte) {
	t.Helper()
	fields := bytes.Split(body, []byte{m.Format.Delimiter})
	if len(fields) != len(m.Fields) {
		t.Fatalf("%s: 필드가 %d개다. %d개를 기대했다\n%q", m.Key, len(fields), len(m.Fields), head(body))
	}
	for i, f := range m.Fields {
		checkFieldValue(t, m, f, fields[i])
	}
}

// checkLEEF는 LEEF 2.0 헤더와 속성을 검사한다.
//
//	LEEF:2.0|Vendor|Product|Version|EventID|DelimiterCharacter|key=value<구분자>...
func checkLEEF(t *testing.T, m *logschema.Module, body []byte) {
	t.Helper()
	// 헤더는 '|' 6개로 끝난다. 속성 값에는 '|'가 들어갈 수 있으므로 앞에서부터 센다.
	const headerPipes = 6
	idx, pipes := -1, 0
	for i := 0; i < len(body); i++ {
		if body[i] == '|' {
			pipes++
			if pipes == headerPipes {
				idx = i
				break
			}
		}
	}
	if idx < 0 {
		t.Fatalf("%s: LEEF 헤더의 '|' %d개를 찾지 못했다: %q", m.Key, headerPipes, head(body))
	}
	header := string(body[:idx])
	if !strings.HasPrefix(header, "LEEF:2.0|") {
		t.Fatalf("%s: 헤더가 LEEF:2.0으로 시작하지 않는다: %q", m.Key, header)
	}
	headerParts := strings.Split(header, "|")
	if len(headerParts) != headerPipes {
		t.Fatalf("%s: 헤더 조각이 %d개다. %d개를 기대했다: %q", m.Key, len(headerParts), headerPipes, header)
	}
	// 6번째 조각은 구분자 표기다. Tab이므로 x09여야 한다.
	wantDelim := "x" + strconv.FormatInt(int64(m.Format.Delimiter), 16)
	if len(wantDelim) == 2 {
		wantDelim = "x0" + wantDelim[1:]
	}
	if headerParts[5] != wantDelim {
		t.Errorf("%s: 구분자 표기가 %q다. %q를 기대했다", m.Key, headerParts[5], wantDelim)
	}

	// 속성: 스키마의 data 필드 이름만 나와야 하고, 같은 키가 두 번 나오면 안 된다.
	byName := make(map[string]logschema.Field, len(m.Fields))
	for _, f := range m.Fields {
		if f.Section != "header" {
			byName[f.Name] = f
		}
	}
	seen := make(map[string]bool, len(byName))
	for _, attr := range bytes.Split(body[idx+1:], []byte{m.Format.Delimiter}) {
		eq := bytes.IndexByte(attr, '=')
		if eq < 1 {
			t.Fatalf("%s: 속성에 key=value 모양이 아닌 것이 있다: %q", m.Key, attr)
		}
		key := string(attr[:eq])
		f, ok := byName[key]
		if !ok {
			t.Errorf("%s: 스키마에 없는 속성 %q가 있다", m.Key, key)
			continue
		}
		if seen[key] {
			t.Errorf("%s: 속성 %q가 두 번 나왔다", m.Key, key)
		}
		seen[key] = true
		checkFieldValue(t, m, f, attr[eq+1:])
	}
	if len(seen) == 0 {
		t.Errorf("%s: 속성이 하나도 없다", m.Key)
	}
}

// checkFieldValue는 값 하나가 타입 규칙에 맞는지 본다.
//
// 빈 값은 모든 타입에서 허용한다 — 원천에 example이 없는 필드가 많고, 실제
// 로그도 빈 칸을 보낸다 (docs/architecture.md 부록 B).
func checkFieldValue(t *testing.T, m *logschema.Module, f logschema.Field, value []byte) {
	t.Helper()
	if len(value) == 0 {
		return
	}
	if bytes.IndexByte(value, m.Format.Delimiter) >= 0 {
		t.Errorf("%s.%s: 값에 구분자가 있다: %q", m.Key, f.Name, value)
	}
	switch f.Type {
	case logschema.TypeIP:
		ip := net.ParseIP(string(value))
		if ip == nil {
			t.Errorf("%s.%s: IP가 아니다: %q", m.Key, f.Name, value)
			return
		}
		if isRoutableTestIP(ip) {
			t.Errorf("%s.%s: 문서·사설용 예약 대역이 아니다: %q "+
				"(docs/coding-rules.md §3.5)", m.Key, f.Name, value)
		}
	case logschema.TypeCountry:
		checkCountry(t, m, f, value)
	case logschema.TypeInt:
		if _, err := strconv.ParseInt(string(value), 10, 64); err != nil {
			// 원천의 타입 표기가 실제 example과 어긋난 필드가 있다
			// (예: Aips_Event.szone_id는 long인데 example이 "defaultGroup"이다).
			// 그런 필드는 example을 그대로 쓰므로 원천과 같은 값인지만 본다.
			if string(value) != f.Example {
				t.Errorf("%s.%s: 숫자가 아니고 example(%q)도 아니다: %q", m.Key, f.Name, f.Example, value)
			}
		}
	case logschema.TypeFloat:
		if _, err := strconv.ParseFloat(string(value), 64); err != nil {
			if string(value) != f.Example {
				t.Errorf("%s.%s: 실수가 아니다: %q", m.Key, f.Name, value)
			}
		}
	case logschema.TypeTimestamp:
		// log-schema의 datetime 표기는 20190528T111400.671 모양이다.
		if _, err := time.Parse(layoutCompactMillis, string(value)); err != nil {
			t.Errorf("%s.%s: datetime 표기가 아니다: %q", m.Key, f.Name, value)
		}
	}
}

func checkCountry(t *testing.T, m *logschema.Module, f logschema.Field, value []byte) {
	t.Helper()
	if len(value) != 2 {
		t.Errorf("%s.%s: 국가 코드가 2자가 아니다: %q", m.Key, f.Name, value)
		return
	}
	for _, c := range value {
		if c < 'A' || c > 'Z' {
			t.Errorf("%s.%s: 국가 코드가 대문자가 아니다: %q", m.Key, f.Name, value)
			return
		}
	}
}

// isRoutableTestIP는 생성 데이터에 들어가면 안 되는 주소인지 본다.
//
// 허용: RFC 1918 사설, RFC 5737 문서용(TEST-NET-1/2/3), RFC 6598 공유 대역.
func isRoutableTestIP(ip net.IP) bool {
	if ip.IsPrivate() || ip.IsLoopback() || ip.IsUnspecified() || ip.IsLinkLocalUnicast() {
		return false
	}
	v4 := ip.To4()
	if v4 == nil {
		return true // 생성기는 IPv4만 만든다
	}
	switch {
	case v4[0] == 192 && v4[1] == 0 && v4[2] == 2: // TEST-NET-1
		return false
	case v4[0] == 198 && v4[1] == 51 && v4[2] == 100: // TEST-NET-2
		return false
	case v4[0] == 203 && v4[1] == 0 && v4[2] == 113: // TEST-NET-3
		return false
	case v4[0] == 100 && v4[1] >= 64 && v4[1] < 128: // RFC 6598
		return false
	}
	return true
}

// head는 오류 메시지에 담을 앞부분이다. 줄 전체를 담으면 읽을 수 없다.
func head(b []byte) string {
	const max = 200
	if len(b) <= max {
		return string(b)
	}
	return string(b[:max]) + "..."
}

// TestZonelessTimeFieldsAreUTC는 시간대 없는 시각 칸(Aips_Event의 stime 등)이 이벤트 시각의 Location과 무관하게
// UTC 벽시계로 써지는지 본다(B7). 실시간(현지 시간대)과 과거 구간(UTC)이 같은 글자를 내야 ingest가 같은 시각으로 읽는다.
func TestZonelessTimeFieldsAreUTC(t *testing.T) {
	reg := loadRegistry(t)
	m, err := reg.Module("Aips_Event")
	if err != nil {
		t.Fatal(err)
	}
	seoul := time.FixedZone("KST", 9*3600)
	utcLine := newGenerator(t, m, nil).Append(nil, 1, fixedTime)
	localLine := newGenerator(t, m, nil).Append(nil, 1, fixedTime.In(seoul))
	if !bytes.Equal(utcLine, localLine) {
		t.Fatalf("같은 순간인데 시간대에 따라 줄이 다르다:\n%q\n%q", utcLine, localLine)
	}
	if !bytes.Contains(utcLine, []byte("stime=20261201T093412.123")) {
		t.Fatalf("stime이 UTC 벽시계가 아니다: %q", utcLine)
	}
}

// TestDeviceTZWritesLocalWallClock은 DeviceTZ를 주면 시간대 없는 시각 칸이 그 시간대 벽시계로 써지는지 본다(B8 --device-tz).
func TestDeviceTZWritesLocalWallClock(t *testing.T) {
	reg := loadRegistry(t)
	m, err := reg.Module("Aips_Event")
	if err != nil {
		t.Fatal(err)
	}
	seoul := time.FixedZone("KST", 9*3600)
	line := newGenerator(t, m, func(o *Options) { o.DeviceTZ = seoul }).Append(nil, 1, fixedTime)
	if !bytes.Contains(line, []byte("stime=20261201T183412.123")) {
		t.Fatalf("stime이 장비 시간대(KST) 벽시계가 아니다: %q", line)
	}
}
