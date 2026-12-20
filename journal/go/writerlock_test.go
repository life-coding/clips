// writer 잠금 테스트 (작업 C5 산출물 1).
//
// Java writer와의 교차 잠금은 Java 쪽 CrossLanguageWriterLockTest가 이 패키지의
// internal/writerlockprobe를 띄워 본다(CI의 go 잡에는 JDK가 없다). 여기서는 Go 쪽 계약을 본다:
// 같은 프로세스, 다른 프로세스, 실패한 두 번째 열기가 첫 잠금을 풀지 않는 것.
package journal

import (
	"bufio"
	"errors"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/life-coding/clips/journal/go/format"
)

const (
	envLockChild = "JOURNAL_TEST_LOCK_CHILD" // hold 또는 try
	envLockRoot  = "JOURNAL_TEST_LOCK_ROOT"
)

// lockTestConfig는 durable 모드의 작은 저널이다(Java smallConfig와 같은 값).
func lockTestConfig(root string) Config { return javaFixtureConfig(root) }

// TestWriterLockSameProcess는 같은 프로세스의 두 번째 writer가 ErrLocked로 실패하고,
// 그 실패가 첫 writer의 잠금을 풀지 않으며, Close 뒤에는 다시 열 수 있는지 본다.
func TestWriterLockSameProcess(t *testing.T) {
	root := t.TempDir()
	cfg := lockTestConfig(root)
	w, err := OpenWriter(cfg)
	if err != nil {
		t.Fatalf("OpenWriter: %v", err)
	}
	if _, err = os.Stat(filepath.Join(cfg.Root, cfg.Stream, writerLockFileName)); err != nil {
		t.Errorf("Java와 같은 자리(<root>/<stream>/writer.lock)에 잠금 파일이 없다: %v", err)
	}

	if w2, err2 := OpenWriter(cfg); !errors.Is(err2, ErrLocked) {
		if w2 != nil {
			_ = w2.Close()
		}
		t.Fatalf("두 번째 OpenWriter = %v, want ErrLocked", err2)
	}
	// 다른 경로 표기(상대 경로 섞기)로 열어도 같은 스트림이다.
	alt := cfg
	alt.Root = filepath.Join(cfg.Root, "..", filepath.Base(cfg.Root))
	if _, err = OpenWriter(alt); !errors.Is(err, ErrLocked) {
		t.Fatalf("다른 경로 표기로 연 OpenWriter = %v, want ErrLocked", err)
	}
	// 실패한 시도가 잠금을 풀지 않았는지 다른 프로세스로 확인한다. POSIX fcntl 잠금은 같은
	// 프로세스가 그 파일의 fd를 하나라도 닫으면 풀리므로, 이것이 heldWriterLocks의 존재 이유다.
	if got := runLockChild(t, root, "try"); got != "LOCKED" {
		t.Fatalf("첫 writer가 열려 있는데 다른 프로세스의 OpenWriter 결과 = %q, want LOCKED", got)
	}

	if err = w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	if got := runLockChild(t, root, "try"); got != "OPENED" {
		t.Fatalf("Close 뒤 다른 프로세스의 OpenWriter 결과 = %q, want OPENED", got)
	}
	w, err = OpenWriter(cfg)
	if err != nil {
		t.Fatalf("Close 뒤 다시 OpenWriter: %v", err)
	}
	if err = w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
}

// TestWriterLockOtherProcessHolds는 다른 프로세스가 잡고 있으면 OpenWriter가 ErrLocked이고,
// 그 프로세스가 끝나면(잠금이 풀리면) 열 수 있는지 본다.
func TestWriterLockOtherProcessHolds(t *testing.T) {
	if mode := os.Getenv(envLockChild); mode != "" {
		runLockChildMain(mode, os.Getenv(envLockRoot))
		return
	}
	root := t.TempDir()
	cfg := lockTestConfig(root)

	cmd, stdin, line := startLockChild(t, root, "hold")
	if line != "HELD" {
		_ = stdin.Close()
		_ = cmd.Wait()
		t.Fatalf("자식이 잠금을 잡지 못했다: %q", line)
	}
	if w, err := OpenWriter(cfg); !errors.Is(err, ErrLocked) {
		if w != nil {
			_ = w.Close()
		}
		_ = stdin.Close()
		_ = cmd.Wait()
		t.Fatalf("다른 프로세스가 잡고 있는데 OpenWriter = %v, want ErrLocked", err)
	}
	// 자식에게 끝내라고 알린다(stdin EOF). 자식은 Close하고 나간다.
	_ = stdin.Close()
	if err := cmd.Wait(); err != nil {
		t.Fatalf("자식 종료: %v", err)
	}
	w, err := OpenWriter(cfg)
	if err != nil {
		t.Fatalf("자식이 끝난 뒤 OpenWriter: %v", err)
	}
	if err = w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
}

