// 장애 테스트 5종. C1 산출물 §4와 완료 기준이 요구하는 목록이다.
//
//  1. kill -9 직후 재시작      TestRecoverAfterKill9
//  2. 세그먼트 꼬리 인위적 절단  TestTruncatedTailIsDiscardedAndWriteContinues,
//     TestGarbledTailIsDetectedByCRC
//  3. 디스크 가득 / tmpfs 가득  TestSpillWhenPrimaryFills, TestWriteFailsWhenBothLocationsFull
//  4. 느린 소비자               TestSlowConsumerHoldsSegments, TestForceDeleteWarnsAndLagsConsumer
//  5. 동시 reader 여러 개        TestConcurrentReadersAreIndependent
//
// 기준: docs/architecture.md §9.1, §11.2 · spec/journal/segment-format.md §6 ·
//
//	spec/journal/streams.md §3
package journal

import (
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"log/slog"

	"github.com/life-coding/clips/journal/go/format"
)

// --- 1. kill -9 --------------------------------------------------------------

// 자식 프로세스를 띄울 때 쓰는 환경 변수 이름.
const (
	envKillChild = "JOURNAL_TEST_KILL_CHILD"
	envKillRoot  = "JOURNAL_TEST_KILL_ROOT"
)

// TestRecoverAfterKill9는 **진짜 SIGKILL** 뒤의 복구를 본다.
//
// 테스트 바이너리를 자식으로 다시 띄워 writer를 돌리고, 자식이 "여기까지
// commit했다"를 보고하면 SIGKILL로 죽인다. 그다음 부모가 저널을 열어
// 마지막 완료 지점까지 손상 없이 복구되는지 확인한다.
//
// 프로세스 안에서 Close를 생략하는 식으로는 이 경로를 검증할 수 없다. 커널
// 페이지 캐시에 있던 쓰기가 어떻게 남는지가 핵심이기 때문이다
// (docs/architecture.md §9.1: ingest 비정상 종료에도 Journal은 유지된다).
func TestRecoverAfterKill9(t *testing.T) {
	if os.Getenv(envKillChild) == "1" {
		runKillChild()
		return
	}

	base := t.TempDir()
	root := filepath.Join(base, "primary")
	spill := filepath.Join(base, "spill")

	// -test.run으로 자기 자신만 실행한다. 자식은 위 분기로 들어간다.
	cmd := exec.Command(os.Args[0], "-test.run=^TestRecoverAfterKill9$", "-test.v=false")
	cmd.Env = append(os.Environ(), envKillChild+"=1", envKillRoot+"="+base)
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatalf("StdoutPipe: %v", err)
	}
	cmd.Stderr = os.Stderr
	if err = cmd.Start(); err != nil {
		t.Fatalf("자식 프로세스 시작 실패: %v", err)
	}

	// 자식이 commit을 보고할 때까지 기다린다. 보고된 값까지는 지속되어 있어야 한다.
	committed, err := readCommittedLine(stdout)
	if err != nil {
		_ = cmd.Process.Kill()
		_ = cmd.Wait()
		t.Fatalf("자식의 commit 보고를 읽지 못했다: %v", err)
	}

	if err = cmd.Process.Kill(); err != nil {
		t.Fatalf("SIGKILL 실패: %v", err)
	}
	// 자식은 SIGKILL로 죽으므로 Wait는 오류를 돌려준다. 그것이 정상이다.
	_ = cmd.Wait()

	// --- 복구 ---
	warns := newWarnCollector()
	cfg := killTestConfig(root, spill)
	cfg.Logger = slog.New(warns)

	// 먼저 verify로 손상이 없는지 본다. 꼬리가 잘려 있을 수는 있지만, 복구가
	// 그것을 잘라낸 뒤에는 다시 온전해야 한다.
	w, err := OpenWriter(cfg)
	if err != nil {
		t.Fatalf("kill -9 후 OpenWriter: %v", err)
	}
	recoveredNext := w.NextOffset()
	if recoveredNext < committed {
		t.Fatalf("복구된 next_offset=%d < 자식이 commit한 %d. 지속된 레코드를 잃었다",
			recoveredNext, committed)
	}

	// 복구 후에도 계속 쓸 수 있어야 한다.
	if _, err = w.Append(makeRecord(0)); err != nil {
		t.Fatalf("복구 후 Append: %v", err)
	}
	if err = w.Commit(); err != nil {
		t.Fatalf("복구 후 Commit: %v", err)
	}
	if err = w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}

	report, err := Verify(cfg)
	if err != nil {
		t.Fatalf("Verify: %v", err)
	}
	if !report.OK {
		for _, seg := range report.Segments {
			if seg.Corrupt {
				t.Errorf("복구 후에도 세그먼트 %d가 손상 상태다: %s", seg.BaseOffset, seg.CorruptReason)
			}
		}
	}

	// commit된 레코드를 전부 읽을 수 있어야 한다.
	r, err := OpenReader(cfg, ReaderConfig{Consumer: format.ConsumerStore, Start: StartEarliest})
	if err != nil {
		t.Fatalf("OpenReader: %v", err)
	}
	defer func() {
		if err := r.Close(); err != nil {
			t.Errorf("reader Close: %v", err)
		}
	}()

	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	for i := uint64(0); i < committed; i++ {
		ok, err := r.Next(ctx)
		if err != nil {
			t.Fatalf("offset %d 읽기 실패: %v", i, err)
		}
		if !ok {
			t.Fatalf("offset %d에서 읽기가 끝났다. commit된 %d건을 모두 읽어야 한다", i, committed)
		}
		if r.Offset() != i {
			t.Fatalf("offset = %d, want %d. 복구가 구멍을 남겼다", r.Offset(), i)
		}
		if _, err := r.Record(); err != nil {
			t.Fatalf("offset %d 디코딩 실패: %v", i, err)
		}
	}
	t.Logf("kill -9 후 복구: commit된 %d건을 모두 복원, next_offset=%d", committed, recoveredNext)
}

