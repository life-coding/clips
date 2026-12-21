// data.journal.* 설정 키 이름과 그 키들로 Config를 만드는 로더.
// 네임스페이스 규칙은 ADR-0008(설정 키는 계층·도메인 네임스페이스)이고,
// 형식에 영향을 주는 키는 spec/journal/segment-format.md §7.1이 이미 제시한다.
//
// **최종 키 목록은 이 작업(C1)이 확정한다**(§7.1). 이 파일이 그 목록이다.
package journal

import (
	"fmt"
	"strconv"
	"strings"
	"time"

	"github.com/life-coding/clips/journal/go/format"
)

// KeyPrefix는 모든 journal 설정 키의 앞머리다 (ADR-0008).
// 제품명(clips)을 쓰지 않는다 — 공통 모듈의 설정 키이기 때문이다.
const KeyPrefix = "data.journal."

// 설정 키. segment-format.md §7.1이 형식에 영향을 주는 다섯 개를 이미 정했고
// (segment_bytes, block_bytes, write_align_bytes, compression, max_record_bytes),
// 나머지는 C1이 추가한 동작 키다.
const (
	KeyRoot      = KeyPrefix + "root"
	KeySpillRoot = KeyPrefix + "spill_root"
	KeyMode      = KeyPrefix + "mode"

	// KeyPreviousRoot는 모드를 바꾸기 전 root다. ingest가 시작 때 옛 모드 자리에 남은 상태를 옮기는 데만 쓴다(MigrateMode, C10).
	KeyPreviousRoot = KeyPrefix + "previous_root"
	// KeyPreviousSpillRoot는 performance → durable에서 새 root가 옛 spill_root가 아닐 때 옛 spill_root다(MigrateMode, C10).
	KeyPreviousSpillRoot = KeyPrefix + "previous_spill_root"

	// 형식에 영향을 주는 키 (segment-format.md §7.1)
	KeySegmentBytes    = KeyPrefix + "segment_bytes"
	KeyBlockBytes      = KeyPrefix + "block_bytes"
	KeyWriteAlignBytes = KeyPrefix + "write_align_bytes"
	KeyCompression     = KeyPrefix + "compression"
	KeyMaxRecordBytes  = KeyPrefix + "max_record_bytes"

	// 동작 키
	KeyCommitInterval    = KeyPrefix + "commit_interval"
	KeyCommitBytes       = KeyPrefix + "commit_bytes"
	KeyPollInterval      = KeyPrefix + "poll_interval"
	KeyRetentionInterval = KeyPrefix + "retention_interval"

	// 보관 키. KeyMinRetention은 전역 기본값이고,
	// MinRetentionKeyFor(stream)이 스트림별로 덮어쓴다 (미결정 S3).
	KeyMinRetention = KeyPrefix + "min_retention"

	// 공간 한도와 spill 임계값 (streams.md §3.2)
	KeyPrimaryMaxBytes = KeyPrefix + "primary_max_bytes"
	KeySpillMaxBytes   = KeyPrefix + "spill_max_bytes"
	KeySpillHighRatio  = KeyPrefix + "spill_high_ratio"
	KeySpillLowRatio   = KeyPrefix + "spill_low_ratio"

	KeyRequiredConsumers = KeyPrefix + "required_consumers"

	// 보류 소비자 한도 (streams.md §3.4, FW-D1). 전역 키이고, HoldMaxAgeKeyFor·HoldMaxBytesKeyFor가 스트림별로 덮어쓴다.
	KeyHoldMaxAge   = KeyPrefix + "hold_max_age"
	KeyHoldMaxBytes = KeyPrefix + "hold_max_bytes"
)

// KeyStreamsPrefix는 스트림별 덮어쓰기 키의 앞머리다:
// data.journal.streams.<stream>.<키>
const KeyStreamsPrefix = KeyPrefix + "streams."

// MinRetentionKeyFor는 스트림별 min_retention 키를 돌려준다.
// 미결정 S3이 요구한 "스트림별 min_retention 기본값과 설정 키"의 설정 키 쪽이다.
//
//	data.journal.streams.received.min_retention
//	data.journal.streams.event.min_retention
func MinRetentionKeyFor(stream string) string {
	return KeyStreamsPrefix + stream + ".min_retention"
}

