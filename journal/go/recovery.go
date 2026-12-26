// 세그먼트 스캔과 시작 시 복구.
// 기준: spec/journal/segment-format.md §6 (복구 규칙)
//
// 목표: **마지막으로 온전히 기록된 지점까지 복구하고 잘린 꼬리를 버린다.**
//
// 이 파일이 reader 쪽 신뢰 경계의 절반이다(나머지 절반은 segmentreader.go).
// 세그먼트 파일이 손상되었거나 조작되었다고 가정하고 읽는다. 헤더의 길이 필드로
// **바로 할당하지 않고** 상한을 먼저 검사한다 (docs/coding-rules.md §3.1).
package journal

import (
	"errors"
	"fmt"
	"io"
	"math"
	"os"

	"github.com/life-coding/clips/journal/go/format"
)

// maxCorruptProbePositions는 손상 지점 뒤에 무엇이 버려지는지 세어 볼 때
// 조사할 정렬 위치의 최대 개수다.
//
// 상한이 필요한 이유: 손상된 파일이 루프 횟수를 정하게 두면 안 된다
// (docs/coding-rules.md §3.1 무한 루프). 256MiB 세그먼트를 8바이트씩 전부
// 뒤지면 3천만 번이다. 찢어진 쓰기 하나를 건너뛰는 데는 몇 번이면 충분하므로
// 이 정도로 끊고, 세어 낸 값은 "최소 몇 건"으로 보고한다.
const maxCorruptProbePositions = 1024

// segmentScan은 세그먼트 하나를 앞에서부터 따라간 결과다.
type segmentScan struct {
	baseOffset uint64
	header     format.SegmentHeader

	// validEnd는 마지막으로 통과한 블록 뒤, 즉 **논리적 끝**이다.
	// writer는 여기부터 이어 쓰고 reader는 이 뒤를 없는 것으로 본다 (§6 4번).
	validEnd int64

	nextOffset uint64
	blockCount uint32

	minEventTimeUS int64
	maxEventTimeUS int64

	// entries는 색인 재생성용 항목이다 (§6 6번).
	entries []format.IndexEntry

	// sealed는 온전한 꼬리를 만났는지다. SEALED 비트가 아니라 **꼬리 magic**이
	// 판단 기준이다 (§4.1).
	sealed bool
	footer format.SegmentFooter

	// endMarker는 블록 영역을 끝낸 이유다.
	endMarker format.Marker

	// 아래는 경고용 집계다. corrupt가 true면 validEnd 뒤를 버렸다는 뜻이다.
	corrupt         bool
	corruptReason   string
	corruptPos      int64
	discardedBytes  int64
	discardedBlocks uint32
	// discardedRecords는 **최소값**이다. maxCorruptProbePositions로 조사를
	// 끊으므로 실제로는 더 많을 수 있다.
	discardedRecords uint64
}

// scanOptions는 스캔의 상한과 깊이를 정한다.
type scanOptions struct {
	// maxRecordBytes는 record_len 상한이다 (segment-format.md §7).
	maxRecordBytes int

	// verifyFraming은 payload를 풀어 레코드 프레이밍과 record_count가 맞는지
	// 본다. writer 시작 복구에서 켠다 — 블록 CRC는 맞는데 프레이밍이 깨진
	// 세그먼트에 이어 쓰면 그 블록을 읽는 소비자가 전부 막힌다.
	verifyFraming bool

	// verifyRecordCRC는 레코드마다 CRC를 본다. journal-cli verify에서만 켠다.
	// 평소에는 읽을 때 확인한다 (segment-format.md §6 마지막 단락).
	verifyRecordCRC bool
}

