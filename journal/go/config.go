// 스트림 하나의 설정과 그 검증.
// 설정 키 이름은 settings.go에 있고 네임스페이스는 data.journal.*다 (ADR-0008).
//
// 검증은 **파일을 하나도 건드리기 전에** 끝낸다. 잘못된 정렬 값이나 블록보다 작은
// 세그먼트 같은 설정은 읽을 수 없는 세그먼트를 만들기 때문이다.
package journal

import (
	"fmt"
	"io"
	"log/slog"
	"time"

	"github.com/life-coding/clips/journal/go/format"
)

// Mode는 스트림의 세그먼트가 어디 사는지다
// (docs/architecture.md §4.3 저장 위치 모드, segment-format.md §2.1).
type Mode string

const (
	// ModePerformance는 tmpfs에 두고 차오르면 sealed 세그먼트를 디스크로 넘긴다.
	// 메모리 속도이고 평소 디스크 쓰기가 없다. 프로세스가 죽어도 유실이 없고,
	// 전원·OS 장애에서만 tmpfs 크기 이내로 잃는다. 기본값이다.
	ModePerformance Mode = "performance"

	// ModeDurable은 항상 디스크에 둔다. 전원 장애에서도 commit 간격 이내로만
	// 잃는다. 무손실을 요구하는 고객용이다.
	ModeDurable Mode = "durable"
)

// StartPosition은 offset 파일이 없는 새 소비자가 어디서 시작하는지다.
// 소비자별 기본값은 streams.md §2가 정한다: store·archive는 earliest,
// realtime·forward-*는 latest.
type StartPosition string

const (
	StartEarliest StartPosition = "earliest"
	StartLatest   StartPosition = "latest"
)

// 기본값. 디스크 바이트에 영향을 주는 값은 segment-format.md §7이 정하고,
// 나머지는 이 흐름(C1)이 정한 값이다. 둘 다 journal/README.md의 설정 키 표에 적혀 있다.
const (
	// DefaultCommitInterval은 group commit 간격이다.
	// docs/architecture.md §4.3이 허용하는 100ms~1s 안에서 가운데를 잡았다.
	// 짧으면 fsync가 잦아 RAID 5에서 비싸고, 길면 reader가 보는 지연이 커진다.
	DefaultCommitInterval = 200 * time.Millisecond

	// DefaultCommitBytes는 간격이 되기 전에 commit을 당기는 바이트 양이다.
	// 유입이 많을 때 commit 하나가 너무 커지지 않게 한다.
	DefaultCommitBytes = 8 << 20

	// DefaultPollInterval은 reader가 head를 다시 읽는 간격이다.
	// segment-format.md §8이 권고하는 20~100ms의 가운데다.
	// TODO(C1 후속): inotify로 바꾸면 지연과 깨우는 횟수를 함께 줄일 수 있다.
	// 지금은 의존성을 늘리지 않으려고 polling만 쓴다(명세가 둘 다 허용한다).
	DefaultPollInterval = 50 * time.Millisecond

	// DefaultRetentionInterval은 spill·삭제를 돌리는 간격이다.
	DefaultRetentionInterval = 1 * time.Second

	// DefaultSpillHighRatio·DefaultSpillLowRatio는 streams.md §3.2가 정한
	// 상한 70%(spill 시작), 하한 50%(spill 중지)다.
	DefaultSpillHighRatio = 0.70
	DefaultSpillLowRatio  = 0.50

	// DefaultHoldMaxAge는 보류 소비자(forward-*)가 세그먼트 삭제를 막을 수 있는 최대 시간이다(streams.md §3.4, FW-D1).
	// docs/architecture.md §4.3의 디스크 보관 목표 4~12시간의 아래쪽이다.
	DefaultHoldMaxAge = 4 * time.Hour

	// DefaultHoldBytesRatio는 보류 크기 한도의 기본값을, 보류 세그먼트가 놓이는 위치의 바이트 한도(0이면 파일시스템 용량)에
	// 대한 비율로 정한다(streams.md §3.4: 50%). 보류만으로는 강제 삭제 한도에 닿지 못하게 해 보류가 수신을 흔들 일을 없앤다.
	DefaultHoldBytesRatio = 0.50
)