// runLockChildMain은 자식 프로세스 쪽이다. 결과를 한 줄로 stdout에 쓴다.
//
//	hold: 잡으면 HELD를 쓰고 stdin이 닫힐 때까지 잡고 있다
//	try:  OPENED(열고 바로 닫음) 또는 LOCKED
func runLockChildMain(mode, root string) {
	w, err := OpenWriter(lockTestConfig(root))
	switch {
	case errors.Is(err, ErrLocked):
		_, _ = os.Stdout.WriteString("LOCKED\n")
		os.Exit(0)
	case err != nil:
		_, _ = os.Stdout.WriteString("ERROR " + err.Error() + "\n")
		os.Exit(1)
	}
	if mode == "hold" {
		_, _ = os.Stdout.WriteString("HELD\n")
		_, _ = io.Copy(io.Discard, os.Stdin)
	} else {
		_, _ = os.Stdout.WriteString("OPENED\n")
	}
	if err = w.Close(); err != nil {
		os.Exit(1)
	}
	os.Exit(0)
}

// startLockChild는 테스트 바이너리를 자식으로 띄우고 첫 줄을 읽는다.
func startLockChild(t *testing.T, root, mode string) (*exec.Cmd, io.WriteCloser, string) {
	t.Helper()
	cmd := exec.Command(os.Args[0], "-test.run=^TestWriterLockOtherProcessHolds$", "-test.v=false")
	cmd.Env = append(os.Environ(), envLockChild+"="+mode, envLockRoot+"="+root)
	cmd.Stderr = os.Stderr
	stdin, err := cmd.StdinPipe()
	if err != nil {
		t.Fatalf("StdinPipe: %v", err)
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatalf("StdoutPipe: %v", err)
	}
	if err = cmd.Start(); err != nil {
		t.Fatalf("자식 시작: %v", err)
	}
	lines := make(chan string, 1)
	go func() {
		s := bufio.NewScanner(stdout)
		if s.Scan() {
			lines <- strings.TrimSpace(s.Text())
		} else {
			lines <- ""
		}
		_, _ = io.Copy(io.Discard, stdout)
	}()
	select {
	case line := <-lines:
		return cmd, stdin, line
	case <-time.After(30 * time.Second):
		_ = cmd.Process.Kill()
		_ = cmd.Wait()
		t.Fatal("자식이 30초 안에 응답하지 않았다")
		return nil, nil, ""
	}
}

// runLockChild는 try 모드 자식을 돌리고 결과 줄을 돌려준다.
func runLockChild(t *testing.T, root, mode string) string {
	t.Helper()
	cmd, stdin, line := startLockChild(t, root, mode)
	_ = stdin.Close()
	if err := cmd.Wait(); err != nil {
		t.Fatalf("자식(%s) 종료: %v (출력 %q)", mode, err, line)
	}
	return line
}

// TestWriterLockReleasedOnFailedOpen은 잠금을 잡은 뒤 열기가 실패하면 잠금을 돌려주는지 본다.
// 돌려주지 않으면 이 프로세스가 사는 동안 아무도 그 스트림을 열 수 없다.
func TestWriterLockReleasedOnFailedOpen(t *testing.T) {
	root := t.TempDir()
	cfg := lockTestConfig(root)
	// 세그먼트 헤더를 깨서 복구(recoverAndOpen)가 실패하게 한다.
	w, err := OpenWriter(cfg)
	if err != nil {
		t.Fatalf("OpenWriter: %v", err)
	}
	if _, err = w.Append(makeRecord(0)); err != nil {
		t.Fatalf("Append: %v", err)
	}
	if err = w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	seg := filepath.Join(cfg.Root, cfg.Stream, "segments", format.SegmentFileName(0))
	f, err := os.OpenFile(seg, os.O_WRONLY, 0)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = f.WriteAt([]byte("XXXXXXXX"), 0); err != nil {
		t.Fatal(err)
	}
	if err = f.Close(); err != nil {
		t.Fatal(err)
	}
	if w2, err2 := OpenWriter(cfg); err2 == nil {
		_ = w2.Close()
		t.Fatal("헤더가 깨진 세그먼트로 OpenWriter가 성공했다")
	} else if errors.Is(err2, ErrLocked) {
		t.Fatalf("열기 실패가 ErrLocked다: %v", err2)
	}
	// 잠금이 남아 있으면 여기서 ErrLocked가 나온다. 복구 실패는 다른 오류여야 한다.
	if _, err = OpenWriter(cfg); errors.Is(err, ErrLocked) {
		t.Fatalf("열기 실패 뒤 잠금이 남았다: %v", err)
	}
}
