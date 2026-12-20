// 목표 EPS에 맞춰 배치 전송 시점을 늦추는 부분.
package loadgen

import (
	"context"
	"time"
)

// limiter는 워커 하나의 전송 속도를 맞춘다.
//
// 토큰 버킷을 시간으로 표현한다: next는 "다음 이벤트를 보낼 수 있는 시각"이고
// 배치를 보낼 때마다 이벤트 수만큼 앞으로 당겨 둔다. 버스트는 next가 현재보다
// 얼마나 뒤처져도 되는지로 표현한다.
//
// 스레드 안전하지 않다. 워커 하나가 독점한다.
type limiter struct {
	perEvent time.Duration // 이벤트 하나당 간격. 0이면 제한 없음
	burst    time.Duration // next가 뒤처질 수 있는 최대 폭
	next     time.Time
}

// autoBurstWindow는 BurstAuto일 때 next가 뒤처질 수 있는 폭이다.
//
// 배치 하나가 수백 µs~수 ms라 타이머가 늦게 깨는 오차(수십~수백 µs)가 목표의 몇 %가 된다. 그 빚을
// 용서하지 않고 따라잡게 하는 폭이다. 100ms면 순간 몰림은 목표의 1/10초 분량을 넘지 않는다.
// WSL에서 잰 값: 버스트 0은 200k 목표에 183k, 이 값은 199,996(B3 결과).
const autoBurstWindow = 100 * time.Millisecond

// setRate는 목표 속도를 바꾼다. eps가 0 이하면 제한 없음이다. burstEvents가 음수면 자동
// (autoBurstWindow), 0이면 버스트 없음이다.
//
// 제어 API로 EPS를 바꿀 수 있어야 하므로 배치마다 부른다.
func (l *limiter) setRate(eps float64, burstEvents int64) {
	if eps <= 0 {
		l.perEvent = 0
		return
	}
	l.perEvent = time.Duration(float64(time.Second) / eps)
	if l.perEvent <= 0 {
		// 1초/eps가 1ns보다 작으면 사실상 제한이 없다.
		l.perEvent = 0
		return
	}
	if burstEvents < 0 {
		l.burst = autoBurstWindow
		return
	}
	l.burst = time.Duration(burstEvents) * l.perEvent
}

// reserve는 이벤트 n개를 보낼 권리를 예약하고 그만큼 기다린다.
//
// ctx가 끝나면 기다리지 않고 ctx.Err()를 돌려준다.
func (l *limiter) reserve(ctx context.Context, n int) error {
	if l.perEvent == 0 {
		return nil
	}
	now := time.Now()
	if l.next.IsZero() {
		l.next = now
	}
	// 오래 멈춰 있었다면 그동안 쌓인 빚을 버스트 폭까지만 인정한다. 그러지
	// 않으면 EPS를 올린 직후 수만 건이 한꺼번에 나간다.
	if earliest := now.Add(-l.burst); l.next.Before(earliest) {
		l.next = earliest
	}
	wait := l.next.Sub(now)
	l.next = l.next.Add(time.Duration(n) * l.perEvent)
	if wait <= 0 {
		return nil
	}
	timer := time.NewTimer(wait)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return nil
	}
}

// batchSize는 이번에 만들 이벤트 수를 정한다.
//
// 목표 EPS가 낮을 때 배치를 크게 잡으면 한 번 보내고 길게 자는 톱니 모양이
// 된다. 배치 하나가 maxBatchInterval 분량을 넘지 않게 줄인다.
func (l *limiter) batchSize(configured int) int {
	if l.perEvent == 0 {
		return configured
	}
	limit := int(maxBatchInterval / l.perEvent)
	if limit < 1 {
		limit = 1
	}
	if limit < configured {
		return limit
	}
	return configured
}

// maxBatchInterval은 배치 하나가 담을 시간 분량의 상한이다.
//
// 50ms면 1,000 eps에서 배치 50건이 되어 전송이 고르게 퍼지고, 20,000 eps
// 이상에서는 --batch 값이 그대로 쓰인다.
const maxBatchInterval = 50 * time.Millisecond
