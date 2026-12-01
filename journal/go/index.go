// 색인 파일(.idx) 읽기·쓰기. 기준: spec/journal/segment-format.md §5
//
// .idx는 파생 파일이다. 손상되거나 없으면 .seg를 스캔해 재생성하고, 오류로
// 처리하지 않는다. 그래서 항목에 CRC가 없고 append-only다.
package journal

import (
	"errors"
	"fmt"
	"os"
	"sort"

	"github.com/life-coding/clips/journal/go/format"
)

// indexWriter는 블록이 **지속된 뒤** 색인 항목을 덧붙인다.
//
// .idx가 .seg보다 앞서가면 안 된다. 뒤처지는 것은 허용한다 — 재생성으로 메운다
// (segment-format.md §5). 그래서 writer는 fdatasync 뒤에만 이것을 부른다.
//
// 동시성 보호가 없다. 소유자인 StreamWriter가 자기 잠금 안에서만 쓴다.
type indexWriter struct {
	file *os.File
	path string
	// writePos는 다음 항목을 쓸 위치다. 파일 크기를 매번 묻지 않기 위해 들고 있다.
	writePos int64
	// encodeBuf는 항목 인코딩 버퍼다. 한 번의 append를 한 번의 쓰기로 묶기 위해
	// 재사용한다.
	encodeBuf []byte
}

// createIndexWriter는 .idx를 새로(또는 다시) 만든다.
//
// 기존 내용을 버린다(O_TRUNC). 세그먼트를 새로 만들 때와 색인을 재생성할 때
// 둘 다 이 경로를 쓰고, 둘 다 "지금 아는 것이 전부"가 맞다.
func createIndexWriter(path string, baseOffset uint64, entries []format.IndexEntry) (_ *indexWriter, err error) {
	// 경로는 layout이 base_offset(숫자)으로 만든다. 외부 입력이 경로가 되지 않는다.
	file, err := os.OpenFile(path, os.O_RDWR|os.O_CREATE|os.O_TRUNC, 0o640) //nolint:gosec // 색인 파일명은 숫자로 생성·검증됨
	if err != nil {
		return nil, fmt.Errorf("색인 %s 생성 실패: %w", path, err)
	}
	// 실패해서 돌아가면 방금 연 핸들을 닫는다. 이미 err로 실패를 보고하는
	// 중이므로 Close 오류로 **원인 오류를 덮지 않는다.** .idx는 파생 파일이라
	// 반쯤 쓰다 남아도 다음에 재생성된다 (segment-format.md §5).
	defer func() {
		if err != nil {
			_ = file.Close() //nolint:errcheck // 실패 정리. 원인 오류를 덮지 않는다
		}
	}()
	writer := &indexWriter{file: file, path: path}

	var header [format.IndexHeaderLen]byte
	if err = (format.IndexHeader{BaseOffset: baseOffset}).Marshal(header[:]); err != nil {
		return nil, fmt.Errorf("색인 %s 헤더 인코딩 실패: %w", path, err)
	}
	if _, err = file.WriteAt(header[:], 0); err != nil {
		return nil, fmt.Errorf("색인 %s 헤더 쓰기 실패: %w", path, err)
	}
	writer.writePos = format.IndexHeaderLen

	if len(entries) > 0 {
		if err = writer.append(entries); err != nil {
			return nil, err
		}
	}
	if err = syncDir(filepathDir(path)); err != nil {
		return nil, err
	}
	return writer, nil
}

// append는 항목들을 덧붙이고 지속시킨다.
//
// 한 번의 WriteAt으로 묶는다. 항목이 40바이트뿐이라 블록마다 쓰기를 내면
// group commit 하나가 여러 번의 작은 쓰기가 된다.
func (w *indexWriter) append(entries []format.IndexEntry) error {
	if len(entries) == 0 {
		return nil
	}
	need := len(entries) * format.IndexEntryLen
	w.encodeBuf = growTo(w.encodeBuf, need)
	for i, entry := range entries {
		if err := entry.Marshal(w.encodeBuf[i*format.IndexEntryLen:]); err != nil {
			return fmt.Errorf("색인 %s 항목 인코딩 실패: %w", w.path, err)
		}
	}
	if _, err := w.file.WriteAt(w.encodeBuf[:need], w.writePos); err != nil {
		return fmt.Errorf("색인 %s 쓰기(위치 %d, %d항목) 실패: %w", w.path, w.writePos, len(entries), err)
	}
	w.writePos += int64(need)
	if err := datasync(w.file); err != nil {
		return fmt.Errorf("색인 %s sync 실패: %w", w.path, err)
	}
	return nil
}

func (w *indexWriter) close() error {
	if err := w.file.Close(); err != nil {
		return fmt.Errorf("색인 %s 닫기 실패: %w", w.path, err)
	}
	return nil
}

// segmentIndex는 세그먼트 하나의 색인 항목 전체다.
//
// 전부 메모리에 올린다. 256MiB 세그먼트에 256KiB 블록이면 항목이 1024개,
// 40KiB다. 이진 탐색을 위해 올려 두는 비용이 무시할 만하다.
type segmentIndex struct {
	baseOffset uint64
	entries    []format.IndexEntry
}

