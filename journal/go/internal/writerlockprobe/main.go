// writerlockprobe는 Go writer 잠금을 다른 언어의 테스트에서 시험하기 위한 도구다 (작업 C5).
//
// Java CrossLanguageWriterLockTest가 띄운다. 제품 코드가 아니고 배포하지 않는다(internal).
//
//	writerlockprobe <root> hold   잠금을 잡으면 "HELD"를 쓰고 stdin이 닫힐 때까지 잡고 있다
//	writerlockprobe <root> try    "OPENED"(열고 바로 닫음) 또는 "LOCKED"를 쓴다
//
// 스트림은 received, 모드는 durable이고 세그먼트·블록·레코드 크기는 Java 테스트의
// WriterTestSupport.smallConfig와 같다. 그래야 잠금이 풀린 뒤 상대가 만든 세그먼트를 이어 열 수 있다.
// 결과 줄 밖의 실패는 "ERROR <내용>"과 종료 코드 1이다.
package main

import (
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/journal/go/format"
)

func main() {
	if len(os.Args) != 3 || (os.Args[2] != "hold" && os.Args[2] != "try") {
		fmt.Fprintln(os.Stderr, "usage: writerlockprobe <root> hold|try")
		os.Exit(2)
	}
	os.Exit(run(os.Args[1], os.Args[2]))
}

func run(root, mode string) int {
	w, err := journal.OpenWriter(journal.Config{
		Root:              root,
		Stream:            format.StreamReceived,
		Mode:              journal.ModeDurable,
		SegmentBytes:      256 << 10,
		BlockBytes:        format.MinBlockBytes,
		MaxRecordBytes:    8 << 10,
		Compression:       format.CompressionLZ4,
		CommitInterval:    time.Hour,
		RetentionInterval: time.Hour,
		Logger:            slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: slog.LevelError})),
	})
	switch {
	case errors.Is(err, journal.ErrLocked):
		fmt.Println("LOCKED")
		return 0
	case err != nil:
		fmt.Println("ERROR", err)
		return 1
	}
	if mode == "hold" {
		fmt.Println("HELD")
		// 부모가 stdin을 닫을 때까지 잡고 있다. 부모가 죽어도 EOF가 오므로 남지 않는다.
		// 읽기 오류도 "부모가 사라졌다"는 뜻이라 같은 길(Close)로 간다. 남기기만 한다.
		if _, err := io.Copy(io.Discard, os.Stdin); err != nil {
			fmt.Fprintln(os.Stderr, "stdin 읽기 실패:", err)
		}
	} else {
		fmt.Println("OPENED")
	}
	if err := w.Close(); err != nil {
		fmt.Println("ERROR", err)
		return 1
	}
	return 0
}
