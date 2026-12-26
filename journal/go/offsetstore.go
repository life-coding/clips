// head 파일과 소비자 offset 파일의 읽기·쓰기.
// 기준: spec/journal/segment-format.md §8, §9
//
// 둘 다 임시 파일 + rename으로 교체하므로 reader는 부분 갱신을 보지 않는다.
package journal

import (
	"fmt"
	"os"
	"strings"

	"github.com/life-coding/clips/journal/go/format"
)

// offsetStore는 스트림 하나의 head와 소비자 offset 파일들을 다룬다.
//
// 파일마다 읽고 쓰므로 상태가 없고, 여러 고루틴에서 동시에 써도 안전하다.
// 다만 **같은 소비자 이름에 동시에 쓰면 서로 덮어쓴다** — 소비자 하나당 Reader
// 하나라는 규칙으로 막는다 (streams.md §2).
type offsetStore struct {
	lay layout
}

// readHead는 head 파일을 읽는다.
//
// 파일이 없으면 (Head{}, false, nil)이다. 새 스트림이라는 뜻이고 오류가 아니다.
func (s offsetStore) readHead() (format.Head, bool, error) {
	raw, err := readFile(s.lay.headPath())
	if err != nil {
		if errIsNotExist(err) {
			return format.Head{}, false, nil
		}
		return format.Head{}, false, fmt.Errorf("head %s 읽기 실패: %w", s.lay.headPath(), err)
	}
	var head format.Head
	if err := head.Unmarshal(raw); err != nil {
		return format.Head{}, false, fmt.Errorf("head %s 해석 실패: %w", s.lay.headPath(), err)
	}
	return head, true, nil
}

// writeHead는 head를 원자적으로 교체한다.
//
// **블록을 fdatasync로 지속시킨 뒤에만** 부른다 (segment-format.md §8 갱신 시점).
// 순서를 뒤집으면 reader가 아직 디스크에 없는 레코드를 읽으러 간다.
func (s offsetStore) writeHead(head format.Head) error {
	var buf [format.HeadLen]byte
	if err := head.Marshal(buf[:]); err != nil {
		return fmt.Errorf("head 인코딩 실패: %w", err)
	}
	if err := writeFileAtomic(s.lay.headPath(), buf[:], 0o640); err != nil {
		return fmt.Errorf("head %s 쓰기 실패: %w", s.lay.headPath(), err)
	}
	return nil
}

// readConsumer는 소비자 offset 파일을 읽는다.
//
// 파일이 없으면 (ConsumerOffset{}, false, nil)이다. 새 소비자라는 뜻이고,
// 시작 위치는 소비자 설정(earliest/latest)이 정한다 (segment-format.md §9).
//
// consumer는 호출 전에 ValidateConsumerName을 통과해야 한다.
func (s offsetStore) readConsumer(consumer string) (format.ConsumerOffset, bool, error) {
	if err := format.ValidateConsumerName(consumer); err != nil {
		return format.ConsumerOffset{}, false, err
	}
	path := s.lay.offsetPath(consumer)
	// consumer는 위에서 ValidateConsumerName을 통과했다(경로 문자 금지,
	// segment-format.md §7). 그래서 외부 입력이 경로를 벗어나지 못한다.
	raw, err := readFile(path) //nolint:gosec // 소비자 이름은 ValidateConsumerName으로 검증됨
	if err != nil {
		if errIsNotExist(err) {
			return format.ConsumerOffset{}, false, nil
		}
		return format.ConsumerOffset{}, false, fmt.Errorf("소비자 offset %s 읽기 실패: %w", path, err)
	}
	var offset format.ConsumerOffset
	if err := offset.Unmarshal(raw); err != nil {
		return format.ConsumerOffset{}, false, fmt.Errorf("소비자 offset %s 해석 실패: %w", path, err)
	}
	return offset, true, nil
}

