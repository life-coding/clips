// 런너 설정과 기본값.
//
// 구체값과 설정 키(data.store.*)는 F 흐름이 정한다(store-writer.md §9 W3). 여기서는
// **기본값만** 두고 키를 만들지 않는다 (docs/plan/tasks/C3.md 범위 밖).
package store

import (
	"fmt"
	"log/slog"
	"time"

	"github.com/life-coding/clips/journal/go/format"
)

// 기본값. 출처를 함께 적는다.
const (
	// DefaultMaxBatchRecords는 배치 하나의 최대 레코드 수다. Info.MaxBatchRecords가 더 작으면
	// 그것을 따른다. docs/architecture.md §4.3의 "1~2초 또는 N행"에서 N의 시작값이다.
	DefaultMaxBatchRecords = 10_000

	// DefaultMaxBatchBytes는 배치 하나가 잡는 메모리(arena + 레코드 구조체 + Fields 모드의 풀어 둔 필드)의 상한이다.
	// 레코드 하나가 최대 1MiB(segment-format.md §7)이므로 행 수만으로는 메모리가 10GiB까지
	// 갈 수 있다 — 자원 고갈 상한이다 (docs/coding-rules.md §3.1).
	DefaultMaxBatchBytes = 32 << 20

	// DefaultMaxBatchWait는 배치를 모으는 최대 시간이다 (docs/architecture.md §4.3 "1~2초").
	DefaultMaxBatchWait = time.Second

	// DefaultFlushInterval은 Flush를 부르는 주기다. 버퍼형 구현은 이 주기로 커밋이 진행된다
	// (store-writer.md §2 "런너는 배치 주기마다 부른다"). 배치 주기와 같게 둔다.
	DefaultFlushInterval = time.Second

	// DefaultCommitInterval은 **멱등 구현(Info.Idempotent)** 의 offset 커밋 주기다.
	// 커밋은 임시 파일 + fdatasync + rename이므로 배치마다 하지 않는다. 비멱등 구현은 이 값을
	// 쓰지 않고 지속 위치가 나아갈 때마다 커밋한다 — 중복 구간을 줄이기 위한 것이다
	// (store-writer.md §4.3).
	DefaultCommitInterval = 5 * time.Second

	// DefaultRetryBackoffInitial·Max는 RETRY·오류 뒤 기다리는 지수 백오프의 처음과 상한이다.
	// WriteResult.RetryAfter가 더 길면 그것을 따르되 Max를 넘지 않는다.
	DefaultRetryBackoffInitial = 100 * time.Millisecond
	DefaultRetryBackoffMax     = 30 * time.Second

	// DefaultMaxRetries는 같은 호출을 다시 주는 최대 횟수다. 넘으면 런너가 멈춘다
	// (store-writer.md §5 "재시도 상한을 넘겼다"). 백오프 상한과 합쳐 약 8분이다 — 저장소의
	// 짧은 재시작은 견디고, 그 이상은 운영자가 알아야 한다(store는 필수 소비자라 Journal이
	// 쌓인다, streams.md §3.2).
	DefaultMaxRetries = 20

	// DefaultRetentionInterval은 ApplyRetention 주기다 (store-writer.md §2 "기본 1분").
	DefaultRetentionInterval = time.Minute

	// DefaultShutdownTimeout은 종료 때 마지막 Flush 한 번에 주는 시간이다. 그 Flush는
	// 재시도하지 않는다 — 실패하면 커밋하지 않은 구간을 다음 시작 때 다시 받는다(최소 1회).
	DefaultShutdownTimeout = 30 * time.Second

	// maxLoggedRejects는 배치 하나에서 거절 레코드를 하나씩 로그에 남기는 최대 수다.
	// 콘텐츠 문제면 배치 전체가 거절될 수 있다 — 나머지는 합계 한 줄로 남긴다(로그 폭주 방지).
	maxLoggedRejects = 10
)