// killTestConfig는 부모와 자식이 **같은** 설정을 쓰게 한다.
// 설정이 다르면 복구가 다른 상한으로 돌아 테스트가 의미를 잃는다.
func killTestConfig(root, spill string) Config {
	return Config{
		Root:            root,
		SpillRoot:       spill,
		Stream:          format.StreamReceived,
		Mode:            ModePerformance,
		SegmentBytes:    testSegmentBytes,
		BlockBytes:      testBlockBytes,
		MaxRecordBytes:  testMaxRecordBytes,
		WriteAlignBytes: format.DefaultWriteAlignBytes,
		Compression:     format.CompressionLZ4,
		// 자식은 바로 commit하고 계속 쓴다. 타이머에 의존하지 않는다.
		CommitInterval:    time.Hour,
		RetentionInterval: time.Hour,
		PollInterval:      5 * time.Millisecond,
	}
}

// runKillChild는 자식 프로세스의 본체다. writer를 열고 일정량을 commit한 뒤
// 그 위치를 stdout으로 보고하고, 죽을 때까지 계속 쓴다.
//
// 보고 뒤에도 계속 쓰는 것이 핵심이다. 그래야 SIGKILL이 **쓰는 중간**에 떨어져
// 잘린 꼬리가 생긴다.
func runKillChild() {
	base := os.Getenv(envKillRoot)
	cfg := killTestConfig(filepath.Join(base, "primary"), filepath.Join(base, "spill"))
	cfg.Logger = slog.New(newWarnCollector())

	w, err := OpenWriter(cfg)
	if err != nil {
		fmt.Fprintf(os.Stderr, "자식: OpenWriter: %v\n", err)
		os.Exit(1)
	}

	const committedCount = 300
	for i := 0; i < committedCount; i++ {
		if _, err := w.Append(makeRecord(i)); err != nil {
			fmt.Fprintf(os.Stderr, "자식: Append: %v\n", err)
			os.Exit(1)
		}
	}
	if err := w.Commit(); err != nil {
		fmt.Fprintf(os.Stderr, "자식: Commit: %v\n", err)
		os.Exit(1)
	}
	fmt.Printf("committed %d\n", w.NextOffset())
	// stdout은 파이프이므로 버퍼가 남지 않게 바로 쓴다(Printf는 즉시 write한다).

	// SIGKILL을 기다리며 계속 쓴다. 중간에 commit도 섞어 head가 움직이게 한다.
	for i := committedCount; ; i++ {
		if _, err := w.Append(makeRecord(i)); err != nil {
			os.Exit(1)
		}
		if i%500 == 0 {
			if err := w.Commit(); err != nil {
				os.Exit(1)
			}
		}
	}
}

// readCommittedLine은 자식의 "committed <n>" 한 줄을 읽는다.
func readCommittedLine(stdout interface{ Read([]byte) (int, error) }) (uint64, error) {
	buf := make([]byte, 0, 128)
	one := make([]byte, 1)
	deadline := time.Now().Add(30 * time.Second)
	for time.Now().Before(deadline) {
		n, err := stdout.Read(one)
		if err != nil {
			return 0, err
		}
		if n == 0 {
			continue
		}
		if one[0] == '\n' {
			line := strings.TrimSpace(string(buf))
			value, found := strings.CutPrefix(line, "committed ")
			if !found {
				// 테스트 프레임워크가 먼저 출력한 줄이다. 버리고 계속 읽는다.
				buf = buf[:0]
				continue
			}
			return strconv.ParseUint(strings.TrimSpace(value), 10, 64)
		}
		buf = append(buf, one[0])
		if len(buf) > 4096 {
			return 0, errors.New("자식 출력이 너무 길다")
		}
	}
	return 0, errors.New("자식의 commit 보고 대기 시간 초과")
}

