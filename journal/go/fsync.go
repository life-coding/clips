// 지속성 원시 연산: 데이터 sync, 사전 할당, 디렉터리 sync.
// 기준: docs/architecture.md §4.3 "쓰기: group commit, fdatasync 사용"
//
// OS별 구현은 fsync_linux.go와 fsync_other.go에 있다. 운영 대상은 Linux
// 어플라이언스이고, 다른 OS는 개발·테스트용이므로 안전한 쪽(느린 쪽)으로 맞춘다.
package journal

import (
	"fmt"
	"os"
)

// syncDir은 디렉터리 엔트리를 지속시킨다.
//
// 파일을 rename하거나 만든 뒤에 필요하다. 파일 내용이 fsync되어도 디렉터리
// 엔트리가 지속되지 않으면 재시작 후 파일이 보이지 않을 수 있다
// (segment-format.md §9: "디렉터리 fsync까지 하면 더 안전하다").
//
// 디렉터리는 읽기 전용으로 열어도 fsync할 수 있다.
func syncDir(dir string) error {
	f, err := os.Open(dir)
	if err != nil {
		return fmt.Errorf("디렉터리 %s 열기 실패: %w", dir, err)
	}
	// Close 오류는 읽기 전용 핸들이라 의미가 없다. sync 오류만 돌려준다.
	defer f.Close()
	if err := f.Sync(); err != nil {
		return fmt.Errorf("디렉터리 %s fsync 실패: %w", dir, err)
	}
	return nil
}

// writeFileAtomic은 임시 파일에 쓰고 sync한 뒤 rename으로 교체한다.
//
// head와 소비자 offset 파일이 이 절차를 쓴다. rename이 원자적이므로 reader는
// **부분 갱신을 절대 보지 않는다** (segment-format.md §8, §9).
//
// 절차: tmp 쓰기 → fdatasync(tmp) → rename → fsync(dir).
// 마지막 디렉터리 sync까지 해야 rename 자체가 지속된다.
func writeFileAtomic(path string, data []byte, perm os.FileMode) error {
	tmp := path + ".tmp"
	f, err := os.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, perm)
	if err != nil {
		return fmt.Errorf("임시 파일 %s 열기 실패: %w", tmp, err)
	}
	// 실패 경로에서 임시 파일을 남기지 않는다. 성공하면 rename으로 사라진다.
	defer func() {
		if err != nil {
			_ = f.Close()
			_ = os.Remove(tmp)
		}
	}()

	if _, err = f.Write(data); err != nil {
		return fmt.Errorf("임시 파일 %s 쓰기 실패: %w", tmp, err)
	}
	if err = datasync(f); err != nil {
		return fmt.Errorf("임시 파일 %s sync 실패: %w", tmp, err)
	}
	// 쓰기 경로이므로 Close 오류도 확인한다. 버퍼된 오류가 여기서 나올 수 있다.
	if err = f.Close(); err != nil {
		return fmt.Errorf("임시 파일 %s 닫기 실패: %w", tmp, err)
	}
	if err = os.Rename(tmp, path); err != nil {
		return fmt.Errorf("%s -> %s rename 실패: %w", tmp, path, err)
	}
	if err = syncDir(filepathDir(path)); err != nil {
		return err
	}
	return nil
}
