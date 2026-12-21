// 저장 위치 모드(performance ↔ durable)를 바꿔 다시 띄울 때, 옛 모드 자리에 남은 상태를 새 모드 자리로 옮긴다(작업 C10).
// 기준: docs/poc/journal-mode-compare.md §5.3(이전 절차)·§6.2(결정 2026-12-22: 기본 성능 모드, 전환은 ingest 시작 때 자동),
// spec/journal/segment-format.md §2.1(위치별 파일), §8·§8.1·§8.2(head·generation·written), §9·§9.1(소비자 위치와 사본).
//
// 옮기는 순서가 안전성의 전부다:
//  1. 두 자리의 writer 잠금을 잡는다 — writer가 떠 있는 자리는 건드리지 않는다.
//  2. 세그먼트·색인·소비자 위치·written·generation을 새 자리에 **복사**한다(임시 이름 → fdatasync → rename).
//  3. head를 마지막에 복사하고 옛 head를 지운다. **여기가 커밋이다.** head가 있는 쪽이 스트림의 자리다.
//  4. 커밋 뒤에만 옛 자리에서 옮긴 파일을 지운다(tmpfs 메모리를 돌려준다). 실패해도 경고만 한다 — 아무도 읽지 않는 파일이다.
//
// 커밋 전에 실패하면 새 자리에 **새로 만든** 파일만 치우고 옛 자리는 손대지 않는다. 호출자는 Fallback(옛 모드 설정)으로
// 열어 옛 자리를 그대로 읽는다. 데이터를 지우는 것은 4번뿐이고, 그때는 같은 바이트가 새 자리에 지속되어 있다.
package journal

import (
	"bytes"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"time"

	"github.com/life-coding/clips/journal/go/format"
)

// MigrationOutcome은 MigrateMode의 결과 종류다. 로그·지표의 값으로 쓰므로 바꾸지 않는다.
type MigrationOutcome string

const (
	// MigrationNone: 옮길 것이 없다(옛 자리에 head가 없다). 모드를 바꾸지 않은 평소 시작이 이것이다.
	MigrationNone MigrationOutcome = "none"
	// MigrationMoved: 옮겼다. 새 설정으로 연다.
	MigrationMoved MigrationOutcome = "moved"
	// MigrationFailed: 옮기지 못했다. 옛 자리는 그대로다. Fallback(옛 모드 설정)으로 연다.
	MigrationFailed MigrationOutcome = "failed"
)

// MigrationReport는 MigrateMode가 한 일이다.
type MigrationReport struct {
	Outcome MigrationOutcome
	// From·To는 옛 스트림 디렉터리와 새 primary 스트림 디렉터리다. Outcome이 none이면 비어 있을 수 있다.
	From, To string
	// Segments·Bytes는 복사한 세그먼트 수와 바이트(.seg + .idx)다. 세그먼트가 이미 새 자리에 있으면(durable → performance에서
	// 새 spill_root = 옛 root) 0이다.
	Segments int
	Bytes    int64
	// Consumers는 옮긴 소비자 위치 파일 수다.
	Consumers int
	// Resumed는 지난 시작이 커밋한 뒤 정리를 마치지 못해 이번에 이어 했다는 뜻이다.
	Resumed bool
	// Duration은 걸린 시간이다. 수신은 이 시간 동안 열리지 않는다.
	Duration time.Duration
	// Err는 failed의 원인이다.
	Err error
	// CleanupErr는 커밋 뒤 옛 자리 정리에서 난 오류다. 옮기기는 성공했다(Outcome moved).
	CleanupErr error
}