// writeConsumer는 소비자 offset을 원자적으로 교체한다.
//
// 소비자가 레코드를 **처리한 뒤** 부른다. 그래서 전달 보장이 최소 1회다
// (segment-format.md §9 전달 보장).
func (s offsetStore) writeConsumer(consumer string, offset format.ConsumerOffset) error {
	if err := format.ValidateConsumerName(consumer); err != nil {
		return err
	}
	var buf [format.ConsumerOffsetLen]byte
	if err := offset.Marshal(buf[:]); err != nil {
		return fmt.Errorf("소비자 %s offset 인코딩 실패: %w", consumer, err)
	}
	path := s.lay.offsetPath(consumer)
	if err := writeFileAtomic(path, buf[:], 0o640); err != nil {
		return fmt.Errorf("소비자 offset %s 쓰기 실패: %w", path, err)
	}
	return nil
}

// ensureConsumerCopyDir은 소비자 위치 사본 디렉터리를 만든다(segment-format.md §9.1). writer가 열 때 만들지만, reader가
// writer보다 먼저 커밋할 수 있으므로(같은 프로세스가 아니다) reader도 처음 한 번 확인한다.
func (s offsetStore) ensureConsumerCopyDir() error {
	dir := s.lay.consumerCopyDir()
	if dir == "" {
		return nil
	}
	if err := os.MkdirAll(dir, 0o750); err != nil { //nolint:gosec // 설정 spill 루트 + 고정 이름
		return fmt.Errorf("소비자 위치 사본 디렉터리 %s 생성 실패: %w", dir, err)
	}
	return nil
}

// writeConsumerCopy는 performance 모드에서 소비자 위치 사본을 원자적으로 교체한다(segment-format.md §9.1).
// 원본(writeConsumer)을 교체한 **뒤** 부른다. durable 모드면 아무것도 하지 않는다.
func (s offsetStore) writeConsumerCopy(consumer string, offset format.ConsumerOffset) error {
	if s.lay.consumerCopyDir() == "" {
		return nil
	}
	if err := format.ValidateConsumerName(consumer); err != nil {
		return err
	}
	var buf [format.ConsumerOffsetLen]byte
	if err := offset.Marshal(buf[:]); err != nil {
		return fmt.Errorf("소비자 %s offset 인코딩 실패: %w", consumer, err)
	}
	path := s.lay.offsetCopyPath(consumer)
	if err := writeFileAtomic(path, buf[:], 0o640); err != nil {
		return fmt.Errorf("소비자 위치 사본 %s 쓰기 실패(원본은 바뀌었다): %w", path, err)
	}
	return nil
}

// deleteConsumer는 소비자 offset 원본과 사본을 둘 다 지운다(segment-format.md §9 파일 지우기). 사본을 남기면 §9.2가 그
// 소비자를 되살린다. 없으면 오류가 아니다.
func (s offsetStore) deleteConsumer(consumer string) error {
	if err := format.ValidateConsumerName(consumer); err != nil {
		return err
	}
	paths := []string{s.lay.offsetPath(consumer)}
	if s.lay.consumerCopyDir() != "" {
		paths = append(paths, s.lay.offsetCopyPath(consumer))
	}
	for _, path := range paths {
		if err := os.Remove(path); err != nil && !errIsNotExist(err) { //nolint:gosec // 소비자 이름은 ValidateConsumerName으로 검증됨
			return fmt.Errorf("소비자 offset %s 지우기 실패: %w", path, err)
		}
		if err := syncDir(filepathDir(path)); err != nil {
			return err
		}
	}
	return nil
}