// MinRetentionFor는 스트림의 min_retention 기본값이다.
// **streams.md §5의 미결정 S3을 여기서 결정한다.**
//
// min_retention은 보관 목표가 아니라 **바닥값**이다. 재시작한 소비자가 되돌릴
// 구간이 남아 있도록 보장하는 것이 전부다. 천장은 바이트 한도가 정한다:
// tmpfs는 유입량 기준 3분 남짓만 담으므로(docs/architecture.md §4.3) 거기 있는
// 세그먼트는 이 바닥값이 지나기 훨씬 전에 디스크로 spill되고, 디스크 4~12시간
// 목표는 data.journal.spill_max_bytes가 맞춘다. 강제 삭제는 이 바닥값을 아예
// 무시한다 (streams.md §3.2).
//
// 결정한 값:
//
//	received  10m  유입이 많다. 바닥값은 소비자 재시작을 버티면 충분하다
//	event      1h  알람·인시던트·감사로그. 양이 적어 길게 잡아도 싸다
//
// 설정 키는 data.journal.min_retention(전역)과
// data.journal.streams.<stream>.min_retention(스트림별 우선)이다.
func MinRetentionFor(stream string) time.Duration {
	if stream == format.StreamEvent {
		return 1 * time.Hour
	}
	return 10 * time.Minute
}

// RequiredConsumersFor는 스트림의 일반 삭제를 막는 **필수 소비자**다 (streams.md §2).
//
// event 스트림에서 archive가 필수인지는 미결정 S1이다(아카이브 설계와 함께
// 단계 2에서 정한다). 그래서 여기서는 필수로 넣지 않는다. 아직 아무도 돌리지
// 않는 소비자를 필수로 두면 삭제가 영원히 멈춘다. received의 archive도 같은 이유로
// offset 파일이 생기기 전에는 삭제를 막지 않는다(streams.md §3.1 조건 2 예외, C9 —
// requiredConsumerFloorLocked).
func RequiredConsumersFor(stream string) []string {
	if stream == format.StreamEvent {
		return []string{format.ConsumerStore}
	}
	return []string{format.ConsumerStore, format.ConsumerArchive}
}

