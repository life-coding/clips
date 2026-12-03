// 지속성 원시 연산: 데이터 sync, 사전 할당, 디렉터리 sync.
// 기준: docs/architecture.md §4.3 "쓰기: group commit, fdatasync 사용"
//
// OS별 구현은 fsync_linux.go와 fsync_other.go에 있다. 운영 대상은 Linux
// 어플라이언스이고, 다른 OS는 개발·테스트용이므로 안전한 쪽(느린 쪽)으로 맞춘다.
package journal

import (
	"fmt"
	"os"
	"time"
)

// syncHook은 테스트 전용이다. nil이 아니면 모든 데이터·디렉터리 sync 앞에서 불린다.
//
// 왜 두는가: fsync 지연이 튀는 디스크(I1 D1, WSL)에서 writer가 어떻게 버티는지를
// 실제 디스크 상태에 기대지 않고 결정적으로 시험하려는 것이다. 운영 코드는 설정하지 않는다.
// writer를 열기 **전에** 설정하고 닫은 **뒤에** 되돌려야 한다(잠금 없이 읽는다).
var syncHook func(path string)

// datasync는 파일 데이터를 지속시킨다(Linux fdatasync, 그 밖의 OS fsync).
func datasync(f *os.File) error {
	if h := syncHook; h != nil {
		h(f.Name())
	}
	return osDatasync(f)
}

// syncDir은 디렉터리 엔트리를 지속시킨다.
//
// 파일을 rename하거나 만든 뒤에 필요하다. 파일 내용이 fsync되어도 디렉터리
// 엔트리가 지속되지 않으면 재시작 후 파일이 보이지 않을 수 있다
// (segment-format.md §9: "디렉터리 fsync까지 하면 더 안전하다").
//
// 디렉터리는 읽기 전용으로 열어도 fsync할 수 있다.
func syncDir(dir string) error {
	// 디렉터리 경로는 layout이 만든다(외부 입력이 경로가 되지 않는다).
	f, err := os.Open(dir) //nolint:gosec // 디렉터리 경로는 설정 루트 + 고정 이름으로 조립된다
	if err != nil {
		return fmt.Errorf("디렉터리 %s 열기 실패: %w", dir, err)
	}
	// 읽기 전용으로 연 디렉터리 핸들이다. 쓴 것이 없으므로 Close가 늦게
	// 알려줄 오류가 없다. 지속성은 아래 Sync가 책임지고 그 오류만 돌려준다.
	defer f.Close() //nolint:errcheck // 읽기 전용 핸들. 지속성은 Sync가 보장한다
	if h := syncHook; h != nil {
		h(dir)
	}
	if err := f.Sync(); err != nil {
		if skipDirSyncError(err) {
			return nil
		}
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
	f, err := os.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, perm) //nolint:gosec // path는 layout이 만든 경로다(외부 입력이 아니다)
	if err != nil {
		return fmt.Errorf("임시 파일 %s 열기 실패: %w", tmp, err)
	}
	// 실패 경로에서 임시 파일을 남기지 않는다. 성공하면 rename으로 사라진다.
	//
	// 여기서는 Close·Remove 오류를 버린다. 이미 err로 실패를 돌려주는 중이고,
	// 치우다가 난 오류로 **원인 오류를 덮으면 안 된다.** 임시 파일이 남더라도
	// 다음 쓰기가 O_TRUNC로 덮으므로 누적되지 않는다.
	defer func() {
		if err != nil {
			_ = f.Close()      //nolint:errcheck // 실패 정리. 원인 오류를 덮지 않는다
			_ = os.Remove(tmp) //nolint:errcheck // 같음. 남아도 다음 쓰기가 O_TRUNC로 덮는다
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
	if err = replaceFile(tmp, path); err != nil {
		return fmt.Errorf("%s -> %s rename 실패: %w", tmp, path, err)
	}
	if err = syncDir(filepathDir(path)); err != nil {
		return err
	}
	return nil
}

// renameDeadline·renameMaxSleep은 Windows에서 열린 파일 때문에 rename을 다시 하는 최대 시간과 대기 상한이다.
// reader가 파일을 여는 시간(마이크로초)보다 훨씬 길다. Java DurableFiles와 같은 값이다.
const (
	renameDeadline = 2 * time.Second
	renameMaxSleep = 50 * time.Millisecond
)

// replaceFile은 tmp를 dst 자리로 rename한다(있으면 덮어쓴다).
//
// **Windows에서만** 다른 핸들이 dst를 열고 있어 실패하면(retryableRenameError) 1ms부터 두 배씩(최대
// renameMaxSleep) renameDeadline 동안 다시 한다. 교체는 여전히 rename 한 번이라 원자성은 그대로다. 파일을
// 오래 여는 다른 프로세스(백신 등)가 있으면 마지막 오류를 돌려준다 — 무한정 막히는 것보다 commit 실패를
// 알리는 쪽이 낫다. Linux에서는 다시 하지 않는다(동작이 예전과 같다).
func replaceFile(tmp, dst string) error {
	deadline := time.Now().Add(renameDeadline)
	sleep := time.Millisecond
	for {
		err := os.Rename(tmp, dst) //nolint:gosec // 경로는 layout이 만든다(외부 입력이 아니다)
		if err == nil || !retryableRenameError(err) || time.Now().After(deadline) {
			return err
		}
		time.Sleep(sleep)
		sleep = min(sleep*2, renameMaxSleep)
	}
}
