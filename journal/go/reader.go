// StreamReader: 소비자 하나가 스트림을 자기 속도로 읽는다.
// 기준: spec/journal/segment-format.md §8 (head까지만 읽는다), §9 (offset 커밋),
//
//	§2.1 (primary -> spill 순서로 찾기), §6 (손상 처리)
//
// **여기가 신뢰 경계의 나머지 절반이다**(앞 절반은 recovery.go). 블록 헤더의 길이
// 필드를 그대로 믿고 할당하지 않고, 압축 해제 크기에 상한을 둔다
// (docs/coding-rules.md §3.1).
package journal

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"time"

	"github.com/life-coding/clips/journal/go/format"
	"google.golang.org/protobuf/encoding/protowire"
	"google.golang.org/protobuf/proto"
)

// ReaderConfig는 소비자 하나의 읽기 설정이다.
type ReaderConfig struct {
	// Consumer는 소비자 이름이다. consumers/<name>.offset 파일 이름이 된다.
	// 문자 규칙은 [a-z0-9][a-z0-9_-]{0,63}이다 (streams.md §2).
	Consumer string

	// Start는 offset 파일이 **없을 때만** 쓰는 시작 위치다. 기본값은
	// streams.md §2의 소비자 표를 따른다: store·archive는 earliest,
	// realtime·forward-*는 latest. 비어 있으면 그 표에서 고른다.
	Start StartPosition

	// ReadLimit은 읽기 한도다(streams.md §2.1). 비어 있으면 소비자별 기본값(realtime=written, 나머지 head).
	// written은 realtime만 쓸 수 있다 — 다른 이름이면 OpenReader가 거부한다.
	ReadLimit ReadLimit

	// OnOutOfRange는 다음에 읽을 offset이 지워졌을 때 할 일이다(streams.md §3.5). 비어 있으면 소비자별 기본값
	// (forward-*·realtime=skip, 나머지 error). skip은 forward-*·realtime만 쓸 수 있다 — 다른 이름이면 OpenReader가 거부한다.
	OnOutOfRange OutOfRange
}

// defaultStartFor는 소비자 이름에서 기본 시작 위치를 고른다 (streams.md §2).
//
// 필수 소비자(store, archive)는 하나도 빠뜨리면 안 되므로 earliest다.
// 선택 소비자(realtime, forward-*)는 밀린 것을 따라잡는 것보다 지금을 보는 것이
// 중요하므로 latest다.
func defaultStartFor(consumer string) StartPosition {
	switch consumer {
	case format.ConsumerStore, format.ConsumerArchive:
		return StartEarliest
	default:
		return StartLatest
	}
}

// openSegment는 reader가 지금 읽고 있는 세그먼트다.
type openSegment struct {
	file   *os.File
	info   segmentInfo
	header format.SegmentHeader
	// index는 offset·시간 기준 탐색에 쓴다. 읽을 수 없으면 nil이고, 그때는
	// 블록을 앞에서부터 따라간다(파생 파일이므로 없어도 읽기는 된다).
	index *segmentIndex
	// sealed·footer는 꼬리 magic으로 판단한다. 헤더의 SEALED 비트는 믿지 않는다
	// (segment-format.md §4.1).
	sealed bool
	footer format.SegmentFooter
	// payloadLimit은 uncompressed_len·compressed_len의 상한이다(압축 폭탄 방어).
	payloadLimit int64
	// footerMissWarned는 writer가 넘어갔는데 꼬리를 못 찾았다는 경고를 이미 남겼다는 뜻이다.
	footerMissWarned bool
	// corruptWarnedAt은 이 세그먼트에서 건너뛸 자리를 아직 못 정해 기다리는 손상 위치로, 이미 경고했다는 뜻이다(polling마다
	// 경고를 쌓지 않는다). 0이면 없다(블록은 64 뒤에서 시작한다).
	corruptWarnedAt int64
}

// findFooterAfterRoll은 footerBuf로 블록 헤더도 읽는다. 두 길이가 다르면 컴파일이 깨진다.
var _ = [1]struct{}{}[format.SegmentFooterLen-format.BlockHeaderLen]

// StreamReader는 Reader를 구현한다.
//
// # 동시성
//
// **여러 고루틴에서 동시에 쓰면 안 된다.** 버퍼를 재사용하므로 동시 호출은 서로의
// 레코드를 덮어쓴다. 소비자마다 StreamReader 하나, offset 파일 하나다. 서로 다른
// 소비자의 StreamReader는 동시에 돌아도 영향을 주지 않는다 — 각자 자기 파일만
// 열고, writer가 쓰는 것은 읽지 않는다(head까지만 읽는다).
//
// # 자원
//
// 호출자는 Close를 불러야 한다. Close는 commit하지 않는다.
type StreamReader struct {
	cfg      Config
	lay      layout
	offsets  offsetStore
	log      *slog.Logger
	consumer string

	// limitMode·oorMode는 열 때 정한 읽기 한도와 범위 초과 처리다(readeropts.go).
	limitMode ReadLimit
	oorMode   OutOfRange

	// head는 지속된 위치(head 파일)다. limit은 실제로 읽는 한도다: head 모드면 head, written 모드면 head와 written 중
	// next_offset이 큰 쪽(segment-format.md §8.2 순서). written은 찢어져 읽힐 수 있어 마지막으로 온전히 읽은 값을 둔다.
	head        format.Head
	limit       format.Head
	lastWritten format.Head
	seg         *openSegment

	// spillCopyReady는 사본 디렉터리(<spill>/<stream>/consumers)를 이미 만들었다는 뜻이다(커밋마다 MkdirAll하지 않게).
	spillCopyReady bool

	// nextReadOffset은 다음에 돌려줄 레코드의 offset이다.
	nextReadOffset uint64

	// --- 현재 레코드 ---
	curOffset      uint64
	curBytes       []byte // plainBuf를 가리킨다
	curEventTimeUS int64
	hasCurrent     bool

	// --- 블록 상태 ---
	blockPos         int64 // 현재 세그먼트에서 다음 블록을 읽을 위치
	blockFirstOffset uint64
	blockRecordCount uint32
	blockRecordsRead uint32
	framePos         int

	// --- 재사용 버퍼 ---
	headerBuf  [format.BlockHeaderLen]byte
	footerBuf  [format.SegmentFooterLen]byte
	payloadBuf []byte
	plainBuf   []byte

	// record는 Record()가 재사용하는 디코딩 대상이다.
	record        *Record
	recordDecoded bool

	// skippedRecords는 record_crc32c 불일치로 건너뛴 레코드 수다.
	skippedRecords uint64

	closed bool
}

