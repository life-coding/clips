// 파일 출력. 과거 구간 데이터셋을 만들거나 생성 결과를 눈으로 확인할 때 쓴다.
package send

import (
	"bufio"
	"context"
	"fmt"
	"os"
)

// fileWriteBufferBytes는 파일 출력 버퍼 크기다. 1MB면 30일치 생성에서
// write syscall이 이벤트 수의 1/1000 아래로 떨어진다.
const fileWriteBufferBytes = 1 << 20

type fileSink struct {
	file   *os.File // 표준출력이면 닫지 않는다
	closes bool
	w      *bufio.Writer
}

// openFile은 출력 파일을 만든다. 경로가 "-"면 표준출력을 쓴다.
//
// 경로는 사용자가 CLI로 준 값만 쓴다. 생성한 로그 내용으로 경로를 만들지
// 않는다 (docs/coding-rules.md §3.1 경로 조작).
func openFile(cfg Config) (Sink, error) {
	if cfg.FilePath == "" {
		return nil, fmt.Errorf("파일 출력에는 경로가 필요하다")
	}
	if cfg.FilePath == "-" {
		return &fileSink{file: os.Stdout, closes: false, w: bufio.NewWriterSize(os.Stdout, fileWriteBufferBytes)}, nil
	}
	f, err := os.Create(cfg.FilePath)
	if err != nil {
		return nil, fmt.Errorf("출력 파일 %s 만들기: %w", cfg.FilePath, err)
	}
	return &fileSink{file: f, closes: true, w: bufio.NewWriterSize(f, fileWriteBufferBytes)}, nil
}

// SendBatch는 프레임마다 한 줄씩 쓴다.
//
// 파일은 줄 단위로 읽는 것이 쓸모 있으므로 프레이밍 설정과 무관하게 LF를 쓴다.
func (s *fileSink) SendBatch(ctx context.Context, frames [][]byte) (int, int64, error) {
	sent, total := 0, int64(0)
	for _, f := range frames {
		if err := ctx.Err(); err != nil {
			return sent, total, err
		}
		n, err := s.w.Write(f)
		if err != nil {
			return sent, total, fmt.Errorf("파일 쓰기: %w", err)
		}
		if err := s.w.WriteByte('\n'); err != nil {
			return sent, total, fmt.Errorf("파일 쓰기: %w", err)
		}
		sent++
		total += int64(n) + 1
	}
	return sent, total, nil
}

// Close는 버퍼를 비우고 파일을 닫는다.
//
// 쓰기 경로이므로 Flush 오류를 삼키지 않는다 — 비우지 못한 버퍼는 곧 사라진
// 이벤트다. 표준출력은 닫지 않는다(프로세스가 계속 쓴다).
func (s *fileSink) Close() error {
	if s.w == nil {
		return nil
	}
	err := s.w.Flush()
	s.w = nil
	if s.closes {
		if cerr := s.file.Close(); err == nil {
			err = cerr
		}
	}
	if err != nil {
		return fmt.Errorf("출력 파일 닫기: %w", err)
	}
	return nil
}