// Config는 스트림 하나를 기술한다. 0 값인 필드는 문서화된 기본값을 받으므로
// Root와 Stream만 채우면 쓸 수 있다.
//
// 모든 필드가 data.journal.* 설정 키에 대응한다 (ADR-0008). LoadConfig가 그
// 키들로 Config를 만들고, 키 이름은 settings.go에 있다.
type Config struct {
	// Root는 <stream>/을 담는 디렉터리다. performance 모드에서는 tmpfs
	// (/dev/shm/...), durable 모드에서는 디스크다.
	Root string

	// SpillRoot는 performance 모드에서 sealed 세그먼트가 옮겨 갈 디스크
	// 디렉터리다. 그 모드에서는 필수이고 durable 모드에서는 쓰지 않는다.
	SpillRoot string

	// Stream은 "received" 또는 "event"다 (streams.md §1).
	Stream string

	Mode Mode

	// PreviousRoot는 모드를 바꾸기 전 root다(data.journal.previous_root). MigrateMode만 읽는다 — writer·reader는 쓰지
	// 않는다. performance → durable에서 옛 tmpfs 자리를 알려 주는 데 필요하다(durable 설정에는 그 자리가 없다).
	// durable → performance는 비워 두어도 된다: 옛 root가 새 SpillRoot라고 본다(docs/poc/journal-mode-compare.md §5.3).
	PreviousRoot string

	// PreviousSpillRoot는 performance → durable에서 새 Root가 옛 spill_root가 아닐 때 옛 spill_root다
	// (data.journal.previous_spill_root). MigrateMode가 그 세그먼트도 새 Root로 옮긴다. 비우면 Root가 옛 spill_root여야 한다.
	PreviousSpillRoot string

	// SegmentBytes는 세그먼트 사전 할당 크기(file_size_target)다.
	SegmentBytes int64

	// BlockBytes는 목표 (압축 전) 블록 크기(block_bytes_target)로 64KiB~1MiB다.
	// 압축 단위이기도 하다.
	BlockBytes int

	// WriteAlignBytes는 블록 시작을 정렬한다. RAID stripe 크기의 배수로 맞추면
	// 현재 어플라이언스(SATA HDD RAID 5)의 작은 쓰기 패널티를 피할 수 있다
	// (docs/architecture.md §4.3 디스크 고려사항).
	WriteAlignBytes uint32

	// Compression은 새 블록의 코덱이다.
	//
	// 줄어들지 않은 블록은 이 값과 무관하게 비압축으로 저장하고, reader는 블록마다
	// 자기 헤더를 따르므로 이 값을 바꿔도 기존 세그먼트는 그대로 읽힌다
	// (segment-format.md §4.4).
	//
	// **Go 제로값은 none이지만 설정에서 온 기본값은 LZ4다**(LoadConfig). 제로값이
	// 곧 none이라 withDefaults()가 "미설정"을 알아볼 수 없기 때문이다. Config를
	// 손으로 만드는 쪽(테스트, 라이브러리 사용자)은 이 칸을 직접 정한다.
	Compression format.Compression

	// MaxRecordBytes는 record_len 상한이다. 읽기 쪽에서는 손상된 길이로 큰
	// 메모리를 잡지 않기 위한 방어선이다.
	MaxRecordBytes int

	// CommitInterval·CommitBytes가 group commit을 움직인다. 간격이 지나거나
	// 지속되지 않은 바이트가 그만큼 쌓이면 sync한다.
	CommitInterval time.Duration
	CommitBytes    int64

	// PollInterval은 reader가 head를 다시 읽는 간격이다.
	PollInterval time.Duration

	// MinRetention은 MinRetentionFor(Stream)을 덮어쓴다 (미결정 S3).
	MinRetention time.Duration

	// RetentionInterval은 writer가 spill·삭제를 돌리는 간격이다.
	RetentionInterval time.Duration

	// PrimaryMaxBytes는 Root 안에서 이 스트림이 쓸 수 있는 바이트 한도다.
	// 0이면 파일시스템 전체 용량을 본다 — journal 전용 tmpfs 마운트라면 그게 맞다.
	// 한도를 주면 테스트와 공유 디스크에서 결정적으로 동작한다.
	PrimaryMaxBytes int64

	// SpillMaxBytes는 SpillRoot 안에서의 한도다. 0이면 파일시스템 용량을 본다.
	// 디스크 보관 4~12시간 목표는 이 값으로 맞춘다 (docs/architecture.md §4.3).
	SpillMaxBytes int64

	// SpillHighRatio에서 spill을 시작하고 SpillLowRatio에서 멈춘다
	// (streams.md §3.2: 70%, 50%).
	SpillHighRatio float64
	SpillLowRatio  float64

	// HoldMaxAge는 보류 소비자가 세그먼트를 붙잡을 수 있는 최대 시간이다(sealed 시각 기준, streams.md §3.4). 0이면
	// DefaultHoldMaxAge.
	HoldMaxAge time.Duration

	// HoldMaxBytes는 보류 바이트 한도다(streams.md §3.4). 0이면 보류 세그먼트가 놓이는 위치(performance: spill,
	// durable: primary)의 바이트 한도의 DefaultHoldBytesRatio다. 그 한도도 0이면 그 파일시스템 용량의 비율이다.
	HoldMaxBytes int64

	// RequiredConsumers는 RequiredConsumersFor(Stream)을 덮어쓴다.
	// 일반 삭제를 막는 소비자들이다. 멈춘 **선택** 소비자는 세그먼트를 붙잡지 못한다.
	RequiredConsumers []string

	// Logger는 명세가 요구하는 경고를 받는다: 버린 꼬리, 강제 삭제, 되돌린 소비자
	// offset, 건너뛴 레코드. nil이면 slog.Default()를 쓴다.
	Logger *slog.Logger

	// Now는 시계다. 보관 테스트가 실제로 기다리지 않게 하려고 주입할 수 있다.
	Now func() time.Time

	// GenerationRand는 새 세대 ID(segment-format.md §8.1)를 만들 난수원이다. nil이면 crypto/rand. 시험 고정본처럼
	// 바이트가 정해져야 하는 곳만 바꾼다 — 운영에서 바꾸면 세대가 겹쳐 멱등 키가 다시 부딪친다.
	GenerationRand io.Reader
}