// OpenReader는 소비자 하나의 reader를 연다.
//
// offset 파일이 있으면 그 위치에서, 없으면 ReaderConfig.Start(또는 소비자별
// 기본값)에서 시작한다 (segment-format.md §9 파일이 없을 때).
//
// 커밋된 offset이 현존하는 가장 오래된 세그먼트보다 과거면: on_out_of_range=error(store·archive 기본)는
// ErrOffsetOutOfRange다 — **자동으로 건너뛰지 않는다**(유실을 조용히 넘기지 않는다, 운영자가 journal-cli offset으로
// 되돌린다, streams.md §3.2). skip(forward-*·realtime 기본)은 열기는 성공하고(위치는 그대로) 첫 Next가 *GapError를
// 돌려준다(§3.5).
//
// 스트림에 세대 파일은 있는데 head가 없으면 ErrNotReady다(segment-format.md §9.2): writer가 지속 위치를 잃은 스트림을
// 아직 복구하지 않았다. 이때 시작 위치를 정하면 소비자 사본이 되살아나기 전의 빈 위치로 시작해 그것을 커밋하게 된다.
// 호출자는 잠시 뒤 다시 연다.
//
// 소비자 이름이 허용하지 않는 ReadLimit·OnOutOfRange면 거부한다(readeropts.go).
func OpenReader(cfg Config, rc ReaderConfig) (*StreamReader, error) {
	cfg, err := cfg.prepared()
	if err != nil {
		return nil, err
	}
	if err = format.ValidateConsumerName(rc.Consumer); err != nil {
		return nil, err
	}
	limitMode, oorMode, err := resolveReaderOptions(rc)
	if err != nil {
		return nil, err
	}
	lay := newLayout(cfg)
	r := &StreamReader{
		cfg:       cfg,
		lay:       lay,
		offsets:   offsetStore{lay: lay},
		log:       cfg.Logger.With("stream", cfg.Stream, "consumer", rc.Consumer),
		consumer:  rc.Consumer,
		limitMode: limitMode,
		oorMode:   oorMode,
		record:    &Record{},
	}
	if err = r.checkWriterReady(); err != nil {
		return nil, err
	}
	if err = r.refreshHead(); err != nil {
		return nil, err
	}

	committed, found, err := r.offsets.readConsumer(rc.Consumer)
	if err != nil {
		return nil, err
	}
	switch {
	case found:
		r.nextReadOffset = committed.CommittedNextOffset
	default:
		start := rc.Start
		if start == "" {
			start = defaultStartFor(rc.Consumer)
		}
		switch start {
		case StartEarliest:
			r.nextReadOffset, err = r.earliestOffset()
			if err != nil {
				return nil, err
			}
		case StartLatest:
			r.nextReadOffset = r.limit.NextOffset
		default:
			return nil, fmt.Errorf("journal: 모르는 시작 위치 %q (earliest 또는 latest)", start)
		}
	}

	if err := r.checkOffsetInRange(r.nextReadOffset); err != nil {
		// skip이면 열기는 성공하고 위치도 **그대로 둔다**. 첫 Next가 세그먼트를 열다 범위 밖을 알아채고 잃은 구간을 알린다
		// (openSegmentFor). 열 때 옮기면 NextReadOffset이 건너뛴 위치를 돌려줘, 그것을 확정 위치로 쓰는 호출자(forwarder)가
		// 잃은 구간을 모른 채 지나간다.
		if r.oorMode != OutOfRangeSkip || !errors.Is(err, ErrOffsetOutOfRange) {
			return nil, err
		}
	}
	return r, nil
}

// checkWriterReady는 writer가 지속 위치를 잃은 스트림을 아직 복구하지 않았는지 본다(segment-format.md §9.2).
// 세대 파일이 어느 자리든 있는데 head가 없으면 ErrNotReady다. 둘 다 없으면 아직 아무도 쓰지 않은 새 스트림이다(지금 동작).
func (r *StreamReader) checkWriterReady() error {
	_, found, err := r.offsets.readHead()
	if err != nil || found {
		// 깨진 head는 refreshHead가 다룬다(직전 값 유지). 여기서는 "없음"만 본다.
		return nil
	}
	if generationExists(r.lay) {
		return fmt.Errorf("%w: 스트림 %q에 세대 파일은 있는데 head가 없다", ErrNotReady, r.cfg.Stream)
	}
	return nil
}

// earliestOffset은 현존하는 가장 오래된 레코드 offset이다.
// 세그먼트가 없으면 head의 next_offset이다(아직 아무것도 없다).
func (r *StreamReader) earliestOffset() (uint64, error) {
	segments, err := r.lay.listSegments()
	if err != nil {
		return 0, err
	}
	if len(segments) == 0 {
		return r.head.NextOffset, nil
	}
	return segments[0].baseOffset, nil
}

// checkOffsetInRange는 offset이 현존하는 세그먼트 범위 안인지 본다.
func (r *StreamReader) checkOffsetInRange(offset uint64) error {
	earliest, err := r.earliestOffset()
	if err != nil {
		return err
	}
	if offset < earliest {
		return fmt.Errorf("%w: 소비자 %q의 offset %d < 가장 오래된 offset %d. "+
			"journal-cli offset --to-earliest 또는 --to-time으로 되돌린다",
			ErrOffsetOutOfRange, r.consumer, offset, earliest)
	}
	return nil
}

// refreshHead는 head 파일을 다시 읽는다.
//
// CRC 불일치나 해석 실패는 오류로 올리지 않는다. **직전에 읽은 값을 유지하고 다음
// polling에서 다시 읽는다** (segment-format.md §8 CRC 불일치). head 하나 때문에
// 소비를 멈추면 안 된다.
//
// written 모드면 written도 다시 읽어 한도(limit)를 head와 written 중 큰 쪽으로 정한다(segment-format.md §8.2 순서). written이
// 찢어졌거나 깨졌으면 직전 값을 쓰고, 없으면 head로 물러선다(옛 writer, Java writer).
func (r *StreamReader) refreshHead() error {
	head, found, err := r.offsets.readHead()
	switch {
	case err != nil:
		r.log.Warn("head를 읽을 수 없다. 직전 값을 유지하고 다시 시도한다", "error", err)
	case found:
		r.head = head
	}
	r.limit = r.head
	if r.limitMode != ReadLimitWritten {
		return nil
	}
	written, found, err := r.offsets.readWritten()
	switch {
	case err != nil:
		// 찢어진 읽기다(writer가 제자리에 덮어쓰는 중). 직전 값을 쓴다. 경고하지 않는다 — 정상 경로다.
	case found:
		r.lastWritten = written
	default:
		r.lastWritten = format.Head{}
	}
	if r.lastWritten.NextOffset > r.limit.NextOffset {
		r.limit = r.lastWritten
	}
	return nil
}

