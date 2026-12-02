// writer 잠금: 스트림 하나에 writer는 하나 (streams.md §1).
//
// Java writer(JournalWriter)와 **같은 파일·같은 OS 잠금**을 잡는다. 그래야 Go writer와 Java
// writer가 같은 스트림에 동시에 뜨면 늦게 온 쪽이 실패한다(작업 C5). 파일은
// <primary>/<stream>/writer.lock이고, 잠금 방식은 OS별 파일(writerlock_unix.go,
// writerlock_windows.go)에 있다.
package journal

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sync"
)

// writerLockFileName은 Java StreamLayout.writerLockPath()와 같아야 한다.
const writerLockFileName = "writer.lock"

// errLockHeld는 OS별 lockFile이 "다른 쪽이 잡고 있다"를 알리는 값이다. 그 밖의 오류(권한,
// 잠금을 지원하지 않는 파일시스템)와 구분해야 ErrLocked를 정확히 돌려줄 수 있다.
var errLockHeld = errors.New("잠금을 다른 프로세스가 잡고 있다")

// heldWriterLocks는 이 프로세스가 잡은 writer 잠금이다.
//
// 왜 필요한가: POSIX fcntl 잠금은 **프로세스 단위**다. 같은 프로세스가 같은 파일을 두 번
// 잠그면 둘 다 성공하고, 더 나쁘게는 그 파일의 fd를 아무거나 닫아도 프로세스의 잠금이 전부
// 풀린다. 그래서 같은 프로세스의 두 번째 OpenWriter는 파일을 열기 **전에** 여기서
// 막는다. Java가 같은 JVM 안의 두 번째 tryLock을 OverlappingFileLockException으로
// 막는 것과 같은 역할이다.
var heldWriterLocks = struct {
	sync.Mutex
	paths map[string]struct{}
}{paths: make(map[string]struct{})}

// writerLock은 잡은 잠금이다. release가 풀 때까지 파일을 열어 둔다(닫으면 OS가 푼다).
type writerLock struct {
	file *os.File
	key  string
}

// acquireWriterLock은 primaryDir/writer.lock을 기다리지 않고 잠근다.
//
// 다른 writer(이 프로세스든 다른 프로세스든, Go든 Java든)가 잡고 있으면 ErrLocked로
// 감싼 오류를 돌려준다. primaryDir은 이미 있어야 한다(layout.ensureDirs 뒤에 부른다).
//
// 잠금 파일은 지우지 않는다. 지우면 다른 프로세스가 열어 둔 옛 inode와 새로 만든 파일을
// 서로 다른 두 writer가 각각 잠그는 경쟁이 생긴다. Java도 지우지 않는다.
func acquireWriterLock(primaryDir string) (*writerLock, error) {
	// 같은 디렉터리를 다른 경로(상대 경로, 심볼릭 링크)로 열어도 같은 키가 되게 한다.
	dir, err := filepath.EvalSymlinks(primaryDir)
	if err != nil {
		return nil, fmt.Errorf("스트림 디렉터리 %s 확인 실패: %w", primaryDir, err)
	}
	dir, err = filepath.Abs(dir)
	if err != nil {
		return nil, fmt.Errorf("스트림 디렉터리 %s 확인 실패: %w", primaryDir, err)
	}
	path := filepath.Join(dir, writerLockFileName)

	heldWriterLocks.Lock()
	defer heldWriterLocks.Unlock()
	if _, held := heldWriterLocks.paths[path]; held {
		return nil, fmt.Errorf("%w: %s를 이 프로세스의 다른 writer가 잡고 있다", ErrLocked, path)
	}
	file, err := os.OpenFile(path, os.O_RDWR|os.O_CREATE, 0o640) //nolint:gosec // 설정 루트 + 검증된 스트림 이름 + 고정 이름
	if err != nil {
		return nil, fmt.Errorf("writer 잠금 파일 %s 열기 실패: %w", path, err)
	}
	if err := lockFile(file); err != nil {
		// 잠그지 못했으니 연 파일을 닫는다. 잡은 것이 없고 원인 오류를 덮지 않게 닫기 오류는 버린다.
		_ = file.Close() //nolint:errcheck // 실패 정리. 잠금을 잡지 못했다
		if errors.Is(err, errLockHeld) {
			return nil, fmt.Errorf("%w: %s를 다른 writer가 잡고 있다. 스트림 하나에 writer는 하나다 (streams.md §1)",
				ErrLocked, path)
		}
		return nil, fmt.Errorf("writer 잠금 %s 실패: %w", path, err)
	}
	heldWriterLocks.paths[path] = struct{}{}
	return &writerLock{file: file, key: path}, nil
}

// release는 잠금을 푼다. 파일을 닫으면 OS가 잠금을 푼다. 두 번 불러도 안전하다.
func (l *writerLock) release() error {
	if l == nil || l.file == nil {
		return nil
	}
	err := l.file.Close()
	l.file = nil
	heldWriterLocks.Lock()
	delete(heldWriterLocks.paths, l.key)
	heldWriterLocks.Unlock()
	if err != nil {
		return fmt.Errorf("writer 잠금 %s 닫기 실패: %w", l.key, err)
	}
	return nil
}
