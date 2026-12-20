//go:build !windows

package journal

// skipDirSyncError는 Unix에서 늘 false다. 디렉터리 fsync 실패는 지속성 실패이므로 돌려준다.
// Windows 쪽 사정은 fsync_windows.go.
func skipDirSyncError(error) bool { return false }

// retryableRenameError는 Unix에서 늘 false다. 열린 파일도 rename으로 바꿀 수 있으므로 다시 하지 않는다.
// Windows 쪽 사정은 fsync_windows.go.
func retryableRenameError(error) bool { return false }