// scanSegment는 .seg를 앞에서부터 따라가며 논리적 끝을 찾는다.
//
// 오류를 돌려주는 경우는 **파일을 읽을 수 없거나 헤더가 깨진 경우뿐**이다.
// 블록 영역의 손상은 오류가 아니라 segmentScan.corrupt로 보고한다. 손상된 꼬리를
// 만나면 죽지 말고 잘라내고 계속해야 하기 때문이다 (C1 완료 기준).
//
// 호출자가 파일을 닫는다.
func scanSegment(file *os.File, path string, nameBase uint64, opts scanOptions) (*segmentScan, error) {
	info, err := file.Stat()
	if err != nil {
		return nil, fmt.Errorf("세그먼트 %s stat 실패: %w", path, err)
	}
	fileSize := info.Size()

	var headerBuf [format.SegmentHeaderLen]byte
	if _, err := readFullAt(file, headerBuf[:], 0); err != nil {
		return nil, fmt.Errorf("세그먼트 %s 헤더 읽기 실패: %w", path, err)
	}
	scan := &segmentScan{
		minEventTimeUS: math.MaxInt64,
		maxEventTimeUS: math.MinInt64,
	}
	if err := scan.header.Unmarshal(headerBuf[:]); err != nil {
		return nil, fmt.Errorf("세그먼트 %s 헤더 해석 실패: %w", path, err)
	}
	if !format.ValidWriteAlign(scan.header.WriteAlignBytes) {
		// 정렬 값이 틀리면 다음 블록 자리를 계산할 수 없다. 헤더 CRC는 맞으므로
		// 손상이 아니라 알 수 없는 writer가 쓴 파일이다.
		return nil, fmt.Errorf("세그먼트 %s: write_align_bytes=%d가 유효하지 않다",
			path, scan.header.WriteAlignBytes)
	}
	if scan.header.BaseOffset != nameBase {
		// 이어 쓸 offset을 정할 수 없다(파일 이름과 헤더 중 무엇이 맞는지 모른다). 추측하지 않고 거부한다(§6 3번).
		return nil, fmt.Errorf("세그먼트 %s: 헤더 base_offset %d가 파일 이름의 %d와 다르다",
			path, scan.header.BaseOffset, nameBase)
	}
	scan.baseOffset = scan.header.BaseOffset
	scan.nextOffset = scan.header.BaseOffset
	scan.validEnd = format.SegmentHeaderLen

	// 압축 해제 상한. 블록은 목표 크기만큼 담거나, 목표보다 큰 레코드 하나를
	// 혼자 담는다(§4.3). 헤더는 CRC로 보호되지만 그래도 형식이 허용하는
	// 절대 상한으로 한 번 더 자른다 — 압축 폭탄 방어선이다.
	payloadLimit := int64(scan.header.BlockBytesTarget) + int64(opts.maxRecordBytes) + format.RecordFrameLen
	if absoluteMax := int64(format.MaxBlockBytes) + int64(format.DefaultMaxRecordBytes) + format.RecordFrameLen; payloadLimit > absoluteMax {
		payloadLimit = absoluteMax
	}

	walker := &blockWalker{
		file:         file,
		path:         path,
		fileSize:     fileSize,
		align:        scan.header.WriteAlignBytes,
		payloadLimit: payloadLimit,
		opts:         opts,
	}

	pos := int64(format.SegmentHeaderLen)
	for {
		step, err := walker.at(pos)
		if err != nil {
			return nil, err // 읽기 자체가 실패했다. 손상과 다르다.
		}
		scan.endMarker = step.marker

		if step.marker == format.MarkerBlock && step.header.FirstOffset != scan.nextOffset {
			// 블록 자체는 온전한데 offset이 이어지지 않는다. 꼬리를 잘라 이어 쓴 뒤 다시 죽으면 잘라낸 뒤의 옛 블록이 다시
			// 보일 수 있다. 받아들이면 offset이 겹치거나 빈다 — 손상으로 보고 여기서 끊는다(segment-format.md §6 3번).
			step = blockStep{
				marker: format.MarkerCorrupt,
				reason: fmt.Sprintf("위치 %d 블록의 first_offset %d가 기대한 %d와 이어지지 않는다",
					pos, step.header.FirstOffset, scan.nextOffset),
			}
		}
		if step.marker != format.MarkerBlock {
			if step.marker == format.MarkerSealed {
				scan.sealed = true
				scan.footer = step.footer
			}
			if step.marker == format.MarkerCorrupt {
				scan.corrupt = true
				scan.corruptReason = step.reason
				scan.corruptPos = pos
			}
			break
		}

		scan.entries = append(scan.entries, format.IndexEntry{
			FirstOffset:    step.header.FirstOffset,
			FilePos:        uint64(pos),
			MinEventTimeUS: step.header.MinEventTimeUS,
			MaxEventTimeUS: step.header.MaxEventTimeUS,
			RecordCount:    step.header.RecordCount,
			CompressedLen:  step.header.CompressedLen,
		})
		scan.blockCount++
		scan.nextOffset = step.header.NextOffset()
		if step.header.MinEventTimeUS < scan.minEventTimeUS {
			scan.minEventTimeUS = step.header.MinEventTimeUS
		}
		if step.header.MaxEventTimeUS > scan.maxEventTimeUS {
			scan.maxEventTimeUS = step.header.MaxEventTimeUS
		}
		pos = step.next
		scan.validEnd = pos
	}

	if scan.corrupt {
		scan.measureDiscarded(walker)
	}
	if scan.blockCount == 0 {
		// 빈 세그먼트다. 센티넬을 0으로 돌려놔야 꼬리에 MaxInt64가 들어가지 않는다.
		scan.minEventTimeUS = 0
		scan.maxEventTimeUS = 0
	}
	return scan, nil
}

