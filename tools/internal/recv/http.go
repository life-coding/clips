// HTTP 수신. OCSF JSON/NDJSON 수집 API 흉내다 (docs/architecture.md §4.1).
//
// 본문 형식 계약이 아직 spec/openapi에 없으므로 줄 단위로 세기만 한다.
// loggen의 --http-body 두 형식 모두 한 줄에 이벤트 하나이므로 줄 수가 건수다.
// TODO(B1): spec/openapi에 수집 API가 생기면 본문을 그 스키마로 검증한다.
package recv

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"net"
	"net/http"
	"time"
)

// maxHTTPBodyBytes는 요청 본문 상한이다. loggen의 배치 하나가 수 MB를 넘지
// 않으므로 32MB면 넉넉하고, 상한 없이 읽는 것을 막는다.
const maxHTTPBodyBytes = 32 << 20

func (s *Server) startHTTP(ctx context.Context) error {
	ln, err := net.Listen("tcp", s.cfg.Bind)
	if err != nil {
		return fmt.Errorf("HTTP %s 바인드: %w", s.cfg.Bind, err)
	}

	mux := http.NewServeMux()
	path := s.cfg.HTTPPath
	if path == "" {
		path = "/"
	}
	mux.HandleFunc(path, s.handleIngest)
	srv := &http.Server{
		Handler:           mux,
		ReadHeaderTimeout: 5 * time.Second, // Slowloris 방지
	}

	s.mu.Lock()
	s.listener, s.addr = ln, ln.Addr().String()
	s.mu.Unlock()

	// ctx가 끝나면 열린 연결까지 닫는다. Close는 리스너를 닫아 Serve를
	// 돌려보낸다. 둘 중 무엇이 먼저 와도 goroutine이 끝난다.
	//nolint:errcheck // 취소 경로의 Close. 아래 Serve가 ErrServerClosed로 끝나는 것으로 확인한다
	stopOnCancel := context.AfterFunc(ctx, func() { _ = srv.Close() })

	s.wg.Add(1)
	go func() {
		defer s.wg.Done()
		defer stopOnCancel()
		if err := srv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
			// 리스너가 닫혀서 끝난 경우다. 여기서 더 할 일이 없다.
			_ = err
		}
	}()
	return nil
}

// handleIngest는 NDJSON 본문의 줄 수를 센다.
//
// 본문은 신뢰할 수 없다. 전체 크기와 한 줄 크기 모두 상한을 둔다.
func (s *Server) handleIngest(w http.ResponseWriter, req *http.Request) {
	if req.Method != http.MethodPost {
		w.Header().Set("Allow", http.MethodPost)
		http.Error(w, "POST만 받는다", http.StatusMethodNotAllowed)
		return
	}
	s.applyDelay(req.Context())
	if s.shouldFail() {
		// 실패 흉내: 보내는 쪽의 재시도·실패 집계 경로를 시험한다.
		http.Error(w, "실패 흉내 (--fail-rate)", http.StatusServiceUnavailable)
		return
	}

	body := http.MaxBytesReader(w, req.Body, maxHTTPBodyBytes)
	r := bufio.NewReaderSize(body, streamReadBufferBytes)
	now := time.Now()
	for {
		line, err := r.ReadSlice('\n')
		if len(line) > 0 {
			trimmed := trimCR(trimTrailingLF(line))
			if len(trimmed) > 0 {
				s.counter.Observe(trimmed, now)
			}
		}
		if errors.Is(err, bufio.ErrBufferFull) {
			s.counter.AddRejected()
			// 남은 줄을 버린다. 경계를 찾을 때까지 읽는다.
			if derr := discardToNewline(r); derr != nil {
				break
			}
			continue
		}
		if err != nil {
			break
		}
	}
	w.WriteHeader(http.StatusNoContent)
}

func trimTrailingLF(b []byte) []byte {
	if len(b) > 0 && b[len(b)-1] == '\n' {
		return b[:len(b)-1]
	}
	return b
}

// discardToNewline은 다음 LF까지 버린다. 상한을 넘은 줄을 건너뛰기 위한 것이다.
func discardToNewline(r *bufio.Reader) error {
	for {
		_, err := r.ReadSlice('\n')
		if errors.Is(err, bufio.ErrBufferFull) {
			continue
		}
		return err
	}
}