// HoldMaxAgeKeyFor·HoldMaxBytesKeyFor는 스트림별 보류 한도 키다(streams.md §3.4):
//
//	data.journal.streams.<stream>.hold_max_age
//	data.journal.streams.<stream>.hold_max_bytes
func HoldMaxAgeKeyFor(stream string) string   { return KeyStreamsPrefix + stream + ".hold_max_age" }
func HoldMaxBytesKeyFor(stream string) string { return KeyStreamsPrefix + stream + ".hold_max_bytes" }

// LoadConfig는 설정 맵에서 스트림 하나의 Config를 만든다.
//
// 없는 키는 기본값이 된다. 모르는 키는 **조용히 무시한다** — 이 맵은 보통 다른
// 도메인(data.store.*, data.ingest.*)의 키까지 들어 있는 전체 설정이기 때문이다.
// 다만 data.journal.* 앞머리를 가진 키 중 이 목록에 없는 것은 오타일 가능성이
// 크므로 오류로 돌려준다.
//
// 값 형식: 기간은 Go 기간 문자열("200ms", "10m", "1h"), 바이트는 정수 또는
// 단위 접미어("256MiB", "8MB"), 압축은 "none"·"lz4", 소비자 목록은 쉼표 구분이다.
//
// 돌려준 Config는 기본값이 채워지고 검증까지 끝난 상태다.
func LoadConfig(stream string, settings map[string]string) (Config, error) {
	cfg := Config{Stream: stream}

	if err := checkUnknownKeys(stream, settings); err != nil {
		return Config{}, err
	}

	get := func(key string) (string, bool) {
		v, ok := settings[key]
		if !ok {
			return "", false
		}
		v = strings.TrimSpace(v)
		return v, v != ""
	}

	if v, ok := get(KeyRoot); ok {
		cfg.Root = v
	}
	if v, ok := get(KeySpillRoot); ok {
		cfg.SpillRoot = v
	}
	if v, ok := get(KeyMode); ok {
		cfg.Mode = Mode(v)
	}
	if v, ok := get(KeyPreviousRoot); ok {
		cfg.PreviousRoot = v
	}
	if v, ok := get(KeyPreviousSpillRoot); ok {
		cfg.PreviousSpillRoot = v
	}

	var err error
	if cfg.SegmentBytes, err = optBytes(settings, KeySegmentBytes, 0); err != nil {
		return Config{}, err
	}
	var blockBytes int64
	if blockBytes, err = optBytes(settings, KeyBlockBytes, 0); err != nil {
		return Config{}, err
	}
	cfg.BlockBytes = int(blockBytes)
	var align int64
	if align, err = optBytes(settings, KeyWriteAlignBytes, 0); err != nil {
		return Config{}, err
	}
	// u32 칸에 들어가야 한다 (세그먼트 헤더 off 36, §4.1).
	if align < 0 || align > 1<<31 {
		return Config{}, fmt.Errorf("journal: %s=%d는 u32 범위를 넘는다", KeyWriteAlignBytes, align)
	}
	cfg.WriteAlignBytes = uint32(align)
	var maxRecord int64
	if maxRecord, err = optBytes(settings, KeyMaxRecordBytes, 0); err != nil {
		return Config{}, err
	}
	cfg.MaxRecordBytes = int(maxRecord)

	// 압축 기본값은 LZ4다. 이 기본값이 withDefaults()가 아니라 여기 있는 이유는
	// format.CompressionNone이 0, 즉 Go 제로값이라 "설정하지 않았다"와 "none을 달라"를
	// Config 칸만 보고 가를 수 없기 때문이다. 키가 있는지로 가르는 여기가 유일한 자리다.
	// 비압축이 필요하면 data.journal.compression=none을 명시한다.
	cfg.Compression = format.CompressionLZ4
	if v, ok := get(KeyCompression); ok {
		if cfg.Compression, err = parseCompression(v); err != nil {
			return Config{}, err
		}
	}

	if cfg.CommitInterval, err = optDuration(settings, KeyCommitInterval); err != nil {
		return Config{}, err
	}
	if cfg.CommitBytes, err = optBytes(settings, KeyCommitBytes, 0); err != nil {
		return Config{}, err
	}
	if cfg.PollInterval, err = optDuration(settings, KeyPollInterval); err != nil {
		return Config{}, err
	}
	if cfg.RetentionInterval, err = optDuration(settings, KeyRetentionInterval); err != nil {
		return Config{}, err
	}

	// 스트림별 min_retention이 전역보다 우선한다 (미결정 S3).
	if cfg.MinRetention, err = optDuration(settings, KeyMinRetention); err != nil {
		return Config{}, err
	}
	streamKey := MinRetentionKeyFor(stream)
	if _, ok := get(streamKey); ok {
		if cfg.MinRetention, err = optDuration(settings, streamKey); err != nil {
			return Config{}, err
		}
	}

	// 스트림별 보류 한도가 전역보다 우선한다 (streams.md §3.4).
	if cfg.HoldMaxAge, err = optDuration(settings, KeyHoldMaxAge); err != nil {
		return Config{}, err
	}
	if _, ok := get(HoldMaxAgeKeyFor(stream)); ok {
		if cfg.HoldMaxAge, err = optDuration(settings, HoldMaxAgeKeyFor(stream)); err != nil {
			return Config{}, err
		}
	}
	if cfg.HoldMaxBytes, err = optBytes(settings, KeyHoldMaxBytes, 0); err != nil {
		return Config{}, err
	}
	if _, ok := get(HoldMaxBytesKeyFor(stream)); ok {
		if cfg.HoldMaxBytes, err = optBytes(settings, HoldMaxBytesKeyFor(stream), 0); err != nil {
			return Config{}, err
		}
	}

	if cfg.PrimaryMaxBytes, err = optBytes(settings, KeyPrimaryMaxBytes, 0); err != nil {
		return Config{}, err
	}
	if cfg.SpillMaxBytes, err = optBytes(settings, KeySpillMaxBytes, 0); err != nil {
		return Config{}, err
	}
	if cfg.SpillHighRatio, err = optFloat(settings, KeySpillHighRatio); err != nil {
		return Config{}, err
	}
	if cfg.SpillLowRatio, err = optFloat(settings, KeySpillLowRatio); err != nil {
		return Config{}, err
	}

	if v, ok := get(KeyRequiredConsumers); ok {
		names := strings.Split(v, ",")
		// 빈 목록("")과 "키 없음"은 다르다. 전자는 "필수 소비자 없음"이고
		// 그래야 아무도 붙지 않은 스트림에서 삭제가 돈다.
		cfg.RequiredConsumers = make([]string, 0, len(names))
		for _, name := range names {
			name = strings.TrimSpace(name)
			if name == "" {
				continue
			}
			cfg.RequiredConsumers = append(cfg.RequiredConsumers, name)
		}
	}

	return cfg.prepared()
}

