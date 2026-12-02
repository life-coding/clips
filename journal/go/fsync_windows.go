//go:build windows

package journal

// skipDirSyncError는 Windows에서 디렉터리 sync 실패를 건너뛴다.
//
// Windows는 읽기 전용으로 연 디렉터리 핸들에 FlushFileBuffers를 허용하지 않는다(Access is
// denied). Windows는 개발 PC용이고 전원 장애 내구성이 요구사항이 아니므로 Java
// DurableFiles.syncDirectory와 같이 건너뛴다(C5). 운영 대상 Linux에서는 이 함수가 늘 false다.
func skipDirSyncError(error) bool { return true }
