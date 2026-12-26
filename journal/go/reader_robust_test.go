package journal

import (
	"context"
	"encoding/binary"
	"errors"
	"os"
	"testing"
	"time"

	"github.com/life-coding/clips/journal/go/format"
)

// TestReaderStopsBeforeLimitWithoutConsumingFrame은 reader가 sealed 세그먼트를 head보다 먼저 보았을 때(writer가 seal한 뒤
// head를 쓰기 전) 한도에서 **프레임을 소비하지 않고** 멈추는지 본다. head가 따라오면 멈춘 레코드부터 빠짐없이 이어 읽어야 한다.
//
// 고치기 전: 한도 검사 전에 프레임을 소비해 그 레코드를 잃었고, 세그먼트 끝에서 nextReadOffset < footer.next_offset이라
// 영원히 다음 세그먼트로 넘어가지 못했다.
func TestReaderStopsBeforeLimitWithoutConsumingFrame(t *testing.T) {
	env := newTestEnv(t)
	w := env.openWriter(t)
	offsets := offsetStore{lay: newLayout(env.cfg)}

	writeRecords(t, w, 5)
	lagging := readHeadForTest(t, env) // seg 0, next_offset 5
	writeRecords(t, w, 5)
	if err := w.Rotate(); err != nil {
		t.Fatalf("Rotate: %v", err)
	}
	writeRecords(t, w, 5)
	current := readHeadForTest(t, env)

	// seal은 끝났는데 head는 아직 옛 값인 틈을 만든다.
	if err := offsets.writeHead(lagging); err != nil {
		t.Fatalf("writeHead: %v", err)
	}
	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	got := readRecords(t, r, 5)
	if got[4] != 4 {
		t.Fatalf("마지막 offset %d, 기대 4", got[4])
	}
	// head 한도에 닿았다. 더 읽으면 안 된다.
	ctx, cancel := context.WithTimeout(context.Background(), 50*time.Millisecond)
	ok, err := r.Next(ctx)
	cancel()
	if ok || !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("한도 뒤에서 Next = (%v, %v), 기다려야 한다", ok, err)
	}

	if err := offsets.writeHead(current); err != nil {
		t.Fatalf("writeHead: %v", err)
	}
	got = readRecords(t, r, 10)
	for i, off := range got {
		if off != uint64(5+i) {
			t.Fatalf("%d번째 offset %d, 기대 %d (한도에서 멈춘 레코드를 잃었다)", i, off, 5+i)
		}
	}
	if r.SkippedRecords() != 0 {
		t.Fatalf("건너뛴 레코드 %d, 기대 0", r.SkippedRecords())
	}
}

