// 세그먼트 파일(.seg) 하나의 쓰기 쪽 상태와 연산: 생성(사전 할당), 블록 추가, seal.
// 기준: spec/journal/segment-format.md §4, §4.5
package journal

import (
	"fmt"
	"math"
	"os"

	"github.com/life-coding/clips/journal/go/format"
)

// segmentFile은 쓰고 있는(또는 막 닫은) 세그먼트 하나다.
//
// 동시성 보호가 없다. 소유자인 StreamWriter가 자기 잠금 안에서만 쓴다.
type segmentFile struct {
	file *os.File
	path string

	header format.SegmentHeader
	// headerBuf는 인코딩된 헤더를 그대로 들고 있는다. seal의 마지막 단계가
	// SEALED 비트만 바꿔 64바이트를 다시 쓰는 것이므로 헤더를 다시 만들지 않는다.
	headerBuf [format.SegmentHeaderLen]byte
	footerBuf [format.SegmentFooterLen]byte

	// dataEnd는 다음 블록을 쓸 파일 위치다. 사전 할당 때문에 파일 크기로는
	// 데이터 끝을 알 수 없다 (segment-format.md §4).
	dataEnd int64

	// nextOffset은 이 세그먼트가 다음에 부여할 레코드 offset이다.
	nextOffset uint64

	blockCount uint32

	// 세그먼트 전체 event_time 범위. 꼬리에 들어간다. 레코드가 시간순이라고
	// 가정하지 않으므로 블록마다 갱신한다.
	minEventTimeUS int64
	maxEventTimeUS int64

	sealed bool
}

// createSegment는 세그먼트를 새로 만든다.
//
// O_EXCL로 연다. 같은 base_offset의 세그먼트를 덮어쓰는 것은 writer가 둘 돌거나
// 복구가 잘못된 경우뿐이고, 둘 다 조용히 덮어쓰면 데이터를 잃는다.
//
// 절차: 생성 → 사전 할당 → 헤더 쓰기 → datasync → 디렉터리 fsync.
// 디렉터리 fsync까지 해야 전원 장애 후에도 파일이 보인다.
func createSegment(path string, header format.SegmentHeader) (*segmentFile, error) {
	// 경로는 layout이 base_offset(숫자)으로 만든다. 외부 입력이 경로가 되지 않는다.
	file, err := os.OpenFile(path, os.O_RDWR|os.O_CREATE|os.O_EXCL, 0o640) //nolint:gosec // 세그먼트 파일명은 숫자로 생성·검증됨
	if err != nil {
		return nil, fmt.Errorf("세그먼트 %s 생성 실패: %w", path, err)
	}
	seg := &segmentFile{
		file:           file,
		path:           path,
		header:         header,
		dataEnd:        format.SegmentHeaderLen,
		nextOffset:     header.BaseOffset,
		minEventTimeUS: math.MaxInt64,
		maxEventTimeUS: math.MinInt64,
	}

	// 실패하면 반쯤 만들어진 세그먼트를 남기지 않는다. 남으면 다음 복구가
	// 유령 세그먼트로 읽는다.
	//
	// 이미 cause로 실패를 보고하는 중이므로 치우다 난 오류로 **원인 오류를
	// 덮지 않는다.** 지우지 못해 남더라도 헤더가 없으므로 복구가 거절한다(§4.1).
	cleanup := func(cause error) (*segmentFile, error) {
		_ = file.Close()    //nolint:errcheck // 실패 정리. 원인 오류를 덮지 않는다
		_ = os.Remove(path) //nolint:errcheck,gosec // 같음. 남아도 복구가 헤더 CRC로 거절한다
		return nil, cause
	}

	if err := preallocate(file, int64(header.FileSizeTarget)); err != nil {
		return cleanup(fmt.Errorf("세그먼트 %s 사전 할당(%d바이트) 실패: %w", path, header.FileSizeTarget, err))
	}
	if err := header.Marshal(seg.headerBuf[:]); err != nil {
		return cleanup(fmt.Errorf("세그먼트 %s 헤더 인코딩 실패: %w", path, err))
	}
	if _, err := file.WriteAt(seg.headerBuf[:], 0); err != nil {
		return cleanup(fmt.Errorf("세그먼트 %s 헤더 쓰기 실패: %w", path, err))
	}
	if err := datasync(file); err != nil {
		return cleanup(fmt.Errorf("세그먼트 %s sync 실패: %w", path, err))
	}
	if err := syncDir(filepathDir(path)); err != nil {
		return cleanup(err)
	}
	return seg, nil
}

