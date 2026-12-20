//go:build linux

package main

import "syscall"

// freeBytes는 path가 놓인 파일 시스템에서 일반 사용자가 쓸 수 있는 여유 바이트다. 모르면 -1.
func freeBytes(path string) int64 {
	var st syscall.Statfs_t
	if err := syscall.Statfs(path, &st); err != nil {
		return -1
	}
	return int64(st.Bavail) * int64(st.Bsize)
}
