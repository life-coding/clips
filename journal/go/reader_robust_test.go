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

// TestReaderSkipsCorruptBlockInSealedSegment는 닫힌 세그먼트의 중간 블록 payload가 깨졌을 때 reader가 멈추지 않고 그
// 세그먼트의 나머지를 버린 뒤 다음 세그먼트로 넘어가는지, 버린 레코드 수를 SkippedRecords로 세는지 본다(segment-format.md
// §6 5번 "손상 지점에서 끊는다").
//
// 고치기 전: 꼬리 자리로 뛰었지만 nextReadOffset < footer.next_offset이라 오류 없이 영원히 기다렸다.
func TestReaderSkipsCorruptBlockInSealedSegment(t *testing.T) {
	env := newTestEnv(t)
	w := env.openWriter(t)
	const perBlock = 4
	for b := 0; b < 3; b++ { // 세그먼트 0에 블록 3개(offset 0..11)
		writeRecords(t, w, perBlock)
	}
	if err := w.Rotate(); err != nil {
		t.Fatalf("Rotate: %v", err)
	}
	writeRecords(t, w, 5) // 세그먼트 1: offset 12..16

	lay := newLayout(env.cfg)
	segments, err := lay.listSegments()
	if err != nil {
		t.Fatalf("listSegments: %v", err)
	}
	index, err := readIndex(segments[0].indexPath, segments[0].baseOffset)
	if err != nil {
		t.Fatalf("readIndex: %v", err)
	}
	if len(index.entries) != 3 {
		t.Fatalf("세그먼트 0 블록 %d개, 기대 3", len(index.entries))
	}
	// 가운데 블록의 payload 한 바이트를 뒤집는다(payload CRC 불일치).
	flipByteAt(t, segments[0].path, int64(index.entries[1].FilePos)+format.BlockHeaderLen+3)

	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	got := readRecords(t, r, perBlock+5)
	want := []uint64{0, 1, 2, 3, 12, 13, 14, 15, 16}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("읽은 offset %v, 기대 %v", got, want)
		}
	}
	if r.SkippedRecords() != 2*perBlock {
		t.Fatalf("건너뛴 레코드 %d, 기대 %d", r.SkippedRecords(), 2*perBlock)
	}
	if env.warns.countContaining("payload CRC 불일치") == 0 {
		t.Fatalf("손상 경고가 없다: %v", env.warns.warnings())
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
