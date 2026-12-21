// 스트림 디렉터리 레이아웃과 세그먼트 찾기.
// 기준: spec/journal/segment-format.md §2, §2.1
//
// 경로는 전부 여기서 만든다. 세그먼트 파일 이름은 base_offset(숫자)에서 생성하고,
// 소비자 이름은 문자 규칙으로 검증한 뒤에만 경로가 된다 — 외부 입력으로 경로를
// 만들지 않기 위한 것이다 (docs/coding-rules.md §3.1).
package journal

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"

	"github.com/life-coding/clips/journal/go/format"
)

// location은 세그먼트가 primary(tmpfs)에 있는지 spill(디스크)에 있는지다.
type location uint8

const (
	locationPrimary location = iota
	locationSpill
)

func (l location) String() string {
	if l == locationSpill {
		return "spill"
	}
	return "primary"
}

// layout은 스트림 하나의 디렉터리들이다.
//
// head·written과 consumers/ 원본은 **항상 primary에만** 둔다 (segment-format.md §2.1).
// 그래야 "지금 어디까지 지속되었나"와 "소비자가 어디까지 읽었나"를 찾는 데
// 두 곳을 볼 필요가 없다. performance 모드는 spill에 소비자 위치 **사본**을 두지만(§9.1)
// 그것을 읽는 것은 지속 위치를 잃은 스트림을 여는 writer뿐이다(§9.2).
type layout struct {
	stream string
	// primaryDir은 <root>/<stream>이다.
	primaryDir string
	// spillDir은 <spill_root>/<stream>이다. durable 모드에서는 빈 문자열이다.
	spillDir string
}

func newLayout(cfg Config) layout {
	l := layout{
		stream:     cfg.Stream,
		primaryDir: filepath.Join(cfg.Root, cfg.Stream),
	}
	if cfg.Mode == ModePerformance {
		l.spillDir = filepath.Join(cfg.SpillRoot, cfg.Stream)
	}
	return l
}

func (l layout) dir(loc location) string {
	if loc == locationSpill {
		return l.spillDir
	}
	return l.primaryDir
}

// segmentsDir은 세그먼트가 들어가는 디렉터리다.
func (l layout) segmentsDir(loc location) string {
	return filepath.Join(l.dir(loc), "segments")
}

// headPath는 head 파일이다. 항상 primary다.
func (l layout) headPath() string { return filepath.Join(l.primaryDir, "head") }

// consumersDir은 소비자 offset 파일들이 들어가는 디렉터리다. 항상 primary다.
func (l layout) consumersDir() string { return filepath.Join(l.primaryDir, "consumers") }

// consumerCopyDir은 소비자 위치 사본 디렉터리다(segment-format.md §9.1). durable 모드에서는 빈 문자열이다.
func (l layout) consumerCopyDir() string {
	if l.spillDir == "" {
		return ""
	}
	return filepath.Join(l.spillDir, "consumers")
}

// offsetCopyPath는 소비자 위치 사본 경로다. offsetPath와 같이 이름을 먼저 검증해야 한다.
func (l layout) offsetCopyPath(consumer string) string {
	return filepath.Join(l.consumerCopyDir(), consumer+".offset")
}

// offsetPath는 소비자 offset 파일 경로다.
//
// 호출자가 **반드시 먼저** format.ValidateConsumerName으로 이름을 검증해야 한다.
// 검증을 지나면 경로 구분자와 "."이 이름에 들어갈 수 없으므로 디렉터리 탈출이
// 문법적으로 불가능하다.
func (l layout) offsetPath(consumer string) string {
	return filepath.Join(l.consumersDir(), consumer+".offset")
}

// segmentPath·indexPath는 base_offset에서 경로를 만든다. 이름이 숫자에서
// 생성되므로 외부 입력이 경로에 섞일 수 없다.
func (l layout) segmentPath(loc location, baseOffset uint64) string {
	return filepath.Join(l.segmentsDir(loc), format.SegmentFileName(baseOffset))
}

func (l layout) indexPath(loc location, baseOffset uint64) string {
	return filepath.Join(l.segmentsDir(loc), format.IndexFileName(baseOffset))
}