// tentativeAt은 지금 세그먼트의 pos가 head(지속된 위치)가 덮지 않는, written만 공개한 구간인지 본다.
//
// 그 구간의 블록이 검사를 통과하지 못하면 손상이 아니라 "아직 안 보임"이다(segment-format.md §8.2 쓰인 구간의 검증) —
// writer가 다시 열기 전의 옛 written이 장애로 사라진 블록을 가리킬 수 있다. head 모드에서는 언제나 false다.
func (r *StreamReader) tentativeAt(pos int64) bool {
	if r.limitMode != ReadLimitWritten || r.seg == nil || r.seg.sealed {
		return false
	}
	switch {
	case r.head.SegmentBaseOffset > r.seg.info.baseOffset:
		return false // writer가 이 세그먼트를 sync하고 넘어갔다. 전부 지속됐다
	case r.head.SegmentBaseOffset == r.seg.info.baseOffset:
		return pos >= int64(r.head.DataEnd)
	default:
		return true
	}
}

// Next는 Reader 인터페이스를 만족한다. 계약은 Reader.Next를 본다.
func (r *StreamReader) Next(ctx context.Context) (bool, error) {
	if r.closed {
		return false, ErrClosed
	}
	r.hasCurrent = false
	for {
		if err := ctx.Err(); err != nil {
			return false, err
		}
		if ok, err := r.nextFromBlock(); err != nil {
			return false, err
		} else if ok {
			return true, nil
		}
		ready, err := r.loadNextBlock()
		if err != nil {
			return false, err
		}
		if ready {
			continue
		}
		// 지금 읽을 것이 없다. head가 움직이거나 ctx가 끝날 때까지 기다린다.
		if err := r.waitForData(ctx); err != nil {
			return false, err
		}
	}
}

// nextFromBlock은 지금 들고 있는 블록에서 다음 레코드를 꺼낸다.
//
// 레코드 CRC가 틀리면 **그 레코드만 건너뛰고(경고) 블록의 나머지는 계속 읽는다**
// (segment-format.md §6 마지막 단락). 한 건이 깨져도 블록 전체를 버리지 않는다.
func (r *StreamReader) nextFromBlock() (bool, error) {
	for r.pendingInBlock() {
		offset := r.blockFirstOffset + uint64(r.blockRecordsRead)
		// 한도(head, written 모드면 written)를 넘는 레코드는 전달하지 않는다 (segment-format.md §8·§8.2 읽기 한도). 프레임을
		// **소비하기 전에** 멈춘다 — 소비한 뒤 멈추면 한도가 늘어난 다음 호출에서 이 레코드를 건너뛴다. writer가 seal한 뒤
		// head를 쓰기 전에 세그먼트를 열면 꼬리까지 보이므로 실제로 일어난다.
		if offset >= r.nextReadOffset && offset >= r.limit.NextOffset {
			return false, nil
		}
		frame, err := format.ReadRecordFrame(r.plainBuf, r.framePos, r.cfg.MaxRecordBytes)
		if err != nil {
			// payload CRC는 통과했는데 프레이밍이 깨졌다. 블록의 남은 부분을
			// 신뢰할 수 없으므로 버리고 다음 블록으로 간다. 죽지는 않는다.
			r.log.Warn("블록 프레이밍이 깨졌다. 블록의 나머지를 건너뛴다",
				"segment", r.segmentPathForLog(),
				"block_first_offset", r.blockFirstOffset,
				"error", err)
			r.skippedRecords += uint64(r.blockRecordCount - r.blockRecordsRead)
			r.blockRecordsRead = r.blockRecordCount
			// 버린 레코드도 지나간 것으로 둔다. 그러지 않으면 이 블록이 닫힌 세그먼트의 마지막 블록일 때 nextReadOffset이
			// 꼬리의 next_offset에 못 미쳐 다음 세그먼트로 넘어가지 못한다.
			if end := r.blockFirstOffset + uint64(r.blockRecordCount); end > r.nextReadOffset {
				r.nextReadOffset = end
			}
			return false, nil
		}
		r.blockRecordsRead++
		r.framePos = frame.Next

		// 탐색 중이면 목표 offset 전의 레코드를 버린다.
		if offset < r.nextReadOffset {
			continue
		}
		if !frame.CRCOK {
			r.skippedRecords++
			r.log.Warn("레코드 CRC 불일치. 이 레코드만 건너뛴다",
				"segment", r.segmentPathForLog(), "offset", offset)
			r.nextReadOffset = offset + 1
			continue
		}

		r.curOffset = offset
		r.curBytes = frame.Bytes
		r.curEventTimeUS = peekEventTimeUS(frame.Bytes)
		r.recordDecoded = false
		r.hasCurrent = true
		r.nextReadOffset = offset + 1
		return true, nil
	}
	return false, nil
}

// pendingInBlock은 들고 있는 블록에 아직 꺼내지 않은 레코드가 있는지다.
func (r *StreamReader) pendingInBlock() bool {
	return r.blockRecordsRead < r.blockRecordCount && r.framePos < len(r.plainBuf)
}

// readLimit은 지금 세그먼트에서 읽어도 되는 블록 영역의 끝이다.
//
// sealed 세그먼트는 꼬리까지, 쓰고 있는 세그먼트는 **한도(head, written 모드면 written)가 공개한 data_end까지**다
// (segment-format.md §8·§8.2 읽기 한도). 한도가 다른 세그먼트를 가리키고 우리 세그먼트가
// sealed도 아니면 읽을 것이 없다고 본다(refreshSealed가 곧 꼬리를 찾는다).
func (r *StreamReader) readLimit() int64 {
	if r.seg == nil {
		return 0
	}
	if r.seg.sealed {
		return int64(r.seg.footer.DataEnd)
	}
	if r.limit.SegmentBaseOffset == r.seg.info.baseOffset {
		return int64(r.limit.DataEnd)
	}
	return format.SegmentHeaderLen
}