// TestReaderSkipsOnlyCorruptBlock은 블록 하나가 깨졌을 때 reader가 멈추지 않고 **그 블록만** 건너뛰어 뒤의 온전한 블록을
// 계속 읽는지, 건너뛴 레코드 수를 SkippedRecords로 세는지 본다(segment-format.md §6 5번 reader 규칙). 닫힌 세그먼트와 쓰는 중인
// 세그먼트, payload 손상(블록 헤더로 끝을 안다)과 헤더 손상(.idx로 다음 블록을 찾는다)을 다 본다.
//
// 고치기 전: 닫힌 세그먼트에서는 꼬리 자리로 뛰었지만 nextReadOffset < footer.next_offset이라 영원히 기다렸다.
func TestReaderSkipsOnlyCorruptBlock(t *testing.T) {
	for _, tc := range []struct {
		name   string
		sealed bool
		header bool // true면 블록 헤더를 깨뜨린다(헤더 CRC 불일치)
	}{
		{"닫힌 세그먼트·payload", true, false},
		{"닫힌 세그먼트·헤더", true, true},
		{"쓰는 중·payload", false, false},
		{"쓰는 중·헤더", false, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			env := newTestEnv(t)
			w := env.openWriter(t)
			const perBlock = 4
			for b := 0; b < 3; b++ { // 세그먼트 0에 블록 3개(offset 0..11)
				writeRecords(t, w, perBlock)
			}
			if tc.sealed {
				if err := w.Rotate(); err != nil {
					t.Fatalf("Rotate: %v", err)
				}
			}
			writeRecords(t, w, 5) // offset 12..16

			lay := newLayout(env.cfg)
			segments, err := lay.listSegments()
			if err != nil {
				t.Fatalf("listSegments: %v", err)
			}
			index, err := readIndex(segments[0].indexPath, segments[0].baseOffset)
			if err != nil {
				t.Fatalf("readIndex: %v", err)
			}
			at := int64(index.entries[1].FilePos) + format.BlockHeaderLen + 3 // payload 한 바이트
			if tc.header {
				at = int64(index.entries[1].FilePos) + 12 // uncompressed_len 한 바이트 → 헤더 CRC 불일치
			}
			flipByteAt(t, segments[0].path, at)

			r := env.openReader(t, format.ConsumerStore, StartEarliest)
			got := readRecords(t, r, perBlock*2+5)
			want := []uint64{0, 1, 2, 3, 8, 9, 10, 11, 12, 13, 14, 15, 16}
			for i := range want {
				if got[i] != want[i] {
					t.Fatalf("읽은 offset %v, 기대 %v", got, want)
				}
			}
			if r.SkippedRecords() != perBlock {
				t.Fatalf("건너뛴 레코드 %d, 기대 %d", r.SkippedRecords(), perBlock)
			}
			if env.warns.countContaining("손상된 블록을 건너뛴다") == 0 {
				t.Fatalf("손상 경고가 없다: %v", env.warns.warnings())
			}
		})
	}
}

// TestReaderWaitsAtCorruptLastBlockUntilNextCommit은 쓰는 중인 세그먼트의 **마지막** 블록 헤더가 깨져 건너뛸 자리를 아직 모를 때
// reader가 기다렸다가, writer가 다음 블록을 commit해 .idx에 항목이 생기면 그리로 건너뛰어 이어 읽는지 본다. 세그먼트가 넘어갈
// 때까지(저조량 현장에서는 하루 가까이) 멈추지 않는다.
func TestReaderWaitsAtCorruptLastBlockUntilNextCommit(t *testing.T) {
	env := newTestEnv(t)
	w := env.openWriter(t)
	writeRecords(t, w, 4)
	writeRecords(t, w, 4) // 마지막 블록 offset 4..7
	lay := newLayout(env.cfg)
	segments, err := lay.listSegments()
	if err != nil {
		t.Fatalf("listSegments: %v", err)
	}
	index, err := readIndex(segments[0].indexPath, segments[0].baseOffset)
	if err != nil {
		t.Fatalf("readIndex: %v", err)
	}
	flipByteAt(t, segments[0].path, int64(index.entries[1].FilePos)+12)

	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	readRecords(t, r, 4)
	ctx, cancel := context.WithTimeout(context.Background(), 50*time.Millisecond)
	ok, err := r.Next(ctx)
	cancel()
	if ok || !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("건너뛸 자리가 없는데 Next = (%v, %v)", ok, err)
	}
	if n := env.warns.countContaining("건너뛸 자리"); n != 1 {
		t.Fatalf("기다림 경고 %d건, 기대 1(polling마다 쌓지 않는다)", n)
	}

	writeRecords(t, w, 3) // offset 8..10. .idx에 손상 블록 뒤 항목이 생긴다
	got := readRecords(t, r, 3)
	if got[0] != 8 || got[2] != 10 {
		t.Fatalf("읽은 offset %v, 기대 8..10", got)
	}
	if r.SkippedRecords() != 4 {
		t.Fatalf("건너뛴 레코드 %d, 기대 4", r.SkippedRecords())
	}
}

