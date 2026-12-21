// written 파일: writer가 "여기까지 쓰였다(아직 지속되었다고 보장하지 않는다)"를 공개한다.
// 기준: spec/journal/segment-format.md §8.2 · spec/journal/streams.md §2.1 (S23, AL-D19)
//
// head는 fdatasync 뒤에야 움직이므로 durable 모드에서 fsync가 멈추면(1초~33초 기록) head를 기다리는 realtime도 멈춘다.
// written은 블록 WriteAt 직후 공개해 fsync와 무관하게 realtime이 읽게 한다.
package journal

import (
	"fmt"
	"os"
	"path/filepath"

	"github.com/life-coding/clips/journal/go/format"
)

// writtenFile은 스트림 디렉터리 안 written 파일 이름이다(segment-format.md §2).
const writtenFile = "written"

// writtenPath는 written 파일이다. head처럼 항상 primary다(§2.1).
func (l layout) writtenPath() string { return filepath.Join(l.primaryDir, writtenFile) }

// writtenPublisher는 writer가 열어 둔 written 파일이다.
//
// **제자리 덮어쓰기만 한다(pwrite, fdatasync·rename 없음)** — 이 값은 장애 뒤 의미가 없어 지속시킬 필요가 없고, rename은
// 디렉터리 메타데이터를 건드려 fsync가 멈춘 파일시스템에서 같이 멈출 수 있다(§8.2 갱신 방법). 그래서 reader는 찢어진 56B를
// 볼 수 있고, CRC로 걸러 직전 값을 쓴다.
//
// 동시성 보호가 없다. StreamWriter가 mu 안에서만 쓴다. buf를 재사용해 블록마다 할당하지 않는다.
type writtenPublisher struct {
	file *os.File
	buf  [format.HeadLen]byte
	last format.Head
}

// openWrittenPublisher는 written 파일을 열고(없으면 만든다) 처음 값을 쓴다.
//
// 복구를 마친 writer가 append를 받기 **전에** 부른다. 처음 값은 복구된 head다(§6 8번) — 장애 전 written은 지속되지 않은
// 블록을 가리킬 수 있으므로 믿지 않고 덮어쓴다.
func openWrittenPublisher(path string, initial format.Head) (*writtenPublisher, error) {
	file, err := openFile(path, os.O_RDWR|os.O_CREATE, 0o640) //nolint:gosec // 경로는 layout이 만든다(설정 루트 + 고정 이름)
	if err != nil {
		return nil, fmt.Errorf("written %s 열기 실패: %w", path, err)
	}
	p := &writtenPublisher{file: file}
	if err := p.publish(initial); err != nil {
		_ = file.Close() //nolint:errcheck // 실패 정리. 원인 오류를 덮지 않는다
		return nil, err
	}
	return p, nil
}

// publish는 written을 제자리에 덮어쓴다. 위치(offset·세그먼트·data_end)가 같으면 쓰지 않는다 — 시각만 바뀐 쓰기는
// reader에게 새 정보가 없다.
func (p *writtenPublisher) publish(h format.Head) error {
	if h.NextOffset == p.last.NextOffset && h.SegmentBaseOffset == p.last.SegmentBaseOffset && h.DataEnd == p.last.DataEnd &&
		p.last.UpdatedTimeUS != 0 {
		return nil
	}
	if err := h.MarshalWritten(p.buf[:]); err != nil {
		return fmt.Errorf("written 인코딩 실패: %w", err)
	}
	if _, err := p.file.WriteAt(p.buf[:], 0); err != nil {
		return fmt.Errorf("written %s 쓰기 실패: %w", p.file.Name(), err)
	}
	p.last = h
	return nil
}

// close는 파일을 닫는다. 지속시키지 않으므로(위 주석) Close가 알려줄 지속성 오류는 없지만 쓰기 핸들이라 오류를 돌려준다.
func (p *writtenPublisher) close() error {
	if err := p.file.Close(); err != nil {
		return fmt.Errorf("written %s 닫기 실패: %w", p.file.Name(), err)
	}
	return nil
}

// publishWrittenLocked는 방금 쓴 블록까지를 written으로 공개한다. flushBlockLocked가 WriteAt 직후 부른다(mu 안).
//
// 공개 실패는 append를 실패시키지 않는다: written은 realtime의 지연을 줄이는 **보조** 위치이고, 실패하면 reader는 head로
// 물러선다(§8.2 "없거나 깨졌을 때"). 수신을 written 하나 때문에 멈추지 않는다(G2 수신 우선). 대신 경고를 남긴다 — 한 번만
// 남기지 않는 이유: 계속 실패하면 운영자가 계속 봐야 한다. 같은 원인이면 디스크·tmpfs 오류가 다른 곳에서도 먼저 보인다.
func (w *StreamWriter) publishWrittenLocked() {
	if w.written == nil || w.seg == nil {
		return
	}
	h := format.Head{
		NextOffset:        w.seg.nextOffset,
		SegmentBaseOffset: w.seg.header.BaseOffset,
		DataEnd:           uint64(w.seg.dataEnd),
		UpdatedTimeUS:     w.nowUS(),
	}
	if err := w.written.publish(h); err != nil {
		w.log.Warn("written 공개 실패. reader는 head로 물러선다", "error", err)
	}
}

// readWritten은 written 파일을 읽는다. 없으면 (Head{}, false, nil), 찢어졌거나 깨졌으면 오류다.
func (s offsetStore) readWritten() (format.Head, bool, error) {
	path := s.lay.writtenPath()
	raw, err := readFile(path)
	if err != nil {
		if errIsNotExist(err) {
			return format.Head{}, false, nil
		}
		return format.Head{}, false, fmt.Errorf("written %s 읽기 실패: %w", path, err)
	}
	var h format.Head
	if err := h.UnmarshalWritten(raw); err != nil {
		return format.Head{}, false, fmt.Errorf("written %s 해석 실패: %w", path, err)
	}
	return h, true, nil
}