// MigrateMode는 cfg로 writer를 열기 **전에** 부른다. 옛 모드 자리에 남은 스트림 상태(head가 있다)를 cfg의 자리로 옮기고,
// 열 설정을 돌려준다: none·moved면 cfg, failed면 옛 모드 설정(Fallback)이다. error는 설정 검증 실패와 ErrOldSpillUnknown
// (열 설정이 없다 — 호출자는 시작을 멈춘다)뿐이다.
//
// 옛 자리:
//   - cfg.PreviousRoot가 있으면 그것.
//   - 없고 cfg가 performance면 cfg.SpillRoot — durable → performance에서 새 spill_root를 옛 root로 잡는 것이
//     리포트 §5.3의 절차다. performance로 평소 시작할 때는 spill에 head가 없으므로 none이다.
//   - 없고 cfg가 durable이면 찾을 수 없다(옛 tmpfs 자리는 설정에 없다). head를 잃은 흔적이 있으면 그 키를 쓰라고 경고만 한다.
//
// performance → durable의 옛 spill: 기본은 새 root = 옛 spill_root(리포트 §5.3)다 — 옛 spill의 세그먼트·세대·소비자 사본이 이미
// 거기 있어 tmpfs의 것만 옮긴다. 다르면 cfg.PreviousSpillRoot에 옛 spill_root를 적는다 — 그 세그먼트도 새 root로 옮긴다.
// 어느 쪽인지는 세대 파일로 확인한다(performance writer는 세대를 tmpfs와 spill 둘 다에 둔다, §8.1): 옛 spill 후보의 세대가
// 옛 tmpfs의 세대와 같지 않으면 **ErrOldSpillUnknown**을 돌려준다. 이때는 열 설정이 없다 — 옛 spill 자리를 모르므로 옛 모드
// 설정도 만들 수 없고, 틀린 spill로 열면 소비자가 아직 읽지 않은 옛 spill 구간을 조용히 건너뛸 수 있다. 호출자는 시작을 멈춘다.
//
// 다른 프로세스가 옛 자리나 새 자리의 writer 잠금을 잡고 있으면 failed다. 결과는 cfg.Logger로도 남긴다.
// 스레드 안전성: 같은 스트림에 대해 동시에 부르지 않는다(시작 때 한 번).
func MigrateMode(cfg Config) (Config, MigrationReport, error) {
	start := time.Now()
	cfg.withDefaults()
	if err := cfg.validate(); err != nil {
		return cfg, MigrationReport{}, err
	}
	log := cfg.Logger.With("stream", cfg.Stream)
	lay := newLayout(cfg)

	srcRoot := migrationSourceRoot(cfg)
	if srcRoot == "" || samePath(filepath.Join(srcRoot, cfg.Stream), lay.primaryDir) {
		warnIfLostWithoutPrevious(cfg, lay, log.Warn)
		return cfg, MigrationReport{Outcome: MigrationNone}, nil
	}
	m := &migration{cfg: cfg, lay: lay, src: layout{stream: cfg.Stream, primaryDir: filepath.Join(srcRoot, cfg.Stream)},
		rep: MigrationReport{From: filepath.Join(srcRoot, cfg.Stream), To: lay.primaryDir}, warn: log.Warn}

	err := m.run()
	m.rep.Duration = time.Since(start)
	switch {
	case errors.Is(err, ErrOldSpillUnknown):
		m.rep.Outcome, m.rep.Err = MigrationFailed, err
		log.Error("모드 전환: 옛 spill 자리를 알 수 없어 옮기지 않았다. 옛 자리는 그대로다 — 설정을 맞춘 뒤 다시 시작한다",
			"from", m.rep.From, "to", m.rep.To, "error", err)
		return cfg, m.rep, fmt.Errorf("journal: 모드 전환: %w", err)
	case err != nil:
		fallback := fallbackConfig(cfg, srcRoot)
		if verr := fallback.validate(); verr != nil {
			return cfg, m.rep, fmt.Errorf("journal: 모드 전환 이전 실패(%w) 뒤 옛 모드 설정도 맞지 않다: %w", err, verr)
		}
		m.rep.Outcome, m.rep.Err = MigrationFailed, err
		log.Warn("모드 전환: 옛 자리의 Journal을 옮기지 못했다. 옛 모드 자리를 그대로 읽는다 — 원인을 고친 뒤 다시 시작하면 다시 옮긴다",
			"from", m.rep.From, "to", m.rep.To, "open_mode", fallback.Mode, "open_root", fallback.Root, "error", err)
		return fallback, m.rep, nil
	case m.rep.Outcome == MigrationNone:
		return cfg, m.rep, nil
	}
	if m.rep.CleanupErr != nil {
		log.Warn("모드 전환: 옮겼지만 옛 자리의 파일 일부를 지우지 못했다. 읽는 쪽은 없다 — 공간(tmpfs면 메모리)만 차지한다",
			"from", m.rep.From, "error", m.rep.CleanupErr)
	}
	log.Info("모드 전환: 옛 자리의 Journal을 새 자리로 옮겼다",
		"from", m.rep.From, "to", m.rep.To, "mode", cfg.Mode, "segments", m.rep.Segments, "bytes", m.rep.Bytes,
		"consumers", m.rep.Consumers, "resumed", m.rep.Resumed, "duration", m.rep.Duration)
	return cfg, m.rep, nil
}