// openSegmentForAppend는 복구된 위치에서 이어 쓰기 위해 기존 세그먼트를 연다.
//
// scan이 정한 ValidEnd부터 이어 쓴다. 파일은 사전 할당 상태이므로 **줄이지 않는다**
// (segment-format.md §6 4번).
//
// 이어 쓰기 전에 ValidEnd부터 정렬된 다음 블록 자리까지를 0으로 덮어쓴다.
// 거기 남은 쓰레기 바이트가 나중에 BLK1처럼 보이면 복구가 없는 블록을 읽는다.
func openSegmentForAppend(path string, scan *segmentScan) (*segmentFile, error) {
	file, err := os.OpenFile(path, os.O_RDWR, 0o640) //nolint:gosec // 세그먼트 파일명은 숫자로 생성·검증됨
	if err != nil {
		return nil, fmt.Errorf("세그먼트 %s 열기 실패: %w", path, err)
	}
	seg := &segmentFile{
		file:           file,
		path:           path,
		header:         scan.header,
		dataEnd:        scan.validEnd,
		nextOffset:     scan.nextOffset,
		blockCount:     scan.blockCount,
		minEventTimeUS: scan.minEventTimeUS,
		maxEventTimeUS: scan.maxEventTimeUS,
	}
	// 실패해서 돌아가면 방금 연 핸들을 닫는다. 기존 파일이므로 **지우지 않는다** —
	// 이미 지속된 블록이 들어 있다. 이미 cause로 실패를 보고하는 중이라
	// Close 오류로 원인을 덮지 않는다.
	closeOnError := func(cause error) (*segmentFile, error) {
		_ = file.Close() //nolint:errcheck // 실패 정리. 원인 오류를 덮지 않는다
		return nil, cause
	}
	if err := seg.header.Marshal(seg.headerBuf[:]); err != nil {
		return closeOnError(fmt.Errorf("세그먼트 %s 헤더 인코딩 실패: %w", path, err))
	}
	if err := seg.zeroResumeGap(); err != nil {
		return closeOnError(err)
	}
	return seg, nil
}

// zeroResumeGap은 dataEnd부터 다음 정렬 경계까지를 0으로 덮어쓴다.
//
// 블록은 정렬된 자리에서 시작하므로(§4.2) dataEnd가 정렬되어 있지 않으면 그
// 사이에 아무 블록도 올 수 없다. 그 틈에 남은 바이트가 magic처럼 보이는 일만
// 막으면 된다 (§6 4번).
func (s *segmentFile) zeroResumeGap() error {
	gapEnd := format.Align(s.dataEnd, s.header.WriteAlignBytes)
	// 꼬리 자리까지 포함해 넉넉히 지운다. 다음 블록 헤더 자리(56B)가 0이어야
	// ClassifyMarker가 MarkerZero로 보고 멈춘다.
	gapEnd += int64(format.BlockHeaderLen)
	if gapEnd > int64(s.header.FileSizeTarget) {
		gapEnd = int64(s.header.FileSizeTarget)
	}
	if gapEnd <= s.dataEnd {
		return nil
	}
	zeros := make([]byte, gapEnd-s.dataEnd)
	if _, err := s.file.WriteAt(zeros, s.dataEnd); err != nil {
		return fmt.Errorf("세그먼트 %s 이어쓰기 틈(%d~%d) 0 채우기 실패: %w",
			s.path, s.dataEnd, gapEnd, err)
	}
	if err := datasync(s.file); err != nil {
		return fmt.Errorf("세그먼트 %s 이어쓰기 틈 sync 실패: %w", s.path, err)
	}
	return nil
}

// frameEnd는 payload가 compressedLen바이트인 블록을 쓴 뒤의 dataEnd를 계산한다.
// 패딩을 포함한 값이다 (segment-format.md §4.2).
func (s *segmentFile) frameEnd(compressedLen int) int64 {
	return format.Align(s.dataEnd+int64(format.BlockHeaderLen)+int64(compressedLen), s.header.WriteAlignBytes)
}

// hasRoomFor는 compressedLen바이트 payload의 블록과 그 뒤의 꼬리까지 들어가는지 본다.
// 꼬리 자리를 미리 비워 두지 않으면 seal을 못 해서 세그먼트가 영원히 열려 있게 된다.
func (s *segmentFile) hasRoomFor(compressedLen int) bool {
	return s.frameEnd(compressedLen)+int64(format.SegmentFooterLen) <= int64(s.header.FileSizeTarget)
}

