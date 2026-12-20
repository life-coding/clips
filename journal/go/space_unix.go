//go:build !windows

package journal

import (
	"fmt"
	"syscall"
)

// usage는 statfs로 파일시스템 전체 사용량을 본다.
//
// tmpfs 사용률이 바로 이 값이고, streams.md §3.2가 말하는 "tmpfs 사용률 상한
// 70%"의 분모다. 다른 프로세스가 같은 tmpfs를 쓰면 그 사용량도 포함된다 —
// 그게 맞다. 공간이 없는 것은 누가 썼든 같은 문제다.
func (s filesystemSpace) usage() (used, capacity int64, err error) {
	var st syscall.Statfs_t
	if err := syscall.Statfs(s.path, &st); err != nil {
		return 0, 0, fmt.Errorf("%s statfs 실패: %w", s.path, err)
	}
	// Bsize의 타입이 OS마다 다르다(Linux int64, darwin uint32). uint64로 올려서 맞춘다.
	blockSize := int64(uint64(st.Bsize))
	capacity = int64(st.Blocks) * blockSize
	// 사용량은 전체 - 사용 가능이다. Bfree(전체 여유)가 아니라 Bavail(비특권
	// 사용자가 쓸 수 있는 여유)을 쓴다. journal은 root로 돌지 않을 수 있고,
	// 예약 블록까지 쓸 수 있다고 믿으면 한도를 넘겨 쓰게 된다.
	used = capacity - int64(st.Bavail)*blockSize
	if used < 0 {
		used = 0
	}
	return used, capacity, nil
}