// TestRecoveryCutBelowHeadStartsNewGeneration은 writer 복구가 손상 지점에서 잘라 head보다 앞으로 돌아가면 새 세대를 여는지 본다
// (segment-format.md §6 9번). reader는 손상 블록만 건너뛰고 그 뒤 블록을 이미 넘겼을 수 있으므로, 같은 세대로 offset을 다시
// 붙이면 저장소가 새 레코드를 이미 저장한 것으로 거른다. 손상이 없으면 세대는 그대로다.
func TestRecoveryCutBelowHeadStartsNewGeneration(t *testing.T) {
	env := newTestEnv(t)
	env.cfg.Mode = ModeDurable
	env.cfg.SpillRoot = ""
	w, err := OpenWriter(env.cfg)
	if err != nil {
		t.Fatalf("OpenWriter: %v", err)
	}
	writeRecords(t, w, 4)
	writeRecords(t, w, 4)
	first := w.Generation()
	if err = w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	// 손상 없이 다시 열면 세대는 그대로다.
	if w, err = OpenWriter(env.cfg); err != nil {
		t.Fatalf("OpenWriter: %v", err)
	}
	if w.Generation() != first {
		t.Fatalf("손상이 없는데 세대가 바뀌었다")
	}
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
	flipByteAt(t, segments[0].path, int64(index.entries[1].FilePos)+format.BlockHeaderLen+3)

	w = env.openWriter(t)
	if w.NextOffset() != 4 {
		t.Fatalf("복구된 next_offset %d, 기대 4", w.NextOffset())
	}
	if w.Generation() == first {
		t.Fatal("복구가 head(8)보다 앞(4)에서 잘랐는데 세대가 그대로다")
	}
	if env.warns.countContaining("새 세대로 연다") == 0 {
		t.Fatalf("새 세대 경고가 없다: %v", env.warns.warnings())
	}
}

// TestReaderSkipsBrokenFramingInLastBlockOfSealedSegment는 닫힌 세그먼트 **마지막** 블록의 프레이밍이 깨졌을 때(payload CRC는
// 맞다) reader가 그 블록의 나머지를 버리고 다음 세그먼트로 넘어가는지 본다. 고치기 전: 버린 레코드만큼 nextReadOffset이
// 꼬리의 next_offset에 못 미쳐 다음 세그먼트로 넘어가지 못했다.
func TestReaderSkipsBrokenFramingInLastBlockOfSealedSegment(t *testing.T) {
	env := newTestEnv(t)
	env.cfg.Compression = format.CompressionNone
	w := env.openWriter(t)
	writeRecords(t, w, 4)
	writeRecords(t, w, 4) // 마지막 블록: offset 4..7
	if err := w.Rotate(); err != nil {
		t.Fatalf("Rotate: %v", err)
	}
	writeRecords(t, w, 3) // offset 8..10

	lay := newLayout(env.cfg)
	segments, err := lay.listSegments()
	if err != nil {
		t.Fatalf("listSegments: %v", err)
	}
	index, err := readIndex(segments[0].indexPath, segments[0].baseOffset)
	if err != nil {
		t.Fatalf("readIndex: %v", err)
	}
	breakSecondFrameLen(t, segments[0].path, index.entries[len(index.entries)-1])

	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	got := readRecords(t, r, 4+1+3)
	want := []uint64{0, 1, 2, 3, 4, 8, 9, 10}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("읽은 offset %v, 기대 %v", got, want)
		}
	}
	if r.SkippedRecords() != 3 {
		t.Fatalf("건너뛴 레코드 %d, 기대 3", r.SkippedRecords())
	}
}