func (c *Config) withDefaults() {
	if c.Mode == "" {
		c.Mode = ModePerformance
	}
	if c.SegmentBytes == 0 {
		c.SegmentBytes = format.DefaultSegmentBytes
	}
	if c.BlockBytes == 0 {
		c.BlockBytes = format.DefaultBlockBytes
	}
	if c.WriteAlignBytes == 0 {
		c.WriteAlignBytes = format.DefaultWriteAlignBytes
	}
	if c.MaxRecordBytes == 0 {
		c.MaxRecordBytes = format.DefaultMaxRecordBytes
	}
	if c.CommitInterval == 0 {
		c.CommitInterval = DefaultCommitInterval
	}
	if c.CommitBytes == 0 {
		c.CommitBytes = DefaultCommitBytes
	}
	if c.PollInterval == 0 {
		c.PollInterval = DefaultPollInterval
	}
	if c.RetentionInterval == 0 {
		c.RetentionInterval = DefaultRetentionInterval
	}
	if c.MinRetention == 0 {
		c.MinRetention = MinRetentionFor(c.Stream)
	}
	if c.SpillHighRatio == 0 {
		c.SpillHighRatio = DefaultSpillHighRatio
	}
	if c.SpillLowRatio == 0 {
		c.SpillLowRatio = DefaultSpillLowRatio
	}
	if c.RequiredConsumers == nil {
		c.RequiredConsumers = RequiredConsumersFor(c.Stream)
	}
	if c.HoldMaxAge == 0 {
		c.HoldMaxAge = DefaultHoldMaxAge
	}
	if c.Logger == nil {
		c.Logger = slog.Default()
	}
	if c.Now == nil {
		c.Now = time.Now
	}
}

