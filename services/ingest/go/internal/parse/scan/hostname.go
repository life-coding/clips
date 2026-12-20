package scan

// SyslogHostname은 줄의 syslog 봉투(RFC 5424 또는 RFC 3164)에서 HOSTNAME 자리를 찾는다. 없으면 (-1, -1)이다.
//
// 장비 식별(docs/spec/ingest-config.md §4.2 1단계)에 쓴다. 장비를 정하기 전이라 파서 정의를 모른다 — 그래서 봉투만
// 읽고 본문은 보지 않는다. 봉투는 모든 형식에 공통이라 장비 중립이다(ADR-0009). 규칙은 Scanner의 rfc5424·rfc3164와
// 같다(같은 시각 인식, 같은 호스트 모양 검사). 다른 점: 본문 표지(CEF:·LEEF:)는 모르므로 그 검사는 하지 않는다 —
// 표지는 ':'로 끝나 isHostname이 이미 거른다.
//
// 데이터 경로다: 할당하지 않고 줄을 한 번만 앞에서부터 읽는다. 입력은 적대적이다 — 길이 상한(255바이트)과
// 글자 모양을 지키지 않는 토막은 호스트 이름이 아니다.
func SyslogHostname(line []byte) (start, end int) {
	_, p, ok := parsePRI(line)
	if !ok {
		return -1, -1
	}
	n := len(line)
	if looksLike5424(line) {
		// VERSION SP TIMESTAMP SP HOSTNAME SP
		for p < n && line[p] != ' ' {
			p++
		}
		p++ // VERSION 뒤 SP
		t0 := p
		for p < n && line[p] != ' ' {
			p++
		}
		if p == t0 || p >= n || p-t0 > maxTimestamp {
			return -1, -1
		}
		p++
		h0 := p
		for p < n && line[p] != ' ' {
			p++
		}
		if p == h0 || p-h0 > maxHostname || (p-h0 == 1 && line[h0] == '-') {
			return -1, -1
		}
		return h0, p
	}
	tsEnd := bsdTimestamp(line, p)
	if tsEnd < 0 {
		tsEnd = isoTimestamp(line, p)
	}
	if tsEnd < 0 {
		return -1, -1
	}
	p = tsEnd
	if p < n {
		p++
	}
	h0 := p
	for p < n && line[p] != ' ' {
		p++
	}
	if p > h0 && p-h0 <= maxHostname && isHostname(line[h0:p]) {
		return h0, p
	}
	return -1, -1
}
