// 디스크 쓰기량. 플랫폼 제약을 한곳에 적어 둔다.
package report

// CollectDisk는 디스크 쓰기량을 모은다.
//
// 프로세스 단위 쓰기량은 리눅스의 /proc/self/io에만 있고 macOS에는 없다.
// 흐름별로 다른 머신에서 재면 값이 비교되지 않으므로 v0는 아예 측정하지 않고
// null과 이유를 함께 남긴다.
// TODO(B1): 저장소 비교(흐름 I)에서는 데이터 디렉터리 크기 변화로 잰다.
func CollectDisk() Disk {
	return Disk{Note: "프로세스 단위 쓰기량은 v0에서 측정하지 않는다. 흐름 I가 데이터 디렉터리 크기로 잰다"}
}