func migrationSourceRoot(cfg Config) string {
	if cfg.PreviousRoot != "" {
		return cfg.PreviousRoot
	}
	if cfg.Mode == ModePerformance {
		return cfg.SpillRoot
	}
	return ""
}

// warnIfLostWithoutPrevious는 durable로 열려는 자리에 세대는 있는데 head가 없을 때(performance의 옛 spill 자리) 알린다.
// writer가 새 세대로 열어 tmpfs의 꼬리를 잃게 되므로, 옛 tmpfs가 아직 남아 있다면 previous_root로 옮길 수 있다.
func warnIfLostWithoutPrevious(cfg Config, lay layout, warn func(string, ...any)) {
	if cfg.Mode != ModeDurable || cfg.PreviousRoot != "" || !generationExists(lay) {
		return
	}
	if _, err := os.Stat(lay.headPath()); !errors.Is(err, os.ErrNotExist) {
		return
	}
	warn("Journal 자리에 head가 없다. performance에서 durable로 바꿨고 옛 tmpfs가 남아 있다면 "+KeyPreviousRoot+
		"에 옛 root를 적고 다시 시작해야 tmpfs의 레코드·소비자 위치를 옮긴다", "root", cfg.Root)
}

// fallbackConfig는 옮기지 못했을 때 열 옛 모드 설정이다. 옛 모드는 cfg의 반대로 본다 — PreviousRoot는 모드를 바꿀 때 쓰는 키다.
// 바이트 한도는 같은 종류의 저장소끼리 넘긴다(디스크 한도 → 디스크). tmpfs 한도는 0(파일시스템 용량)이다.
func fallbackConfig(cfg Config, srcRoot string) Config {
	fb := cfg
	fb.PreviousRoot, fb.PreviousSpillRoot = "", ""
	if cfg.Mode == ModePerformance {
		fb.Mode, fb.Root, fb.SpillRoot = ModeDurable, srcRoot, ""
		fb.PrimaryMaxBytes, fb.SpillMaxBytes = cfg.SpillMaxBytes, 0
		return fb
	}
	fb.Mode, fb.Root, fb.SpillRoot = ModePerformance, srcRoot, cfg.Root
	if cfg.PreviousSpillRoot != "" {
		fb.SpillRoot = cfg.PreviousSpillRoot
	}
	fb.PrimaryMaxBytes, fb.SpillMaxBytes = 0, cfg.PrimaryMaxBytes
	return fb
}

// migration은 MigrateMode 한 번의 상태다.
type migration struct {
	cfg  Config
	lay  layout // 새 자리
	src  layout // 옛 자리(스트림 디렉터리 하나에 모든 파일이 있다 — 옛 모드의 primary)
	rep  MigrationReport
	warn func(string, ...any)
	// created는 이번에 새로 만든 파일이다. 커밋 전에 실패하면 이것만 지운다(원래 있던 파일은 덮어썼어도 같은 스트림의 온전한 값이다).
	created []string
	// moved는 커밋 뒤 옛 자리에서 지울 파일이다.
	moved []string
	// oldSpill은 performance → durable에서 새 root가 아닌 옛 spill 스트림 디렉터리다(PreviousSpillRoot). 없으면 빈 문자열.
	oldSpill string
}