// knownKeys는 전역 키 전부다. 오타를 잡기 위한 허용 목록이다.
func knownKeys() []string {
	return []string{
		KeyRoot, KeySpillRoot, KeyMode, KeyPreviousRoot, KeyPreviousSpillRoot,
		KeySegmentBytes, KeyBlockBytes, KeyWriteAlignBytes, KeyCompression, KeyMaxRecordBytes,
		KeyCommitInterval, KeyCommitBytes, KeyPollInterval, KeyRetentionInterval,
		KeyMinRetention,
		KeyPrimaryMaxBytes, KeySpillMaxBytes, KeySpillHighRatio, KeySpillLowRatio,
		KeyRequiredConsumers,
		KeyHoldMaxAge, KeyHoldMaxBytes,
	}
}

// checkUnknownKeys는 data.journal.* 앞머리를 가진 모르는 키를 오류로 만든다.
// 오타난 설정 키가 조용히 무시되면 운영자는 값을 바꿨다고 믿는데 동작은 그대로다.
func checkUnknownKeys(stream string, settings map[string]string) error {
	known := make(map[string]bool, len(knownKeys())+len(format.Streams()))
	for _, k := range knownKeys() {
		known[k] = true
	}
	// 스트림별 덮어쓰기 키는 정의된 모든 스트림에 대해 허용한다. 다른 스트림의
	// 키가 같은 맵에 있는 것은 정상이다.
	for _, s := range append(format.Streams(), stream) {
		known[MinRetentionKeyFor(s)] = true
		known[HoldMaxAgeKeyFor(s)] = true
		known[HoldMaxBytesKeyFor(s)] = true
	}

	for key := range settings {
		if !strings.HasPrefix(key, KeyPrefix) || known[key] {
			continue
		}
		return fmt.Errorf("journal: 모르는 설정 키 %q (오타인가? 목록은 journal/README.md)", key)
	}
	return nil
}

