// 생성·전송 워커. 생성 경로에서 할당하지 않는 것이 이 파일의 목적이다
// (AGENTS.md §5.6).
package loadgen

import (
	"context"
	"errors"
	"sync/atomic"
	"time"

	"github.com/life-coding/clips/tools/internal/send"
)

// epsHolder는 워커가 배치마다 읽는 목표 속도다.
//
// 제어 API가 실행 중에 바꾸므로 원자적으로 읽고 써야 한다. 두 값을 하나의
// int64에 담는다: 음수면 제한 없음이다.
type epsHolder struct {
	v atomic.Int64
}

// unlimitedSentinel은 "속도 제한 없음"을 뜻한다. 목표 EPS는 0 이상이므로
// 음수 하나를 표식으로 쓸 수 있다.
const unlimitedSentinel = int64(-1)

func (h *epsHolder) set(eps int64, unlimited bool) {
	if unlimited {
		h.v.Store(unlimitedSentinel)
		return
	}
	h.v.Store(eps)
}

// get은 (목표 EPS, 제한 없음)을 돌려준다.
func (h *epsHolder) get() (int64, bool) {
	v := h.v.Load()
	if v < 0 {
		return 0, true
	}
	return v, false
}

// seqCounter는 워커들이 함께 쓰는 순번이다.
//
// 이벤트마다 고유한 순번이 있어야 logsink가 유실을 셀 수 있고, 과거 구간
// 채우기에서 event_time을 정할 수 있다.
type seqCounter struct {
	v atomic.Int64
}

// reserve는 순번 n개를 예약하고 첫 번호를 돌려준다.
func (s *seqCounter) reserve(n int64) int64 { return s.v.Add(n) - n }
func (s *seqCounter) reset()                { s.v.Store(0) }

type worker struct {
	runner *Runner
	gen    LineGenerator
	sink   send.Sink
	cfg    Config

	// 재사용 버퍼. 이 세 개가 이 파일의 존재 이유다.
	buf     []byte   // 배치 하나의 모든 줄을 이어 담는다
	offsets []int    // buf 안에서 각 줄이 시작하는 위치
	frames  [][]byte // Sink에 넘길 프레임 슬라이스
	// perModule은 배치 하나의 템플릿별 생성 수다. 배치 끝에 Runner.modules로 옮긴다
	// (이벤트마다 원자 연산을 하지 않으려고).
	perModule []int64
}

// run은 워커 하나를 돈다.
//
// ctx가 끝나거나(Stop, Duration 만료) Count에 도달하면 돌아온다. Sink는
// Runner가 닫는다 — 워커가 닫으면 다른 워커가 쓰는 동안 닫힐 수 있다.
func (w *worker) run(ctx context.Context) {
	if w.sink == nil {
		return // 파일 출력에서 줄인 워커 자리
	}
	var lim limiter
	batchCap := w.cfg.BatchSize
	w.buf = make([]byte, 0, batchCap*bytesPerLineGuess)
	w.offsets = make([]int, 0, batchCap)
	w.frames = make([][]byte, 0, batchCap)
	w.perModule = make([]int64, len(w.runner.modulesSnapshot()))

	for {
		if ctx.Err() != nil {
			return
		}
		eps, unlimited := w.runner.targetEPS.get()
		if !unlimited && eps == 0 {
			// spec의 target_eps=0: 생성만 준비하고 보내지 않는다. 정지가
			// 아니므로 상태는 running을 유지하고 EPS가 올라오길 기다린다.
			if !sleepCtx(ctx, idlePollInterval) {
				return
			}
			continue
		}
		perWorker := float64(eps) / float64(w.cfg.Workers)
		if unlimited {
			perWorker = 0
		}
		burst := w.cfg.BurstEvents
		if burst > 0 {
			burst /= int64(w.cfg.Workers)
		}
		lim.setRate(perWorker, burst)

		n := lim.batchSize(batchCap)
		base := w.runner.seq.reserve(int64(n))
		if w.cfg.Count > 0 {
			if base >= w.cfg.Count {
				return // 총 건수에 도달했다
			}
			if remaining := w.cfg.Count - base; remaining < int64(n) {
				n = int(remaining)
			}
		}
		if err := lim.reserve(ctx, n); err != nil {
			return
		}
		w.sendBatch(ctx, base, n)
	}
}

// idlePollInterval은 target_eps=0일 때 EPS 변경을 다시 확인하는 간격이다.
const idlePollInterval = 100 * time.Millisecond

// sleepCtx는 d만큼 잔다. ctx가 끝나면 false를 돌려준다.
func sleepCtx(ctx context.Context, d time.Duration) bool {
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}