// measureDiscarded는 손상 지점 뒤에 무엇이 버려지는지 세어 경고에 쓸 수치를 만든다.
//
// 손상이 **중간**에 있으면 뒤에 온전한 블록이 더 있어도 거기서 끊고 그 뒤를
// 버린다 (segment-format.md §6 5번). 조용히 버리면 아무도 모르므로 버린 양을
// 세어서 경고로 남긴다. 조사 범위는 maxCorruptProbePositions로 끊으므로
// discardedRecords는 **최소값**이다.
func (s *segmentScan) measureDiscarded(walker *blockWalker) {
	s.discardedBytes = walker.fileSize - s.validEnd

	pos := s.validEnd
	for probes := 0; probes < maxCorruptProbePositions; probes++ {
		step, err := walker.at(pos)
		if err != nil {
			return // 읽기 실패. 세어 본 것까지만 보고한다.
		}
		switch step.marker {
		case format.MarkerBlock:
			s.discardedBlocks++
			s.discardedRecords += uint64(step.header.RecordCount)
			pos = step.next
			continue
		case format.MarkerSealed, format.MarkerZero:
			return // 뒤에 더 없다
		default:
			// 정렬 단위만큼 밀어 다음 자리를 본다. 찢어진 쓰기 하나를 건너뛰는 용도다.
			pos = format.Align(pos+1, walker.align)
			if pos >= walker.fileSize {
				return
			}
		}
	}
}

// blockStep은 어떤 위치에서 무엇을 만났는지다.
type blockStep struct {
	marker format.Marker
	header format.BlockHeader
	footer format.SegmentFooter
	// next는 블록을 만났을 때 다음 블록 자리다(패딩 포함).
	next int64
	// reason은 손상일 때 사람이 읽을 이유다. 경고 로그에 들어간다.
	reason string
}

// blockWalker는 세그먼트의 한 위치를 검사한다. 버퍼를 재사용한다.
//
// 동시성 보호가 없다. 스캔은 한 번에 한 고루틴에서만 돈다.
type blockWalker struct {
	file     *os.File
	path     string
	fileSize int64
	align    uint32
	// payloadLimit은 uncompressed_len의 상한이다(압축 폭탄 방어).
	payloadLimit int64
	opts         scanOptions

	headerBuf  [format.BlockHeaderLen]byte
	footerBuf  [format.SegmentFooterLen]byte
	payloadBuf []byte
	plainBuf   []byte
}

