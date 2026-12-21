// reader 옵션: 읽기 한도(read_limit)와 범위 초과 처리(on_out_of_range), 잃은 구간 알림.
// 기준: spec/journal/streams.md §2.1 (read_limit, S23 AL-D19), §3.5 (skip·잃은 구간, FW-D2·S5 결정)
package journal

import (
	"errors"
	"fmt"
	"os"
	"strings"

	"github.com/life-coding/clips/journal/go/format"
)

// ReadLimit은 reader가 어디까지 읽는지다(streams.md §2.1).
type ReadLimit string

const (
	// ReadLimitHead는 지속된 위치(head)까지 읽는다. 기본값이고 realtime 밖의 모든 소비자가 쓴다.
	ReadLimitHead ReadLimit = "head"
	// ReadLimitWritten은 쓰인 위치(written, segment-format.md §8.2)까지 읽는다. fsync를 기다리지 않는 대신 전원·OS 장애 때
	// 이미 읽은 레코드가 사라질 수 있다(AL-D19). **realtime만** 쓸 수 있고 realtime의 기본값이다.
	ReadLimitWritten ReadLimit = "written"
)

// OutOfRange는 다음에 읽을 offset이 지워진 구간일 때 할 일이다(streams.md §3.5).
type OutOfRange string

const (
	// OutOfRangeError는 ErrOffsetOutOfRange로 멈춘다. 기본값이다 — store·archive가 조용히 건너뛰면 유실이 숨는다.
	OutOfRangeError OutOfRange = "error"
	// OutOfRangeSkip은 가장 오래된 위치로 건너뛰고 잃은 구간을 *GapError로 한 번 알린다. forward-*와 realtime만 쓸 수 있고
	// 두 소비자의 기본값이다.
	OutOfRangeSkip OutOfRange = "skip"
)

// forwardConsumerPrefix는 보류 소비자(streams.md §3.4)이자 skip 허용 소비자의 이름 앞머리다.
const forwardConsumerPrefix = "forward-"

// isForwardConsumer는 소비자 이름이 forward-<대상>인지 본다(streams.md §2).
func isForwardConsumer(name string) bool { return strings.HasPrefix(name, forwardConsumerPrefix) }

// defaultReadLimitFor·defaultOutOfRangeFor는 streams.md §2 소비자 표의 기본값이다.
func defaultReadLimitFor(consumer string) ReadLimit {
	if consumer == format.ConsumerRealtime {
		return ReadLimitWritten
	}
	return ReadLimitHead
}

func defaultOutOfRangeFor(consumer string) OutOfRange {
	if consumer == format.ConsumerRealtime || isForwardConsumer(consumer) {
		return OutOfRangeSkip
	}
	return OutOfRangeError
}

// resolveReaderOptions는 빈 옵션에 기본값을 채우고, 소비자 이름이 허용하지 않는 옵션이면 **열기를 거부**한다.
// 설정 실수가 조용한 중복·유실이 되지 않게 하려는 것이다(streams.md §2.1·§3.5).
func resolveReaderOptions(rc ReaderConfig) (ReadLimit, OutOfRange, error) {
	limit := rc.ReadLimit
	if limit == "" {
		limit = defaultReadLimitFor(rc.Consumer)
	}
	switch limit {
	case ReadLimitHead:
	case ReadLimitWritten:
		if rc.Consumer != format.ConsumerRealtime {
			return "", "", fmt.Errorf("journal: 소비자 %q는 read_limit=written을 쓸 수 없다(realtime만, streams.md §2.1)", rc.Consumer)
		}
	default:
		return "", "", fmt.Errorf("journal: 모르는 read_limit %q (head 또는 written)", limit)
	}
	oor := rc.OnOutOfRange
	if oor == "" {
		oor = defaultOutOfRangeFor(rc.Consumer)
	}
	switch oor {
	case OutOfRangeError:
	case OutOfRangeSkip:
		if rc.Consumer != format.ConsumerRealtime && !isForwardConsumer(rc.Consumer) {
			return "", "", fmt.Errorf("journal: 소비자 %q는 on_out_of_range=skip을 쓸 수 없다(forward-*·realtime만, streams.md §3.5)", rc.Consumer)
		}
	default:
		return "", "", fmt.Errorf("journal: 모르는 on_out_of_range %q (error 또는 skip)", oor)
	}
	return limit, oor, nil
}

// Gap은 잃은 구간 알림이다(streams.md §3.5 "잃은 구간 알림의 내용").
//
// 소비자는 이것을 기록(지표·server 보고)한 **뒤** ToOffset을 커밋한다. reader는 스스로 커밋하지 않는다. 그 전에 죽으면
// 다시 열 때 같은 구간을 다시 받는다(ToOffset은 그사이 더 지워졌으면 커진다) — 소비자는 (Stream, Generation, FromOffset)으로
// 중복을 합친다.
type Gap struct {
	Stream   string
	Consumer string
	// Generation은 스트림 세대다. GenerationKnown이 false면 세대 파일을 못 읽었다(값은 0).
	Generation      format.Generation
	GenerationKnown bool
	// FromOffset은 잃은 첫 offset(건너뛰기 전 읽기 위치), ToOffset은 다시 읽기 시작하는 offset(배타적)이다.
	FromOffset uint64
	ToOffset   uint64
	// RecordCount는 ToOffset − FromOffset이다. Journal 레코드 수로는 정확하나 "못 보낸·평가 못 한 건수"로는 상한이다.
	RecordCount uint64
	// FromTimeUS는 그 소비자 offset 파일의 last_event_time_us(근사, 0이면 모른다), ToTimeUS는 다시 읽기 시작한 세그먼트
	// 첫 블록의 min_event_time_us(근사, 0이면 모른다), DetectedTimeUS는 reader가 알아챈 시각이다.
	FromTimeUS     int64
	ToTimeUS       int64
	DetectedTimeUS int64
}

