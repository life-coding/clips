package send

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"runtime"
	"strconv"
	"sync"
	"testing"
	"time"
)

// 루프백 TCP로 수신 쪽 행동(느린 읽기, 읽기 멈춤, 강제 끊기)을 흉내 내 streamSink의
// 재전송 규칙을 본다. 외부 네트워크는 쓰지 않는다.

// readPolicy는 연결 하나에서 수신 쪽이 어떻게 읽는지다.
type readPolicy struct {
	initialPause time.Duration // 처음 읽기 전에 쉬는 시간(수신이 밀린 상태)
	readSize     int           // 한 번에 읽는 최대 바이트
	pause        time.Duration // 읽기 사이에 쉬는 시간
	holdAfter    int           // 이만큼 읽은 뒤 hold만큼 읽지 않는다(0이면 안 함)
	hold         time.Duration
	abortAfter   int // 이만큼 읽은 뒤 RST로 끊는다(0이면 안 함)
}

// frameServer는 RFC 6587 프레임을 읽어 모으는 루프백 수신기다. ingest-go와 같게 연결이
// 프레임 중간에서 끝나면 그 조각은 넣지 않고 truncated로 센다.
type frameServer struct {
	t       *testing.T
	ln      net.Listener
	framing Framing
	policy  func(conn int) readPolicy

	mu        sync.Mutex
	got       []string
	truncated int
	conns     int
	wg        sync.WaitGroup
}

func newFrameServer(t *testing.T, framing Framing, policy func(conn int) readPolicy) *frameServer {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	s := &frameServer{t: t, ln: ln, framing: framing, policy: policy}
	s.wg.Add(1)
	go s.accept()
	t.Cleanup(func() {
		_ = ln.Close() //nolint:errcheck // 테스트 정리
		s.wg.Wait()
	})
	return s
}

func (s *frameServer) port() int { return s.ln.Addr().(*net.TCPAddr).Port }

func (s *frameServer) accept() {
	defer s.wg.Done()
	for {
		c, err := s.ln.Accept()
		if err != nil {
			return
		}
		s.mu.Lock()
		idx := s.conns
		s.conns++
		s.mu.Unlock()
		s.wg.Add(1)
		go func() {
			defer s.wg.Done()
			s.serve(c.(*net.TCPConn), s.policy(idx))
		}()
	}
}

func (s *frameServer) serve(c *net.TCPConn, p readPolicy) {
	defer func() { _ = c.Close() }() //nolint:errcheck // 테스트 정리
	if p.readSize <= 0 {
		p.readSize = 64 << 10
	}
	// 버퍼를 작게 고정해 루프백 소켓 버퍼 크기(OS·커널 설정마다 다르다)와 상관없이 수신이
	// 읽지 않으면 보내는 쪽이 곧 막히게 한다.
	_ = c.SetReadBuffer(testSocketBuffer) //nolint:errcheck // 실패하면 기본 버퍼로 돈다(배치가 훨씬 크다)
	time.Sleep(p.initialPause)
	var pending []byte
	buf := make([]byte, p.readSize)
	total := 0
	held := false
	for {
		want := len(buf)
		if p.holdAfter > 0 && !held {
			want = min(want, p.holdAfter-total)
		}
		if p.abortAfter > 0 {
			want = min(want, p.abortAfter-total)
		}
		_ = c.SetReadDeadline(time.Now().Add(20 * time.Second)) //nolint:errcheck // 테스트가 멈추지 않게
		n, err := c.Read(buf[:want])
		total += n
		pending = append(pending, buf[:n]...)
		pending = s.frames(pending)
		if err != nil {
			if len(pending) > 0 {
				s.mu.Lock()
				s.truncated++
				s.mu.Unlock()
			}
			if !errors.Is(err, io.EOF) {
				s.t.Logf("수신 연결 끝: %v", err)
			}
			return
		}
		if p.abortAfter > 0 && total >= p.abortAfter {
			// 읽지 않은 데이터를 남긴 채 RST로 끊는다(대상이 죽은 경우).
			_ = c.SetLinger(0) //nolint:errcheck // 테스트
			if len(pending) > 0 {
				s.mu.Lock()
				s.truncated++
				s.mu.Unlock()
			}
			return
		}
		if p.holdAfter > 0 && !held && total >= p.holdAfter {
			held = true
			time.Sleep(p.hold)
		}
		time.Sleep(p.pause)
	}
}