// RunnerConfig는 런너 하나의 설정이다. 0 값인 필드는 위 기본값을 받는다.
type RunnerConfig struct {
	// Consumer는 소비자 이름이다. 비어 있으면 "store"다 (streams.md §2).
	Consumer string

	// MaxBatchRecords는 배치 하나의 최대 레코드 수(건너뛴 것은 세지 않는다).
	// Info.MaxBatchRecords보다 크면 그쪽으로 줄인다.
	MaxBatchRecords int

	// MaxBatchBytes는 배치 하나가 잡는 메모리의 상한이다(store-writer.md §3.1.5). 레코드 하나가 이보다 크면 혼자 한 배치가 된다.
	MaxBatchBytes int

	// MaxBatchWait는 배치를 모으는 최대 시간이다. 그 사이에 MaxBatchRecords를 못 채우면 있는 만큼 보낸다.
	MaxBatchWait time.Duration

	// FlushInterval은 Write 뒤 Flush를 부르는 주기다.
	FlushInterval time.Duration

	// CommitInterval은 멱등 구현의 커밋 주기다. 비멱등 구현에는 쓰지 않는다(위 기본값 주석).
	CommitInterval time.Duration

	// RetryBackoffInitial·RetryBackoffMax·MaxRetries는 RETRY와 오류의 재시도 규칙이다.
	RetryBackoffInitial time.Duration
	RetryBackoffMax     time.Duration
	MaxRetries          int

	// RetentionInterval은 ApplyRetention 주기다. More가 오면 이 주기를 기다리지 않고 다시 부른다.
	RetentionInterval time.Duration

	// ShutdownTimeout은 Run이 끝날 때 마지막 Flush에 주는 시간이다.
	ShutdownTimeout time.Duration

	// Logger는 경고(거절 레코드, 재시도, 멈춤)를 받는다. nil이면 slog.Default()다.
	Logger *slog.Logger

	// Now는 시계다. 테스트가 lag 계산을 고정할 수 있게 주입한다. nil이면 time.Now다.
	Now func() time.Time
}

// withDefaults는 0 값을 기본값으로 채운 사본을 돌려준다.
func (c RunnerConfig) withDefaults() RunnerConfig {
	if c.Consumer == "" {
		c.Consumer = format.ConsumerStore
	}
	if c.MaxBatchRecords == 0 {
		c.MaxBatchRecords = DefaultMaxBatchRecords
	}
	if c.MaxBatchBytes == 0 {
		c.MaxBatchBytes = DefaultMaxBatchBytes
	}
	if c.MaxBatchWait == 0 {
		c.MaxBatchWait = DefaultMaxBatchWait
	}
	if c.FlushInterval == 0 {
		c.FlushInterval = DefaultFlushInterval
	}
	if c.CommitInterval == 0 {
		c.CommitInterval = DefaultCommitInterval
	}
	if c.RetryBackoffInitial == 0 {
		c.RetryBackoffInitial = DefaultRetryBackoffInitial
	}
	if c.RetryBackoffMax == 0 {
		c.RetryBackoffMax = DefaultRetryBackoffMax
	}
	if c.MaxRetries == 0 {
		c.MaxRetries = DefaultMaxRetries
	}
	if c.RetentionInterval == 0 {
		c.RetentionInterval = DefaultRetentionInterval
	}
	if c.ShutdownTimeout == 0 {
		c.ShutdownTimeout = DefaultShutdownTimeout
	}
	if c.Logger == nil {
		c.Logger = slog.Default()
	}
	if c.Now == nil {
		c.Now = time.Now
	}
	return c
}

// validate는 음수와 모순을 거른다. 0은 withDefaults가 이미 채웠다.
//
// MaxRetries는 0이 "기본값"이라 "재시도 없이 바로 멈춤"을 표현할 수 없다. 그런 설정은
// 일시 장애마다 멈추므로 운영에서 쓸 일이 없어 따로 길을 두지 않는다.
func (c RunnerConfig) validate() error {
	if err := format.ValidateConsumerName(c.Consumer); err != nil {
		return err
	}
	positive := []struct {
		name  string
		value int64
	}{
		{"MaxBatchRecords", int64(c.MaxBatchRecords)},
		{"MaxBatchBytes", int64(c.MaxBatchBytes)},
		{"MaxBatchWait", int64(c.MaxBatchWait)},
		{"FlushInterval", int64(c.FlushInterval)},
		{"CommitInterval", int64(c.CommitInterval)},
		{"RetryBackoffInitial", int64(c.RetryBackoffInitial)},
		{"RetryBackoffMax", int64(c.RetryBackoffMax)},
		{"MaxRetries", int64(c.MaxRetries)},
		{"RetentionInterval", int64(c.RetentionInterval)},
		{"ShutdownTimeout", int64(c.ShutdownTimeout)},
	}
	for _, p := range positive {
		if p.value <= 0 {
			return fmt.Errorf("store: RunnerConfig.%s는 양수여야 한다 (%d)", p.name, p.value)
		}
	}
	if c.RetryBackoffInitial > c.RetryBackoffMax {
		return fmt.Errorf("store: RetryBackoffInitial(%s)이 RetryBackoffMax(%s)보다 크다",
			c.RetryBackoffInitial, c.RetryBackoffMax)
	}
	return nil
}
