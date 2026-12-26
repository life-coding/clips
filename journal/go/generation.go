package journal

import (
	"crypto/rand"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"

	"github.com/life-coding/clips/journal/go/format"
)

// generationFile은 스트림 디렉터리 안 세대 파일 이름이다(segment-format.md §8.1).
const generationFile = "generation"

// ErrNoGeneration은 스트림에 세대 파일이 없거나 깨졌다는 뜻이다. reader·런너는 세대를 모르는 채로 소비하지 않는다
// (§8.1 — writer가 만들기 전이다. 다시 시도한다).
var ErrNoGeneration = errors.New("journal: 세대(generation) 파일이 없거나 깨졌다")

// generationPaths는 세대 파일 자리다. durable 모드는 하나, performance 모드는 <spill>(디스크)이 먼저다 —
// 둘이 다르면 디스크 값을 쓴다(§8.1).
func (l layout) generationPaths() []string {
	if l.spillDir != "" {
		return []string{filepath.Join(l.spillDir, generationFile), filepath.Join(l.primaryDir, generationFile)}
	}
	return []string{filepath.Join(l.primaryDir, generationFile)}
}

// readGenerationAt은 한 자리의 세대 파일을 읽는다. 없으면 (0, false, nil), 깨졌으면 오류다.
func readGenerationAt(path string) (format.Generation, bool, error) {
	var g format.Generation
	b, err := readFile(path) //nolint:gosec // 경로는 layout이 만든다(외부 입력이 아니다)
	if errors.Is(err, fs.ErrNotExist) {
		return g, false, nil
	}
	if err != nil {
		return g, false, fmt.Errorf("세대 파일 %s 읽기 실패: %w", path, err)
	}
	if len(b) != format.GenerationLen {
		return g, false, fmt.Errorf("세대 파일 %s: 크기 %d", path, len(b))
	}
	if err := g.Unmarshal(b); err != nil {
		return g, false, fmt.Errorf("세대 파일 %s: %w", path, err)
	}
	return g, true, nil
}

// generationExists는 세대 파일이 어느 자리든 있는지 본다(내용은 보지 않는다). segment-format.md §9.2의 "지속 위치를 잃은
// 스트림"을 알아채는 데 쓴다 — 깨진 파일도 "있었다"는 증거다.
func generationExists(l layout) bool {
	for _, p := range l.generationPaths() {
		if _, err := os.Stat(p); err == nil {
			return true
		}
	}
	return false
}

// readGeneration은 세대를 읽는다(reader·런너). 앞 자리(디스크)부터 보고 처음 온전한 값을 쓴다. 없거나 모두 깨졌으면
// ErrNoGeneration이다.
func readGeneration(l layout) (format.Generation, error) {
	for _, p := range l.generationPaths() {
		g, ok, err := readGenerationAt(p)
		if err == nil && ok {
			return g, nil
		}
	}
	return format.Generation{}, ErrNoGeneration
}

// ensureGeneration은 writer가 스트림을 열 때 세대를 정한다(§8.1). 세그먼트를 쓰기 전에 부른다.
//
//   - 온전한 값이 있으면 그것(performance 모드에서 두 자리가 다르면 디스크 값, 빠진 자리는 채운다).
//   - 없거나 모두 깨졌으면 새 무작위 값을 만들어 모든 자리에 쓴다. 세그먼트가 이미 있으면(옛 Journal, 파일 유실)
//     경고한다 — 새 세대로 다시 소비된 레코드가 저장소에 두 번 들어갈 수는 있어도 빠지지는 않는다.
//   - forceNew면 있는 값을 버리고 새 값을 모든 자리에 쓴다. 지속 위치(head)를 잃은 스트림을 열 때다(segment-format.md §9.2):
//     잃은 꼬리의 offset이 새 레코드에 다시 붙으므로 세대를 바꿔 멱등 키가 겹치지 않게 한다.
func ensureGeneration(l layout, hasSegments, forceNew bool, rnd io.Reader, warn func(msg string, args ...any)) (format.Generation, error) {
	paths := l.generationPaths()
	var chosen format.Generation
	found := false
	bad := map[string]bool{}
	values := map[string]format.Generation{}
	for _, p := range paths {
		g, ok, err := readGenerationAt(p)
		switch {
		case err != nil:
			bad[p] = true
			warn("세대 파일이 깨졌다", "path", p, "err", err)
		case ok:
			values[p] = g
			if !found && !forceNew {
				chosen, found = g, true
			}
		}
	}
	if !found {
		if rnd == nil {
			rnd = rand.Reader
		}
		if _, err := io.ReadFull(rnd, chosen[:]); err != nil {
			return chosen, fmt.Errorf("세대 ID 만들기 실패: %w", err)
		}
		switch {
		case forceNew:
			warn("지속된 레코드를 잃은 스트림이라 새 세대로 연다(head를 잃었거나 복구가 head보다 앞에서 잘랐다, segment-format.md §9.2·§6 9번). 잃은 구간의 offset이 새 레코드에 다시 붙는다",
				"generation", chosen.String())
		case hasSegments:
			warn("세대 파일이 없거나 깨져 새 세대를 만들었다. 이미 소비한 구간이 저장소에 다시 들어갈 수 있다(빠지지는 않는다)",
				"generation", chosen.String())
		}
	}
	var buf [format.GenerationLen]byte
	if err := chosen.Marshal(buf[:]); err != nil {
		return chosen, err
	}
	for _, p := range paths {
		if g, ok := values[p]; ok && g == chosen && !bad[p] {
			continue
		}
		if g, ok := values[p]; ok && g != chosen && !forceNew {
			warn("세대 파일 두 자리가 다르다. 디스크(spill) 값으로 맞춘다", "path", p, "had", g.String(), "use", chosen.String())
		}
		if err := writeFileAtomic(p, buf[:], 0o640); err != nil {
			return chosen, fmt.Errorf("세대 파일 %s 쓰기 실패: %w", p, err)
		}
	}
	return chosen, nil
}

// Generation은 이 writer가 쓰는 스트림의 세대 ID다(segment-format.md §8.1).
func (w *StreamWriter) Generation() format.Generation { return w.generation }

// ReadGeneration은 스트림의 세대 ID를 읽는다(운영 도구·런너용). 없거나 깨졌으면 ErrNoGeneration이다.
func ReadGeneration(cfg Config) (format.Generation, error) {
	cfg, err := cfg.prepared()
	if err != nil {
		return format.Generation{}, err
	}
	return readGeneration(newLayout(cfg))
}

// Generation은 이 reader가 읽는 스트림의 세대 ID를 디스크에서 읽는다(segment-format.md §8.1). 없거나 깨졌으면
// ErrNoGeneration이다 — 런너는 세대를 모르는 채로 저장소에 넘기지 않는다. 열 때 읽지 않는 이유: 세대 파일이 없는
// 옛 Journal(이 변경 전, Java 시험 고정본 등)도 reader로는 그대로 읽을 수 있어야 한다.
func (r *StreamReader) Generation() (format.Generation, error) { return readGeneration(r.lay) }