// frames는 완성된 프레임을 꺼내 모으고 남은 조각을 돌려준다.
func (s *frameServer) frames(b []byte) []byte {
	for {
		var msg []byte
		if s.framing == FramingNewline {
			i := bytes.IndexByte(b, '\n')
			if i < 0 {
				return b
			}
			msg, b = b[:i], b[i+1:]
		} else {
			sp := bytes.IndexByte(b, ' ')
			if sp < 0 {
				return b
			}
			n, err := strconv.Atoi(string(b[:sp]))
			if err != nil {
				s.t.Errorf("프레임 길이를 읽지 못했다(경계가 어긋났다): %q", b[:min(len(b), 20)])
				return nil
			}
			if len(b) < sp+1+n {
				return b
			}
			msg, b = b[sp+1:sp+1+n], b[sp+1+n:]
		}
		s.mu.Lock()
		s.got = append(s.got, string(msg))
		s.mu.Unlock()
	}
}

func (s *frameServer) result() ([]string, int) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]string(nil), s.got...), s.truncated
}

// testFrames는 순번이 든 고정 길이 프레임 n개를 만든다. 수신 쪽은 모양으로 잘린
// 프레임을, 순번으로 중복·빠짐을 가린다.
func testFrames(first, n, size int) [][]byte {
	out := make([][]byte, n)
	for i := range out {
		f := fmt.Appendf(nil, "seq=%09d|", first+i)
		for len(f) < size {
			f = append(f, 'x')
		}
		out[i] = f
	}
	return out
}

// checkFrames는 받은 프레임이 모두 온전한 모양이고 중복이 없는지 본다. 받은 순번 집합을 돌려준다.
func checkFrames(t *testing.T, got []string, size int) map[int]bool {
	t.Helper()
	seen, dups := checkFramesDup(t, got, size)
	if dups > 0 {
		t.Fatalf("중복 %d건이 들어갔다", dups)
	}
	return seen
}

// checkFramesDup는 checkFrames와 같되 중복을 실패로 하지 않고 센다.
func checkFramesDup(t *testing.T, got []string, size int) (map[int]bool, int) {
	t.Helper()
	seen := make(map[int]bool, len(got))
	dups := 0
	for _, g := range got {
		var seq int
		if len(g) != size || g[:4] != "seq=" || g[13] != '|' {
			t.Fatalf("잘리거나 깨진 프레임이 들어갔다: %q", g[:min(len(g), 30)])
		}
		seq, err := strconv.Atoi(g[4:13])
		if err != nil {
			t.Fatalf("순번을 읽지 못했다: %q", g[:20])
		}
		if seen[seq] {
			dups++
		}
		seen[seq] = true
	}
	return seen, dups
}

func openTestStream(t *testing.T, port int, framing Framing, cfg Config) (Sink, *StreamCounters) {
	t.Helper()
	cfg.Kind, cfg.Host, cfg.Port, cfg.Framing = KindTCP, "127.0.0.1", port, framing
	if cfg.Stream == nil {
		cfg.Stream = &StreamCounters{}
	}
	sink, err := Open(context.Background(), cfg)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = sink.Close() }) //nolint:errcheck // 테스트 정리
	if tc, ok := sink.(*streamSink).conn.(*net.TCPConn); ok {
		// 수신 쪽과 같은 이유로 송신 버퍼도 작게 고정한다(Linux에서는 자동 조정도 꺼진다).
		_ = tc.SetWriteBuffer(testSocketBuffer) //nolint:errcheck // 실패하면 기본 버퍼로 돈다
	}
	return sink, cfg.Stream
}