func parseCompression(v string) (format.Compression, error) {
	switch v {
	case "none":
		return format.CompressionNone, nil
	case "lz4":
		return format.CompressionLZ4, nil
	case "zstd":
		// 형식에는 있지만 v0 구현에는 없다. validate가 같은 이유로 거절한다.
		return format.CompressionZstd, nil
	default:
		return 0, fmt.Errorf("journal: %s=%q는 모르는 값이다. none 또는 lz4", KeyCompression, v)
	}
}

func optDuration(settings map[string]string, key string) (time.Duration, error) {
	v, ok := settings[key]
	if v = strings.TrimSpace(v); !ok || v == "" {
		return 0, nil
	}
	d, err := time.ParseDuration(v)
	if err != nil {
		return 0, fmt.Errorf("journal: %s=%q 기간 해석 실패: %w", key, v, err)
	}
	if d < 0 {
		return 0, fmt.Errorf("journal: %s=%q는 음수일 수 없다", key, v)
	}
	return d, nil
}

func optFloat(settings map[string]string, key string) (float64, error) {
	v, ok := settings[key]
	if v = strings.TrimSpace(v); !ok || v == "" {
		return 0, nil
	}
	f, err := strconv.ParseFloat(v, 64)
	if err != nil {
		return 0, fmt.Errorf("journal: %s=%q 실수 해석 실패: %w", key, v, err)
	}
	return f, nil
}

// byteUnits는 바이트 값의 단위 접미어다. 긴 접미어가 먼저 와야 "MiB"가 "B"로
// 잘리지 않는다.
var byteUnits = []struct {
	suffix string
	factor int64
}{
	{"KiB", 1 << 10}, {"MiB", 1 << 20}, {"GiB", 1 << 30}, {"TiB", 1 << 40},
	{"KB", 1000}, {"MB", 1000 * 1000}, {"GB", 1000 * 1000 * 1000}, {"TB", 1000 * 1000 * 1000 * 1000},
	{"B", 1},
}

// optBytes는 바이트 값을 읽는다. 키가 없거나 비면 fallback을 돌려준다.
//
// 오버플로를 검사한다: 설정은 신뢰할 수 있는 입력이지만, "9999999999GiB"가
// 음수 크기로 둘러싸여 사전 할당에 들어가면 진단하기 어려운 고장이 된다.
func optBytes(settings map[string]string, key string, fallback int64) (int64, error) {
	raw, ok := settings[key]
	if raw = strings.TrimSpace(raw); !ok || raw == "" {
		return fallback, nil
	}
	num, factor := raw, int64(1)
	for _, u := range byteUnits {
		if rest, found := strings.CutSuffix(raw, u.suffix); found {
			num, factor = strings.TrimSpace(rest), u.factor
			break
		}
	}
	n, err := strconv.ParseInt(num, 10, 64)
	if err != nil {
		return 0, fmt.Errorf("journal: %s=%q 바이트 해석 실패: %w", key, raw, err)
	}
	if n < 0 {
		return 0, fmt.Errorf("journal: %s=%q는 음수일 수 없다", key, raw)
	}
	if factor != 1 && n > (1<<62)/factor {
		return 0, fmt.Errorf("journal: %s=%q가 너무 크다", key, raw)
	}
	return n * factor, nil
}