// loadNextBlock은 다음 블록(또는 다음 세그먼트)으로 넘어간다.
// 읽을 것이 생겼으면 true, 지금은 없으면 false다.
func (r *StreamReader) loadNextBlock() (bool, error) {
	if r.seg == nil {
		return r.openSegmentFor(r.nextReadOffset)
	}
	if r.pendingInBlock() {
		// 한도에서 멈춰 둔 레코드가 지금 블록에 남아 있다. 다음 블록으로 가면 그것을 잃으므로 한도가 늘기를 기다린다.
		if err := r.refreshHead(); err != nil {
			return false, err
		}
		return r.blockFirstOffset+uint64(r.blockRecordsRead) < r.limit.NextOffset, nil
	}
	if r.blockPos >= r.readLimit() {
		// head가 그 사이에 움직였을 수 있다.
		if err := r.refreshHead(); err != nil {
			return false, err
		}
	}
	if r.blockPos < r.readLimit() {
		return r.readBlockAt(r.blockPos)
	}

	// 한도에 닿았다. 그 사이에 writer가 이 세그먼트를 닫았을 수 있다.
	// 닫혔다면 head는 이미 다음 세그먼트를 가리키므로 꼬리를 직접 확인한다.
	if !r.seg.sealed {
		if err := r.refreshSealed(); err != nil {
			return false, err
		}
	}
	if !r.seg.sealed && r.limit.SegmentBaseOffset > r.seg.info.baseOffset {
		// writer가 이 세그먼트를 닫고 다음으로 넘어갔다. 그런데 blockPos는 꼬리 자리가 아니다:
		// 우리가 마지막으로 본 head(data_end)와 seal 사이에 블록이 더 쓰였고, seal 직후 head
		// (이 세그먼트의 최종 data_end)는 다음 세그먼트의 head가 덮어써 보지 못했다. 여기서
		// 기다리면 head가 다시는 이 세그먼트를 가리키지 않으므로 **영원히 멈춘다**(I1 D1 측정에서
		// 고부하 roll 뒤 저장이 2만 건에서 멈춘 원인). 닫힌 세그먼트는 더 바뀌지 않으므로
		// 블록 헤더를 따라가 꼬리를 직접 찾는다.
		r.findFooterAfterRoll()
		if r.blockPos < r.readLimit() {
			return r.readBlockAt(r.blockPos)
		}
		if !r.seg.sealed {
			// 꼬리를 못 찾았다: 따라가던 블록 중에 손상이 있다. 닫힌 세그먼트라 더 기다릴 것이 없으므로 그 자리 블록을 읽어
			// 손상 처리(블록 헤더 → .idx → 다음 세그먼트, onCorruptBlock)에 맡긴다. 온전한 블록이면 그대로 읽는다.
			return r.readBlockAt(r.blockPos)
		}
	}
	if r.seg.sealed && r.nextReadOffset >= r.seg.footer.NextOffset {
		if err := r.closeSegment(); err != nil {
			return false, err
		}
		return r.openSegmentFor(r.nextReadOffset)
	}
	return false, nil
}

// refreshSealed는 blockPos 자리에 꼬리가 생겼는지 본다.
//
// blockPos가 읽기 한도와 같을 때만 부른다. 그 자리는 블록 영역의 끝이므로
// 꼬리가 있다면 바로 거기 있다 (segment-format.md §4.5).
func (r *StreamReader) refreshSealed() error {
	if _, err := readFullAt(r.seg.file, r.footerBuf[:], r.blockPos); err != nil {
		// 아직 꼬리가 없거나 파일 끝이다. 손상이 아니다.
		return nil
	}
	if format.ClassifyMarker(r.footerBuf[:4]) != format.MarkerSealed {
		return nil
	}
	var footer format.SegmentFooter
	if err := footer.Unmarshal(r.footerBuf[:]); err != nil {
		r.log.Warn("꼬리를 해석할 수 없다. 블록을 계속 따라간다",
			"segment", r.segmentPathForLog(), "pos", r.blockPos, "error", err)
		return nil
	}
	r.seg.sealed = true
	r.seg.footer = footer
	return nil
}

// findFooterAfterRoll은 writer가 떠난(head가 뒤 세그먼트를 가리키는) 세그먼트에서
// blockPos부터 블록 헤더를 따라가 꼬리를 찾는다. 찾으면 sealed로 표시한다.
//
// 블록 헤더 CRC만 확인하고 payload는 읽지 않는다(읽기는 readBlockAt이 다시 한다).
// 길이 필드는 payloadLimit로 자르므로 깨진 헤더가 위치를 파일 밖으로 보내지 못한다.
// 꼬리를 못 찾으면(손상) 경고를 한 번 남기고 그대로 둔다 — 조용히 멈추지 않게 한다.
func (r *StreamReader) findFooterAfterRoll() {
	pos := r.blockPos
	for {
		if _, err := readFullAt(r.seg.file, r.footerBuf[:], pos); err != nil {
			break
		}
		switch format.ClassifyMarker(r.footerBuf[:4]) {
		case format.MarkerSealed:
			var footer format.SegmentFooter
			if err := footer.Unmarshal(r.footerBuf[:]); err != nil {
				r.warnNoFooter(pos, err)
				return
			}
			r.seg.sealed = true
			r.seg.footer = footer
			r.log.Info("writer가 넘어간 세그먼트의 꼬리를 블록을 따라가 찾았다",
				"segment", r.segmentPathForLog(), "from", r.blockPos, "data_end", footer.DataEnd)
			return
		case format.MarkerBlock:
			var header format.BlockHeader
			// footerBuf와 블록 헤더는 길이가 같다(둘 다 56바이트, segment-format.md §4.2·§4.5).
			if err := header.Unmarshal(r.footerBuf[:format.BlockHeaderLen]); err != nil {
				r.warnNoFooter(pos, err)
				return
			}
			n := int64(header.CompressedLen)
			if n <= 0 || n > r.seg.payloadLimit {
				r.warnNoFooter(pos, fmt.Errorf("compressed_len %d가 상한 %d를 벗어났다", n, r.seg.payloadLimit))
				return
			}
			pos = format.Align(pos+int64(format.BlockHeaderLen)+n, r.seg.header.WriteAlignBytes)
		default:
			r.warnNoFooter(pos, errors.New("블록도 꼬리도 아닌 자리"))
			return
		}
	}
	r.warnNoFooter(pos, errors.New("꼬리 전에 파일 끝"))
}

// warnNoFooter는 넘어간 세그먼트의 꼬리를 못 찾았음을 세그먼트마다 한 번 경고한다.
func (r *StreamReader) warnNoFooter(pos int64, cause error) {
	if r.seg.footerMissWarned {
		return
	}
	r.seg.footerMissWarned = true
	r.log.Warn("writer가 넘어간 세그먼트의 꼬리를 찾을 수 없다. 블록을 하나씩 읽으며 손상을 건너뛴다",
		"segment", r.segmentPathForLog(), "pos", pos, "next_read_offset", r.nextReadOffset, "error", cause)
}

// readBlockAt은 pos의 블록을 읽어 압축을 풀고 블록 상태를 세운다.
//
// 검사 순서가 안전의 핵심이다: 헤더 CRC → 길이 필드 상한 → payload 읽기 →
// payload CRC → 압축 해제. 길이 필드로 **먼저 할당하지 않는다.**
//
// written 모드에서 head가 덮지 않는 구간(tentativeAt)의 검사 실패는 "아직 안 보임"이다: 위치를 옮기지 않고
// (false, nil)로 돌아가 다음 polling에서 다시 본다(segment-format.md §8.2).
func (r *StreamReader) readBlockAt(pos int64) (bool, error) {
	if _, err := readFullAt(r.seg.file, r.headerBuf[:], pos); err != nil {
		if r.tentativeAt(pos) {
			return false, nil
		}
		return false, fmt.Errorf("세그먼트 %s 위치 %d 블록 헤더 읽기 실패: %w",
			r.seg.info.path, pos, err)
	}
	if ok, err := r.decodeBlockAt(pos); ok || err != nil || !r.tentativeAt(pos) {
		return ok, err
	}
	// 아직 안 보이는 블록이었다. decodeBlockAt이 끊으려고 옮긴 위치를 되돌린다.
	r.blockPos = pos
	r.blockRecordCount, r.blockRecordsRead = 0, 0
	return false, nil
}