// at은 pos 위치를 분류한다.
//
// 오류는 **읽기 실패일 때만** 돌려준다. 형식 위반은 MarkerCorrupt + reason이다.
func (w *blockWalker) at(pos int64) (blockStep, error) {
	if pos < 0 || pos >= w.fileSize {
		return blockStep{marker: format.MarkerZero}, nil
	}
	remaining := w.fileSize - pos

	// 먼저 4바이트만 보고 분류한다. 블록 헤더 56바이트를 다 읽기 전에
	// "0 영역"과 "꼬리"를 구분해야 한다.
	readLen := int64(format.BlockHeaderLen)
	if remaining < readLen {
		readLen = remaining
	}
	buf := w.headerBuf[:readLen]
	if _, err := readFullAt(w.file, buf, pos); err != nil {
		return blockStep{}, fmt.Errorf("세그먼트 %s 위치 %d 읽기 실패: %w", w.path, pos, err)
	}

	switch format.ClassifyMarker(buf) {
	case format.MarkerZero:
		return blockStep{marker: format.MarkerZero}, nil

	case format.MarkerSealed:
		return w.readFooter(pos, remaining)

	case format.MarkerCorrupt:
		return blockStep{
			marker: format.MarkerCorrupt,
			reason: fmt.Sprintf("위치 %d의 4바이트가 BLK1·SGE1·0 중 어느 것도 아니다(%x)", pos, buf[:4]),
		}, nil

	case format.MarkerBlock:
		return w.readBlock(pos, remaining, readLen)
	}
	// ClassifyMarker가 위 네 가지만 돌려주므로 여기 올 수 없다.
	return blockStep{marker: format.MarkerCorrupt, reason: "분류 실패"}, nil
}

func (w *blockWalker) readFooter(pos, remaining int64) (blockStep, error) {
	if remaining < int64(format.SegmentFooterLen) {
		return blockStep{
			marker: format.MarkerCorrupt,
			reason: fmt.Sprintf("위치 %d의 꼬리가 %d바이트만 남아 잘렸다", pos, remaining),
		}, nil
	}
	if _, err := readFullAt(w.file, w.footerBuf[:], pos); err != nil {
		return blockStep{}, fmt.Errorf("세그먼트 %s 꼬리 읽기 실패: %w", w.path, err)
	}
	var footer format.SegmentFooter
	if err := footer.Unmarshal(w.footerBuf[:]); err != nil {
		return blockStep{
			marker: format.MarkerCorrupt,
			reason: fmt.Sprintf("위치 %d의 꼬리 해석 실패: %v", pos, err),
		}, nil
	}
	return blockStep{marker: format.MarkerSealed, footer: footer}, nil
}