// breakSecondFrameLen은 비압축 블록의 두 번째 프레임 record_len을 0으로 만든다(형식 위반). payload·헤더 CRC는 다시 맞춰
// 블록 검사는 통과하고 프레이밍만 깨진 상태를 만든다.
func breakSecondFrameLen(t *testing.T, path string, entry format.IndexEntry) {
	t.Helper()
	file, err := openFile(path, os.O_RDWR, 0)
	if err != nil {
		t.Fatalf("세그먼트 열기: %v", err)
	}
	defer func() {
		if cerr := file.Close(); cerr != nil {
			t.Errorf("Close: %v", cerr)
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
		t.Fatalf("비압축 블록만 다룬다(지금은 %s)", header.Compression)
	}
	payload := make([]byte, header.CompressedLen)
	payloadPos := int64(entry.FilePos) + format.BlockHeaderLen
	if _, err = readFullAt(file, payload, payloadPos); err != nil {
		t.Fatalf("payload 읽기: %v", err)
	}
	first, err := format.ReadRecordFrame(payload, 0, format.DefaultMaxRecordBytes)
	if err != nil {
		t.Fatalf("첫 프레임 읽기: %v", err)
	}
	binary.LittleEndian.PutUint32(payload[first.Next:], 0)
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
}

// TestCorruptSkipThenWriterRestart는 reader가 쓰는 중인 세그먼트의 손상 블록을 건너뛰어 그 뒤를 읽고 커밋한 다음 writer가 다시
// 열 때(복구가 손상 지점에서 자른다) 어떻게 맞물리는지 본다: 새 세대가 열리고, 소비자 위치는 복구된 next_offset으로 되돌아가며,
// 되돌린 자리부터 새로 쓴 레코드를 빠짐없이 읽는다. 세대가 바뀌므로 저장소는 이 레코드를 이미 저장한 것으로 거르지 않는다.
func TestCorruptSkipThenWriterRestart(t *testing.T) {
	env := newTestEnv(t)
	env.cfg.Mode = ModeDurable
	env.cfg.SpillRoot = ""
	w, err := OpenWriter(env.cfg)
	if err != nil {
		t.Fatalf("OpenWriter: %v", err)
	}
	for b := 0; b < 3; b++ {
		writeRecords(t, w, 4) // offset 0..11
	}
	firstGen := w.Generation()
	lay := newLayout(env.cfg)
	segments, err := lay.listSegments()
	if err != nil {
		t.Fatalf("listSegments: %v", err)
	}
	index, err := readIndex(segments[0].indexPath, segments[0].baseOffset)
	if err != nil {
		t.Fatalf("readIndex: %v", err)
	}
	flipByteAt(t, segments[0].path, int64(index.entries[1].FilePos)+format.BlockHeaderLen+3)

	r, err := OpenReader(env.cfg, ReaderConfig{Consumer: format.ConsumerStore, Start: StartEarliest})
	if err != nil {
		t.Fatalf("OpenReader: %v", err)
	}
	got := readRecords(t, r, 8)
	if got[3] != 3 || got[4] != 8 || got[7] != 11 {
		t.Fatalf("읽은 offset %v, 기대 0..3, 8..11", got)
	}
	if err = r.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	if err = r.Close(); err != nil {
		t.Fatalf("reader Close: %v", err)
	}
	if err = w.Close(); err != nil {
		t.Fatalf("writer Close: %v", err)
	}

	w = env.openWriter(t)
	if w.NextOffset() != 4 {
		t.Fatalf("복구된 next_offset %d, 기대 4", w.NextOffset())
	}
	if w.Generation() == firstGen {
		t.Fatal("복구가 head보다 앞에서 잘랐는데 세대가 그대로다")
	}
	committed, found, err := (offsetStore{lay: lay}).readConsumer(format.ConsumerStore)
	if err != nil || !found || committed.CommittedNextOffset != 4 {
		t.Fatalf("소비자 위치 %+v found=%v err=%v, 기대 4로 되돌림", committed, found, err)
	}
	writeRecords(t, w, 6) // 새 레코드 offset 4..9
	r2 := env.openReader(t, format.ConsumerStore, StartEarliest)
	got = readRecords(t, r2, 6)
	for i, off := range got {
		if off != uint64(4+i) {
			t.Fatalf("다시 연 뒤 읽은 offset %v, 기대 4..9", got)
		}
	}
}
