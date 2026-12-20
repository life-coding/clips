package scan

// syslog 봉투: RFC 5424, RFC 3164(BSD), 자동. 봉투가 읽은 값은 정적 번호의 이름 칸(syslog.*)이 되고,
// RFC 5424 구조화 데이터는 syslog.sd.<SD-ID>.<PARAM> 동적 이름 칸이 된다(docs/plan/tasks/A10.md §1).

import (
	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// maxPRI는 PRI의 상한이다(RFC 5424 §6.2.1: facility 23 * 8 + severity 7).
const maxPRI = 191

var utf8BOM = []byte{0xEF, 0xBB, 0xBF}

var sdPrefix = []byte("syslog.sd.")

// envelope은 봉투를 읽고 s.BodyStart를 정한다. 봉투가 없거나 깨졌을 때 정의가 봉투를 요구하면 framing_invalid,
// 아니면 봉투 값 없이 줄 전체를 본문으로 본다.
func (s *Scanner) envelope(line []byte, sp *Spec) (schemagen.RejectReason, bool) {
	var ok bool
	switch sp.Framing {
	case schemagen.FramingNone:
		return 0, true
	case schemagen.FramingSyslogRFC5424:
		ok = s.rfc5424(line, sp)
	case schemagen.FramingSyslogRFC3164:
		ok = s.rfc3164(line, sp)
	case schemagen.FramingSyslog:
		if looksLike5424(line) {
			ok = s.rfc5424(line, sp)
		} else {
			ok = s.rfc3164(line, sp)
		}
	default:
		ok = false
	}
	if ok {
		return 0, true
	}
	if sp.FramingRequired {
		return schemagen.RejectFramingInvalid, false
	}
	// 봉투가 없어도 되는 정의다. 읽다 만 봉투 값을 버리고 줄 전체를 본문으로 본다.
	s.Named = s.Named[:0]
	s.work = s.work[:0]
	s.fields = 0
	s.BodyStart = 0
	return 0, true
}

// parsePRI는 '<' 1~3자리 '>'를 읽는다. 값과 '>' 다음 위치를 돌려준다.
func parsePRI(line []byte) (pri, next int, ok bool) {
	if len(line) < 3 || line[0] != '<' {
		return 0, 0, false
	}
	i := 1
	for i < len(line) && i <= 3 && isDigit(line[i]) {
		pri = pri*10 + int(line[i]-'0')
		i++
	}
	if i == 1 || i >= len(line) || line[i] != '>' || pri > maxPRI {
		return 0, 0, false
	}
	return pri, i + 1, true
}

// looksLike5424는 '<PRI>' 뒤가 VERSION(1~2자리) SP인가다. RFC 3164의 시각은 글자(월 이름)나 4자리 연도로 시작하므로
// 겹치지 않는다.
func looksLike5424(line []byte) bool {
	_, p, ok := parsePRI(line)
	if !ok {
		return false
	}
	n := len(line)
	if p < n && isDigit(line[p]) {
		if p+1 < n && line[p+1] == ' ' {
			return true
		}
		return p+2 < n && isDigit(line[p+1]) && line[p+2] == ' '
	}
	return false
}

func (s *Scanner) emitPRI(pri, end int) {
	s.addStatic(EnvPri, spanOf(1, end-1))
	s.addStatic(EnvFacility, s.appendUint(pri/8))
	s.addStatic(EnvSeverity, s.appendUint(pri%8))
}

// rfc5424는 다음을 읽는다(RFC 5424 §6).
//
//	<PRI>VERSION SP TIMESTAMP SP HOSTNAME SP APP-NAME SP PROCID SP MSGID SP STRUCTURED-DATA [SP MSG]
//
// '-'(NILVALUE)인 칸은 값이 없다. MSG 앞 UTF-8 BOM은 벗긴다.
func (s *Scanner) rfc5424(line []byte, sp *Spec) bool {
	pri, p, ok := parsePRI(line)
	if !ok {
		return false
	}
	s.emitPRI(pri, p)
	n := len(line)
	v0 := p
	for p < n && p-v0 < 2 && isDigit(line[p]) {
		p++
	}
	if p == v0 || line[v0] == '0' || p >= n || line[p] != ' ' {
		return false
	}
	s.addStatic(EnvVersion, spanOf(v0, p))
	p++
	ids := [...]int{EnvTimestamp, EnvHostname, EnvAppName, EnvProcID, EnvMsgID}
	limits := [...]int{maxTimestamp, maxHostname, maxAppName, maxProcID, maxMsgID}
	for k := range ids {
		start := p
		for p < n && line[p] != ' ' {
			p++
		}
		if p == start || p >= n || p-start > limits[k] {
			return false
		}
		if p-start != 1 || line[start] != '-' {
			s.addStatic(ids[k], spanOf(start, p))
		}
		p++
	}
	if p >= n {
		return false
	}
	switch line[p] {
	case '-':
		p++
	case '[':
		if p, ok = s.structuredData(line, p, sp); !ok {
			return false
		}
	default:
		return false
	}
	if p == n {
		s.BodyStart = n
		return true
	}
	if line[p] != ' ' {
		return false
	}
	p++
	if hasPrefix(line, p, utf8BOM) {
		p += len(utf8BOM)
	}
	s.BodyStart = p
	return true
}

// isSDName은 SD-NAME 글자다(RFC 5424 §6: PRINTUSASCII에서 '=', SP, ']', '"' 제외).
func isSDName(b byte) bool {
	return b >= 33 && b <= 126 && b != '=' && b != ']' && b != '"'
}

// structuredData는 '[' SD-ID *(SP PARAM-NAME '="' PARAM-VALUE '"') ']' 묶음을 하나 이상 읽는다.
// 값 안의 '"'·'\'·']'는 '\'로 이스케이프한다(RFC 5424 §6.3.3). 그 밖의 '\'는 글자 그대로다.
func (s *Scanner) structuredData(line []byte, p int, sp *Spec) (int, bool) {
	n := len(line)
	for p < n && line[p] == '[' {
		p++
		id0 := p
		for p < n && isSDName(line[p]) {
			p++
		}
		id1 := p
		if id1 == id0 || id1-id0 > maxSDName {
			return 0, false
		}
		for {
			if p >= n {
				return 0, false
			}
			if line[p] == ']' {
				p++
				break
			}
			if line[p] != ' ' {
				return 0, false
			}
			p++
			n0 := p
			for p < n && isSDName(line[p]) {
				p++
			}
			n1 := p
			if n1 == n0 || n1-n0 > maxSDName || p+1 >= n || line[p] != '=' || line[p+1] != '"' {
				return 0, false
			}
			p += 2
			v0 := p
			escaped := false
			for p < n && line[p] != '"' {
				if line[p] == '\\' && p+1 < n {
					escaped = true
					p++
				}
				p++
			}
			if p >= n || p-v0 > sp.Limits.MaxFieldBytes {
				return 0, false
			}
			v1 := p
			p++ // 닫는 '"'
			key := s.sdName(line, id0, id1, n0, n1)
			val := spanOf(v0, v1)
			if escaped {
				val = s.unescapeSD(line, v0, v1)
			}
			if !s.addDynamic(key, val, sp) {
				return 0, false
			}
		}
	}
	return p, true
}

// sdName은 syslog.sd.<SD-ID>.<PARAM-NAME>을 작업 버퍼에 만든다(길이는 최대 10+32+1+32 < MaxNameBytes).
func (s *Scanner) sdName(line []byte, id0, id1, n0, n1 int) Span {
	start := s.workPos()
	s.work = append(s.work, sdPrefix...)
	s.work = append(s.work, line[id0:id1]...)
	s.work = append(s.work, '.')
	s.work = append(s.work, line[n0:n1]...)
	return Span{start, s.workPos()}
}

func (s *Scanner) unescapeSD(line []byte, from, to int) Span {
	start := s.workPos()
	for i := from; i < to; i++ {
		c := line[i]
		if c == '\\' && i+1 < to {
			if next := line[i+1]; next == '"' || next == '\\' || next == ']' {
				s.work = append(s.work, next)
				i++
				continue
			}
		}
		s.work = append(s.work, c)
	}
	return Span{start, s.workPos()}
}

// rfc3164는 BSD syslog 헤더를 읽는다(RFC 3164 §4.1).
//
//	<PRI>TIMESTAMP SP HOSTNAME SP TAG[PID]: MSG
//
// PRI만 반드시 있어야 한다. 시각을 알아보지 못하면 시각·호스트 없이 PRI 뒤를 TAG·본문으로 본다(§4.3.3).
// HOSTNAME 자리 토막이 호스트 모양이 아니면(isHostname) 호스트가 빠진 줄로 보고 TAG·본문으로 읽는다. 본문 표지(CEF:·LEEF:)가
// 호스트·TAG 자리에서 시작하면 그 자리부터 본문이다.
func (s *Scanner) rfc3164(line []byte, sp *Spec) bool {
	pri, p, ok := parsePRI(line)
	if !ok {
		return false
	}
	s.emitPRI(pri, p)
	n := len(line)
	magic := magicOf(sp.Body)
	content := p
	tsEnd := bsdTimestamp(line, p)
	if tsEnd < 0 {
		tsEnd = isoTimestamp(line, p)
	}
	if tsEnd > 0 {
		s.addStatic(EnvTimestamp, spanOf(p, tsEnd))
		p = tsEnd
		if p < n {
			p++ // 시각 뒤 SP(시각 파서가 SP 또는 줄 끝을 확인했다)
		}
		h0 := p
		for p < n && line[p] != ' ' {
			p++
		}
		magicHere := magic != nil && hasPrefix(line, h0, magic)
		if p > h0 && p-h0 <= maxHostname && isHostname(line[h0:p]) && !magicHere {
			s.addStatic(EnvHostname, spanOf(h0, p))
			if p < n {
				p++
			}
		} else {
			p = h0
		}
		content = p
	}
	if magic != nil && hasPrefix(line, content, magic) {
		s.BodyStart = content
		return true
	}
	s.BodyStart = s.tag(line, content)
	return true
}

// isHostname은 HOSTNAME 자리 토막이 호스트 이름·주소 모양인가다: 영숫자와 '.'·'-'·'_'·':'(IPv6)만 있고 ':'로 끝나지
// 않는다. 아니면 호스트가 빠진 줄로 보고 그 자리를 TAG·본문으로 읽는다('su:', 'sshd[42]:', 'user=a').
func isHostname(tok []byte) bool {
	if tok[len(tok)-1] == ':' {
		return false
	}
	for _, b := range tok {
		if !isHostChar(b) {
			return false
		}
	}
	return true
}

func isHostChar(b byte) bool {
	return b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z' || isDigit(b) || b == '.' || b == '-' || b == '_' || b == ':'
}

// isTagChar는 TAG 글자다. RFC 3164 §4.1.3은 영숫자만 적었지만 실제 장비는 '_'·'-'·'.'·'/'(postfix/smtpd)를 쓴다.
// '='·'{'·'"' 같은 글자가 나오면 TAG가 아니라 본문(kv·JSON)으로 본다.
func isTagChar(b byte) bool {
	return b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z' || isDigit(b) || b == '_' || b == '-' || b == '.' || b == '/'
}

// tag는 TAG[PID]: 를 읽고 본문 시작 위치를 돌려준다. TAG 모양이 아니면 content가 곧 본문이다.
func (s *Scanner) tag(line []byte, content int) int {
	n := len(line)
	i := content
	for i < n && i-content < maxTag && isTagChar(line[i]) {
		i++
	}
	if i == content || i >= n {
		return content
	}
	switch line[i] {
	case ':':
		s.addStatic(EnvAppName, spanOf(content, i))
		i++
	case '[':
		p0 := i + 1
		j := p0
		for j < n && j-p0 < maxProcID && line[j] != ']' && line[j] != ' ' {
			j++
		}
		if j >= n || line[j] != ']' || j == p0 {
			return content
		}
		s.addStatic(EnvAppName, spanOf(content, i))
		s.addStatic(EnvProcID, spanOf(p0, j))
		i = j + 1
		if i < n && line[i] == ':' {
			i++
		}
	default:
		return content
	}
	if i < n && line[i] == ' ' {
		i++
	}
	return i
}

var monthNames = []byte("JanFebMarAprMayJunJulAugSepOctNovDec")

func isMonth(b []byte) bool {
	for m := 0; m+3 <= len(monthNames); m += 3 {
		if b[0] == monthNames[m] && b[1] == monthNames[m+1] && b[2] == monthNames[m+2] {
			return true
		}
	}
	return false
}

// bsdTimestamp는 'Mmm dd hh:mm:ss'와 그 변형(일 공백 채움·한 자리, 'Mmm dd yyyy hh:mm:ss', 소수 초 9자리까지)을
// 읽고 끝 위치를 돌려준다. 시각 뒤는 SP 또는 줄 끝이어야 한다. 아니면 -1.
func bsdTimestamp(line []byte, p int) int {
	n := len(line)
	if p+3 > n || !isMonth(line[p:p+3]) {
		return -1
	}
	p += 3
	if p >= n || line[p] != ' ' {
		return -1
	}
	p++
	if p < n && line[p] == ' ' {
		p++ // 'Dec  6'
	}
	d0 := p
	for p < n && p-d0 < 2 && isDigit(line[p]) {
		p++
	}
	if p == d0 || p >= n || line[p] != ' ' {
		return -1
	}
	p++
	// 연도가 낀 변형: 'Dec 06 2026 10:00:00'
	if p+5 <= n && isDigit(line[p]) && isDigit(line[p+1]) && isDigit(line[p+2]) && isDigit(line[p+3]) && line[p+4] == ' ' {
		p += 5
	}
	if p+8 > n || !isDigit(line[p]) || !isDigit(line[p+1]) || line[p+2] != ':' || !isDigit(line[p+3]) ||
		!isDigit(line[p+4]) || line[p+5] != ':' || !isDigit(line[p+6]) || !isDigit(line[p+7]) {
		return -1
	}
	p += 8
	if p < n && line[p] == '.' {
		f0 := p + 1
		q := f0
		for q < n && q-f0 < 9 && isDigit(line[q]) {
			q++
		}
		if q == f0 {
			return -1
		}
		p = q
	}
	if p < n && line[p] != ' ' {
		return -1
	}
	return p
}

// isoTimestamp는 RFC 3339 시각(rsyslog 고정밀: '2026-12-06T10:00:00.123456+09:00')을 읽는다. 날짜·'T'·시각 모양을
// 확인하고, 뒤의 소수·시간대는 허용 글자만 SP까지 읽는다. 아니면 -1.
func isoTimestamp(line []byte, p int) int {
	n := len(line)
	const shape = "dddd-dd-ddTdd:dd:dd"
	if p+len(shape) > n {
		return -1
	}
	for i := 0; i < len(shape); i++ {
		c := line[p+i]
		if shape[i] == 'd' {
			if !isDigit(c) {
				return -1
			}
		} else if c != shape[i] {
			return -1
		}
	}
	q := p + len(shape)
	for q < n && line[q] != ' ' {
		c := line[q]
		if !isDigit(c) && c != '.' && c != ':' && c != '+' && c != '-' && c != 'Z' {
			return -1
		}
		q++
		if q-p > maxTimestamp {
			return -1
		}
	}
	return q
}