// --- 2. 세그먼트 꼬리 절단 -----------------------------------------------------

// TestTruncatedTailIsDiscardedAndWriteContinues는 꼬리를 인위적으로 잘랐을 때
// 복구가 그것을 버리고 **계속 쓰는지** 본다 (segment-format.md §6 4번).
func TestTruncatedTailIsDiscardedAndWriteContinues(t *testing.T) {
	env := newTestEnv(t)

	w, err := OpenWriter(env.cfg)
	if err != nil {
		t.Fatalf("OpenWriter: %v", err)
	}
	writeRecords(t, w, 400)
	durableNext := w.NextOffset()
	if err = w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}

	// 마지막 블록 뒤를 0이 아닌 쓰레기로 덮는다. 전원 장애 뒤 섹터에 옛 데이터가
	// 남아 있는 상황을 흉내 낸 것이다. 0이면 "쓰지 않은 영역"으로 정상 처리된다.
	headBefore := readHeadForTest(t, env)
	garbleAt(t, env, int64(headBefore.DataEnd), []byte("BLK1GARBAGEGARBAGEGARBAGE"))

	w2, err := OpenWriter(env.cfg)
	if err != nil {
		t.Fatalf("꼬리 절단 후 OpenWriter: %v", err)
	}
	if got := w2.NextOffset(); got != durableNext {
		t.Errorf("복구된 next_offset = %d, want %d. 지속된 레코드를 잃거나 더 읽었다",
			got, durableNext)
	}
	// 꼬리를 잘라냈다는 경고가 있어야 한다. 조용히 넘기면 유실을 아무도 모른다.
	if env.warns.countContaining("손상된 꼬리") == 0 {
		t.Errorf("꼬리 절단 경고가 없다. 경고 목록: %v", env.warns.warnings())
	}

	// 복구 지점부터 계속 쓸 수 있어야 한다.
	writeRecords(t, w2, 100)
	if err = w2.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}

	report, err := Verify(env.cfg)
	if err != nil {
		t.Fatalf("Verify: %v", err)
	}
	if !report.OK {
		t.Errorf("이어 쓴 뒤에도 손상이 남아 있다: %+v", report.Segments)
	}

	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	offsets := readRecords(t, r, int(durableNext)+100)
	for i, offset := range offsets {
		if offset != uint64(i) {
			t.Fatalf("%d번째 offset = %d. 꼬리 절단 뒤 구멍이 생겼다", i, offset)
		}
	}
}

// TestGarbledTailIsDetectedByCRC는 블록 **내용**을 조작했을 때 CRC가 잡는지 본다.
//
// 앞의 테스트는 블록 영역 뒤를 덮었고, 이것은 이미 쓴 블록의 payload를 건드린다.
// payload_crc32c가 어긋나므로 그 블록부터 손상으로 처리해야 한다 (§6 3번).
func TestGarbledTailIsDetectedByCRC(t *testing.T) {
	env := newTestEnv(t)
	w, err := OpenWriter(env.cfg)
	if err != nil {
		t.Fatalf("OpenWriter: %v", err)
	}
	writeRecords(t, w, 600)
	if err = w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}

	// 마지막 블록의 payload 한 바이트를 뒤집는다. 색인에서 마지막 블록 위치를 얻는다.
	lay := newLayout(env.cfg)
	segments, err := lay.listSegments()
	if err != nil {
		t.Fatalf("listSegments: %v", err)
	}
	last := segments[len(segments)-1]
	index, err := readIndex(last.indexPath, last.baseOffset)
	if err != nil {
		t.Fatalf("readIndex: %v", err)
	}
	if len(index.entries) < 2 {
		t.Skip("블록이 2개 미만이다. 이 테스트는 마지막 블록만 손상시킨다")
	}
	lastEntry := index.entries[len(index.entries)-1]
	flipByteAt(t, last.path, int64(lastEntry.FilePos)+format.BlockHeaderLen+1)

	report, err := Verify(env.cfg)
	if err != nil {
		t.Fatalf("Verify: %v", err)
	}
	if report.OK {
		t.Fatal("payload를 조작했는데 Verify가 통과했다. CRC가 잡아야 한다")
	}

	// 복구는 손상된 블록 앞까지만 살린다.
	w2, err := OpenWriter(env.cfg)
	if err != nil {
		t.Fatalf("손상 후 OpenWriter: %v", err)
	}
	defer func() {
		if err := w2.Close(); err != nil {
			t.Errorf("Close: %v", err)
		}
	}()
	if got, want := w2.NextOffset(), lastEntry.FirstOffset; got != want {
		t.Errorf("복구된 next_offset = %d, want %d (손상된 블록 앞까지)", got, want)
	}
	if env.warns.countContaining("손상된 꼬리") == 0 {
		t.Errorf("손상 경고가 없다: %v", env.warns.warnings())
	}
}

