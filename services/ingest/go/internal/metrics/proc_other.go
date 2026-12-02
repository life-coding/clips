//go:build !linux

package metrics

type procStats struct {
	rss, vsz, fds, threads *uint64
	cpuSeconds             *float64
}

// readProc는 /proc이 없는 OS에서 모든 값을 null로 둔다(모르는 값은 0이 아니다).
func readProc() procStats { return procStats{} }

// UDPKernelDrops는 /proc이 없는 OS에서 모른다.
func UDPKernelDrops(int) (uint64, bool) { return 0, false }