// writeFrame은 블록 하나(헤더 + payload + 패딩)를 dataEnd에 쓴다.
//
// frame은 호출자가 이미 패딩까지 붙여 정렬 크기로 맞춘 버퍼다. 쓰기를 **한 번의
// WriteAt**으로 하는 이유가 그것이다: 정렬된 크기의 한 번 쓰기여야 RAID 5의
// read-modify-write 패널티를 피할 수 있다 (docs/architecture.md §4.3).
//
// 여기서 sync하지 않는다. group commit이 묶어서 처리한다.
func (s *segmentFile) writeFrame(frame []byte, blockHeader format.BlockHeader) error {
	if _, err := s.file.WriteAt(frame, s.dataEnd); err != nil {
		return fmt.Errorf("세그먼트 %s 블록 쓰기(위치 %d, %d바이트) 실패: %w",
			s.path, s.dataEnd, len(frame), err)
	}
	s.dataEnd += int64(len(frame))
	s.blockCount++
	s.nextOffset = blockHeader.NextOffset()
	if blockHeader.MinEventTimeUS < s.minEventTimeUS {
		s.minEventTimeUS = blockHeader.MinEventTimeUS
	}
	if blockHeader.MaxEventTimeUS > s.maxEventTimeUS {
		s.maxEventTimeUS = blockHeader.MaxEventTimeUS
	}
	return nil
}

// sync는 지금까지 쓴 블록을 지속시킨다.
func (s *segmentFile) sync() error {
	if err := datasync(s.file); err != nil {
		return fmt.Errorf("세그먼트 %s sync 실패: %w", s.path, err)
	}
	return nil
}

// seal은 세그먼트를 닫는다. 꼬리를 쓰고 헤더의 SEALED 비트를 세운다.
//
// 순서는 명세가 못 박아 두었다 (segment-format.md §4.5):
// 마지막 블록 fdatasync → 꼬리 기록 → fdatasync → 헤더 비트 갱신 → fdatasync.
// 이 순서라면 어느 지점에서 죽어도 "꼬리 magic"으로 상태를 판단할 수 있다.
// 꼬리는 있는데 비트가 0인 경우는 정상으로 다룬다.
func (s *segmentFile) seal(sealedTimeUS int64) error {
	if s.sealed {
		return nil
	}
	if s.blockCount == 0 {
		// 빈 세그먼트를 seal하면 min/max가 센티넬 값으로 꼬리에 들어간다.
		// writer는 빈 세그먼트를 닫지 않으므로 여기 오면 호출 쪽 실수다.
		return fmt.Errorf("세그먼트 %s: 블록이 없는 세그먼트는 seal하지 않는다", s.path)
	}
	if err := s.sync(); err != nil {
		return err
	}

	footer := format.SegmentFooter{
		BlockCount:     s.blockCount,
		NextOffset:     s.nextOffset,
		MinEventTimeUS: s.minEventTimeUS,
		MaxEventTimeUS: s.maxEventTimeUS,
		DataEnd:        uint64(s.dataEnd),
		SealedTimeUS:   sealedTimeUS,
	}
	if err := footer.Marshal(s.footerBuf[:]); err != nil {
		return fmt.Errorf("세그먼트 %s 꼬리 인코딩 실패: %w", s.path, err)
	}
	if _, err := s.file.WriteAt(s.footerBuf[:], s.dataEnd); err != nil {
		return fmt.Errorf("세그먼트 %s 꼬리 쓰기(위치 %d) 실패: %w", s.path, s.dataEnd, err)
	}
	if err := s.sync(); err != nil {
		return err
	}

	if err := format.SetSealedBit(s.headerBuf[:]); err != nil {
		return fmt.Errorf("세그먼트 %s SEALED 비트 설정 실패: %w", s.path, err)
	}
	if _, err := s.file.WriteAt(s.headerBuf[:], 0); err != nil {
		return fmt.Errorf("세그먼트 %s 헤더 갱신 실패: %w", s.path, err)
	}
	if err := s.sync(); err != nil {
		return err
	}
	s.header.SegmentFlags |= format.SegmentFlagSealed
	s.sealed = true
	return nil
}

// close는 파일을 닫는다. sync하지 않으므로 호출자가 먼저 sync·commit한다.
func (s *segmentFile) close() error {
	if err := s.file.Close(); err != nil {
		return fmt.Errorf("세그먼트 %s 닫기 실패: %w", s.path, err)
	}
	return nil
}