// ErrOldSpillUnknown은 performance → durable에서 옛 spill 자리를 확인하지 못했다는 뜻이다(MigrateMode 주석). 옮기지 않았고
// 옛 자리는 그대로다. 운영자가 root를 옛 spill_root로 맞추거나 previous_spill_root를 적어야 한다.
var ErrOldSpillUnknown = errors.New("옛 spill 자리를 알 수 없다")

// resolveOldSpill은 옛 모드가 performance(새 모드 durable)일 때 옛 spill 자리를 정하고 세대로 확인한다.
func (m *migration) resolveOldSpill() error {
	if m.cfg.Mode != ModeDurable {
		return nil
	}
	root, how := m.cfg.Root, KeyRoot
	if m.cfg.PreviousSpillRoot != "" {
		root, how = m.cfg.PreviousSpillRoot, KeyPreviousSpillRoot
	}
	dir := filepath.Join(root, m.cfg.Stream)
	srcGen, srcOK, err := readGenerationAt(filepath.Join(m.src.primaryDir, generationFile))
	if err != nil {
		return err
	}
	spillGen, spillOK, err := readGenerationAt(filepath.Join(dir, generationFile))
	if err != nil {
		return err
	}
	if !srcOK || !spillOK || srcGen != spillGen {
		return fmt.Errorf("%w: %s(%s)의 세대가 옛 tmpfs %s의 세대와 같지 않다 — 옛 spill에 소비자가 아직 읽지 않은 세그먼트가 있으면 "+
			"새 자리에서 닿지 않는다. %s를 옛 %s로 맞추거나 %s에 옛 %s를 적는다",
			ErrOldSpillUnknown, dir, how, m.src.primaryDir, KeyRoot, KeySpillRoot, KeyPreviousSpillRoot, KeySpillRoot)
	}
	if !samePath(dir, m.lay.primaryDir) {
		m.oldSpill = dir
	}
	return nil
}

func (m *migration) run() error {
	srcHead, err := readFile(m.src.headPath())
	if errors.Is(err, os.ErrNotExist) {
		m.rep.Outcome = MigrationNone
		return nil
	}
	if err != nil {
		return fmt.Errorf("옛 head %s 읽기 실패: %w", m.src.headPath(), err)
	}
	var h format.Head
	if err = h.Unmarshal(srcHead); err != nil {
		return fmt.Errorf("옛 head %s가 깨졌다: %w", m.src.headPath(), err)
	}
	if err = m.lay.ensureDirs(); err != nil {
		return err
	}
	unlock, err := m.lockBoth()
	if err != nil {
		return err
	}
	defer unlock()
	if err = m.resolveOldSpill(); err != nil {
		return err
	}

	dstHead, err := readFile(m.lay.headPath())
	switch {
	case err == nil && bytes.Equal(dstHead, srcHead):
		// 지난 시작이 head를 복사(커밋)한 뒤 옛 head를 지우기 전에 멈췄다. 새 자리는 완전하다 — 정리만 이어 한다.
		m.rep.Resumed = true
		m.collectMoved()
		return m.commitAndClean()
	case err == nil:
		return fmt.Errorf("두 자리에 서로 다른 head가 있다(옛 %s, 새 %s). 어느 쪽이 최신인지 정할 수 없어 옮기지 않는다",
			m.src.headPath(), m.lay.headPath())
	case !errors.Is(err, os.ErrNotExist):
		return fmt.Errorf("새 head %s 읽기 실패: %w", m.lay.headPath(), err)
	}

	if err := m.copyAll(); err != nil {
		return m.rollback(err)
	}
	if _, err := m.copyNew(m.src.headPath(), m.lay.headPath()); err != nil {
		return m.rollback(err)
	}
	return m.commitAndClean()
}