// readBlock은 블록 하나를 검사한다. 검사 순서가 안전의 핵심이다.
func (w *blockWalker) readBlock(pos, remaining, readLen int64) (blockStep, error) {
	if readLen < int64(format.BlockHeaderLen) {
		return blockStep{
			marker: format.MarkerCorrupt,
			reason: fmt.Sprintf("위치 %d의 블록 헤더가 %d바이트만 남아 잘렸다", pos, readLen),
		}, nil
	}
	var header format.BlockHeader
	if err := header.Unmarshal(w.headerBuf[:]); err != nil {
		// 헤더 CRC 불일치는 손상이다 (segment-format.md §6 3번).
		return blockStep{
			marker: format.MarkerCorrupt,
			reason: fmt.Sprintf("위치 %d의 블록 헤더: %v", pos, err),
		}, nil
	}

	// --- 길이 필드 검증. 할당·슬라이싱 전에 전부 끝낸다. ---
	if header.RecordCount == 0 {
		return blockStep{
			marker: format.MarkerCorrupt,
			reason: fmt.Sprintf("위치 %d의 record_count가 0이다(최소 1)", pos),
		}, nil
	}
	compressedLen := int64(header.CompressedLen)
	uncompressedLen := int64(header.UncompressedLen)
	if compressedLen <= 0 || uncompressedLen <= 0 {
		return blockStep{
			marker: format.MarkerCorrupt,
			reason: fmt.Sprintf("위치 %d의 길이가 0 이하다(compressed=%d uncompressed=%d)",
				pos, compressedLen, uncompressedLen),
		}, nil
	}
	if uncompressedLen > w.payloadLimit {
		return blockStep{
			marker: format.MarkerCorrupt,
			reason: fmt.Sprintf("위치 %d의 uncompressed_len=%d이 상한 %d을 넘는다",
				pos, uncompressedLen, w.payloadLimit),
		}, nil
	}
	// 압축 payload도 상한을 넘을 수 없다. 비압축 블록이면 둘이 같기 때문이다.
	if compressedLen > w.payloadLimit {
		return blockStep{
			marker: format.MarkerCorrupt,
			reason: fmt.Sprintf("위치 %d의 compressed_len=%d이 상한 %d을 넘는다",
				pos, compressedLen, w.payloadLimit),
		}, nil
	}
	if int64(format.BlockHeaderLen)+compressedLen > remaining {
		// 파일 범위를 넘는다 = 잘렸다 (segment-format.md §6 3번).
		return blockStep{
			marker: format.MarkerCorrupt,
			reason: fmt.Sprintf("위치 %d의 블록이 파일 끝을 넘는다(필요 %d, 남음 %d)",
				pos, int64(format.BlockHeaderLen)+compressedLen, remaining),
		}, nil
	}

	// --- payload를 읽고 CRC를 본다. ---
	w.payloadBuf = growTo(w.payloadBuf, int(compressedLen))
	payload := w.payloadBuf[:compressedLen]
	if _, err := readFullAt(w.file, payload, pos+format.BlockHeaderLen); err != nil {
		return blockStep{}, fmt.Errorf("세그먼트 %s 위치 %d payload 읽기 실패: %w", w.path, pos, err)
	}
	if got := format.CRC32C(payload); got != header.PayloadCRC32C {
		return blockStep{
			marker: format.MarkerCorrupt,
			reason: fmt.Sprintf("위치 %d의 payload_crc32c 불일치(기대 %#08x, 실제 %#08x)",
				pos, header.PayloadCRC32C, got),
		}, nil
	}

	if w.opts.verifyFraming {
		if reason := w.verifyFraming(pos, payload, header, uncompressedLen); reason != "" {
			return blockStep{marker: format.MarkerCorrupt, reason: reason}, nil
		}
	}

	return blockStep{
		marker: format.MarkerBlock,
		header: header,
		next:   format.Align(pos+int64(format.BlockHeaderLen)+compressedLen, w.align),
	}, nil
}

// verifyFraming은 payload를 풀어 레코드 프레이밍과 record_count를 확인한다.
// 손상 이유를 돌려주고, 문제가 없으면 빈 문자열을 돌려준다.
func (w *blockWalker) verifyFraming(pos int64, payload []byte, header format.BlockHeader, uncompressedLen int64) string {
	// uncompressedLen은 위에서 payloadLimit 이내임을 확인했다. 그래서 이 할당은
	// 상한이 걸린 안전한 할당이다.
	w.plainBuf = growTo(w.plainBuf, int(uncompressedLen))
	plain := w.plainBuf[:uncompressedLen]
	if err := decompressBlock(plain, payload, header.Compression); err != nil {
		return fmt.Sprintf("위치 %d의 블록 압축 해제 실패: %v", pos, err)
	}

	framePos, seen := 0, uint32(0)
	for framePos < len(plain) {
		frame, err := format.ReadRecordFrame(plain, framePos, w.opts.maxRecordBytes)
		if err != nil {
			return fmt.Sprintf("위치 %d의 블록 프레이밍: %v", pos, err)
		}
		if w.opts.verifyRecordCRC && !frame.CRCOK {
			return fmt.Sprintf("위치 %d의 블록: offset %d 레코드의 record_crc32c 불일치",
				pos, header.FirstOffset+uint64(seen))
		}
		seen++
		framePos = frame.Next
		// record_count보다 레코드가 많으면 즉시 끊는다. 외부 입력이 루프 횟수를
		// 정하게 두지 않는다.
		if seen > header.RecordCount {
			break
		}
	}
	if seen != header.RecordCount || framePos != len(plain) {
		return fmt.Sprintf("위치 %d의 블록: 레코드 %d건을 읽었으나 record_count=%d, payload %d/%d바이트 소비",
			pos, seen, header.RecordCount, framePos, len(plain))
	}
	return ""
}

