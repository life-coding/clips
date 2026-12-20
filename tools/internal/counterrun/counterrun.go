// Package counterrun은 카운터·상태 로그 생성기(gen.CounterGenerator, B5)를 구간마다 돌려 보낸다.
// `loggen counters`(CLI)와 시나리오 실행(runctl, B6)이 같은 코드를 쓴다.
//
// 이벤트 부하 경로(loadgen.Runner)와 섞지 않는다: 연결 하나, goroutine 하나, 구간마다 한 배치다. 카운터는
// 초당 수십 줄이라 이벤트 워커·토큰 버킷에 넣을 까닭이 없고, 넣으면 목표 EPS 계산이 바뀐다.
package counterrun

import (
	"context"
	"sync/atomic"
	"time"

	"github.com/life-coding/clips/tools/internal/gen"
	"github.com/life-coding/clips/tools/internal/send"
)

// Stats는 지금까지의 누적이다. 다른 goroutine에서 읽어도 된다.
type Stats struct {
	Ticks, Lines, Bytes, SendErrors, AttacksStarted int64
	FirstTick, LastTick                             time.Time // 줄에 적힌 구간 시각. 아직 없으면 0
}

// Runner는 생성기 하나와 전송 하나다. Realtime·Backfill·Close는 한 goroutine에서 부른다. Stats는 어디서든.
type Runner struct {
	g      *gen.CounterGenerator
	sink   send.Sink
	buf    []byte
	offs   []int
	frames [][]byte

	ticks, lines, bytes, sendErrors, attacks atomic.Int64
	firstTick, lastTick                      atomic.Int64 // UnixNano, 0이면 없음
}

// New는 실행기를 만든다. sink는 Runner가 닫는다(Close).
func New(g *gen.CounterGenerator, sink send.Sink) *Runner {
	return &Runner{
		g:      g,
		sink:   sink,
		offs:   make([]int, 0, g.MaxLinesPerTick()),
		frames: make([][]byte, 0, g.MaxLinesPerTick()),
	}
}

// Interval은 구간 길이다.
func (r *Runner) Interval() time.Duration { return r.g.Interval() }

// Realtime은 벽시계 구간 경계마다 한 구간을 보낸다. 줄의 시각은 그 경계다. limit이 0보다 크면 그 시간이
// 지난 뒤의 경계에서 멈춘다. ctx가 끝나면 ctx.Err()를 돌려준다.
func (r *Runner) Realtime(ctx context.Context, limit time.Duration) error {
	interval := r.g.Interval()
	next := time.Now().Truncate(interval).Add(interval)
	var deadline time.Time
	if limit > 0 {
		deadline = time.Now().Add(limit)
	}
	timer := time.NewTimer(time.Until(next))
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-timer.C:
		}
		if !deadline.IsZero() && next.After(deadline) {
			return nil
		}
		r.emit(ctx, next)
		next = next.Add(interval)
		timer.Reset(time.Until(next))
	}
}

// Backfill은 (start, end] 구간을 기다리지 않고 채운다. 줄의 시각은 각 구간의 끝이다.
func (r *Runner) Backfill(ctx context.Context, start, end time.Time) error {
	interval := r.g.Interval()
	for t := start.Add(interval); !t.After(end); t = t.Add(interval) {
		if err := ctx.Err(); err != nil {
			return err
		}
		r.emit(ctx, t)
	}
	return nil
}

// emit은 구간 하나를 만들어 한 배치로 보낸다. 전송 실패는 치명적이지 않다 — 다음 구간을 계속 보내고 센다(B1과 같다).
func (r *Runner) emit(ctx context.Context, at time.Time) {
	r.buf, r.offs = r.g.AppendTick(r.buf[:0], r.offs[:0], at)
	// 프레임은 생성이 끝난 뒤에 자른다. 생성 중 buf가 늘면 먼저 자른 조각이 옛 배열을 가리킨다.
	r.frames = r.frames[:0]
	for i, off := range r.offs {
		end := len(r.buf)
		if i+1 < len(r.offs) {
			end = r.offs[i+1]
		}
		r.frames = append(r.frames, r.buf[off:end])
	}
	n, b, err := r.sink.SendBatch(ctx, r.frames)
	r.ticks.Add(1)
	r.lines.Add(int64(n))
	r.bytes.Add(b)
	r.attacks.Store(r.g.AttacksStarted())
	if err != nil && ctx.Err() == nil {
		r.sendErrors.Add(1)
	}
	r.firstTick.CompareAndSwap(0, at.UnixNano())
	r.lastTick.Store(at.UnixNano())
}

// Close는 HTTP 재시도 버퍼를 비우고(drain 상한 안에서) 전송을 닫는다. 비우기 실패는 flushErr, 닫기 실패는 closeErr.
func (r *Runner) Close() (flushErr, closeErr error) {
	if f, ok := r.sink.(send.Flusher); ok {
		ctx, cancel := context.WithTimeout(context.Background(), f.DrainTimeout())
		n, b, err := f.Flush(ctx)
		cancel()
		r.lines.Add(int64(n))
		r.bytes.Add(b)
		flushErr = err
	}
	return flushErr, r.sink.Close()
}

// Stats는 지금까지의 누적이다.
func (r *Runner) Stats() Stats {
	s := Stats{Ticks: r.ticks.Load(), Lines: r.lines.Load(), Bytes: r.bytes.Load(), SendErrors: r.sendErrors.Load(),
		AttacksStarted: r.attacks.Load()}
	if v := r.firstTick.Load(); v != 0 {
		s.FirstTick = time.Unix(0, v)
	}
	if v := r.lastTick.Load(); v != 0 {
		s.LastTick = time.Unix(0, v)
	}
	return s
}