// lockBoth는 옛 자리와 새 primary의 writer 잠금을 잡는다. 돌려준 함수가 둘 다 푼다(OpenWriter가 곧 다시 잡는다).
func (m *migration) lockBoth() (func(), error) {
	srcLock, err := acquireWriterLock(m.src.primaryDir)
	if err != nil {
		return nil, fmt.Errorf("옛 자리: %w", err)
	}
	dstLock, err := acquireWriterLock(m.lay.primaryDir)
	if err != nil {
		_ = srcLock.release() //nolint:errcheck // 실패 정리. 원인 오류를 덮지 않는다
		return nil, fmt.Errorf("새 자리: %w", err)
	}
	return func() {
		if err := errors.Join(dstLock.release(), srcLock.release()); err != nil {
			m.warn("모드 전환: writer 잠금 풀기 실패", "error", err)
		}
	}, nil
}

// segmentDest는 옛 세그먼트가 갈 디렉터리다. performance는 spill(디스크) — tmpfs에 다 담기지 않을 수 있고 sealed 세그먼트의
// 평소 자리다. durable은 primary다.
func (m *migration) segmentDest() string {
	if m.cfg.Mode == ModePerformance {
		return m.lay.segmentsDir(locationSpill)
	}
	return m.lay.segmentsDir(locationPrimary)
}

// keptByNewLayout은 옛 자리의 path가 새 모드에서도 쓰는 파일인지다. 그런 파일은 커밋 뒤에도 지우지 않는다
// (durable → performance에서 새 spill = 옛 root면 세그먼트·세대·소비자 사본 자리가 그대로다).
func (m *migration) keptByNewLayout(dir string) bool {
	for _, d := range []string{m.lay.segmentsDir(locationSpill), m.lay.consumerCopyDir(), m.lay.spillDir} {
		if d != "" && samePath(d, dir) {
			return true
		}
	}
	return false
}

func (m *migration) copyAll() error {
	if err := m.checkNoStrayPrimarySegments(); err != nil {
		return err
	}
	// 옛 spill을 먼저, tmpfs를 나중에 복사한다. 같은 base_offset이 둘 다에 있으면(spill 도중 멈춤) tmpfs 쪽이 원본이다(listSegments).
	for _, srcSegs := range m.segmentSources() {
		if err := m.copySegments(srcSegs, m.segmentDest()); err != nil {
			return err
		}
	}
	srcCons := m.src.consumersDir()
	names, err := listOffsetNames(srcCons)
	if err != nil {
		return err
	}
	for _, name := range names {
		// 원본을 덮어쓴다: 새 자리의 consumers/는 비었거나(새 tmpfs) 사본(옛 spill, §9.1 — 원본보다 같거나 뒤처진다)이다.
		if _, err := m.copyNew(filepath.Join(srcCons, name+".offset"), m.lay.offsetPath(name)); err != nil {
			return err
		}
		m.rep.Consumers++
	}
	if !m.keptByNewLayout(srcCons) {
		for _, name := range names {
			m.moved = append(m.moved, filepath.Join(srcCons, name+".offset"))
		}
	}
	if err := m.copyIfPresent(m.src.writtenPath(), m.lay.writtenPath(), true); err != nil {
		return err
	}
	// 세대는 빈 자리에만 채운다. 이미 있으면 옛 writer가 쓰던 값이다 — performance는 디스크 쪽 값을 쓰고(§8.1), 그 자리가
	// 새 durable root이거나(성능 → 안정) 옛 root 그 자체다(안정 → 성능).
	srcGen := filepath.Join(m.src.primaryDir, generationFile)
	for _, dst := range m.lay.generationPaths() {
		if _, err := os.Stat(dst); err == nil {
			continue
		}
		if err := m.copyIfPresent(srcGen, dst, false); err != nil {
			return err
		}
	}
	return nil
}

// checkNoStrayPrimarySegments는 performance의 새 tmpfs에 head 없이 남은 세그먼트가 없는지 본다. 있으면 오래전 것이다 —
// 같은 base_offset이면 primary가 이기므로(listSegments) 옮긴 레코드 대신 읽히게 된다.
func (m *migration) checkNoStrayPrimarySegments() error {
	if m.cfg.Mode != ModePerformance {
		return nil
	}
	dir := m.lay.segmentsDir(locationPrimary)
	entries, err := os.ReadDir(dir)
	if err != nil {
		return fmt.Errorf("새 자리 %s 읽기 실패: %w", dir, err)
	}
	for _, e := range entries {
		if _, perr := format.ParseSegmentName(e.Name()); perr == nil {
			return fmt.Errorf("새 자리 %s에 head 없는 옛 세그먼트(%s)가 있다. 섞이면 옮긴 레코드 대신 읽혀 옮기지 않는다", dir, e.Name())
		}
	}
	return nil
}

