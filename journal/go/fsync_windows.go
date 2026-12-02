//go:build windows

package journal

import (
	"errors"
	"io/fs"
)

// skipDirSyncError는 Windows에서 디렉터리 sync 실패를 건너뛴다.
//
// Windows는 읽기 전용으로 연 디렉터리 핸들에 FlushFileBuffers를 허용하지 않는다(Access is
// denied). Windows는 개발 PC용이고 전원 장애 내구성이 요구사항이 아니므로 Java
// DurableFiles.syncDirectory와 같이 건너뛴다(C5). 운영 대상 Linux에서는 이 함수가 늘 false다.
func skipDirSyncError(error) bool { return true }

// retryableRenameError는 Windows에서 rename이 "Access is denied"로 실패했는지 본다.
//
// Windows는 다른 핸들이 연 파일을 rename으로 덮지 못한다. reader는 head·소비자 offset 파일을 읽는 아주
// 짧은 동안(os.ReadFile) 그것을 열므로, 그 순간 writer commit이 실패했다(C6 후속, Java DurableFiles.replace와
// 같은 문제). 잠깐 뒤에는 reader가 닫았으므로 다시 하면 된다.
func retryableRenameError(err error) bool { return errors.Is(err, fs.ErrPermission) }
