//go:build !unix

// 자원 사용량을 쓸 수 없는 플랫폼. 값을 0으로 채우지 않고 null로 둔다.
package report

import "runtime"

// CollectProcess는 Go 런타임이 아는 것만 모은다. CPU와 RSS는 null이다.
func CollectProcess() *Process {
	var ms runtime.MemStats
	runtime.ReadMemStats(&ms)
	heap := int64(ms.HeapAlloc)
	allocs := int64(ms.Mallocs)
	return &Process{HeapAllocBytes: &heap, TotalAllocs: &allocs}
}
