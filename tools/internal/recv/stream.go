// TCP·TLS 수신. 프레이밍은 RFC 6587이다.
package recv

import (
	"bufio"
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"net"
	"time"
)

// streamReadBufferBytes는 연결마다 두는 읽기 버퍼다. 줄바꿈 프레이밍에서
// 한 줄이 이 크기를 넘으면 그 줄은 버린다(상한을 두지 않으면 메모리가 늘어난다).
const streamReadBufferBytes = 64 << 10

// maxLengthDigits는 octet-counting의 길이 숫자 자릿수 상한이다.
// MaxFrameBytes가 7자리이므로 8자리를 넘으면 형식 위반이다.
const maxLengthDigits = 8

func (s *Server) startStream(ctx context.Context, tlsConf *tls.Config) error {
	ln, err := net.Listen("tcp", s.cfg.Bind)
	if err != nil {
		return fmt.Errorf("TCP %s 바인드: %w", s.cfg.Bind, err)
	}
	if tlsConf != nil {
		ln = tls.NewListener(ln, tlsConf)
	}

	s.mu.Lock()
	s.listener, s.addr = ln, ln.Addr().String()
	s.mu.Unlock()

	s.wg.Add(1)
	// ctx 취소나 Close(리스너 닫기)로 끝난다. 연결 goroutine도 같은 wg를 쓴다.
	go func() {
		defer s.wg.Done()
		s.acceptLoop(ctx, ln)
	}()
	return nil
}

func (s *Server) acceptLoop(ctx context.Context, ln net.Listener) {
	for {
		conn, err := ln.Accept()
		if err != nil {
			return // 리스너가 닫혔다
		}
		// 아래 세 Close는 모두 **읽기** 쪽 연결을 버리는 경로다. 닫기가 실패해도
		// 받지 못한 프레임은 유실로 이미 집계되므로 더 할 일이 없다.
		if ctx.Err() != nil {
			_ = conn.Close() //nolint:errcheck // 위 주석 참고
			return
		}
		if s.shouldFail() {
			// 실패 흉내: 받자마자 끊는다. 보내는 쪽의 재연결 경로를 시험한다.
			_ = conn.Close() //nolint:errcheck // 위 주석 참고
			continue
		}
		s.wg.Add(1)
		go func() {
			defer s.wg.Done()
			defer func() { _ = conn.Close() }() //nolint:errcheck // 위 주석 참고
			s.readStream(ctx, conn)
		}()
	}
}

// readStream은 연결 하나에서 프레임을 읽는다.
//
// 깨진 프레임을 만나면 그 연결만 끊는다. 프레이밍이 어긋난 뒤로는 경계를
// 믿을 수 없기 때문이다. 상대가 다시 연결하면 계속 받는다.
func (s *Server) readStream(ctx context.Context, conn net.Conn) {
	r := bufio.NewReaderSize(conn, streamReadBufferBytes)
	framing := s.cfg.Framing
	if framing == FramingAuto {
		detected, err := detectFraming(r)
		if err != nil {
			return
		}
		framing = detected
	}
	frame := make([]byte, 0, streamReadBufferBytes)
	for {
		if ctx.Err() != nil {
			return
		}
		if err := conn.SetReadDeadline(time.Now().Add(streamIdleTimeout)); err != nil {
			return
		}
		var err error
		frame, err = readFrame(r, framing, frame[:0])
		if len(frame) > 0 {
			s.applyDelay(ctx)
			s.counter.Observe(frame, time.Now())
		}
		if err == nil {
			continue
		}
		if errors.Is(err, errFrameTooLarge) {
			s.counter.AddRejected()
			return
		}
		if errors.Is(err, errMalformedFrame) {
			s.counter.AddMalformed()
			return
		}
		var netErr net.Error
		if errors.As(err, &netErr) && netErr.Timeout() {
			continue
		}
		return // EOF 또는 연결 종료
	}
}

// streamIdleTimeout은 ctx 취소를 확인하기 위한 읽기 제한 시간이다.
const streamIdleTimeout = 200 * time.Millisecond

var (
	errFrameTooLarge  = errors.New("프레임이 상한을 넘었다")
	errMalformedFrame = errors.New("프레이밍을 해석할 수 없다")
)

// detectFraming은 첫 바이트로 프레이밍을 판별한다 (RFC 6587).
//
// octet-counting은 길이 숫자로 시작하므로 첫 바이트가 숫자다. 버퍼에서
// 엿보기만 하고 소비하지 않는다.
func detectFraming(r *bufio.Reader) (Framing, error) {
	b, err := r.Peek(1)
	if err != nil {
		return "", err
	}
	if b[0] >= '0' && b[0] <= '9' {
		return FramingOctetCounting, nil
	}
	return FramingNewline, nil
}

// readFrame은 프레임 하나를 dst에 읽는다. dst의 용량을 재사용한다.
func readFrame(r *bufio.Reader, framing Framing, dst []byte) ([]byte, error) {
	if framing == FramingNewline {
		return readNewlineFrame(r, dst)
	}
	return readCountedFrame(r, dst)
}

// readNewlineFrame은 LF까지 읽는다 (RFC 6587 §3.4.2).
//
// 한 줄이 버퍼보다 길면 그 줄을 버리고 errFrameTooLarge를 돌려준다.
func readNewlineFrame(r *bufio.Reader, dst []byte) ([]byte, error) {
	for {
		chunk, err := r.ReadSlice('\n')
		if errors.Is(err, bufio.ErrBufferFull) {
			// 상한을 넘은 줄이다. 남은 부분을 버린다.
			return dst, errFrameTooLarge
		}
		if err != nil {
			if len(chunk) > 0 && errors.Is(err, io.EOF) {
				// 마지막 줄에 LF가 없는 경우다. 받은 만큼은 유효하다.
				return append(dst, trimCR(chunk)...), nil
			}
			return dst, err
		}
		line := trimCR(chunk[:len(chunk)-1])
		if len(line) == 0 {
			continue // 빈 줄은 메시지가 아니다 (RFC 6587 §3.4.2)
		}
		return append(dst, line...), nil
	}
}

func trimCR(b []byte) []byte {
	if len(b) > 0 && b[len(b)-1] == '\r' {
		return b[:len(b)-1]
	}
	return b
}

// readCountedFrame은 "<길이> <메시지>"를 읽는다 (RFC 6587 §3.4.1).
//
// 길이는 자릿수와 값 모두 상한을 확인한 뒤에 쓴다. 확인 없이 길이만큼
// 할당하면 선언 하나로 메모리를 늘릴 수 있다 (docs/coding-rules.md §3.1).
func readCountedFrame(r *bufio.Reader, dst []byte) ([]byte, error) {
	length := 0
	digits := 0
	for {
		c, err := r.ReadByte()
		if err != nil {
			return dst, err
		}
		if c == ' ' {
			break
		}
		if c < '0' || c > '9' {
			return dst, errMalformedFrame
		}
		digits++
		if digits > maxLengthDigits {
			return dst, errFrameTooLarge
		}
		length = length*10 + int(c-'0')
		if length > MaxFrameBytes {
			return dst, errFrameTooLarge
		}
	}
	if digits == 0 {
		return dst, errMalformedFrame
	}
	if length == 0 {
		return dst, nil
	}
	if cap(dst) < length {
		dst = make([]byte, 0, length)
	}
	dst = dst[:length]
	if _, err := io.ReadFull(r, dst); err != nil {
		return dst[:0], err
	}
	return dst, nil
}