func (m *migration) copySegments(srcDir, dstDir string) error {
	entries, err := os.ReadDir(srcDir)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		return fmt.Errorf("옛 세그먼트 디렉터리 %s 읽기 실패: %w", srcDir, err)
	}
	for _, e := range entries {
		base, perr := format.ParseSegmentName(e.Name())
		if perr != nil || e.IsDir() {
			continue // .idx는 세그먼트와 함께 옮긴다. .tmp 등은 옮기지 않는다
		}
		// 이름은 base_offset(숫자)에서 다시 만든다 — 디렉터리에서 읽은 문자열로 경로를 만들지 않는다.
		seg, idx := format.SegmentFileName(base), format.IndexFileName(base)
		// 같은 base_offset이 새 자리에 있으면(spill 도중 멈춤) 덮어쓴다. 옛 primary 쪽이 원본이다(listSegments).
		n, err := m.copyNew(filepath.Join(srcDir, seg), filepath.Join(dstDir, seg))
		if err != nil {
			return err
		}
		m.rep.Segments++
		m.rep.Bytes += n
		m.moved = append(m.moved, filepath.Join(srcDir, seg))
		if err := m.copyIfPresent(filepath.Join(srcDir, idx), filepath.Join(dstDir, idx), true); err != nil {
			// 색인은 다시 만들 수 있다(recovery). spill과 같이 경고만 한다.
			m.warn("모드 전환: 색인 복사 실패. 필요할 때 다시 만든다", "base_offset", base, "error", err)
		}
	}
	return nil
}

// copyIfPresent는 src가 있으면 복사한다. move면 커밋 뒤 옛 파일을 지운다(새 모드가 그 자리를 쓰지 않을 때).
func (m *migration) copyIfPresent(src, dst string, move bool) error {
	n, err := m.copyNew(src, dst)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	if filepath.Ext(dst) == ".idx" {
		m.rep.Bytes += n
	}
	if move && !m.keptByNewLayout(filepath.Dir(src)) {
		m.moved = append(m.moved, src)
	}
	return nil
}

// copyNew는 copyFileAtomic이고, dst가 없던 파일이면 created에 적는다.
func (m *migration) copyNew(src, dst string) (int64, error) {
	if _, err := os.Stat(src); err != nil {
		return 0, err
	}
	_, statErr := os.Stat(dst)
	existed := statErr == nil
	if err := os.MkdirAll(filepath.Dir(dst), 0o750); err != nil {
		return 0, fmt.Errorf("디렉터리 %s 만들기 실패: %w", filepath.Dir(dst), err)
	}
	n, err := copyFileAtomic(src, dst)
	if err != nil {
		return n, err
	}
	if !existed {
		m.created = append(m.created, dst)
	}
	return n, nil
}

// rollback은 커밋 전 실패에서 새로 만든 파일만 지운다. 옛 자리는 건드리지 않았다.
func (m *migration) rollback(cause error) error {
	var errs []error
	for i := len(m.created) - 1; i >= 0; i-- {
		if err := os.Remove(m.created[i]); err != nil && !errors.Is(err, os.ErrNotExist) {
			errs = append(errs, err)
		}
	}
	if len(errs) > 0 {
		// 남은 복사본은 옛 자리의 같은 바이트다. 다음 시작이 다시 옮기며 덮어쓴다. 새 head만은 남으면 안 되지만,
		// head는 마지막에 만들므로 head 복사가 실패한 경우뿐이고 그때 copyFileAtomic이 이미 임시 파일을 치웠다.
		m.warn("모드 전환: 실패 뒤 새 자리의 복사본 일부를 치우지 못했다", "error", errors.Join(errs...))
	}
	m.created = nil
	return cause
}

