package msgfmt

import "strconv"

// Framing은 스트림 위의 메시지 구분이다(forwarding.yaml ForwardAdvanced.framing).
type Framing uint8

// 프레이밍.
const (
	// FramingDatagram은 UDP다: 데이터그램 하나 = 메시지 하나(RFC 5426). 구분 문자를 붙이지 않는다.
	FramingDatagram Framing = iota + 1
	// FramingLF는 줄바꿈 구분(RFC 6587 §3.4.2). 원본 안의 CR·LF를 공백으로 바꾼다(§4.8 메시지 끼워 넣기 방지).
	FramingLF
	// FramingOctet은 길이 접두(RFC 6587 §3.4.1, RFC 5425 §4.3): "<길이> <메시지>". 원문을 바꾸지 않는다.
	FramingOctet
)

// ParseFraming은 스냅샷의 framing 값을 읽는다. UDP면 framing은 null이다.
func ParseFraming(protocol string, framing *string) (Framing, bool) {
	if protocol == "udp" {
		return FramingDatagram, framing == nil
	}
	if framing == nil {
		return 0, false
	}
	switch *framing {
	case "lf":
		return FramingLF, true
	case "octet":
		return FramingOctet, true
	}
	return 0, false
}

// Framer는 메시지 하나를 프레임으로 만든다. 값 타입이고 상태가 없어 여러 고루틴에서 써도 된다.
type Framer struct {
	// Max는 메시지 크기 상한(max_message_bytes)이다. 프레이밍 바이트는 세지 않는다.
	Max     int
	Framing Framing
}

// FrameResult는 프레임 하나를 만든 결과다. 지표(truncated·sanitized)와 미리 보기에 쓴다.
type FrameResult struct {
	Size      int // 프레이밍을 뺀 메시지 바이트
	Truncated bool
	Sanitized bool
}

// Append는 msg를 상한에서 자르고(§4.8 "아주 긴 줄": 버리지 않는다), LF 구분이면 CR·LF를 공백으로 바꿔 dst 뒤에 붙인다.
// msg와 dst는 겹치면 안 된다.
func (f Framer) Append(dst, msg []byte) ([]byte, FrameResult) {
	var res FrameResult
	if f.Max > 0 && len(msg) > f.Max {
		msg = msg[:f.Max]
		res.Truncated = true
	}
	res.Size = len(msg)
	switch f.Framing {
	case FramingOctet:
		dst = strconv.AppendInt(dst, int64(len(msg)), 10)
		dst = append(dst, ' ')
		dst = append(dst, msg...)
	case FramingLF:
		start := len(dst)
		dst = append(dst, msg...)
		body := dst[start:]
		for i, c := range body {
			if c == '\n' || c == '\r' {
				body[i] = ' '
				res.Sanitized = true
			}
		}
		dst = append(dst, '\n')
	default:
		dst = append(dst, msg...)
	}
	return dst, res
}
