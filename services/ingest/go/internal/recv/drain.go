package recv

import (
	"sync/atomic"
	"time"
)

// 정상 종료 때 소켓 비우기(ST-K3, D7 할 일 3).
//
// 커널이 받은 데이터는 송신자에게 이미 "받았다"로 확인됐다 — TCP는 ACK를 보냈고, UDP는 ST-K3이 "커널에서 받은 뒤부터"를
// 수신으로 센다. 그런데 소켓을 바로 닫으면 커널 수신 버퍼에 남은 것이 버려진다(C8 측정: 정상 종료 때 TCP 약 400건,
// docs/poc/journal-mode-compare.md §4.1). 그래서 닫기 전에 더 받지 않을 때까지(수신 버퍼가 빌 때까지) 읽는다.
//
// 끝나는 조건: 읽기 한 번이 drainQuiet 동안 아무것도 받지 못하면(버퍼가 비었다) 그 소켓을 닫는다. 송신자가 쉬지 않고 계속
// 보내면 버퍼가 비는 순간이 없으므로 drainMax에서 끊는다 — 그때 남은 것은 잃는다(결과 절, 남은 문제).
const (
	// drainQuiet는 "버퍼가 비었다"고 보는 조용한 시간이다. 버퍼에 데이터가 있으면 읽기는 기다리지 않고 바로 돌아오므로, 이
	// 시간은 버퍼가 빈 뒤 새 패킷이 올 틈만 정한다. 루프백·LAN 왕복(1ms 미만)보다 충분히 길고 종료를 눈에 띄게 늦추지 않는 값.
	drainQuiet = 100 * time.Millisecond
	// drainMax는 비우기 전체의 상한이다. 종료(systemd 기본 90초 안)를 무한정 붙잡지 않는다. 비우기 자체는 파이프라인이
	// 받아 주는 속도로 진행되므로 몇 초면 수신 버퍼(기본 수 MiB)를 다 읽는다.
	drainMax = 5 * time.Second
)

// deadliner는 읽기 시한을 걸 수 있는 소켓이다(net.Conn, *net.UDPConn).
type deadliner interface {
	SetReadDeadline(t time.Time) error
}

// drainer는 리스너 하나의 비우기 상태다. 0 값은 "비우지 않는 중"이다. 여러 고루틴이 함께 불러도 된다.
type drainer struct {
	// until은 비우기의 끝 시각(UnixNano)이다. 0이면 비우는 중이 아니다.
	until atomic.Int64
}

// start는 비우기를 시작한다. 두 번째 부름부터는 끝 시각을 늦추지 않는다.
func (d *drainer) start(now time.Time) {
	d.until.CompareAndSwap(0, now.Add(drainMax).UnixNano())
}

// active는 비우는 중인지다.
func (d *drainer) active() bool { return d.until.Load() != 0 }

// next는 비우는 중에 걸 읽기 시한이다: drainQuiet 뒤, 단 끝 시각을 넘지 않는다. 끝 시각이 지났으면 과거 시각이라 읽기가
// 기다리지 않고 바로 시한 초과로 돌아온다 — 그래서 비우기가 drainMax 안에 끝난다.
func (d *drainer) next(now time.Time) time.Time {
	quiet := now.Add(drainQuiet)
	if until := time.Unix(0, d.until.Load()); until.Before(quiet) {
		return until
	}
	return quiet
}

// apply는 평소 시한 normal을 건다. 비우는 중이면 비우기 시한을 건다.
//
// 시한을 건 **뒤에** 다시 본다: 평소 시한을 거는 사이에 start + 비우기 시한 걸기(닫는 쪽)가 끼면, 닫는 쪽이 건 짧은 시한을
// 이 긴 시한이 덮어써 읽기가 TCP 유휴 시간(기본 5분)만큼 막힌다. 닫는 쪽은 start를 먼저 하고 시한을 걸므로, 여기서 다시 봤을 때
// 비우는 중이 아니면 닫는 쪽의 시한 걸기는 이 뒤에 일어난다.
func (d *drainer) apply(c deadliner, normal time.Time) error {
	if d.active() {
		return c.SetReadDeadline(d.next(time.Now()))
	}
	if err := c.SetReadDeadline(normal); err != nil {
		return err
	}
	if d.active() {
		return c.SetReadDeadline(d.next(time.Now()))
	}
	return nil
}

// wake는 닫는 쪽이 부른다: start 뒤에 막혀 있는 읽기를 비우기 시한으로 깨운다.
func (d *drainer) wake(c deadliner) {
	// 이미 끊긴 소켓이면 실패한다. 그 소켓의 읽기는 오류로 이미 끝났으므로 잃을 것이 없다.
	_ = c.SetReadDeadline(d.next(time.Now())) //nolint:errcheck // 위 주석
}
