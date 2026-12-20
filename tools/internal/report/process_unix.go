//go:build unix

// 프로세스 자원 사용량 수집 (unix).
package report

import (
	"runtime"
	"sort"
	"syscall"
	"time"
)

// CollectProcess는 이 프로세스의 자원 사용량을 모은다.
//
// getrusage(RUSAGE_SELF)의 ru_maxrss 단위는 플랫폼마다 다르다: 리눅스는 KiB,
// macOS는 바이트다. 그래서 maxRSSUnit으로 가른다.
func CollectProcess() *Process {
	out := &Process{}

	var ru syscall.Rusage
	if err := syscall.Getrusage(syscall.RUSAGE_SELF, &ru); err == nil {
		cpu := timevalSeconds(ru.Utime) + timevalSeconds(ru.Stime)
		out.CPUSeconds = &cpu
		rss := int64(ru.Maxrss) * maxRSSUnit
		out.MaxRSSBytes = &rss
	}
	// getrusage가 실패하면 CPU·RSS는 null로 남는다. 0으로 채우지 않는다.

	var ms runtime.MemStats
	runtime.ReadMemStats(&ms)
	heap := int64(ms.HeapAlloc)
	allocs := int64(ms.Mallocs)
	out.HeapAllocBytes = &heap
	out.TotalAllocs = &allocs
	if p99 := gcPauseP99(&ms); p99 != nil {
		out.GCPauseP99Ms = p99
	}
	return out
}

func timevalSeconds(tv syscall.Timeval) float64 {
	return float64(tv.Sec) + float64(tv.Usec)/1e6
}

// gcPauseP99는 MemStats의 최근 GC 멈춤 기록에서 p99를 구한다.
//
// PauseNs는 최근 256번의 순환 버퍼다. NumGC가 그보다 적으면 그만큼만 쓴다.
// 언어 스파이크의 "GC 멈춤 p99"(docs/architecture.md §13.2)와 같은 지표다.
func gcPauseP99(ms *runtime.MemStats) *float64 {
	n := int(ms.NumGC)
	if n == 0 {
		return nil
	}
	if n > len(ms.PauseNs) {
		n = len(ms.PauseNs)
	}
	pauses := make([]uint64, 0, n)
	for i := 0; i < n; i++ {
		pauses = append(pauses, ms.PauseNs[i])
	}
	sort.Slice(pauses, func(i, j int) bool { return pauses[i] < pauses[j] })
	idx := int(float64(len(pauses)) * 0.99)
	if idx >= len(pauses) {
		idx = len(pauses) - 1
	}
	v := float64(time.Duration(pauses[idx])) / float64(time.Millisecond)
	return &v
}