// decodeBlockAt은 headerBuf에 읽어 둔 pos의 블록을 검사하고 풀어 블록 상태를 세운다(readBlockAt의 본체).
func (r *StreamReader) decodeBlockAt(pos int64) (bool, error) {
	marker := format.ClassifyMarker(r.headerBuf[:4])
	if marker != format.MarkerBlock {
		// 읽기 한도 안인데 블록이 아니다. head나 꼬리가 가리킨 범위와 실제
		// 바이트가 어긋났다는 뜻이다. 손상이다. 블록 길이를 모르므로 .idx로 건너뛴다.
		return r.onCorruptBlock(pos, nil, fmt.Sprintf("블록 자리의 4바이트가 블록이 아니다(%x)", r.headerBuf[:4]))
	}

	var header format.BlockHeader
	if err := header.Unmarshal(r.headerBuf[:]); err != nil {
		return r.onCorruptBlock(pos, nil, "블록 헤더가 깨졌다: "+err.Error())
	}

	compressedLen := int64(header.CompressedLen)
	uncompressedLen := int64(header.UncompressedLen)
	if compressedLen <= 0 || uncompressedLen <= 0 ||
		compressedLen > r.seg.payloadLimit || uncompressedLen > r.seg.payloadLimit ||
		header.RecordCount == 0 {
		// 헤더 CRC는 맞는데 길이가 말이 안 된다. 그 길이로 끝을 계산하지 않는다.
		return r.onCorruptBlock(pos, nil, fmt.Sprintf("블록 길이 필드가 상한을 벗어났다: compressed_len %d, uncompressed_len %d, "+
			"record_count %d, 상한 %d", compressedLen, uncompressedLen, header.RecordCount, r.seg.payloadLimit))
	}
	blockEnd := format.Align(pos+int64(format.BlockHeaderLen)+compressedLen, r.seg.header.WriteAlignBytes)

	// 이 블록이 전부 목표 offset 앞이면 압축 해제 없이 건너뛴다.
	// 탐색이 블록 색인 없이도 싸게 되는 이유다.
	if header.NextOffset() <= r.nextReadOffset {
		r.blockPos = blockEnd
		return true, nil
	}

	r.payloadBuf = growTo(r.payloadBuf, int(compressedLen))
	payload := r.payloadBuf[:compressedLen]
	if _, err := readFullAt(r.seg.file, payload, pos+format.BlockHeaderLen); err != nil {
		if r.tentativeAt(pos) {
			return false, nil
		}
		return false, fmt.Errorf("세그먼트 %s 위치 %d payload 읽기 실패: %w",
			r.seg.info.path, pos, err)
	}
	if got := format.CRC32C(payload); got != header.PayloadCRC32C {
		return r.onCorruptBlock(pos, &header, fmt.Sprintf("블록 payload CRC 불일치: 기록 0x%08x, 계산 0x%08x", header.PayloadCRC32C, got))
	}

	// uncompressedLen은 위에서 상한 이내임을 확인했다. 그래서 이 할당은 안전하다.
	r.plainBuf = growTo(r.plainBuf, int(uncompressedLen))
	if err := decompressBlock(r.plainBuf[:uncompressedLen], payload, header.Compression); err != nil {
		return r.onCorruptBlock(pos, &header, "블록 압축 해제 실패: "+err.Error())
	}
	r.plainBuf = r.plainBuf[:uncompressedLen]

	r.blockFirstOffset = header.FirstOffset
	r.blockRecordCount = header.RecordCount
	r.blockRecordsRead = 0
	r.framePos = 0
	r.blockPos = blockEnd
	return true, nil
}

// onCorruptBlock은 pos의 블록이 손상됐을 때 **그 블록만 건너뛸** 자리를 정한다(segment-format.md §6 5번 reader 규칙).
// 세그먼트 끝까지 버리지 않고 멈추지도 않는다. 순서:
//
//  1. 블록 헤더가 온전하면(header != nil: 헤더 CRC 통과, 길이가 상한 안) 그 블록의 끝.
//  2. 아니면 .idx를 다시 읽어 pos 뒤의 첫 항목(.idx는 commit마다 블록이 지속된 뒤 늘어난다).
//  3. 닫힌 세그먼트면 꼬리의 next_offset, 쓰는 중이면 다음 세그먼트가 생겼을 때 그 base_offset.
//  4. 아무것도 없으면 위치를 그대로 두고 (false, nil) — 다음 polling에서 같은 자리를 다시 본다. writer가 commit하면 2번이,
//     writer가 다시 열어 복구했으면 그 자리의 새 블록이 읽힌다.
//
// 건너뛴 레코드는 SkippedRecords로 센다. reader가 넘긴 블록을 writer 복구가 나중에 버리고 offset을 다시 붙이는 경우는
// writer가 새 세대를 열어 막는다(§6 9번). head가 덮지 않는 written 구간(tentativeAt)은 손상이 아니라 "아직 안 보임"이므로
// (false, nil)로 돌아가 readBlockAt이 위치를 되돌린다.
func (r *StreamReader) onCorruptBlock(pos int64, header *format.BlockHeader, why string) (bool, error) {
	if r.tentativeAt(pos) {
		return false, nil
	}
	if header != nil {
		end := format.Align(pos+int64(format.BlockHeaderLen)+int64(header.CompressedLen), r.seg.header.WriteAlignBytes)
		r.skipCorrupt(pos, end, header.NextOffset(), why)
		return true, nil
	}
	if index, err := readIndex(r.seg.info.indexPath, r.seg.info.baseOffset); err == nil {
		r.seg.index = index
		for _, entry := range index.entries {
			if int64(entry.FilePos) > pos {
				r.skipCorrupt(pos, int64(entry.FilePos), entry.FirstOffset, why)
				return true, nil
			}
		}
	}
	if r.seg.sealed {
		r.skipCorrupt(pos, int64(r.seg.footer.DataEnd), r.seg.footer.NextOffset, why)
		return true, nil
	}
	segments, err := r.lay.listSegments()
	if err != nil {
		return false, err
	}
	for _, info := range segments {
		if info.baseOffset <= r.seg.info.baseOffset {
			continue
		}
		r.skipCorrupt(pos, pos, info.baseOffset, why)
		if err := r.closeSegment(); err != nil {
			return false, err
		}
		return r.openSegmentFor(r.nextReadOffset)
	}
	if r.seg.corruptWarnedAt != pos {
		r.seg.corruptWarnedAt = pos
		r.log.Warn("손상된 블록을 만났다. 건너뛸 자리(.idx의 다음 블록·다음 세그먼트)가 생길 때까지 기다린다",
			"segment", r.segmentPathForLog(), "pos", pos, "next_read_offset", r.nextReadOffset, "reason", why)
	}
	r.blockPos = pos
	r.blockRecordCount, r.blockRecordsRead = 0, 0
	return false, nil
}