// segmentSources는 새 자리로 옮길 옛 세그먼트 디렉터리다(옛 spill → 옛 primary 순서). 새 자리와 같은 디렉터리는 뺀다.
func (m *migration) segmentSources() []string {
	var dirs []string
	for _, d := range []string{m.oldSpill, m.src.primaryDir} {
		if d == "" {
			continue
		}
		if segs := filepath.Join(d, "segments"); !samePath(segs, m.segmentDest()) {
			dirs = append(dirs, segs)
		}
	}
	return dirs
}

// collectMoved는 정리를 이어 할 때 옮긴 파일 목록을 다시 만든다. 새 자리에 같은 이름이 있는 옛 파일만이다.
func (m *migration) collectMoved() {
	dstSegs := m.segmentDest()
	for _, srcSegs := range m.segmentSources() {
		entries, err := os.ReadDir(srcSegs)
		if err != nil {
			continue
		}
		for _, e := range entries {
			base, perr := format.ParseSegmentName(e.Name())
			if perr != nil || e.IsDir() {
				continue
			}
			for _, name := range []string{format.SegmentFileName(base), format.IndexFileName(base)} {
				if _, serr := os.Stat(filepath.Join(dstSegs, name)); serr == nil {
					m.moved = append(m.moved, filepath.Join(srcSegs, name))
				}
			}
		}
	}
	srcCons := m.src.consumersDir()
	if !m.keptByNewLayout(srcCons) {
		if names, err := listOffsetNames(srcCons); err == nil {
			for _, name := range names {
				m.moved = append(m.moved, filepath.Join(srcCons, name+".offset"))
			}
		}
	}
	if !m.keptByNewLayout(m.src.primaryDir) {
		m.moved = append(m.moved, m.src.writtenPath())
	}
}

// commitAndClean은 옛 head를 지워 커밋하고(이제 head는 새 자리에만 있다) 옮긴 파일을 옛 자리에서 지운다.
// 옛 head를 지우지 못하면 새 head를 치워 커밋 전으로 되돌린다 — 두 자리에 head가 남으면 다음 시작이 어느 쪽인지 모른다.
func (m *migration) commitAndClean() error {
	if err := os.Remove(m.src.headPath()); err != nil && !errors.Is(err, os.ErrNotExist) {
		return m.rollback(fmt.Errorf("옛 head %s 지우기 실패: %w", m.src.headPath(), err))
	}
	if err := syncDir(m.src.primaryDir); err != nil {
		// 옛 head 삭제가 지속되지 않았을 수 있다. 전원이 나가면 두 자리에 같은 head가 남고, 다음 시작이 정리를 이어 한다(Resumed).
		m.warn("모드 전환: 옛 자리 디렉터리 sync 실패", "error", err)
	}
	m.rep.Outcome = MigrationMoved
	m.created = nil
	var errs []error
	dirs := map[string]bool{}
	for _, path := range m.moved {
		if err := os.Remove(path); err != nil && !errors.Is(err, os.ErrNotExist) {
			errs = append(errs, err)
			continue
		}
		dirs[filepath.Dir(path)] = true
	}
	for dir := range dirs {
		if err := syncDir(dir); err != nil {
			errs = append(errs, err)
		}
	}
	m.rep.CleanupErr = errors.Join(errs...)
	return nil
}

// samePath는 두 경로가 같은 디렉터리를 가리키는지다. 둘 다 있으면 os.SameFile로(심볼릭 링크·대소문자), 아니면 정리한 문자열로 본다.
func samePath(a, b string) bool {
	ai, aerr := os.Stat(a)
	bi, berr := os.Stat(b)
	if aerr == nil && berr == nil {
		return os.SameFile(ai, bi)
	}
	aa, aerr := filepath.Abs(a)
	bb, berr := filepath.Abs(b)
	if aerr != nil || berr != nil {
		return filepath.Clean(a) == filepath.Clean(b)
	}
	return aa == bb
}