// readIndex는 .idx를 읽는다.
//
// 읽을 수 없으면(없음, magic·CRC 불일치, 잘린 항목) 오류를 돌려주지만, 호출자는
// 이것을 **재생성 신호로** 다루고 실패시키지 않는다 (segment-format.md §5).
//
// baseOffsetWant와 헤더의 base_offset이 다르면 다른 세그먼트의 색인이 흘러든
// 것이므로 거절한다.
func readIndex(path string, baseOffsetWant uint64) (*segmentIndex, error) {
	raw, err := os.ReadFile(path) //nolint:gosec // 색인 파일명은 숫자로 생성·검증됨
	if err != nil {
		return nil, fmt.Errorf("색인 %s 읽기 실패: %w", path, err)
	}
	if len(raw) < format.IndexHeaderLen {
		return nil, fmt.Errorf("색인 %s가 헤더보다 짧다(%d바이트)", path, len(raw))
	}
	var header format.IndexHeader
	if err := header.Unmarshal(raw); err != nil {
		return nil, fmt.Errorf("색인 %s 헤더 해석 실패: %w", path, err)
	}
	if header.BaseOffset != baseOffsetWant {
		return nil, fmt.Errorf("색인 %s의 base_offset=%d이 세그먼트(%d)와 다르다",
			path, header.BaseOffset, baseOffsetWant)
	}

	body := raw[format.IndexHeaderLen:]
	// 마지막 항목이 찢어져 있을 수 있다(블록은 지속됐지만 색인 쓰기 중에 죽은 경우).
	// 온전한 항목까지만 쓴다. 뒤처진 색인은 허용된다.
	count := len(body) / format.IndexEntryLen
	index := &segmentIndex{baseOffset: header.BaseOffset, entries: make([]format.IndexEntry, count)}
	for i := 0; i < count; i++ {
		if err := index.entries[i].Unmarshal(body[i*format.IndexEntryLen:]); err != nil {
			return nil, fmt.Errorf("색인 %s %d번째 항목 해석 실패: %w", path, i, err)
		}
	}
	return index, nil
}

// nextOffset은 색인이 아는 마지막 블록 다음 offset이다. 항목이 없으면 base_offset이다.
func (i *segmentIndex) nextOffset() uint64 {
	if len(i.entries) == 0 {
		return i.baseOffset
	}
	return i.entries[len(i.entries)-1].NextOffset()
}

// dataEnd는 색인이 아는 블록 영역의 끝이다.
//
// 마지막 항목의 file_pos + 헤더 + payload를 정렬한 값이다. sealed 세그먼트의
// 꼬리가 바로 그 자리에 있으므로, 전체 스캔 없이 꼬리를 찾는 데 쓴다.
func (i *segmentIndex) dataEnd(writeAlignBytes uint32) int64 {
	if len(i.entries) == 0 {
		return format.SegmentHeaderLen
	}
	last := i.entries[len(i.entries)-1]
	return format.Align(
		int64(last.FilePos)+int64(format.BlockHeaderLen)+int64(last.CompressedLen),
		writeAlignBytes)
}

// findBlockForOffset은 offset을 담은 블록 항목의 색인을 돌려준다.
//
// first_offset에 대한 이진 탐색이다 (segment-format.md §5.1). offset이 이
// 세그먼트 범위 밖이면 -1이다.
func (i *segmentIndex) findBlockForOffset(offset uint64) int {
	if len(i.entries) == 0 || offset < i.entries[0].FirstOffset || offset >= i.nextOffset() {
		return -1
	}
	// first_offset <= offset인 마지막 항목을 찾는다.
	found := sort.Search(len(i.entries), func(k int) bool {
		return i.entries[k].FirstOffset > offset
	}) - 1
	if found < 0 {
		return -1
	}
	return found
}

// findBlockForTime은 max_event_time_us >= timeUS인 **첫** 항목을 돌려준다.
//
// min/max 범위가 겹칠 수 있으므로(장비 시계 오차, 늦게 도착한 로그) 그 뒤의
// 블록을 모두 보되 최종 판정은 읽은 레코드의 event_time_us로 한다
// (segment-format.md §5.1). 즉 이 함수는 **시작점**만 준다.
//
// 그런 항목이 없으면(전부 timeUS보다 과거) len(entries)를 돌려준다.
func (i *segmentIndex) findBlockForTime(timeUS int64) int {
	// max_event_time_us는 단조 증가가 아니므로 이진 탐색을 쓸 수 없다.
	// 블록이 세그먼트당 1024개 수준이라 선형 탐색으로 충분하다.
	for k := range i.entries {
		if i.entries[k].MaxEventTimeUS >= timeUS {
			return k
		}
	}
	return len(i.entries)
}

// loadOrRebuildIndex는 .idx를 읽고, 못 읽으면 스캔 결과로 다시 만든다.
//
// 색인이 세그먼트보다 뒤처진 경우(next_offset이 작다)도 재생성한다. 앞서가는
// 경우는 색인이 가리키는 블록이 없다는 뜻이므로 반드시 재생성해야 한다.
func loadOrRebuildIndex(info segmentInfo, scan *segmentScan, logger logWarner) *segmentIndex {
	index, err := readIndex(info.indexPath, info.baseOffset)
	switch {
	case err == nil && index.nextOffset() == scan.nextOffset:
		return index
	case err != nil && !errors.Is(err, os.ErrNotExist):
		logger.warn("색인을 다시 만든다", "segment", info.path, "reason", err.Error())
	}
	return &segmentIndex{baseOffset: info.baseOffset, entries: scan.entries}
}

// logWarner는 경고만 받는 좁은 인터페이스다. 색인·복구 코드가 slog 전체에
// 의존하지 않게 하고, 테스트에서 경고를 세기 쉽게 한다.
type logWarner interface {
	warn(msg string, args ...any)
}
