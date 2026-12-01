// 공간 사용량 측정. spill과 강제 삭제의 판단 근거다 (streams.md §3.2).
package journal

import (
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"syscall"
)

// spaceSource는 "지금 얼마나 썼고 얼마까지 쓸 수 있나"를 돌려준다.
//
// 두 구현이 있다. 설정에 바이트 한도가 있으면 journal 자기 사용량을 세고(budget),
// 없으면 파일시스템 전체를 본다(filesystem). 전자는 디스크를 다른 용도와 공유할
// 때와 테스트에서 결정적으로 동작하고, 후자는 journal 전용 tmpfs 마운트에 맞다.
//
// 여러 고루틴에서 동시에 불러도 안전해야 한다. writer의 보관 고루틴과
// journal-cli stat이 같이 부를 수 있다.
type spaceSource interface {
	// usage는 쓴 바이트와 한도를 돌려준다. capacity가 0이면 비율을 계산할 수
	// 없다는 뜻이고, 호출자는 그때 spill·강제 삭제를 하지 않는다.
	usage() (used, capacity int64, err error)
	describe() string
}

// filesystemSpace는 경로가 속한 파일시스템의 사용률을 본다.
type filesystemSpace struct{ path string }

func (s filesystemSpace) describe() string { return "파일시스템 " + s.path }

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

// budgetSpace는 주어진 디렉터리들에 있는 journal 파일 크기 합을 한도와 비교한다.
type budgetSpace struct {
	dirs  []string
	limit int64
}

func (s budgetSpace) describe() string {
	return fmt.Sprintf("바이트 한도 %d (%v)", s.limit, s.dirs)
}

// usage는 디렉터리들의 파일 크기를 더한다.
//
// 사전 할당된 세그먼트는 **논리 크기**(256MiB)로 센다. 희소 파일이면 실제 점유는
// 더 적지만, tmpfs에서는 쓴 만큼 메모리를 먹고 디스크에서도 결국 그만큼 쓰게
// 되므로 논리 크기로 세는 쪽이 안전하다.
func (s budgetSpace) usage() (used, capacity int64, err error) {
	for _, dir := range s.dirs {
		if dir == "" {
			continue
		}
		err := filepath.WalkDir(dir, func(path string, d fs.DirEntry, err error) error {
			if err != nil {
				// 디렉터리가 아직 없는 것은 정상이다(스트림을 막 만든 경우).
				if os.IsNotExist(err) {
					return nil
				}
				return err
			}
			if d.IsDir() {
				return nil
			}
			info, err := d.Info()
			if err != nil {
				// 보관 고루틴과 경쟁해 방금 지워졌을 수 있다. 0으로 센다.
				if os.IsNotExist(err) {
					return nil
				}
				return err
			}
			used += info.Size()
			return nil
		})
		if err != nil {
			return 0, 0, fmt.Errorf("%s 사용량 계산 실패: %w", dir, err)
		}
	}
	return used, s.limit, nil
}

// newSpaceSource는 한도가 있으면 budgetSpace, 없으면 filesystemSpace를 준다.
func newSpaceSource(limit int64, dirs ...string) spaceSource {
	if limit > 0 {
		return budgetSpace{dirs: dirs, limit: limit}
	}
	return filesystemSpace{path: dirs[0]}
}

// usedRatio는 사용률을 돌려준다. capacity가 0이면 비율을 알 수 없으므로 0을
// 돌려주고, 호출자는 그때 임계값 판단을 건너뛴다.
func usedRatio(used, capacity int64) float64 {
	if capacity <= 0 {
		return 0
	}
	return float64(used) / float64(capacity)
}

// filepathDir은 filepath.Dir의 얇은 별칭이다. fsync.go가 filepath를 직접
// import하지 않게 해서 그 파일을 순수한 지속성 연산만 담게 유지한다.
func filepathDir(path string) string { return filepath.Dir(path) }

// openForRead는 읽기 전용으로 파일을 연다. 오류에 경로를 붙이는 것을 한 곳에 모은다.
//
// path는 layout이 만든 경로여야 한다. 이 함수는 외부에서 받은 문자열을 경로로
// 받지 않는다는 전제 위에 있다 (코딩 규칙 §3.1 경로 조작).
func openForRead(path string) (*os.File, error) {
	file, err := os.Open(path) //nolint:gosec // 호출자가 layout으로 만든 경로만 넘긴다
	if err != nil {
		return nil, fmt.Errorf("파일 %s 열기 실패: %w", path, err)
	}
	return file, nil
}