// TestRecordCRCSkipsOnlyThatRecord는 레코드 하나의 CRC만 어긋났을 때 그 레코드만
// 건너뛰고 블록의 나머지는 계속 읽는지 본다 (segment-format.md §6 마지막 단락).
//
// 블록을 다시 만들어야 한다. 레코드 본문만 건드리면 payload CRC도 어긋나서 블록
// 전체가 손상으로 처리되기 때문이다. 그래서 압축을 풀어 한 바이트를 뒤집고
// 다시 압축해 payload·헤더 CRC를 맞춰 쓴다 — 레코드 CRC만 틀린 상태를 만든다.
func TestRecordCRCSkipsOnlyThatRecord(t *testing.T) {
	env := newTestEnv(t)
	env.cfg.Compression = format.CompressionNone // 다시 만들기를 간단히 하기 위해
	w, err := OpenWriter(env.cfg)
	if err != nil {
		t.Fatalf("OpenWriter: %v", err)
	}
	const count = 200
	writeRecords(t, w, count)
	if err = w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}

	lay := newLayout(env.cfg)
	segments, err := lay.listSegments()
	if err != nil {
		t.Fatalf("listSegments: %v", err)
	}
	index, err := readIndex(segments[0].indexPath, segments[0].baseOffset)
	if err != nil {
		t.Fatalf("readIndex: %v", err)
	}
	entry := index.entries[0]
	damagedOffset := corruptOneRecordCRC(t, segments[0].path, entry)

	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	seen := make(map[uint64]bool, count)
	for i := 0; i < count-1; i++ {
		ok, err := r.Next(ctx)
		if err != nil {
			t.Fatalf("Next: %v", err)
		}
		if !ok {
			t.Fatalf("%d건만 읽혔다. 깨진 레코드 1건만 건너뛰어야 한다", i)
		}
		seen[r.Offset()] = true
	}
	if seen[damagedOffset] {
		t.Errorf("CRC가 깨진 offset %d가 전달됐다", damagedOffset)
	}
	if r.SkippedRecords() != 1 {
		t.Errorf("건너뛴 레코드 = %d, want 1", r.SkippedRecords())
	}
	if env.warns.countContaining("레코드 CRC 불일치") == 0 {
		t.Errorf("레코드 CRC 경고가 없다: %v", env.warns.warnings())
	}
	t.Logf("offset %d 한 건만 건너뛰고 나머지 %d건을 읽었다", damagedOffset, count-1)
}

// --- 3. 디스크·tmpfs 가득 -----------------------------------------------------

// TestSpillWhenPrimaryFills는 primary(tmpfs)가 상한을 넘으면 sealed 세그먼트가
// 디스크로 옮겨지고, reader가 **위치를 신경 쓰지 않고** 계속 읽는지 본다
// (streams.md §3.2 ①, segment-format.md §2.1).
func TestSpillWhenPrimaryFills(t *testing.T) {
	env := newTestEnv(t)
	// 세그먼트 3개 분량만 허용한다. 그 이상 쌓이면 상한 70%를 넘는다.
	env.cfg.PrimaryMaxBytes = testSegmentBytes * 3
	env.cfg.SpillMaxBytes = testSegmentBytes * 50
	// 필수 소비자가 아직 아무것도 처리하지 않았으므로 일반 삭제는 일어나지 않는다.
	w := env.openWriter(t)

	const count = 12000
	writeRecords(t, w, count)
	if _, err := w.RunRetention(); err != nil {
		t.Fatalf("RunRetention: %v", err)
	}

	primary, spill := env.segmentFiles(t)
	if spill == 0 {
		t.Fatalf("spill이 일어나지 않았다 (primary=%d, spill=%d)", primary, spill)
	}
	t.Logf("spill 후 primary=%d개, spill=%d개", primary, spill)

	// 소비자는 두 위치에 걸친 레코드를 끊김 없이 읽어야 한다.
	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	offsets := readRecords(t, r, count)
	for i, offset := range offsets {
		if offset != uint64(i) {
			t.Fatalf("%d번째 offset = %d. spill 경계에서 구멍이 생겼다", i, offset)
		}
	}

	metrics := w.Metrics()
	if metrics.SpillEventsTotal == 0 {
		t.Error("spill 지표가 0이다")
	}
}

