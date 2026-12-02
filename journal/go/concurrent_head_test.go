package journal

import (
	"context"
	"sync/atomic"
	"testing"
	"time"

	"github.com/life-coding/clips/journal/go/format"
)

// TestWriterCommitsWhileReaderPollsHead는 writer가 head를 바꿔치는 동안 reader(저장 런너와 같은 모양)가
// 그것을 계속 읽고 자기 offset을 커밋해도 둘 다 실패하지 않는지 본다(C6 후속).
//
// Windows는 다른 핸들이 연 파일을 rename으로 덮어쓰지 못해, reader가 head를 읽는 순간에 commit이
// 실패했다(replaceFile이 다시 한다). Linux에서는 원래 문제가 없고 이 테스트는 두 OS 모두에서 돈다.
func TestWriterCommitsWhileReaderPollsHead(t *testing.T) {
	const commits = 500
	env := newTestEnv(t)
	w := env.openWriter(t)
	r := env.openReader(t, format.ConsumerStore, StartEarliest)

	var done atomic.Bool
	readerErr := make(chan error, 1)
	var read int
	go func() {
		defer close(readerErr)
		for !done.Load() || r.NextReadOffset() < commits {
			ctx, cancel := context.WithTimeout(context.Background(), time.Millisecond)
			ok, err := r.Next(ctx)
			cancel()
			if err != nil && ctx.Err() == nil {
				readerErr <- err
				return
			}
			if ok {
				read++
				if err := r.Commit(); err != nil { // consumers/store.offset 교체
					readerErr <- err
					return
				}
			}
			if _, err := r.HeadNextOffset(); err != nil { // head 읽기
				readerErr <- err
				return
			}
		}
	}()

	for i := range commits {
		if _, err := w.Append(makeRecord(i)); err != nil {
			done.Store(true)
			t.Fatalf("Append %d: %v", i, err)
		}
		if err := w.Commit(); err != nil { // 매번 head를 바꿔친다
			done.Store(true)
			t.Fatalf("Commit %d: %v", i, err)
		}
	}
	done.Store(true)
	if err := <-readerErr; err != nil {
		t.Fatalf("reader: %v", err)
	}
	if read != commits {
		t.Fatalf("읽은 레코드 %d, 기대 %d", read, commits)
	}
}
