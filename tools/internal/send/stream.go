// TCP·TLS 전송. 프레이밍은 RFC 6587(octet-counting / 줄바꿈), TLS는 RFC 5425다.
package send

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"net"
	"os"
	"strconv"
	"time"
)

// streamSink는 연결 지향 전송이다.
//
// 배치 하나를 **큰 조각(writeChunk) 몇 번의 Write**로 보낸다. 프레임마다 쓰면 syscall
// 수가 이벤트 수와 같아져서(배치 256이면 256배) 로컬 측정에서 처리량이 절반 이하로
// 떨어졌다.
//
// # 수신이 느릴 때와 연결이 끊겼을 때
//
// 어디까지 나갔는지(커널 송신 버퍼가 받아 간 바이트)를 배치 안의 바이트 위치로 따라간다.
//
//   - 수신이 느리면(backpressure) 나아가는 동안 기다린다. 조각 하나의 쓰기가
//     Config.Timeout보다 오래 걸리면 SlowWrites로 센다. 조각 하나(writeChunk)가
//     StallTimeout 안에 다 나가지 못할 때만(초당 약 1 KiB 미만) 연결이 죽었다고 본다.
//   - 연결이 끊기면(쓰기 오류 또는 진척 없음) 닫고 다시 연결해 **아직 다 나가지 않은 첫
//     프레임의 시작부터** 이어 보낸다. 다 나간 프레임은 다시 보내지 않는다(중복 없음).
//   - 끊긴 순간 프레임 하나가 앞부분만 나갔을 수 있다. 그 조각 뒤에서 이어 보내면 수신
//     쪽이 프레임 경계를 잃으므로(octet-counting은 길이가 어긋나고 줄바꿈은 두 줄이 붙는다)
//     그 프레임은 새 연결에서 처음부터 다시 보낸다. 옛 연결에는 잘린 프레임 1건이 남고
//     TruncatedFrames로 센다. ingest-go는 연결이 프레임 중간에 끝나면 그 조각을 저장하지
//     않고 truncated로 센다. 건수는 새 연결의 온전한 1건으로만 센다.
//   - 재연결 시도는 배치마다 MaxReconnects번, 배치 하나의 총 시간은 BatchTimeout까지다.
//     넘으면 남은 이벤트를 FailedEvents로 세고 오류를 돌려준다.
//   - 배치 하나를 그렇게 포기한 뒤로는 대상이 사라졌다고 보고, 배치가 다시 하나 끝까지
//     나갈 때까지 배치마다 연결을 **한 번만** 시도한다. 그러지 않으면 대상이 아주 죽었을 때
//     배치마다 재연결 주기(기본 약 25초)를 되풀이해 과거 구간 채우기가 끝나지 않는다.
//
// # 이 방식이 막지 못하는 것
//
// Syslog TCP에는 응답이 없다(RFC 6587). 커널이 받아 간 바이트를 "나갔다"로 세는데,
// 대상이 강제로 끊기면(RST) 그때 송·수신 버퍼에 있던 프레임은 대상에 닿지 못하고
// 보내는 쪽은 그 사실을 알 수 없다. 그래서 "다 들어갔나"는 언제나 저장 건수를 목표
// 건수와 맞춰 본다(bench report). 수신이 느린 것만으로는 이 손실이 생기지 않는다.
//
// Windows에서는 제한 시간으로 취소된 송신이 실제로는 나갔는데 n을 0으로 알려 줄 수 있다.
// 그러면 진척 없음·정지로 연결을 버릴 때 마지막 조각 안의 프레임(최대 writeChunk 분량)이
// 새 연결로 한 번 더 갈 수 있다(중복). Linux(측정 환경)에서는 n이 정확해 중복이 없다.
// 둘 다 stream_test.go가 확인한다.
type streamSink struct {
	cfg  Config
	conn net.Conn
	// scratch는 배치 하나를 담는 재사용 버퍼다. 배치 크기가 커지면 자동으로
	// 늘어나고 줄어들지 않는다.
	scratch []byte
	// ends[i]는 scratch 안에서 i번째 프레임이 끝나는 위치(다음 프레임의 시작)다.
	ends    []int
	tlsConf *tls.Config
	stats   *StreamCounters
	// failing은 직전 배치가 상한을 넘겨 포기했고 그 뒤 끝까지 나간 배치가 없다는 뜻이다.
	failing bool
}

// writeChunk는 Write 한 번에 넘기는 최대 바이트다. 조각 하나가 끝날 때마다 진척을
// 기록하므로 TLS(시간 초과 뒤 연결을 다시 쓸 수 없다)에서도 진척을 알 수 있다.
// 배치 256건 × 수백 바이트면 Write 2~3번이다.
const writeChunk = 64 << 10