// TestWriteFailsWhenBothLocationsFull은 primary와 spill이 모두 가득 차면 writer가
// **조용히 버리지 않고 실패하는지** 본다 (streams.md §3.2 쓰기 실패).
//
// ingest는 이 오류를 역압으로 바꾼다 (docs/architecture.md §4.1).
func TestWriteFailsWhenBothLocationsFull(t *testing.T) {
	env := newTestEnv(t)
	// 세그먼트 하나도 못 만들 만큼 작은 한도. 첫 세그먼트는 만들어지지만
	// 두 번째를 만들 자리가 없다.
	env.cfg.PrimaryMaxBytes = testSegmentBytes + 4096
	env.cfg.SpillMaxBytes = 4096
	// 공간이 고갈된 뒤에는 Close의 마지막 commit도 실패한다. 그것이 요구되는
	// 동작이다 — 디스크에 못 내려간 블록을 성공으로 보고하면 안 된다.
	env.expectCloseError = true
	w := env.openWriter(t)

	// 세그먼트 하나를 채우고 두 번째를 요구할 때까지 쓴다.
	var appendErr error
	for i := 0; i < 200000 && appendErr == nil; i++ {
		_, appendErr = w.Append(makeRecord(i))
	}
	if appendErr == nil {
		t.Fatal("공간이 없는데 Append가 계속 성공했다")
	}
	if !errors.Is(appendErr, ErrNoSpace) {
		t.Fatalf("Append 오류 = %v, want ErrNoSpace", appendErr)
	}
	// 오류 메시지에 판단 근거가 들어 있어야 한다. 운영자가 무엇을 늘릴지 알아야 한다.
	if !strings.Contains(appendErr.Error(), "바이트 한도") {
		t.Errorf("오류 메시지에 공간 정보가 없다: %v", appendErr)
	}
	t.Logf("공간 부족 오류: %v", appendErr)

	// 그 전까지 쓴 것은 읽을 수 있어야 한다. 실패가 기존 데이터를 망치지 않는다.
	report, err := Verify(env.cfg)
	if err != nil {
		t.Fatalf("Verify: %v", err)
	}
	if !report.OK {
		t.Errorf("공간 부족 뒤 세그먼트가 손상됐다: %+v", report.Segments)
	}
}

// --- 4. 느린 소비자 ----------------------------------------------------------

// TestSlowConsumerHoldsSegments는 필수 소비자가 뒤처져 있으면 세그먼트가
// 일반 삭제되지 않는지 본다 (streams.md §3.1 2번).
func TestSlowConsumerHoldsSegments(t *testing.T) {
	// Windows에서도 돈다: reader가 열어 둔 세그먼트를 지울 수 있게 공유 삭제로 연다(fileopen_windows.go, C7 — 전에는
	// 공유 위반으로 건너뛰었다).
	env := newTestEnv(t)
	// 한도를 넉넉히 둬 강제 삭제가 끼어들지 않게 한다. 여기서 보는 것은 일반 삭제다.
	env.cfg.PrimaryMaxBytes = testSegmentBytes * 100
	env.cfg.SpillMaxBytes = testSegmentBytes * 100
	w := env.openWriter(t)

	writeRecords(t, w, 6000)
	if err := w.Rotate(); err != nil {
		t.Fatalf("Rotate: %v", err)
	}
	before, _ := env.segmentFiles(t)
	// archive가 붙어 처음 위치를 커밋했다. archive는 offset 파일이 생긴 뒤부터 필수 소비자로 센다(streams.md §3.1 조건 2, C9).
	if err := SetConsumerOffset(env.cfg, format.ConsumerArchive, 0); err != nil {
		t.Fatalf("SetConsumerOffset(archive): %v", err)
	}

	// min_retention을 지나게 한다. 그래도 소비자가 안 지났으면 삭제되지 않아야 한다.
	env.clock.advance(2 * MinRetentionFor(format.StreamReceived))
	report, err := w.RunRetention()
	if err != nil {
		t.Fatalf("RunRetention: %v", err)
	}
	if len(report.Deleted) != 0 {
		t.Errorf("필수 소비자가 뒤처져 있는데 %d개를 삭제했다", len(report.Deleted))
	}

	// store만 끝까지 읽고 커밋한다. archive는 그대로 둔다.
	store := env.openReader(t, format.ConsumerStore, StartEarliest)
	readRecords(t, store, 6000)
	if err = store.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	report, err = w.RunRetention()
	if err != nil {
		t.Fatalf("RunRetention: %v", err)
	}
	if len(report.Deleted) != 0 {
		t.Errorf("archive가 아직 뒤처져 있는데 %d개를 삭제했다. "+
			"필수 소비자는 **모두** 지나야 한다", len(report.Deleted))
	}

	// archive까지 커밋하면 삭제된다.
	archive := env.openReader(t, format.ConsumerArchive, StartEarliest)
	readRecords(t, archive, 6000)
	if err = archive.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	report, err = w.RunRetention()
	if err != nil {
		t.Fatalf("RunRetention: %v", err)
	}
	if len(report.Deleted) == 0 {
		t.Errorf("필수 소비자가 모두 지났는데 삭제되지 않았다 (세그먼트 %d개)", before)
	}
	if len(report.ForceDeleted) != 0 {
		t.Errorf("강제 삭제가 %d건 일어났다. 일반 삭제로 처리돼야 한다", len(report.ForceDeleted))
	}
	t.Logf("일반 삭제 %d개 (강제 삭제 0)", len(report.Deleted))
}