// ensureDirs는 스트림 디렉터리들을 만든다.
//
// 만든 뒤 상위 디렉터리를 fsync한다. 디렉터리 엔트리가 지속되지 않으면 전원
// 장애 후 방금 만든 세그먼트가 사라진 것처럼 보인다.
func (l layout) ensureDirs() error {
	dirs := []string{l.segmentsDir(locationPrimary), l.consumersDir()}
	if l.spillDir != "" {
		dirs = append(dirs, l.segmentsDir(locationSpill), l.consumerCopyDir())
	}
	for _, dir := range dirs {
		// dir는 설정 루트 + 고정된 하위 이름(segments, consumers)이다.
		if err := os.MkdirAll(dir, 0o750); err != nil { //nolint:gosec // 설정 루트 + 고정 이름. 외부 입력이 경로가 되지 않는다
			return fmt.Errorf("디렉터리 %s 생성 실패: %w", dir, err)
		}
	}
	for _, dir := range dirs {
		if err := syncDir(dir); err != nil {
			return err
		}
	}
	return nil
}

// segmentInfo는 현존하는 세그먼트 하나다.
type segmentInfo struct {
	baseOffset uint64
	loc        location
	path       string
	indexPath  string
	// size는 파일의 논리 크기다. 사전 할당되어 있으므로 보통 file_size_target과 같고,
	// 데이터 끝을 뜻하지 **않는다**.
	size    int64
	modTime int64 // epoch 마이크로초
}

// listSegments는 두 위치의 세그먼트를 base_offset 순으로 모은다.
//
// 같은 base_offset이 양쪽에 있으면 **primary를 택한다.** spill 절차가
// 복사 → rename → 원본 삭제이므로 중간에 죽으면 양쪽에 남는데, 그때 primary가
// 원본이다 (segment-format.md §2.1).
//
// 세그먼트 이름 규칙에 맞지 않는 파일은 조용히 건너뛴다. .idx와 .tmp가 같은
// 디렉터리에 있으므로 이것이 정상 경로다.
func (l layout) listSegments() ([]segmentInfo, error) {
	byOffset := make(map[uint64]segmentInfo)
	// spill을 먼저 넣고 primary로 덮어써서 primary 우선을 만든다.
	for _, loc := range []location{locationSpill, locationPrimary} {
		dir := l.segmentsDir(loc)
		if dir == "" || l.dir(loc) == "" {
			continue
		}
		entries, err := os.ReadDir(dir)
		if err != nil {
			if errors.Is(err, os.ErrNotExist) {
				continue
			}
			return nil, fmt.Errorf("세그먼트 디렉터리 %s 읽기 실패: %w", dir, err)
		}
		for _, entry := range entries {
			if entry.IsDir() {
				continue
			}
			baseOffset, err := format.ParseSegmentName(entry.Name())
			if err != nil {
				continue // .idx, .tmp, 그 밖의 파일
			}
			info, err := entry.Info()
			if err != nil {
				if errors.Is(err, os.ErrNotExist) {
					continue // 보관 고루틴과 경쟁해 방금 지워졌다
				}
				return nil, fmt.Errorf("세그먼트 %s 정보 읽기 실패: %w", entry.Name(), err)
			}
			byOffset[baseOffset] = segmentInfo{
				baseOffset: baseOffset,
				loc:        loc,
				path:       l.segmentPath(loc, baseOffset),
				indexPath:  l.indexPath(loc, baseOffset),
				size:       info.Size(),
				modTime:    info.ModTime().UnixMicro(),
			}
		}
	}

	segments := make([]segmentInfo, 0, len(byOffset))
	for _, info := range byOffset {
		segments = append(segments, info)
	}
	slices.SortFunc(segments, func(a, b segmentInfo) int {
		switch {
		case a.baseOffset < b.baseOffset:
			return -1
		case a.baseOffset > b.baseOffset:
			return 1
		default:
			return 0
		}
	})
	return segments, nil
}

// findSegment는 base_offset 하나를 primary → spill 순서로 찾는다.
//
// reader가 읽던 세그먼트가 ENOENT가 되면(spill로 옮겨졌다) 이것으로 다시 찾는다
// (segment-format.md §2.1). 양쪽에 없으면 ErrSegmentMissing이다.
func (l layout) findSegment(baseOffset uint64) (segmentInfo, error) {
	for _, loc := range []location{locationPrimary, locationSpill} {
		if l.dir(loc) == "" {
			continue
		}
		path := l.segmentPath(loc, baseOffset)
		info, err := os.Stat(path)
		if err != nil {
			if errors.Is(err, os.ErrNotExist) {
				continue
			}
			return segmentInfo{}, fmt.Errorf("세그먼트 %s stat 실패: %w", path, err)
		}
		return segmentInfo{
			baseOffset: baseOffset,
			loc:        loc,
			path:       path,
			indexPath:  l.indexPath(loc, baseOffset),
			size:       info.Size(),
			modTime:    info.ModTime().UnixMicro(),
		}, nil
	}
	return segmentInfo{}, fmt.Errorf("%w: base_offset=%d (%s)",
		ErrSegmentMissing, baseOffset, format.SegmentFileName(baseOffset))
}