// skipCorrupt는 손상 블록을 건너뛰어 위치를 to(파일 위치)·toOffset(그 자리의 첫 offset)으로 옮기고, 건너뛴 레코드 수를
// SkippedRecords에 더하고 경고한다. 탐색 중이라 다음에 읽을 offset이 이미 더 뒤면 셀 것이 없다.
func (r *StreamReader) skipCorrupt(pos, to int64, toOffset uint64, why string) {
	var lost uint64
	if toOffset > r.nextReadOffset {
		lost = toOffset - r.nextReadOffset
		r.skippedRecords += lost
	}
	r.log.Warn("손상된 블록을 건너뛴다",
		"segment", r.segmentPathForLog(), "pos", pos, "resume_pos", to,
		"from_offset", r.nextReadOffset, "to_offset", toOffset, "records", lost, "reason", why)
	if toOffset > r.nextReadOffset {
		r.nextReadOffset = toOffset
	}
	r.blockPos = to
	r.blockRecordCount, r.blockRecordsRead = 0, 0
	r.framePos = 0
	r.seg.corruptWarnedAt = 0
}

// openSegmentFor는 offset을 담은 세그먼트를 연다.
//
// primary → spill 순서로 찾으므로 소비자는 세그먼트가 어디 있는지 신경 쓰지 않는다
// (segment-format.md §2.1). 아직 그 세그먼트가 없으면 (false, nil)이다.
func (r *StreamReader) openSegmentFor(offset uint64) (bool, error) {
	// head가 공개하지 않은 offset이면 세그먼트를 열지 않는다(segment-format.md §8 "head까지만 읽는다").
	// writer가 세그먼트를 넘기는 순간 새 파일은 생성 → 사전 할당 → 헤더 쓰기 순서로 만들어지므로(segmentfile.go
	// createSegment), 그 사이에 열면 길이 0(EOF)이나 0으로 채운 헤더를 읽는다. 그것을 손상으로 올리면 소비자가
	// 멈춘다(C8 측정: tmpfs·1만 eps에서 store 소비자가 "헤더 읽기 실패: unexpected EOF"로 멈췄다). head는 새 세그먼트의
	// 헤더가 지속되고 블록이 commit된 뒤에야 그 offset을 공개하므로, 공개된 offset을 담은 세그먼트는 다 만들어져 있다.
	if err := r.refreshHead(); err != nil {
		return false, err
	}
	if offset >= r.limit.NextOffset {
		return false, nil
	}
	segments, err := r.lay.listSegments()
	if err != nil {
		return false, err
	}
	if len(segments) == 0 {
		return false, nil
	}
	if offset < segments[0].baseOffset {
		// 강제 삭제가 이 소비자를 추월했다 (streams.md §3.2). skip이면 건너뛰고 잃은 구간을 알린다(§3.5 "읽는 도중").
		if r.oorMode == OutOfRangeSkip {
			gap, gerr := r.skipToEarliest(offset)
			if gerr != nil {
				return false, gerr
			}
			return false, gap
		}
		return false, fmt.Errorf("%w: 소비자 %q의 offset %d < 가장 오래된 offset %d",
			ErrOffsetOutOfRange, r.consumer, offset, segments[0].baseOffset)
	}

	// base_offset <= offset인 마지막 세그먼트를 고른다.
	chosen := -1
	for i := range segments {
		if segments[i].baseOffset <= offset {
			chosen = i
			continue
		}
		break
	}
	if chosen < 0 {
		return false, nil
	}
	info := segments[chosen]

	// 세그먼트 경로는 layout이 base_offset(숫자)으로 만들고 listSegments가
	// 파일명을 검증한다. 외부 입력이 경로가 되지 않는다 (코딩 규칙 §3.1 경로 조작).
	file, err := openFile(info.path, os.O_RDONLY, 0) //nolint:gosec // 세그먼트 파일명은 숫자로 생성·검증됨
	if err != nil {
		if errIsNotExist(err) {
			// 방금 spill되었거나 지워졌다. 다시 찾아본다.
			found, ferr := r.lay.findSegment(info.baseOffset)
			if ferr != nil {
				return false, nil // 정말 사라졌다. 다음 polling에서 다시 본다.
			}
			info = found
			file, err = openFile(info.path, os.O_RDONLY, 0) //nolint:gosec // 세그먼트 파일명은 숫자로 생성·검증됨
			if err != nil {
				return false, nil
			}
		} else {
			return false, fmt.Errorf("세그먼트 %s 열기 실패: %w", info.path, err)
		}
	}

	seg := &openSegment{file: file, info: info}
	// 헤더 검증에 실패하면 방금 연 핸들을 닫는다. 읽기 전용이므로 Close 오류는
	// 알려줄 것이 없고(내보낼 버퍼가 없다), 헤더 오류가 돌려줄 원인이다.
	closeOnError := func(cause error) (bool, error) {
		_ = file.Close() //nolint:errcheck // 읽기 전용 핸들. 원인 오류를 덮지 않는다
		return false, cause
	}
	// written 모드에서 head가 아직 공개하지 않은 offset의 세그먼트라면 헤더 실패는 "아직 안 보임"이다(segment-format.md §8.2):
	// 장애 전 옛 written이 다 만들어지지 않은 세그먼트를 가리킬 수 있다.
	tentative := r.limitMode == ReadLimitWritten && offset >= r.head.NextOffset
	var headerBuf [format.SegmentHeaderLen]byte
	if _, err := readFullAt(file, headerBuf[:], 0); err != nil {
		if tentative {
			return closeOnError(nil)
		}
		return closeOnError(fmt.Errorf("세그먼트 %s 헤더 읽기 실패: %w", info.path, err))
	}
	if err := seg.header.Unmarshal(headerBuf[:]); err != nil {
		if tentative {
			return closeOnError(nil)
		}
		// 모르는 format_version이나 깨진 헤더다. 추측하지 않고 올린다.
		return closeOnError(fmt.Errorf("세그먼트 %s 헤더 해석 실패: %w", info.path, err))
	}
	if !format.ValidWriteAlign(seg.header.WriteAlignBytes) {
		return closeOnError(fmt.Errorf("세그먼트 %s: write_align_bytes=%d가 유효하지 않다",
			info.path, seg.header.WriteAlignBytes))
	}
	seg.payloadLimit = payloadLimitFor(seg.header, r.cfg.MaxRecordBytes)

	// 색인은 있으면 쓰고 없으면 넘어간다(파생 파일이다).
	if index, err := readIndex(info.indexPath, info.baseOffset); err == nil {
		seg.index = index
	}

	r.seg = seg
	r.blockPos = format.SegmentHeaderLen
	r.blockRecordCount = 0
	r.blockRecordsRead = 0
	r.framePos = 0
	r.plainBuf = r.plainBuf[:0]

	// 꼬리가 있으면 sealed다. 헤더 비트가 아니라 꼬리로 판단한다 (§4.1).
	if seg.index != nil && len(seg.index.entries) > 0 {
		r.blockPos = seg.index.dataEnd(seg.header.WriteAlignBytes)
		if err := r.refreshSealed(); err != nil {
			return false, err
		}
		// 색인으로 시작 블록을 바로 찾는다 (segment-format.md §5.1).
		if block := seg.index.findBlockForOffset(offset); block >= 0 {
			r.blockPos = int64(seg.index.entries[block].FilePos)
		} else {
			r.blockPos = format.SegmentHeaderLen
		}
	}
	if err := r.refreshHead(); err != nil {
		return false, err
	}
	return true, nil
}