// TestForceDeleteWarnsAndLagsConsumer는 한도를 넘으면 뒤처진 소비자를 추월해
// 강제 삭제하고, 그 소비자가 ErrOffsetOutOfRange를 받는지 본다
// (streams.md §3.2, segment-format.md §9 범위를 벗어난 offset).
func TestForceDeleteWarnsAndLagsConsumer(t *testing.T) {
	env := newTestEnv(t)
	// primary와 spill 모두 좁게 둬서 강제 삭제가 돌게 한다.
	env.cfg.PrimaryMaxBytes = testSegmentBytes * 3
	env.cfg.SpillMaxBytes = testSegmentBytes * 2
	w := env.openWriter(t)

	// archive 소비자가 맨 앞에 멈춰 있는 상태를 만든다.
	if err := SetConsumerOffset(env.cfg, format.ConsumerArchive, 0); err != nil {
		t.Fatalf("SetConsumerOffset: %v", err)
	}

	writeRecords(t, w, 15000)
	if _, err := w.RunRetention(); err != nil {
		t.Fatalf("RunRetention: %v", err)
	}
	metrics := w.Metrics()
	if metrics.SegmentsForceDeletedTotal == 0 {
		t.Fatalf("강제 삭제가 일어나지 않았다. 지표: %+v", metrics)
	}
	// 유실이므로 반드시 경고가 있어야 한다 (streams.md §3.2 경고).
	if env.warns.countContaining("강제 삭제") == 0 {
		t.Errorf("강제 삭제 경고가 없다: %v", env.warns.warnings())
	}
	t.Logf("강제 삭제 %d개", metrics.SegmentsForceDeletedTotal)

	// 추월당한 소비자는 자동으로 건너뛰지 않고 오류를 받는다.
	_, err := OpenReader(env.cfg, ReaderConfig{Consumer: format.ConsumerArchive})
	if !errors.Is(err, ErrOffsetOutOfRange) {
		t.Fatalf("추월당한 소비자의 OpenReader = %v, want ErrOffsetOutOfRange", err)
	}
	// 오류 메시지가 되돌리는 방법을 알려줘야 한다.
	if !strings.Contains(err.Error(), "journal-cli offset") {
		t.Errorf("오류 메시지에 조치 방법이 없다: %v", err)
	}

	// stat이 그 상태를 그대로 보여야 한다.
	_, lags, err := Stat(env.cfg)
	if err != nil {
		t.Fatalf("Stat: %v", err)
	}
	var archiveLag *ConsumerLag
	for i := range lags {
		if lags[i].Consumer == format.ConsumerArchive {
			archiveLag = &lags[i]
		}
	}
	if archiveLag == nil {
		t.Fatal("stat에 archive 소비자가 없다")
	}
	if !archiveLag.OutOfRange {
		t.Error("stat이 archive를 범위 초과로 보이지 않는다")
	}
	if !archiveLag.Required {
		t.Error("archive는 received의 필수 소비자다")
	}

	// 운영자가 되돌리면 다시 읽을 수 있어야 한다.
	earliest, err := EarliestOffset(env.cfg)
	if err != nil {
		t.Fatalf("EarliestOffset: %v", err)
	}
	if err := SetConsumerOffset(env.cfg, format.ConsumerArchive, earliest); err != nil {
		t.Fatalf("SetConsumerOffset(--to-earliest): %v", err)
	}
	recovered := env.openReader(t, format.ConsumerArchive, StartEarliest)
	if offsets := readRecords(t, recovered, 1); offsets[0] != earliest {
		t.Errorf("되돌린 뒤 첫 offset = %d, want %d", offsets[0], earliest)
	}
}

// --- 5. 동시 reader ----------------------------------------------------------

