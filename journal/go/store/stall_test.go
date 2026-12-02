package store

import (
	"context"
	"sync/atomic"
	"testing"
	"time"
)

// stuckSource는 head가 앞서 있는데 레코드를 하나도 내주지 않는 reader다
// (I1 D1: 세그먼트 경계에서 reader가 오류 없이 멈췄을 때의 모양).
type stuckSource struct{}

func (stuckSource) Next(ctx context.Context) (bool, error) { <-ctx.Done(); return false, ctx.Err() }
func (stuckSource) RecordBytes() []byte                    { return nil }
func (stuckSource) Offset() uint64                         { return 0 }
func (stuckSource) EventTimeUS() int64                     { return 0 }
func (stuckSource) NextReadOffset() uint64                 { return 20_108 }
func (stuckSource) CommitOffset(uint64, int64) error       { return nil }
func (stuckSource) HeadNextOffset() (uint64, error)        { return 4_390_640, nil }
func (stuckSource) Close() error                           { return nil }

// TestReadStallIsReported: 읽을 것이 있는데 readStallAfter 넘게 못 읽으면 ReadStalled로 드러난다.
func TestReadStallIsReported(t *testing.T) {
	var nowUS atomic.Int64
	nowUS.Store(time.Now().UnixMicro())
	cfg := testRunnerConfig()
	cfg.Now = func() time.Time { return time.UnixMicro(nowUS.Load()) }
	cfg = cfg.withDefaults()
	r := newRunner("received", stuckSource{}, &funcWriter{info: defaultInfo()}, defaultInfo(), cfg)

	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- r.Run(ctx) }()
	waitFor(t, "head 갱신", func() bool { return r.Metrics().HeadNextOffset > 0 })
	if r.Metrics().ReadStalled {
		t.Fatal("시작하자마자 멈춤으로 보면 안 된다")
	}
	nowUS.Add((readStallAfter + time.Second).Microseconds())
	waitFor(t, "멈춤 감지", func() bool { return r.Metrics().ReadStalled })
	cancel()
	if err := <-done; err != nil {
		t.Fatal(err)
	}
}