// validate는 파일을 만들기 전에 설정을 거른다.
// 오류 메시지에 설정 키 이름을 넣어서 운영자가 어디를 고칠지 바로 알게 한다.
func (c *Config) validate() error {
	if c.Root == "" {
		return fmt.Errorf("journal: %s가 필요하다", KeyRoot)
	}
	if err := format.ValidateStreamName(c.Stream); err != nil {
		return err
	}
	switch c.Mode {
	case ModePerformance:
		if c.SpillRoot == "" {
			return fmt.Errorf("journal: %s 모드에서는 %s가 필요하다", ModePerformance, KeySpillRoot)
		}
		if c.SpillRoot == c.Root {
			// 같으면 spill이 자기 자신으로 복사하다 원본을 지운다.
			return fmt.Errorf("journal: %s와 %s는 달라야 한다", KeyRoot, KeySpillRoot)
		}
	case ModeDurable:
		// spill 위치가 없다. 이 모드에서는 SpillRoot를 쓰지 않는다.
	default:
		return fmt.Errorf("journal: %s=%q는 %q 또는 %q여야 한다", KeyMode, c.Mode, ModePerformance, ModeDurable)
	}
	if c.BlockBytes < format.MinBlockBytes || c.BlockBytes > format.MaxBlockBytes {
		return fmt.Errorf("journal: %s=%d는 %d과 %d 사이여야 한다 (docs/architecture.md §4.3)",
			KeyBlockBytes, c.BlockBytes, format.MinBlockBytes, format.MaxBlockBytes)
	}
	if !format.ValidWriteAlign(c.WriteAlignBytes) {
		return fmt.Errorf("journal: %s=%d는 8의 배수인 2의 거듭제곱이어야 한다",
			KeyWriteAlignBytes, c.WriteAlignBytes)
	}
	if c.MaxRecordBytes < 1 || c.MaxRecordBytes > format.DefaultMaxRecordBytes {
		return fmt.Errorf("journal: %s=%d는 1과 %d 사이여야 한다 (segment-format.md §7)",
			KeyMaxRecordBytes, c.MaxRecordBytes, format.DefaultMaxRecordBytes)
	}
	switch c.Compression {
	case format.CompressionNone, format.CompressionLZ4:
	case format.CompressionZstd:
		// 형식은 2를 zstd로 예약하지만 v0 구현은 Go·Java 모두 none과 lz4만 한다.
		// 여기서 zstd를 쓰면 Java reader가 거부해야 하는 세그먼트가 만들어진다 —
		// 이 흐름이 막으려는 바로 그 언어 호환 파손이다.
		return fmt.Errorf("journal: %s=zstd는 v0에 구현되지 않았다. none 또는 lz4를 쓴다", KeyCompression)
	default:
		return fmt.Errorf("journal: %s=%d는 모르는 값이다", KeyCompression, uint8(c.Compression))
	}
	// 세그먼트는 적어도 헤더 + 최악 크기 블록 하나 + 꼬리를 담아야 한다.
	// 그러지 못하면 첫 블록부터 쓸 자리가 없어 writer가 앞으로 나아가지 못한다.
	minSegment := int64(format.SegmentHeaderLen) +
		format.Align(int64(format.BlockHeaderLen+c.maxBlockPayload()), c.WriteAlignBytes) +
		int64(format.SegmentFooterLen)
	if c.SegmentBytes < minSegment {
		return fmt.Errorf("journal: %s=%d는 블록 하나를 담기에 작다. 최소 %d 필요",
			KeySegmentBytes, c.SegmentBytes, minSegment)
	}
	if c.SpillHighRatio <= 0 || c.SpillHighRatio > 1 {
		return fmt.Errorf("journal: %s=%g는 (0, 1] 범위여야 한다", KeySpillHighRatio, c.SpillHighRatio)
	}
	if c.SpillLowRatio <= 0 || c.SpillLowRatio >= c.SpillHighRatio {
		return fmt.Errorf("journal: %s=%g는 (0, %s=%g) 범위여야 한다",
			KeySpillLowRatio, c.SpillLowRatio, KeySpillHighRatio, c.SpillHighRatio)
	}
	if c.PrimaryMaxBytes < 0 || c.SpillMaxBytes < 0 || c.HoldMaxBytes < 0 {
		return fmt.Errorf("journal: %s·%s·%s는 음수일 수 없다", KeyPrimaryMaxBytes, KeySpillMaxBytes, KeyHoldMaxBytes)
	}
	if c.HoldMaxAge < 0 {
		return fmt.Errorf("journal: %s는 음수일 수 없다", KeyHoldMaxAge)
	}
	for _, name := range c.RequiredConsumers {
		if err := format.ValidateConsumerName(name); err != nil {
			return err
		}
	}
	return nil
}

// maxBlockPayload는 블록이 담을 수 있는 가장 큰 압축 전 payload다.
// 목표 블록 크기이거나, 목표보다 큰 레코드가 혼자 블록을 차지하는 경우다
// (segment-format.md §4.3: 레코드를 쪼개지 않는다).
func (c *Config) maxBlockPayload() int {
	if n := c.MaxRecordBytes + format.RecordFrameLen; n > c.BlockBytes {
		return n
	}
	return c.BlockBytes
}

// prepared는 기본값을 채우고 검증한 복사본을 돌려준다.
// Config는 값 타입이므로 호출자가 넘긴 설정은 바뀌지 않는다.
func (c Config) prepared() (Config, error) {
	c.withDefaults()
	if err := c.validate(); err != nil {
		return Config{}, err
	}
	return c, nil
}