// readFullAt은 buf를 다 채운다. io.ReaderAt의 짧은 읽기를 호출자가 매번
// 처리하지 않게 한다. 파일 끝에서는 io.ErrUnexpectedEOF다.
func readFullAt(r io.ReaderAt, buf []byte, off int64) (int, error) {
	n, err := r.ReadAt(buf, off)
	if err == io.EOF && n == len(buf) {
		// ReadAt은 정확히 끝까지 읽은 경우에도 EOF를 줄 수 있다.
		return n, nil
	}
	if err == io.EOF {
		return n, io.ErrUnexpectedEOF
	}
	return n, err
}

// streamRecovery는 스트림 하나를 복구한 결과다.
type streamRecovery struct {
	segments []segmentInfo
	// active는 이어 쓸 세그먼트의 스캔 결과다. sealed이거나 세그먼트가 없으면 nil이다.
	active *segmentScan
	// activeInfo는 active에 대응하는 세그먼트다.
	activeInfo segmentInfo
	// nextOffset은 복구된 스트림의 다음 레코드 offset이다.
	nextOffset uint64
	// earliestOffset은 현존하는 가장 오래된 레코드 offset이다.
	earliestOffset uint64
	// rebuiltIndexes는 .seg로 다시 만든 색인들이다. base_offset -> 색인.
	rebuiltIndexes map[uint64]*segmentIndex
}

// recoverStream은 시작할 때 스트림 전체를 복구한다 (segment-format.md §6).
//
// 1. 세그먼트를 base_offset 순으로 정렬한다.
// 2. 마지막이 아닌 세그먼트는 꼬리만 확인한다. 꼬리가 없으면 전체 스캔한다.
// 3. 마지막 세그먼트는 블록을 따라가 논리적 끝을 찾는다.
// 4. 색인을 valid_end 기준으로 다시 만든다.
//
// head와 소비자 offset 되돌리기는 writer가 한다(§6 7번). 여기서는 복구된
// next_offset을 알려주는 것까지다.
func recoverStream(lay layout, opts scanOptions, logger logWarner) (*streamRecovery, error) {
	segments, err := lay.listSegments()
	if err != nil {
		return nil, err
	}
	recovery := &streamRecovery{
		segments:       segments,
		rebuiltIndexes: make(map[uint64]*segmentIndex),
	}
	if len(segments) == 0 {
		return recovery, nil
	}
	recovery.earliestOffset = segments[0].baseOffset

	for i, info := range segments {
		isLast := i == len(segments)-1
		scan, err := scanSegmentFile(info, opts, isLast)
		if err != nil {
			return nil, err
		}

		if scan.corrupt {
			// 꼬리를 잘라 버린다. 조용히 넘기면 유실을 아무도 모른다 (§6 5번).
			logger.warn("세그먼트의 손상된 꼬리를 잘라낸다",
				"segment", info.path,
				"reason", scan.corruptReason,
				"valid_end", scan.validEnd,
				"next_offset", scan.nextOffset,
				"discarded_bytes", scan.discardedBytes,
				"discarded_blocks_at_least", scan.discardedBlocks,
				"discarded_records_at_least", scan.discardedRecords)
		}

		recovery.nextOffset = scan.nextOffset

		// 색인을 valid_end 기준으로 맞춘다 (§6 6번).
		index := loadOrRebuildIndex(info, scan, logger)
		recovery.rebuiltIndexes[info.baseOffset] = index

		// 마지막 세그먼트가 sealed가 아니면 거기에 이어 쓴다.
		if isLast && !scan.sealed {
			recovery.active = scan
			recovery.activeInfo = info
		}
	}
	return recovery, nil
}