// reconnectBackoffMin·Max는 재연결 사이 대기의 범위다. 대상이 다시 뜨는 중이면
// 바로 다시 붙어도 거절되므로 조금씩 늘려 기다린다.
const (
	reconnectBackoffMin = 200 * time.Millisecond
	reconnectBackoffMax = 5 * time.Second
)

// 포기 사유. ctx 오류(정지)가 아니므로 호출자는 전송 실패로 센다.
var (
	errStalled      = errors.New("쓰기가 진척 없이 멈췄다")
	errBatchTimeout = errors.New("배치 대기 상한을 넘었다")
)

func openStream(ctx context.Context, cfg Config) (Sink, error) {
	s := &streamSink{cfg: cfg, stats: cfg.Stream}
	if cfg.Kind == KindTLS {
		conf, err := tlsConfig(cfg)
		if err != nil {
			return nil, err
		}
		s.tlsConf = conf
	}
	if err := s.dial(ctx); err != nil {
		return nil, err
	}
	return s, nil
}

// tlsConfig는 대상 검증 설정을 만든다.
//
// **InsecureSkipVerify를 쓰지 않는다** (docs/coding-rules.md §3.6). 자체 서명
// 인증서를 쓰는 환경은 그 인증서를 TLSCAFile로 주어 신뢰 목록에 넣는다.
func tlsConfig(cfg Config) (*tls.Config, error) {
	conf := &tls.Config{
		MinVersion: tls.VersionTLS12, // RFC 5425는 TLS 1.2 이상을 요구한다
		ServerName: cfg.TLSServerName,
	}
	if conf.ServerName == "" {
		conf.ServerName = cfg.Host
	}
	if cfg.TLSCAFile == "" {
		return conf, nil // 시스템 신뢰 저장소
	}
	pem, err := os.ReadFile(cfg.TLSCAFile)
	if err != nil {
		return nil, fmt.Errorf("TLS CA 파일 %s 읽기: %w", cfg.TLSCAFile, err)
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(pem) {
		return nil, fmt.Errorf("TLS CA 파일 %s: PEM 인증서를 찾지 못했다", cfg.TLSCAFile)
	}
	conf.RootCAs = pool
	return conf, nil
}

func (s *streamSink) dial(ctx context.Context) error {
	d := &net.Dialer{Timeout: s.cfg.Timeout}
	if ip := net.ParseIP(s.cfg.LocalAddr); ip != nil {
		d.LocalAddr = &net.TCPAddr{IP: ip}
	}
	addr := s.cfg.address()
	if s.cfg.Kind == KindTLS {
		conn, err := (&tls.Dialer{NetDialer: d, Config: s.tlsConf}).DialContext(ctx, "tcp", addr)
		if err != nil {
			return fmt.Errorf("TLS %s 연결: %w", addr, err)
		}
		s.conn = conn
		s.cfg.Stream.open.Add(1)
		return nil
	}
	conn, err := d.DialContext(ctx, "tcp", addr)
	if err != nil {
		return fmt.Errorf("TCP %s 연결: %w", addr, err)
	}
	s.conn = conn
	s.cfg.Stream.open.Add(1)
	return nil
}

// SendBatch는 배치를 보낸다. 연결이 끊겨 있거나 보내는 중에 끊기면 다시 연결해 남은
// 프레임만 보낸다(규칙은 streamSink 주석).
//
// 돌려주는 이벤트 수는 **모든 바이트가 커널에 넘어간 프레임 수**, 바이트 수는 그
// 프레임들의 바이트 합이다(다시 보낸 조각은 두 번 세지 않는다). 오류면 남은 프레임은
// 보내지 않은 것이다. ctx가 끝나면 보내던 배치를 Config.Timeout까지 마저 보내 보고, 못
// 끝내면 ctx 오류를 감싸 돌려준다(정지는 전송 실패가 아니다).
func (s *streamSink) SendBatch(ctx context.Context, frames [][]byte) (int, int64, error) {
	s.scratch = s.scratch[:0]
	s.ends = s.ends[:0]
	for _, f := range frames {
		s.scratch = appendFramed(s.scratch, f, s.cfg.Framing)
		s.ends = append(s.ends, len(s.scratch))
	}
	if len(s.scratch) == 0 {
		return 0, 0, nil
	}

	batchDeadline := time.Now().Add(s.cfg.BatchTimeout)
	off := 0      // scratch에서 커널이 받아 간 위치. 연결을 바꿀 때는 프레임 경계로 되감는다
	attempts := 0 // 이 배치에서 한 연결 시도 수
	for {
		if s.conn == nil {
			if err := s.connect(ctx, &attempts, batchDeadline); err != nil {
				return s.giveUp(ctx, off, err)
			}
		}
		err := s.writeFrom(ctx, &off, batchDeadline)
		if err == nil {
			s.failing = false
			return len(frames), int64(off), nil
		}
		// 이 연결은 더 쓰지 않는다. TLS는 쓰기 시간 초과 뒤 상태가 깨지고, TCP도 대상이
		// 응답하지 않는 연결에 이어 쓰면 같은 자리에서 다시 멈춘다.
		off = s.rewind(off)
		s.dropConn()
		if ctx.Err() != nil || errors.Is(err, errBatchTimeout) || s.failing {
			return s.giveUp(ctx, off, err)
		}
		// 다음 바퀴에서 다시 연결해 off(프레임 경계)부터 이어 보낸다.
	}
}

// writeFrom은 scratch[*off:]를 지금 연결로 보낸다. 다 보내면 nil이다.
//
// 기다림의 규칙:
//   - 쓰기 제한 시각은 "마지막 진척 + StallTimeout"과 배치 상한 중 이른 쪽이다.
//     조각 하나가 다 나가면 마지막 진척을 지금으로 당긴다.
//   - 제한 시각에 걸리면 이 연결은 버린다(아래 주석). 호출자가 되감고 다시 연결한다.
//   - ctx가 끝나면 제한 시각을 "그때 + Timeout"으로 당긴다. 정지할 때 배치 하나를 마저
//     보낼 시간은 주되 오래 붙잡지는 않는다(고치기 전 쓰기 제한과 같은 5초).
func (s *streamSink) writeFrom(ctx context.Context, off *int, batchDeadline time.Time) error {
	conn := s.conn
	grace := s.cfg.Timeout
	// 막혀 있는 Write를 정지 신호로 깨운다. 아래 루프가 이 값을 덮어쓰더라도 루프는
	// SetWriteDeadline 뒤에 ctx를 다시 보므로 늦은 제한 시각이 남지 않는다.
	stop := context.AfterFunc(ctx, func() {
		_ = conn.SetWriteDeadline(time.Now().Add(grace)) //nolint:errcheck // 닫힌 연결이면 Write가 곧 오류를 낸다
	})
	defer stop()

	var stopBy time.Time // ctx가 끝난 뒤 마저 보낼 수 있는 마지막 시각
	lastProgress := time.Now()
	for *off < len(s.scratch) {
		now := time.Now()
		if ctx.Err() != nil && stopBy.IsZero() {
			stopBy = now.Add(grace)
		}
		switch {
		case !stopBy.IsZero() && !now.Before(stopBy):
			return ctx.Err()
		case !now.Before(batchDeadline):
			return errBatchTimeout
		case now.Sub(lastProgress) >= s.cfg.StallTimeout:
			return errStalled
		}
		deadline := minTime(lastProgress.Add(s.cfg.StallTimeout), batchDeadline)
		if !stopBy.IsZero() {
			deadline = minTime(deadline, stopBy)
		}
		if err := conn.SetWriteDeadline(deadline); err != nil {
			return fmt.Errorf("쓰기 제한 시간 설정: %w", err)
		}
		if ctx.Err() != nil && stopBy.IsZero() {
			// 위 SetWriteDeadline이 AfterFunc가 당긴 값을 덮었을 수 있다. 다시 당긴다.
			stopBy = time.Now().Add(grace)
			if err := conn.SetWriteDeadline(minTime(deadline, stopBy)); err != nil {
				return fmt.Errorf("쓰기 제한 시간 설정: %w", err)
			}
		}

		end := min(*off+writeChunk, len(s.scratch))
		began := time.Now()
		n, err := conn.Write(s.scratch[*off:end])
		*off += n
		if time.Since(began) > s.cfg.Timeout {
			s.stats.slowWrites.Add(1)
		}
		if n > 0 {
			lastProgress = time.Now()
		}
		if err == nil {
			continue
		}
		if !errors.Is(err, os.ErrDeadlineExceeded) {
			return fmt.Errorf("%s 쓰기: %w", s.cfg.Kind, err)
		}
		// 시간 초과에 걸린 연결에는 더 쓰지 않는다. TLS는 이 뒤 상태가 깨지고(crypto/tls),
		// Windows는 취소된 송신이 실제로 일부 나갔는데도 n을 적게 알려 줄 수 있어서
		// 같은 연결에 이어 쓰면 프레임 경계가 어긋난다(로컬 시험에서 확인). 수신이 느린
		// 것만으로는 여기 오지 않는다 — 조각이 나아가는 한 제한 시각이 계속 밀린다.
		switch {
		case ctx.Err() != nil:
			return ctx.Err()
		case !time.Now().Before(batchDeadline):
			return errBatchTimeout
		default:
			return errStalled
		}
	}
	return nil
}

// rewind는 off를 그 위치가 속한 프레임의 시작으로 되돌린다. off가 프레임 중간이면
// 앞부분만 나간 프레임이 있다는 뜻이고, TruncatedFrames로 센다.
func (s *streamSink) rewind(off int) int {
	done := s.framesDone(off)
	start := 0
	if done > 0 {
		start = s.ends[done-1]
	}
	if off > start {
		s.stats.truncatedFrames.Add(1)
	}
	return start
}

// framesDone은 바이트가 off까지 나갔을 때 끝까지 나간 프레임 수다.
// ends는 증가하므로 이분 탐색한다.
func (s *streamSink) framesDone(off int) int {
	lo, hi := 0, len(s.ends)
	for lo < hi {
		mid := (lo + hi) / 2
		if s.ends[mid] <= off {
			lo = mid + 1
		} else {
			hi = mid
		}
	}
	return lo
}

// connect는 다시 연결한다. 실패하면 간격을 늘려 가며 시도한다.
//
// attempts는 배치 안에서 누적하고 MaxReconnects를 넘지 않는다. 배치를 시작할 때
// 연결이 없는 경우(직전 배치가 연결을 버렸다)도 재연결로 센다.
func (s *streamSink) connect(ctx context.Context, attempts *int, batchDeadline time.Time) error {
	backoff := reconnectBackoffMin
	limit := max(s.cfg.MaxReconnects, 0)
	if s.failing {
		limit = min(limit, 1) // 대상이 사라진 상태다. 배치마다 한 번만 확인한다
	}
	var lastErr error
	for {
		if *attempts >= limit {
			if lastErr == nil {
				lastErr = errors.New("연결이 끊겼다")
			}
			return fmt.Errorf("재연결 %d번 실패: %w", *attempts, lastErr)
		}
		if *attempts > 0 {
			// 첫 시도는 바로 하고 이후로는 기다린다.
			wait := min(backoff, time.Until(batchDeadline))
			if wait <= 0 {
				return errBatchTimeout
			}
			timer := time.NewTimer(wait)
			select {
			case <-ctx.Done():
				timer.Stop()
				return ctx.Err()
			case <-timer.C:
			}
			backoff = min(backoff*2, reconnectBackoffMax)
		}
		if ctx.Err() != nil {
			return ctx.Err()
		}
		*attempts++
		s.stats.retries.Add(1)
		lastErr = s.dial(ctx)
		if lastErr == nil {
			s.stats.reconnects.Add(1)
			return nil
		}
	}
}

// giveUp은 배치를 여기서 끝낸다. off는 프레임 경계다. 끝까지 나간 프레임 수를 돌려주고,
// 나머지는 정지가 아니면 FailedEvents로 센다.
func (s *streamSink) giveUp(ctx context.Context, off int, cause error) (int, int64, error) {
	sent := s.framesDone(off)
	if ctx.Err() == nil {
		s.stats.failedEvents.Add(int64(len(s.ends) - sent))
		s.failing = true
	} else if !errors.Is(cause, context.Canceled) && !errors.Is(cause, context.DeadlineExceeded) {
		// 정지 중에 난 다른 오류(연결 끊김 등)도 정지로 다룬다. 호출자가 전송 실패로
		// 세지 않게 ctx 오류로 감싼다.
		cause = fmt.Errorf("%w (정지 중: %v)", ctx.Err(), cause)
	}
	return sent, int64(off), fmt.Errorf("%s %s: %d/%d건 보내고 멈췄다: %w",
		s.cfg.Kind, s.cfg.address(), sent, len(s.ends), cause)
}

// dropConn은 지금 연결을 버린다. 다음 SendBatch(또는 같은 배치의 다음 바퀴)가 다시 연결한다.
func (s *streamSink) dropConn() {
	if s.conn == nil {
		return
	}
	// 이미 쓰기가 실패했거나 멈춘 연결이다. 닫기 오류는 그 원인을 덮을 뿐이다.
	_ = s.conn.Close() //nolint:errcheck // 위 주석 참고
	s.conn = nil
	s.cfg.Stream.open.Add(-1)
}

func minTime(a, b time.Time) time.Time {
	if a.Before(b) {
		return a
	}
	return b
}

// appendFramed는 프레임 하나를 프레이밍 규칙에 맞게 붙인다.
func appendFramed(dst, msg []byte, framing Framing) []byte {
	if framing == FramingNewline {
		dst = append(dst, msg...)
		return append(dst, '\n')
	}
	dst = strconv.AppendInt(dst, int64(len(msg)), 10)
	dst = append(dst, ' ')
	return append(dst, msg...)
}

func (s *streamSink) Close() error {
	if s.conn == nil {
		return nil
	}
	err := s.conn.Close()
	s.conn = nil
	s.cfg.Stream.open.Add(-1)
	if err != nil && !errors.Is(err, net.ErrClosed) {
		return fmt.Errorf("%s 닫기: %w", s.cfg.Kind, err)
	}
	return nil
}
