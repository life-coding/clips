//go:build windows

package journal

import (
	"os"
	"syscall"
)

// openFile은 Windows에서 파일을 **공유 삭제(FILE_SHARE_DELETE)까지 허용해** 연다.
//
// 왜: Go의 os.Open·os.OpenFile은 Windows에서 FILE_SHARE_READ|FILE_SHARE_WRITE만 준다. 그러면 한 핸들이 파일을 연 동안
// 다른 핸들이 그 파일을 지우거나(보관 삭제·spill 이동) rename으로 덮지(head·소비자 offset 갱신) 못하고 "다른 프로세스가 파일을
// 사용 중"(ERROR_SHARING_VIOLATION)으로 실패한다. 같은 프로세스 안의 store reader가 세그먼트를 열어 둔 채 writer가 보관
// 삭제를 하면 그 삭제가 끝없이 실패하고 공간이 풀리지 않았다(J11이 Windows에서 본 "파일 접근이 겹친다"). Linux와 같은 뜻
// (열린 파일을 지울 수 있다, 연 쪽은 계속 읽는다)을 Windows에서도 갖게 한다. 유닉스 빌드는 os.OpenFile 그대로다.
func openFile(path string, flag int, perm os.FileMode) (*os.File, error) {
	p, err := syscall.UTF16PtrFromString(path)
	if err != nil {
		return nil, &os.PathError{Op: "open", Path: path, Err: err}
	}
	var access uint32
	switch flag & (os.O_RDONLY | os.O_WRONLY | os.O_RDWR) {
	case os.O_RDONLY:
		access = syscall.GENERIC_READ
	case os.O_WRONLY:
		access = syscall.GENERIC_WRITE
	default:
		access = syscall.GENERIC_READ | syscall.GENERIC_WRITE
	}
	var create uint32
	switch {
	case flag&(os.O_CREATE|os.O_EXCL) == os.O_CREATE|os.O_EXCL:
		create = syscall.CREATE_NEW
	case flag&(os.O_CREATE|os.O_TRUNC) == os.O_CREATE|os.O_TRUNC:
		create = syscall.CREATE_ALWAYS
	case flag&os.O_CREATE == os.O_CREATE:
		create = syscall.OPEN_ALWAYS
	case flag&os.O_TRUNC == os.O_TRUNC:
		create = syscall.TRUNCATE_EXISTING
	default:
		create = syscall.OPEN_EXISTING
	}
	attrs := uint32(syscall.FILE_ATTRIBUTE_NORMAL)
	if perm&0o200 == 0 && flag&os.O_CREATE != 0 {
		attrs = syscall.FILE_ATTRIBUTE_READONLY
	}
	const share = syscall.FILE_SHARE_READ | syscall.FILE_SHARE_WRITE | syscall.FILE_SHARE_DELETE
	h, err := syscall.CreateFile(p, access, share, nil, create, attrs, 0)
	if err != nil {
		return nil, &os.PathError{Op: "open", Path: path, Err: err}
	}
	return os.NewFile(uintptr(h), path), nil
}