// restoreConsumerCopies는 spill의 소비자 위치 사본을 primary로 덮어써 되살린다(segment-format.md §9.2 3번). 지속 위치를 잃은
// 스트림을 여는 writer만 부른다. 깨진 사본은 건너뛰고 warn으로 알린다. 되살린 소비자 이름을 돌려준다.
func (s offsetStore) restoreConsumerCopies(warn func(msg string, args ...any)) ([]string, error) {
	dir := s.lay.consumerCopyDir()
	if dir == "" {
		return nil, nil
	}
	names, err := listOffsetNames(dir)
	if err != nil {
		return nil, err
	}
	restored := make([]string, 0, len(names))
	for _, name := range names {
		path := s.lay.offsetCopyPath(name)
		raw, err := readFile(path) //nolint:gosec // 이름은 listOffsetNames가 ValidateConsumerName으로 거른다
		if err != nil {
			warn("소비자 위치 사본을 읽을 수 없어 건너뛴다", "consumer", name, "error", err)
			continue
		}
		var offset format.ConsumerOffset
		if err := offset.Unmarshal(raw); err != nil {
			warn("소비자 위치 사본이 깨져 건너뛴다", "consumer", name, "error", err)
			continue
		}
		if err := s.writeConsumer(name, offset); err != nil {
			return restored, err
		}
		restored = append(restored, name)
	}
	return restored, nil
}

// rewindConsumerCopies는 next보다 앞선 소비자 위치 사본을 next로 되돌린다(segment-format.md §6 7번을 사본에도, §9.1).
// writer가 열 때 원본을 되돌린 **뒤** 부른다. durable 모드(사본 없음)면 아무것도 하지 않는다. 깨진 사본은 그대로 두고
// warn으로 알린다 — §9.2 복원이 깨진 사본을 건너뛴다.
func (s offsetStore) rewindConsumerCopies(next uint64, nowUS int64, warn func(msg string, args ...any)) error {
	dir := s.lay.consumerCopyDir()
	if dir == "" {
		return nil
	}
	names, err := listOffsetNames(dir)
	if err != nil {
		return err
	}
	for _, name := range names {
		raw, err := readFile(s.lay.offsetCopyPath(name)) //nolint:gosec // 이름은 listOffsetNames가 ValidateConsumerName으로 거른다
		if err != nil {
			warn("소비자 위치 사본을 읽을 수 없다. 그대로 둔다", "consumer", name, "error", err)
			continue
		}
		var offset format.ConsumerOffset
		if err := offset.Unmarshal(raw); err != nil {
			warn("소비자 위치 사본이 깨졌다. 그대로 둔다", "consumer", name, "error", err)
			continue
		}
		if offset.CommittedNextOffset <= next {
			continue
		}
		warn("소비자 위치 사본이 복구된 next_offset보다 앞서 있다. 되돌린다",
			"consumer", name, "copy_committed_next_offset", offset.CommittedNextOffset, "recovered_next_offset", next)
		offset.CommittedNextOffset = next
		offset.CommitTimeUS = nowUS
		if err := s.writeConsumerCopy(name, offset); err != nil {
			return err
		}
	}
	return nil
}

// listConsumers는 offset 파일이 있는 소비자 이름을 돌려준다.
//
// 아직 한 번도 커밋하지 않은 소비자는 파일이 없으므로 나오지 않는다.
// journal-cli stat과 보관 판단이 둘 다 이것을 쓴다.
func (s offsetStore) listConsumers() ([]string, error) {
	return listOffsetNames(s.lay.consumersDir())
}

// listOffsetNames는 dir 안 <name>.offset 파일의 소비자 이름이다. 이름 규칙을 어긴 파일은 무시한다.
func listOffsetNames(dir string) ([]string, error) {
	entries, err := os.ReadDir(dir)
	if err != nil {
		if errIsNotExist(err) {
			return nil, nil
		}
		return nil, fmt.Errorf("소비자 디렉터리 %s 읽기 실패: %w", dir, err)
	}
	names := make([]string, 0, len(entries))
	for _, entry := range entries {
		if entry.IsDir() {
			continue
		}
		name, found := strings.CutSuffix(entry.Name(), ".offset")
		if !found {
			continue // 교체 중의 .offset.tmp 등
		}
		// 이름 규칙을 어긴 파일은 우리가 만든 것이 아니다. 무시한다.
		if err := format.ValidateConsumerName(name); err != nil {
			continue
		}
		names = append(names, name)
	}
	return names, nil
}