// TestConcurrentReadersAreIndependent는 reader 여럿이 **각자의 속도로** 읽고
// 서로 영향을 주지 않는지 본다 (C1 산출물 §4).
//
// -race와 함께 돌려야 의미가 있다. CI가 그렇게 돌린다.
func TestConcurrentReadersAreIndependent(t *testing.T) {
	env := newTestEnv(t)
	// 한도를 넉넉히 둬 읽는 중에 삭제가 끼어들지 않게 한다.
	env.cfg.PrimaryMaxBytes = testSegmentBytes * 100
	env.cfg.SpillMaxBytes = testSegmentBytes * 100
	w := env.openWriter(t)

	const count = 3000
	writeRecords(t, w, count)

	// 서로 다른 속도의 소비자 넷. forward-*는 선택 소비자다.
	consumers := []struct {
		name  string
		delay time.Duration
	}{
		{format.ConsumerStore, 0},
		{format.ConsumerArchive, 0},
		{"forward-syslog-a", 50 * time.Microsecond},
		{"forward-syslog-b", 100 * time.Microsecond},
	}

	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()

	var wg sync.WaitGroup
	errs := make([]error, len(consumers))
	for i, consumer := range consumers {
		wg.Add(1)
		go func(i int, name string, delay time.Duration) {
			defer wg.Done()
			// 선택 소비자의 기본 시작 위치는 latest다. 전부 읽게 earliest를 준다.
			r, err := OpenReader(env.cfg, ReaderConfig{Consumer: name, Start: StartEarliest})
			if err != nil {
				errs[i] = fmt.Errorf("%s OpenReader: %w", name, err)
				return
			}
			defer func() {
				if cerr := r.Close(); cerr != nil && errs[i] == nil {
					errs[i] = cerr
				}
			}()

			for seen := 0; seen < count; seen++ {
				ok, err := r.Next(ctx)
				if err != nil {
					errs[i] = fmt.Errorf("%s Next(%d): %w", name, seen, err)
					return
				}
				if !ok {
					errs[i] = fmt.Errorf("%s가 %d건에서 멈췄다", name, seen)
					return
				}
				if r.Offset() != uint64(seen) {
					errs[i] = fmt.Errorf("%s의 offset = %d, want %d", name, r.Offset(), seen)
					return
				}
				// 레코드를 실제로 디코딩해 버퍼 공유 사고를 드러낸다.
				rec, err := r.Record()
				if err != nil {
					errs[i] = fmt.Errorf("%s Record(%d): %w", name, seen, err)
					return
				}
				if rec.GetEventTimeUs() != makeRecord(seen).GetEventTimeUs() {
					errs[i] = fmt.Errorf("%s의 %d번째 레코드 내용이 다르다", name, seen)
					return
				}
				if seen%500 == 0 {
					if err := r.Commit(); err != nil {
						errs[i] = fmt.Errorf("%s Commit: %w", name, err)
						return
					}
				}
				if delay > 0 && seen%500 == 0 {
					time.Sleep(delay)
				}
			}
			if err := r.Commit(); err != nil {
				errs[i] = fmt.Errorf("%s 마지막 Commit: %w", name, err)
			}
		}(i, consumer.name, consumer.delay)
	}
	wg.Wait()

	for i, err := range errs {
		if err != nil {
			t.Errorf("소비자 %s: %v", consumers[i].name, err)
		}
	}

	// 각 소비자의 offset 파일이 독립적으로 끝까지 가 있어야 한다.
	_, lags, err := Stat(env.cfg)
	if err != nil {
		t.Fatalf("Stat: %v", err)
	}
	for _, lag := range lags {
		if lag.CommittedNextOffset != count {
			t.Errorf("%s의 committed_next_offset = %d, want %d", lag.Consumer, lag.CommittedNextOffset, count)
		}
		if lag.LagRecords != 0 {
			t.Errorf("%s의 lag_records = %d, want 0", lag.Consumer, lag.LagRecords)
		}
	}
}

// TestConcurrentWriteAndRead는 쓰면서 읽는 동안 -race가 깨끗한지 본다.
func TestConcurrentWriteAndRead(t *testing.T) {
	env := newTestEnv(t)
	env.cfg.PrimaryMaxBytes = testSegmentBytes * 100
	env.cfg.SpillMaxBytes = testSegmentBytes * 100
	// 쓰는 동안 group commit 타이머가 실제로 돌게 한다.
	env.cfg.CommitInterval = 10 * time.Millisecond
	env.cfg.RetentionInterval = 20 * time.Millisecond
	w := env.openWriter(t)

	const count = 2000
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()

	var wg sync.WaitGroup
	wg.Add(1)
	var writeErr error
	go func() {
		defer wg.Done()
		for i := 0; i < count; i++ {
			if _, err := w.Append(makeRecord(i)); err != nil {
				writeErr = err
				return
			}
		}
		writeErr = w.Commit()
	}()

	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	for seen := 0; seen < count; seen++ {
		ok, err := r.Next(ctx)
		if err != nil {
			t.Fatalf("Next(%d): %v", seen, err)
		}
		if !ok {
			t.Fatalf("%d건에서 멈췄다", seen)
		}
		if r.Offset() != uint64(seen) {
			t.Fatalf("offset = %d, want %d", r.Offset(), seen)
		}
	}
	wg.Wait()
	if writeErr != nil {
		t.Fatalf("쓰기 실패: %v", writeErr)
	}
}

// --- 도우미 ------------------------------------------------------------------

func readHeadForTest(t *testing.T, env *testEnv) format.Head {
	t.Helper()
	head, found, err := (offsetStore{lay: newLayout(env.cfg)}).readHead()
	if err != nil {
		t.Fatalf("readHead: %v", err)
	}
	if !found {
		t.Fatal("head 파일이 없다")
	}
	return head
}