// sendBatch는 이벤트 n개를 만들어 한 번에 보낸다.
func (w *worker) sendBatch(ctx context.Context, baseSeq int64, n int) {
	w.buf = w.buf[:0]
	w.offsets = w.offsets[:0]

	batchStart := time.Now()
	for i := 0; i < n; i++ {
		seq := baseSeq + int64(i)
		w.offsets = append(w.offsets, len(w.buf))
		w.buf = w.gen.Append(w.buf, uint64(seq), w.eventTime(seq, batchStart, i))
		if m := w.gen.Last(); m < len(w.perModule) {
			w.perModule[m]++
		}
	}

	// 프레임 슬라이스는 생성이 **끝난 뒤에** 만든다. 생성 중에 buf가 늘어나면
	// 먼저 잡아 둔 슬라이스가 옛 배열을 가리켜서 깨진 데이터를 보내게 된다.
	w.frames = w.frames[:0]
	for i, off := range w.offsets {
		end := len(w.buf)
		if i+1 < len(w.offsets) {
			end = w.offsets[i+1]
		}
		w.frames = append(w.frames, w.buf[off:end])
	}

	events, bytes, err := w.sink.SendBatch(ctx, w.frames)
	w.runner.counters.Add(events, bytes)
	w.flushModules(events, n)
	if err != nil && !isStopping(err) {
		// 전송 실패는 치명적이지 않다. 실패 수가 곧 측정 결과다
		// (B1 §산출물: 전송 실패·drop 수를 종료 시 보고한다).
		w.runner.counters.AddSendError()
	}
}

// isStopping은 오류가 정상 종료 경로인지 본다.
//
// --duration 만료와 Stop은 ctx를 취소하고, Sink는 배치 중간에 멈추면서
// ctx 오류를 돌려준다. 그것을 전송 실패로 세면 **시간을 정해 돌린 모든
// 측정에 send_errors_total=1이 찍힌다.** 부하를 받는 쪽(흐름 D·E)이 그 값을
// 보고 전송이 실패했다고 읽게 된다. 보내지 못한 프레임은 순번을 받았을 뿐
// 나가지 않았으므로 수신 측 유실 집계도 어긋나지 않는다.
func isStopping(err error) bool {
	return errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded)
}

// eventTime은 이벤트 하나의 event_time을 정한다.
//
// 과거 구간 채우기(TimeStart~TimeEnd)에서는 순번을 구간에 선형으로 펴서
// 시간순으로 증가하게 만든다 — Journal과 ClickHouse 모두 시간순 입력이
// 유리하고, 30일·90일 데이터셋의 시간 분포가 고르게 된다.
//
// 실시간 모드에서는 배치 시작 시각에 이벤트 간격을 더한다. 이벤트마다
// time.Now()를 부르면 초당 수십만 번 clock_gettime이 들어간다.
func (w *worker) eventTime(seq int64, batchStart time.Time, indexInBatch int) time.Time {
	if !w.cfg.TimeStart.IsZero() {
		span := w.cfg.TimeEnd.Sub(w.cfg.TimeStart)
		offset := time.Duration(float64(span) * float64(seq) / float64(w.cfg.Count))
		return w.cfg.TimeStart.Add(offset)
	}
	eps, unlimited := w.runner.targetEPS.get()
	if unlimited || eps == 0 {
		return batchStart
	}
	perEvent := time.Duration(float64(time.Second) / (float64(eps) / float64(w.cfg.Workers)))
	return batchStart.Add(time.Duration(indexInBatch) * perEvent)
}

// flushModules는 배치의 템플릿별 수를 Runner에 더한다. 배치 일부만 나갔으면(전송 실패) 나간
// 비율만큼만 더한다 — 어느 줄이 나갔는지는 Sink가 알려 주지 않으므로 비례로 어림한다.
// HTTP처럼 앞선 배치의 밀린 줄이 이번에 나가면 sent > generated가 될 수 있어 상한을 둔다.
func (w *worker) flushModules(sent, generated int) {
	mods := w.runner.modulesSnapshot()
	for i, n := range w.perModule {
		if n == 0 {
			continue
		}
		add := n
		if sent < generated && generated > 0 {
			add = n * int64(sent) / int64(generated)
		}
		if i < len(mods) {
			mods[i].Add(add)
		}
		w.perModule[i] = 0
	}
}

// modulesSnapshot은 템플릿별 카운터 슬라이스다. Start 사이에는 바뀌지 않는다.
func (r *Runner) modulesSnapshot() []atomic.Int64 {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.modules
}