// payloadLimitFor는 블록 payload 길이 필드의 상한이다(압축 폭탄 방어).
//
// 블록은 목표 크기만큼 담거나, 목표보다 큰 레코드 하나를 혼자 담는다(§4.3).
// 세그먼트 헤더는 CRC로 보호되지만 그래도 형식이 허용하는 절대 상한으로 한 번 더 자른다.
func payloadLimitFor(header format.SegmentHeader, maxRecordBytes int) int64 {
	limit := int64(header.BlockBytesTarget) + int64(maxRecordBytes) + format.RecordFrameLen
	absoluteMax := int64(format.MaxBlockBytes) + int64(format.DefaultMaxRecordBytes) + format.RecordFrameLen
	if limit > absoluteMax {
		return absoluteMax
	}
	return limit
}

func (r *StreamReader) closeSegment() error {
	if r.seg == nil {
		return nil
	}
	// reader는 세그먼트를 읽기 전용으로만 연다. 내보낼 버퍼가 없으므로 Close가
	// 늦게 알려줄 쓰기 오류가 없다. 파일이 사라져도(spill·삭제) 다음 Next가
	// 같은 base_offset을 다시 찾는다 (segment-format.md §2.1).
	_ = r.seg.file.Close() //nolint:errcheck // 읽기 전용 핸들. 지속성에 영향이 없다
	r.seg = nil
	return nil
}

func (r *StreamReader) segmentPathForLog() string {
	if r.seg == nil {
		return ""
	}
	return r.seg.info.path
}

// waitForData는 head가 움직일 때까지 기다린다.
//
// 짧은 polling이다 (segment-format.md §8 권고 20~100ms). inotify는 의존성을
// 늘리므로 v0에서는 쓰지 않는다 — 명세가 둘 다 허용한다.
//
// ctx가 끝나면 ctx.Err()를 돌려준다. 그래야 소비자가 종료할 길이 있다.
func (r *StreamReader) waitForData(ctx context.Context) error {
	ticker := time.NewTicker(r.cfg.PollInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-ticker.C:
			before := r.limit
			if err := r.refreshHead(); err != nil {
				return err
			}
			if r.limit != before {
				return nil
			}
			// head가 그대로여도 세그먼트가 새로 생겼을 수 있다(roll 직후).
			if r.seg == nil {
				return nil
			}
		}
	}
}

// Record는 Reader 인터페이스를 만족한다. 계약은 Reader.Record를 본다.
//
// 디코딩을 **필요할 때만** 한다. RecordBytes만 쓰는 소비자는 protobuf 디코딩
// 비용을 내지 않는다.
func (r *StreamReader) Record() (*Record, error) {
	if !r.hasCurrent {
		return nil, fmt.Errorf("journal: 현재 레코드가 없다. Next를 먼저 부른다")
	}
	if r.recordDecoded {
		return r.record, nil
	}
	// Reset 후 Unmarshal로 같은 메시지를 돌려쓴다. 이벤트마다 메시지를 새로
	// 만들지 않기 위한 것이다 (AGENTS.md §5.6).
	proto.Reset(r.record)
	if err := proto.Unmarshal(r.curBytes, r.record); err != nil {
		return nil, fmt.Errorf("offset %d 레코드 디코딩 실패: %w", r.curOffset, err)
	}
	r.recordDecoded = true
	return r.record, nil
}

// RecordBytes는 Reader 인터페이스를 만족한다. 계약은 Reader.RecordBytes를 본다.
func (r *StreamReader) RecordBytes() []byte { return r.curBytes }

// Offset은 Reader 인터페이스를 만족한다.
func (r *StreamReader) Offset() uint64 { return r.curOffset }

// EventTimeUS는 현재 레코드의 event_time_us다.
//
// 디코딩 없이 protobuf 바이트에서 바로 읽는다(peekEventTimeUS). lag을 시간으로
// 보여주기 위한 정보값이므로 못 읽으면 0이다 (segment-format.md §9).
func (r *StreamReader) EventTimeUS() int64 { return r.curEventTimeUS }

// SkippedRecords는 record_crc32c 불일치나 프레이밍 손상으로 건너뛴 레코드 수다.
// 0이 아니면 세그먼트가 손상되었다는 뜻이다.
func (r *StreamReader) SkippedRecords() uint64 { return r.skippedRecords }

// Commit은 Reader 인터페이스를 만족한다. 계약은 Reader.Commit을 본다.
func (r *StreamReader) Commit() error {
	if r.closed {
		return ErrClosed
	}
	return r.commit(format.ConsumerOffset{
		CommittedNextOffset: r.nextReadOffset,
		CommitTimeUS:        r.cfg.Now().UnixMicro(),
		LastEventTimeUS:     r.curEventTimeUS,
	})
}

// commit은 원본을 교체한 **뒤** performance 모드면 spill에 사본을 쓴다(segment-format.md §9.1). 그래서 사본은 원본과 같거나
// 뒤처진다. written 모드(realtime)는 사본을 쓰지 않는다 — 시작 위치가 latest라 잃어도 지난 구간을 다시 평가하지 않고,
// 실시간 지연을 디스크 fsync에 묶지 않는다. 사본 쓰기 실패는 커밋 실패다(원본은 이미 바뀌었다).
func (r *StreamReader) commit(offset format.ConsumerOffset) error {
	if err := r.offsets.writeConsumer(r.consumer, offset); err != nil {
		return err
	}
	if r.lay.spillDir == "" || r.limitMode == ReadLimitWritten {
		return nil
	}
	if !r.spillCopyReady {
		if err := r.offsets.ensureConsumerCopyDir(); err != nil {
			return err
		}
		r.spillCopyReady = true
	}
	return r.offsets.writeConsumerCopy(r.consumer, offset)
}

// CommitOffset은 "next 앞까지 처리했다"를 지속시킨다. 재시작 후에는 next부터 읽는다.
//
// Commit과 다른 점: Commit은 **읽은 위치**를 커밋하지만, 소비자 런너(store 패키지)는
// 읽은 것보다 **뒤처진 위치**를 커밋해야 한다. 저장소가 버퍼에 들고 있는 구간은 아직
// 지속되지 않았기 때문이다 (spec/interfaces/store-writer.md §5).
//
// lastEventTimeUS는 next-1 레코드의 event_time_us다. lag을 시간으로 보여주기 위한
// 정보값이고 모르면 0이다 (segment-format.md §9).
//
// 오류: next가 지금 읽은 위치(NextReadOffset)보다 크면 거절한다 — 읽지도 않은 레코드를
// 처리했다고 적으면 재시작 때 그 구간을 **조용히 잃는다.** 닫혔으면 ErrClosed.
func (r *StreamReader) CommitOffset(next uint64, lastEventTimeUS int64) error {
	if r.closed {
		return ErrClosed
	}
	if next > r.nextReadOffset {
		return fmt.Errorf("journal: 소비자 %s: 커밋할 offset %d이 읽은 위치 %d보다 크다",
			r.consumer, next, r.nextReadOffset)
	}
	return r.commit(format.ConsumerOffset{
		CommittedNextOffset: next,
		CommitTimeUS:        r.cfg.Now().UnixMicro(),
		LastEventTimeUS:     lastEventTimeUS,
	})
}