// scanSegmentFile은 세그먼트 하나를 열어 스캔한다.
//
// isLast가 아니면 꼬리만 확인해서 전체 스캔을 건너뛴다 (§6 2번). 256MiB를
// 세그먼트마다 다 읽으면 시작 시간이 보관량에 비례해 길어진다.
// 꼬리가 없거나 깨졌으면 그 세그먼트도 전체 스캔한다.
func scanSegmentFile(info segmentInfo, opts scanOptions, isLast bool) (*segmentScan, error) {
	// 세그먼트 경로는 layout이 base_offset(숫자)으로 만든다.
	file, err := openFile(info.path, os.O_RDONLY, 0) //nolint:gosec // 세그먼트 파일명은 숫자로 생성·검증됨
	if err != nil {
		return nil, fmt.Errorf("세그먼트 %s 열기 실패: %w", info.path, err)
	}
	// 복구 스캔은 읽기만 한다. 쓴 것이 없으므로 Close가 알려줄 오류가 없고,
	// 이어 쓰기는 writer가 따로 연 핸들로 한다.
	defer file.Close() //nolint:errcheck // 읽기 전용 핸들. 내보낼 버퍼가 없어 Close가 알려줄 오류가 없다

	if !isLast {
		if scan, ok := quickFooterScan(file, info, opts); ok {
			return scan, nil
		}
	}
	return scanSegment(file, info.path, info.baseOffset, opts)
}

// quickFooterScan은 .idx가 가리키는 자리에서 꼬리를 찾아 전체 스캔을 건너뛴다.
//
// 성공 조건: .idx를 읽을 수 있고, 그 끝 위치에 온전한 꼬리가 있고, 꼬리의
// data_end가 .idx가 말하는 위치와 같다. 하나라도 어긋나면 전체 스캔으로 내린다.
func quickFooterScan(file *os.File, info segmentInfo, opts scanOptions) (*segmentScan, bool) {
	var headerBuf [format.SegmentHeaderLen]byte
	if _, err := readFullAt(file, headerBuf[:], 0); err != nil {
		return nil, false
	}
	var header format.SegmentHeader
	if err := header.Unmarshal(headerBuf[:]); err != nil {
		return nil, false
	}
	if !format.ValidWriteAlign(header.WriteAlignBytes) {
		return nil, false
	}
	index, err := readIndex(info.indexPath, info.baseOffset)
	if err != nil || len(index.entries) == 0 {
		return nil, false
	}
	dataEnd := index.dataEnd(header.WriteAlignBytes)

	var footerBuf [format.SegmentFooterLen]byte
	if _, err := readFullAt(file, footerBuf[:], dataEnd); err != nil {
		return nil, false
	}
	var footer format.SegmentFooter
	if err := footer.Unmarshal(footerBuf[:]); err != nil {
		return nil, false
	}
	if footer.DataEnd != uint64(dataEnd) || footer.NextOffset != index.nextOffset() {
		return nil, false
	}
	return &segmentScan{
		baseOffset:     info.baseOffset,
		header:         header,
		validEnd:       dataEnd,
		nextOffset:     footer.NextOffset,
		blockCount:     footer.BlockCount,
		minEventTimeUS: footer.MinEventTimeUS,
		maxEventTimeUS: footer.MaxEventTimeUS,
		entries:        index.entries,
		sealed:         true,
		footer:         footer,
		endMarker:      format.MarkerSealed,
	}, true
}

// errIsNotExist는 os.ErrNotExist 판별을 한 곳에 모은다.
func errIsNotExist(err error) bool { return errors.Is(err, os.ErrNotExist) }