// waitFrames는 수신기가 want건을 받을 때까지(또는 제한 시간까지) 기다린다.
func waitFrames(s *frameServer, want int) {
	deadline := time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) {
		if got, _ := s.result(); len(got) >= want {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
}

const (
	// testSocketBuffer는 시험 연결의 송·수신 소켓 버퍼 크기다. 배치(16 MB)보다 훨씬 작다.
	testSocketBuffer = 32 << 10
	frameSize        = 2000
	// bigBatch는 루프백 송·수신 버퍼를 넘치게 해 쓰기가 실제로 막히도록 잡은 배치 크기다
	// (2,000 B × 8,000 = 16 MB).
	bigBatch = 8000
)

// TestStreamSlowReceiver는 수신이 느려 쓰기가 Timeout을 넘겨도 배치를 버리지 않고 목표
// 건수가 정확히(빠짐·중복 없이) 도착하는지 본다. 고치기 전에는 Timeout(여기서는 50ms)에
// 걸린 배치의 뒷부분을 버렸다.
func TestStreamSlowReceiver(t *testing.T) {
	for _, framing := range Framings {
		t.Run(string(framing), func(t *testing.T) {
			srv := newFrameServer(t, framing, func(int) readPolicy {
				// 첫 바이트를 받은 **뒤에** 400ms 멈춘다. 연결 직후부터 재면 보내는 쪽의 준비
				// 시간(-race에서 길다)이 멈춤을 다 먹어 쓰기가 막히지 않을 수 있다.
				return readPolicy{holdAfter: 1, hold: 400 * time.Millisecond, readSize: 256 << 10, pause: 5 * time.Millisecond}
			})
			batches := [][][]byte{testFrames(0, bigBatch, frameSize), testFrames(bigBatch, bigBatch, frameSize)}
			sink, stats := openTestStream(t, srv.port(), framing, Config{
				Timeout: 50 * time.Millisecond, StallTimeout: 3 * time.Second,
			})
			total := 0
			for b, frames := range batches {
				n, _, err := sink.SendBatch(context.Background(), frames)
				if err != nil {
					t.Fatalf("배치 %d: %v", b, err)
				}
				if n != len(frames) {
					t.Fatalf("배치 %d: %d건 보냈다고 한다. %d건을 기대했다", b, n, len(frames))
				}
				total += n
			}
			if err := sink.Close(); err != nil {
				t.Fatal(err)
			}
			waitFrames(srv, total)
			got, truncated := srv.result()
			seen := checkFrames(t, got, frameSize)
			if len(seen) != total || truncated != 0 {
				t.Fatalf("받은 건수 %d, 잘린 프레임 %d. %d건, 0을 기대했다", len(seen), truncated, total)
			}
			st := stats.Snapshot()
			if st.SlowWrites == 0 {
				t.Errorf("느린 쓰기가 0이다. 수신이 %v 동안 읽지 않았으므로 1 이상을 기대했다", 400*time.Millisecond)
			}
			if st.Reconnects != 0 || st.FailedEvents != 0 || st.TruncatedFrames != 0 {
				t.Errorf("느린 수신만으로 재연결·실패·잘림이 생겼다: %+v", st)
			}
		})
	}
}

// TestStreamStallReconnect는 수신이 StallTimeout보다 오래 읽지 않을 때 다시 연결해
// 남은 프레임만 보내는지 본다. 첫 연결은 프레임 중간에서 멈췄다가 나중에 끝까지 읽으므로,
// 커널이 받아 간 바이트는 모두 닿는다 — 그래서 결과가 정확해야 한다: 모든 순번이 한 번씩,
// 첫 연결에 남은 잘린 조각은 보내는 쪽이 센 수와 같다.
func TestStreamStallReconnect(t *testing.T) {
	for _, framing := range Framings {
		t.Run(string(framing), func(t *testing.T) {
			srv := newFrameServer(t, framing, func(conn int) readPolicy {
				if conn == 0 {
					// 1.5프레임 읽고 멈춘다. 보내는 쪽이 포기하고 닫은 뒤 나머지를 읽는다.
					return readPolicy{holdAfter: frameSize * 3 / 2, hold: 1500 * time.Millisecond}
				}
				return readPolicy{}
			})
			sink, stats := openTestStream(t, srv.port(), framing, Config{
				Timeout: 100 * time.Millisecond, StallTimeout: 300 * time.Millisecond,
			})
			frames := testFrames(0, bigBatch, frameSize)
			n, _, err := sink.SendBatch(context.Background(), frames)
			if err != nil || n != len(frames) {
				t.Fatalf("SendBatch = %d, %v. %d, nil을 기대했다", n, err, len(frames))
			}
			if err := sink.Close(); err != nil {
				t.Fatal(err)
			}
			waitFrames(srv, len(frames))
			time.Sleep(100 * time.Millisecond) // 첫 연결의 EOF 처리(잘린 조각 셈)를 기다린다
			got, truncated := srv.result()
			seen, dups := checkFramesDup(t, got, frameSize)
			if len(seen) != len(frames) {
				t.Fatalf("받은 건수 %d. %d건을 기대했다", len(seen), len(frames))
			}
			st := stats.Snapshot()
			if runtime.GOOS == "windows" {
				// Windows는 제한 시간으로 취소된 송신이 실제로 나간 바이트를 적게 알려 줄 수
				// 있다(stream.go writeFrom 주석). 그 조각(writeChunk) 안의 프레임만 다시 갈 수
				// 있으므로 중복은 조각 하나 분량을 넘지 않아야 한다. 측정 환경(Linux)은 정확하다.
				if limit := writeChunk/frameSize + 1; dups > limit {
					t.Fatalf("중복 %d건. Windows에서도 조각 하나 분량(%d건) 이하여야 한다", dups, limit)
				}
				t.Logf("Windows: 취소된 송신 때문에 다시 간 프레임 %d건", dups)
				return
			}
			if dups > 0 {
				t.Fatalf("중복 %d건이 들어갔다", dups)
			}
			if st.Reconnects != 1 || st.FailedEvents != 0 {
				t.Errorf("재연결 %d, 실패 %d. 1, 0을 기대했다 (%+v)", st.Reconnects, st.FailedEvents, st)
			}
			if int64(truncated) != st.TruncatedFrames {
				t.Errorf("수신 쪽 잘린 조각 %d, 보내는 쪽 셈 %d. 같아야 한다", truncated, st.TruncatedFrames)
			}
		})
	}
}

// TestStreamAbortReconnect는 대상이 RST로 끊을 때 다시 연결해 이어 보내는지 본다. 이때
// 버퍼에 있던 프레임은 잃을 수 있지만(TCP에 응답이 없다) 중복·잘린 프레임은 들어가면 안 되고,
// 이후 배치는 모두 닿아야 한다.
func TestStreamAbortReconnect(t *testing.T) {
	for _, framing := range Framings {
		t.Run(string(framing), func(t *testing.T) {
			srv := newFrameServer(t, framing, func(conn int) readPolicy {
				if conn == 0 {
					return readPolicy{readSize: 4096, pause: time.Millisecond, abortAfter: 100*frameSize + frameSize/2}
				}
				return readPolicy{}
			})
			sink, stats := openTestStream(t, srv.port(), framing, Config{
				Timeout: 100 * time.Millisecond, StallTimeout: 2 * time.Second,
			})
			sent := 0
			for b := 0; b < 3; b++ {
				frames := testFrames(b*bigBatch, bigBatch, frameSize)
				n, _, err := sink.SendBatch(context.Background(), frames)
				if err != nil || n != len(frames) {
					t.Fatalf("배치 %d: SendBatch = %d, %v", b, n, err)
				}
				sent += n
			}
			if err := sink.Close(); err != nil {
				t.Fatal(err)
			}
			st := stats.Snapshot()
			if st.Reconnects < 1 || st.FailedEvents != 0 {
				t.Fatalf("재연결 %d, 실패 %d. 1 이상, 0을 기대했다", st.Reconnects, st.FailedEvents)
			}
			time.Sleep(300 * time.Millisecond)
			got, _ := srv.result()
			seen := checkFrames(t, got, frameSize)
			if !seen[3*bigBatch-1] || len(seen) > sent {
				t.Fatalf("받은 건수 %d(보낸 %d), 마지막 순번 도착 %v", len(seen), sent, seen[3*bigBatch-1])
			}
			t.Logf("RST로 잃은 건수(버퍼에 있던 것): %d, 통계 %+v", sent-len(seen), st)
		})
	}
}

// TestStreamGivesUpWithinLimits는 대상이 연결은 받지만 전혀 읽지 않을 때 재연결 횟수
// 상한에서 멈추고, 못 보낸 건수를 FailedEvents로 세는지 본다(무한 대기 금지).
func TestStreamGivesUpWithinLimits(t *testing.T) {
	srv := newFrameServer(t, FramingOctetCounting, func(int) readPolicy {
		return readPolicy{initialPause: 5 * time.Second}
	})
	sink, stats := openTestStream(t, srv.port(), FramingOctetCounting, Config{
		Timeout: 50 * time.Millisecond, StallTimeout: 200 * time.Millisecond, MaxReconnects: 2,
	})
	frames := testFrames(0, bigBatch, frameSize)
	began := time.Now()
	n, _, err := sink.SendBatch(context.Background(), frames)
	if err == nil || errors.Is(err, context.Canceled) {
		t.Fatalf("오류 %v. 상한 초과 오류를 기대했다", err)
	}
	if took := time.Since(began); took > 4*time.Second {
		t.Errorf("포기까지 %v 걸렸다. 상한(진척 없음 200ms × 3연결 + 재연결 대기)을 넘는다", took)
	}
	st := stats.Snapshot()
	if st.Retries != 2 || st.Reconnects != 2 {
		t.Errorf("재시도 %d, 재연결 %d. 2, 2를 기대했다", st.Retries, st.Reconnects)
	}
	if st.FailedEvents != int64(len(frames)-n) || st.FailedEvents == 0 {
		t.Errorf("실패 건수 %d, 보낸 건수 %d. 합이 %d여야 한다", st.FailedEvents, n, len(frames))
	}
}

// TestStreamGivesUpWhenRefused는 대상이 사라져 연결이 거절될 때 재시도 상한에서 멈추는지 본다.
func TestStreamGivesUpWhenRefused(t *testing.T) {
	srv := newFrameServer(t, FramingOctetCounting, func(int) readPolicy { return readPolicy{} })
	sink, stats := openTestStream(t, srv.port(), FramingOctetCounting, Config{
		Timeout: 200 * time.Millisecond, MaxReconnects: 3,
	})
	sink.(*streamSink).dropConn()
	_ = srv.ln.Close() //nolint:errcheck // 대상이 사라진 상태를 만든다
	frames := testFrames(0, 10, 100)
	n, _, err := sink.SendBatch(context.Background(), frames)
	if err == nil || n != 0 {
		t.Fatalf("SendBatch = %d, %v. 0, 오류를 기대했다", n, err)
	}
	st := stats.Snapshot()
	if st.Retries != 3 || st.Reconnects != 0 || st.FailedEvents != 10 {
		t.Errorf("%+v. 재시도 3, 재연결 0, 실패 10을 기대했다", st)
	}
	// 한 번 포기한 뒤에는 배치마다 한 번만 시도한다(대상이 아주 죽었을 때 끝없이 늘어지지 않게).
	if _, _, err = sink.SendBatch(context.Background(), frames); err == nil {
		t.Fatal("대상이 없는데 성공했다")
	}
	if st := stats.Snapshot(); st.Retries != 4 || st.FailedEvents != 20 {
		t.Errorf("%+v. 두 번째 배치는 재시도 1번(누적 4), 실패 누적 20을 기대했다", st)
	}
	// 대상이 돌아오면 다시 보낸다.
	ln, lerr := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", srv.port()))
	if lerr != nil {
		t.Skipf("같은 포트를 다시 열지 못했다: %v", lerr)
	}
	back := &frameServer{t: t, ln: ln, framing: FramingOctetCounting, policy: func(int) readPolicy { return readPolicy{} }}
	back.wg.Add(1)
	go back.accept()
	t.Cleanup(func() { _ = ln.Close(); back.wg.Wait() }) //nolint:errcheck // 테스트 정리
	if n, _, err = sink.SendBatch(context.Background(), frames); err != nil || n != len(frames) {
		t.Fatalf("대상이 돌아온 뒤 SendBatch = %d, %v", n, err)
	}
	_ = sink.Close() //nolint:errcheck // 아래에서 받은 건수를 본다
	waitFrames(back, len(frames))
	if got, _ := back.result(); len(got) != len(frames) {
		t.Errorf("돌아온 대상이 %d건 받았다. %d건을 기대했다", len(got), len(frames))
	}
}

// TestStreamStopDuringBackpressure는 수신이 막힌 채로 정지(ctx 취소)하면 유예 시간 안에
// 돌아오고, 정지는 실패로 세지 않는지 본다.
func TestStreamStopDuringBackpressure(t *testing.T) {
	srv := newFrameServer(t, FramingOctetCounting, func(int) readPolicy {
		return readPolicy{initialPause: 3 * time.Second}
	})
	sink, stats := openTestStream(t, srv.port(), FramingOctetCounting, Config{
		Timeout: 200 * time.Millisecond, StallTimeout: 30 * time.Second,
	})
	ctx, cancel := context.WithCancel(context.Background())
	time.AfterFunc(200*time.Millisecond, cancel)
	began := time.Now()
	_, _, err := sink.SendBatch(ctx, testFrames(0, bigBatch, frameSize))
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("오류 %v. context.Canceled를 감싼 오류를 기대했다", err)
	}
	if took := time.Since(began); took > 2*time.Second {
		t.Errorf("정지까지 %v 걸렸다. 유예 200ms 근처를 기대했다", took)
	}
	if st := stats.Snapshot(); st.FailedEvents != 0 {
		t.Errorf("정지를 실패 %d건으로 셌다", st.FailedEvents)
	}
}

func TestFramesDone(t *testing.T) {
	s := &streamSink{ends: []int{10, 20, 30}, stats: &StreamCounters{}}
	for _, c := range []struct{ off, done, rewound int }{
		{0, 0, 0}, {5, 0, 0}, {10, 1, 10}, {25, 2, 20}, {30, 3, 30},
	} {
		if got := s.framesDone(c.off); got != c.done {
			t.Errorf("framesDone(%d) = %d. %d를 기대했다", c.off, got, c.done)
		}
		if got := s.rewind(c.off); got != c.rewound {
			t.Errorf("rewind(%d) = %d. %d를 기대했다", c.off, got, c.rewound)
		}
	}
	// 프레임 중간 두 곳(5, 25)만 잘린 프레임으로 센다.
	if got := s.stats.Snapshot().TruncatedFrames; got != 2 {
		t.Errorf("잘린 프레임 %d. 2를 기대했다", got)
	}
}