// NextReadOffset은 다음에 읽을 레코드 offset이다. 커밋된 위치가 아니라 reader의 현재
// 위치다. 건너뛴(손상·플래그) 레코드도 지나간 것으로 센다.
func (r *StreamReader) NextReadOffset() uint64 { return r.nextReadOffset }

// HeadNextOffset은 head를 다시 읽고 writer가 공개한 next_offset을 돌려준다.
// 소비자 lag(spec/openapi/ops-metrics.yaml ConsumerLag.head_next_offset)에 쓴다.
//
// head를 못 읽으면 직전 값을 돌려준다(refreshHead의 규칙). 닫혔으면 ErrClosed.
func (r *StreamReader) HeadNextOffset() (uint64, error) {
	if r.closed {
		return 0, ErrClosed
	}
	if err := r.refreshHead(); err != nil {
		return 0, err
	}
	return r.head.NextOffset, nil
}

// SeekToOffset은 다음에 읽을 위치를 바꾼다. commit하지 않는다.
//
// 범위를 벗어나면 ErrOffsetOutOfRange이고 위치는 바뀌지 않는다.
func (r *StreamReader) SeekToOffset(offset uint64) error {
	if r.closed {
		return ErrClosed
	}
	if err := r.refreshHead(); err != nil {
		return err
	}
	if err := r.checkOffsetInRange(offset); err != nil {
		return err
	}
	r.nextReadOffset = offset
	r.hasCurrent = false
	r.blockRecordCount = 0
	r.blockRecordsRead = 0
	r.framePos = 0
	r.plainBuf = r.plainBuf[:0]
	return r.closeSegment()
}

// SeekToEarliest는 현존하는 가장 오래된 레코드로 되돌린다.
func (r *StreamReader) SeekToEarliest() error {
	if err := r.refreshHead(); err != nil {
		return err
	}
	earliest, err := r.earliestOffset()
	if err != nil {
		return err
	}
	return r.SeekToOffset(earliest)
}

// SeekToLatest는 지금 head로 건너뛴다. 그 사이의 레코드는 읽지 않는다.
func (r *StreamReader) SeekToLatest() error {
	if err := r.refreshHead(); err != nil {
		return err
	}
	return r.SeekToOffset(r.limit.NextOffset)
}

// SeekToTime은 event_time_us가 timeUS 이후인 레코드가 나올 수 있는 **첫 블록**으로
// 되돌린다 (segment-format.md §5.1 시간으로 찾기).
//
// 레코드가 시간순이 아니므로(장비 시계 오차, 늦게 도착한 로그) 정확한 위치를 줄 수
// 없다. 그 블록부터 읽되 **최종 판정은 읽은 레코드의 event_time_us로** 호출자가
// 한다. 돌려준 위치는 timeUS 이전 레코드를 포함할 수 있다.
func (r *StreamReader) SeekToTime(timeUS int64) error {
	offset, err := ResolveOffsetForTime(r.cfg, timeUS)
	if err != nil {
		return err
	}
	return r.SeekToOffset(offset)
}

// Lag은 지금 적체를 돌려준다: 레코드 수와 시간 둘 다
// (spec/openapi/ops-metrics.yaml ConsumerLag).
//
// lagSeconds는 마지막으로 처리한 레코드의 event_time과 지금의 차이다.
// event_time을 모르면(0) 음수 없이 0을 돌려준다.
func (r *StreamReader) Lag() (lagRecords uint64, lagSeconds float64, err error) {
	if err := r.refreshHead(); err != nil {
		return 0, 0, err
	}
	if r.limit.NextOffset > r.nextReadOffset {
		lagRecords = r.limit.NextOffset - r.nextReadOffset
	}
	if r.curEventTimeUS > 0 {
		delta := r.cfg.Now().UnixMicro() - r.curEventTimeUS
		if delta > 0 {
			lagSeconds = float64(delta) / 1e6
		}
	}
	return lagRecords, lagSeconds, nil
}

// Close는 Reader 인터페이스를 만족한다. 계약은 Reader.Close를 본다.
// 두 번 불러도 안전하다.
func (r *StreamReader) Close() error {
	if r.closed {
		return nil
	}
	r.closed = true
	return r.closeSegment()
}

// eventTimeFieldNumber는 record.proto의 `int64 event_time_us = 1`이다.
//
// 생성 코드를 거치지 않고 와이어 바이트를 직접 읽는 자리라 번호를 손으로 적는다. proto가
// 바뀌어도 컴파일이 알려 주지 않으므로 TestHandWrittenFieldNumbersMatchDescriptor가 생성
// 기술자와 대조한다(C2). 패키지 수준에 두는 것은 그 테스트가 보게 하기 위해서다.
const eventTimeFieldNumber = protowire.Number(1)

// peekEventTimeUS는 직렬화된 JournalRecord에서 event_time_us(필드 1)만 읽는다.
//
// 전체 디코딩을 피하기 위한 것이다. lag을 시간으로 보여주고 블록의 min/max를
// 채우는 **정보값**이므로, 못 찾으면 0을 돌려준다 (segment-format.md §9:
// "모르면 0"). 손상된 바이트를 만나도 오류를 내지 않는다 — 레코드 자체의 유효성은
// record_crc32c와 Record()가 판정한다.
//
// 상한: 필드를 건너뛰는 루프가 입력 길이에 의해 끝난다. 외부 입력이 루프 횟수를
// 무한히 늘릴 수 없다(ConsumeField가 음수를 돌려주면 즉시 멈춘다).
func peekEventTimeUS(rec []byte) int64 {
	buf := rec
	for len(buf) > 0 {
		number, typ, tagLen := protowire.ConsumeTag(buf)
		if tagLen < 0 {
			return 0
		}
		buf = buf[tagLen:]
		if number == eventTimeFieldNumber && typ == protowire.VarintType {
			value, valueLen := protowire.ConsumeVarint(buf)
			if valueLen < 0 {
				return 0
			}
			// proto3의 int64는 2의 보수 varint다. zigzag가 아니다.
			return int64(value)
		}
		fieldLen := protowire.ConsumeFieldValue(number, typ, buf)
		if fieldLen < 0 {
			return 0
		}
		buf = buf[fieldLen:]
	}
	return 0
}