// garbleAt은 세그먼트의 주어진 위치를 쓰레기로 덮는다.
func garbleAt(t *testing.T, env *testEnv, pos int64, garbage []byte) {
	t.Helper()
	lay := newLayout(env.cfg)
	segments, err := lay.listSegments()
	if err != nil {
		t.Fatalf("listSegments: %v", err)
	}
	last := segments[len(segments)-1]
	file, err := os.OpenFile(last.path, os.O_WRONLY, 0o640)
	if err != nil {
		t.Fatalf("세그먼트 열기: %v", err)
	}
	defer func() {
		if err := file.Close(); err != nil {
			t.Errorf("Close: %v", err)
		}
	}()
	if _, err := file.WriteAt(garbage, pos); err != nil {
		t.Fatalf("WriteAt: %v", err)
	}
}

// flipByteAt은 파일의 한 바이트를 뒤집는다.
func flipByteAt(t *testing.T, path string, pos int64) {
	t.Helper()
	file, err := os.OpenFile(path, os.O_RDWR, 0o640)
	if err != nil {
		t.Fatalf("파일 열기: %v", err)
	}
	defer func() {
		if err := file.Close(); err != nil {
			t.Errorf("Close: %v", err)
		}
	}()
	var one [1]byte
	if _, err := file.ReadAt(one[:], pos); err != nil {
		t.Fatalf("ReadAt: %v", err)
	}
	one[0] ^= 0xFF
	if _, err := file.WriteAt(one[:], pos); err != nil {
		t.Fatalf("WriteAt: %v", err)
	}
}

// corruptOneRecordCRC는 블록 하나를 다시 만들어 **레코드 하나의 CRC만** 틀리게
// 한다. payload·블록 헤더 CRC는 맞춰 둔다. 돌려주는 값은 망가진 레코드의 offset이다.
//
// 비압축 블록만 다룬다(테스트가 CompressionNone으로 쓴다). 압축 블록이면
// 다시 압축해야 하고, 그 과정에서 길이가 바뀌어 블록 자리를 넘을 수 있다.
func corruptOneRecordCRC(t *testing.T, path string, entry format.IndexEntry) uint64 {
	t.Helper()
	file, err := os.OpenFile(path, os.O_RDWR, 0o640)
	if err != nil {
		t.Fatalf("세그먼트 열기: %v", err)
	}
	defer func() {
		if err = file.Close(); err != nil {
			t.Errorf("Close: %v", err)
		}
	}()

	headerBuf := make([]byte, format.BlockHeaderLen)
	if _, err = readFullAt(file, headerBuf, int64(entry.FilePos)); err != nil {
		t.Fatalf("블록 헤더 읽기: %v", err)
	}
	var header format.BlockHeader
	if err = header.Unmarshal(headerBuf); err != nil {
		t.Fatalf("블록 헤더 해석: %v", err)
	}
	if header.Compression != format.CompressionNone {
		t.Fatalf("이 도우미는 비압축 블록만 다룬다(지금은 %s)", header.Compression)
	}

	payload := make([]byte, header.CompressedLen)
	payloadPos := int64(entry.FilePos) + format.BlockHeaderLen
	if _, err = readFullAt(file, payload, payloadPos); err != nil {
		t.Fatalf("payload 읽기: %v", err)
	}

	// 두 번째 레코드의 본문 한 바이트를 뒤집는다. 첫 레코드를 고르면 "블록의 첫
	// 레코드만 깨진 경우"라는 특수 사례가 되어 일반성을 잃는다.
	framePos := 0
	frame, err := format.ReadRecordFrame(payload, framePos, format.DefaultMaxRecordBytes)
	if err != nil {
		t.Fatalf("첫 프레임 읽기: %v", err)
	}
	framePos = frame.Next
	frame, err = format.ReadRecordFrame(payload, framePos, format.DefaultMaxRecordBytes)
	if err != nil {
		t.Fatalf("두 번째 프레임 읽기: %v", err)
	}
	// frame.Bytes는 payload를 가리키므로 여기서 뒤집으면 payload가 바뀐다.
	frame.Bytes[0] ^= 0xFF

	// payload CRC와 헤더 CRC를 다시 맞춘다. 블록은 온전하고 레코드만 깨진 상태가 된다.
	header.PayloadCRC32C = format.CRC32C(payload)
	if err := header.Marshal(headerBuf); err != nil {
		t.Fatalf("블록 헤더 인코딩: %v", err)
	}
	if _, err := file.WriteAt(payload, payloadPos); err != nil {
		t.Fatalf("payload 쓰기: %v", err)
	}
	if _, err := file.WriteAt(headerBuf, int64(entry.FilePos)); err != nil {
		t.Fatalf("블록 헤더 쓰기: %v", err)
	}
	return entry.FirstOffset + 1
}