// GapError는 OutOfRangeSkip reader의 Next가 레코드 대신 돌려주는 잃은 구간 알림이다.
//
// errors.Is(err, ErrOffsetOutOfRange)가 참이다 — skip을 모르는 옛 호출자(범위 초과 오류를 보고 스스로 건너뛰던 forwarder)도
// 그대로 동작하게 하려는 것이다. 돌려줄 때 reader 위치는 이미 ToOffset이다. 다음 Next는 거기서부터 읽는다.
type GapError struct {
	Gap Gap
}

func (e *GapError) Error() string {
	return fmt.Sprintf("journal: 소비자 %q가 지워진 구간을 건너뛰었다: offset %d~%d (약 %d건)",
		e.Gap.Consumer, e.Gap.FromOffset, e.Gap.ToOffset, e.Gap.RecordCount)
}

// Is는 GapError를 ErrOffsetOutOfRange의 한 경우로 본다.
func (e *GapError) Is(target error) bool { return target == ErrOffsetOutOfRange }

// AsGap은 err가 잃은 구간 알림이면 그 내용을 돌려준다.
func AsGap(err error) (Gap, bool) {
	var ge *GapError
	if errors.As(err, &ge) {
		return ge.Gap, true
	}
	return Gap{}, false
}

// skipToEarliest는 읽기 위치를 가장 오래된 base_offset으로 옮기고 잃은 구간 알림을 만든다(streams.md §3.5 동작).
// from은 건너뛰기 전 읽기 위치다. 커밋하지 않는다 — 소비자가 기록한 뒤 커밋한다.
func (r *StreamReader) skipToEarliest(from uint64) (*GapError, error) {
	segments, err := r.lay.listSegments()
	if err != nil {
		return nil, err
	}
	to := r.head.NextOffset
	if len(segments) > 0 {
		to = segments[0].baseOffset
	}
	if to < from {
		// 호출 사이에 상황이 바뀌어(새 writer 등) 더는 범위 밖이 아니다. 건너뛸 것이 없다.
		to = from
	}
	gap := Gap{
		Stream:         r.cfg.Stream,
		Consumer:       r.consumer,
		FromOffset:     from,
		ToOffset:       to,
		RecordCount:    to - from,
		DetectedTimeUS: r.cfg.Now().UnixMicro(),
	}
	if g, gerr := readGeneration(r.lay); gerr == nil {
		gap.Generation, gap.GenerationKnown = g, true
	}
	// from_time_us는 offset 파일의 last_event_time_us다(근사, §3.5). 못 읽으면 0(모른다) — 알림을 막지 않는다.
	if off, found, oerr := r.offsets.readConsumer(r.consumer); oerr == nil && found {
		gap.FromTimeUS = off.LastEventTimeUS
	}
	if len(segments) > 0 {
		gap.ToTimeUS = firstBlockMinEventTimeUS(r.lay, segments[0])
	}

	if err := r.closeSegment(); err != nil {
		return nil, err
	}
	r.nextReadOffset = to
	r.hasCurrent = false
	r.blockRecordCount, r.blockRecordsRead, r.framePos = 0, 0, 0
	r.plainBuf = r.plainBuf[:0]
	r.log.Warn("지워진 구간을 건너뛰었다(잃은 구간)",
		"from_offset", gap.FromOffset, "to_offset", gap.ToOffset, "record_count", gap.RecordCount,
		"from_time_us", gap.FromTimeUS, "to_time_us", gap.ToTimeUS)
	return &GapError{Gap: gap}, nil
}

// firstBlockMinEventTimeUS는 세그먼트 첫 블록 헤더의 min_event_time_us다. .idx 첫 항목과 같은 값이다(.idx 항목은 블록
// 헤더를 옮겨 적는다, segment-format.md §5) — .idx가 없어도 되게 블록 헤더를 바로 읽는다. 못 읽으면 0(모른다).
func firstBlockMinEventTimeUS(lay layout, info segmentInfo) int64 {
	file, err := openFile(info.path, os.O_RDONLY, 0) //nolint:gosec // 세그먼트 파일명은 숫자로 생성·검증됨
	if err != nil {
		found, ferr := lay.findSegment(info.baseOffset) // 방금 spill됐을 수 있다
		if ferr != nil {
			return 0
		}
		if file, err = openFile(found.path, os.O_RDONLY, 0); err != nil { //nolint:gosec // 같음
			return 0
		}
	}
	// 읽기 전용 핸들이다. 쓴 것이 없어 Close가 알려줄 오류가 없다.
	defer file.Close() //nolint:errcheck // 읽기 전용 핸들
	var buf [format.BlockHeaderLen]byte
	if _, err := readFullAt(file, buf[:], format.SegmentHeaderLen); err != nil {
		return 0
	}
	var header format.BlockHeader
	if err := header.Unmarshal(buf[:]); err != nil {
		return 0
	}
	return header.MinEventTimeUS
}
