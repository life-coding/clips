package format

import (
	"bytes"
	"encoding/hex"
	"errors"
	"testing"
)

// TestCRC32CVectors는 segment-format.md §1의 검증 벡터 세 개를 확인한다.
// Go와 Java의 체크섬이 같은지 증명하는 가장 싼 방법이고, 세그먼트를 주고받기 전에
// 가장 먼저 맞춰야 하는 값이다. Java 쪽에 같은 테스트가 있다 (Crc32cVectorTest).
func TestCRC32CVectors(t *testing.T) {
	cases := []struct {
		in   string
		want uint32
	}{
		{"", 0x00000000},
		{"123456789", 0xE3069283},
		{"a", 0xC1D04330},
	}
	for _, c := range cases {
		if got := CRC32C([]byte(c.in)); got != c.want {
			t.Errorf("CRC32C(%q) = %#08x, want %#08x", c.in, got, c.want)
		}
	}
}

func TestSegmentHeaderRoundTrip(t *testing.T) {
	in := SegmentHeader{
		BlockBytesTarget:   256 << 10,
		BaseOffset:         131072,
		CreatedTimeUS:      1764547200000000,
		CompressionDefault: CompressionLZ4,
		SegmentFlags:       0,
		WriteAlignBytes:    4096,
		FileSizeTarget:     256 << 20,
	}
	buf := make([]byte, SegmentHeaderLen)
	if err := in.Marshal(buf); err != nil {
		t.Fatal(err)
	}
	var out SegmentHeader
	if err := out.Unmarshal(buf); err != nil {
		t.Fatal(err)
	}
	if in != out {
		t.Fatalf("round trip mismatch:\n got %+v\nwant %+v", out, in)
	}

	// 예약 구간은 쓸 때 0으로 채운다 (segment-format.md §1).
	// 뒤 버전이 이 자리에 값을 넣을 수 있으므로 쓰레기를 남기면 안 된다.
	for _, r := range [][2]int{{34, 36}, {48, 60}} {
		if !bytes.Equal(buf[r[0]:r[1]], make([]byte, r[1]-r[0])) {
			t.Errorf("reserved bytes [%d:%d] not zero: %x", r[0], r[1], buf[r[0]:r[1]])
		}
	}
}

// TestSegmentHeaderGoldenBytes는 바이트 레이아웃을 그대로 고정한다.
// 필드 위치가 움직이면 언어 호환 테스트까지 가기 전에 여기서 먼저 깨진다.
// 기대값은 segment-format.md §4.1 표의 각 칸에 주석으로 대응시켜 두었다.
func TestSegmentHeaderGoldenBytes(t *testing.T) {
	h := SegmentHeader{
		BlockBytesTarget:   0x00040000, // 256 KiB
		BaseOffset:         0x0000000000000100,
		CreatedTimeUS:      0x0000000000989680, // 10_000_000
		CompressionDefault: CompressionLZ4,
		SegmentFlags:       SegmentFlagSealed,
		WriteAlignBytes:    8,
		FileSizeTarget:     0x0000000010000000, // 256 MiB
	}
	buf := make([]byte, SegmentHeaderLen)
	if err := h.Marshal(buf); err != nil {
		t.Fatal(err)
	}
	const want = "4a524e4c53454731" + // magic JRNLSEG1
		"0100" + // format_version = 1
		"4000" + // header_len = 64
		"00000400" + // block_bytes_target
		"0001000000000000" + // base_offset
		"8096980000000000" + // created_time_us
		"01" + // compression_default = lz4
		"01" + // segment_flags = SEALED
		"0000" + // reserved
		"08000000" + // write_align_bytes
		"0000001000000000" + // file_size_target
		"000000000000000000000000" + // reserved[12]
		"7c35d7db" // header_crc32c (위 0~59 바이트에 대한 CRC32C)
	if got := hex.EncodeToString(buf); got != want {
		t.Fatalf("segment header bytes:\n got %s\nwant %s", got, want)
	}
}

func TestSegmentHeaderRejectsCorruption(t *testing.T) {
	buf := make([]byte, SegmentHeaderLen)
	if err := (SegmentHeader{WriteAlignBytes: 8}).Marshal(buf); err != nil {
		t.Fatal(err)
	}
	var h SegmentHeader

	bad := bytes.Clone(buf)
	bad[0] = 'X'
	if err := h.Unmarshal(bad); !errors.Is(err, ErrBadMagic) {
		t.Errorf("bad magic: got %v, want ErrBadMagic", err)
	}

	bad = bytes.Clone(buf)
	bad[20] ^= 0xFF
	if err := h.Unmarshal(bad); !errors.Is(err, ErrBadCRC) {
		t.Errorf("flipped byte: got %v, want ErrBadCRC", err)
	}

	// 모르는 format_version은 하위 호환을 추측하지 않고 거부해야 한다
	// (segment-format.md §10).
	bad = bytes.Clone(buf)
	le.PutUint16(bad[8:], 99)
	le.PutUint32(bad[60:], CRC32C(bad[0:60]))
	if err := h.Unmarshal(bad); !errors.Is(err, ErrUnsupportedVersion) {
		t.Errorf("unknown version: got %v, want ErrUnsupportedVersion", err)
	}

	if err := h.Unmarshal(buf[:10]); !errors.Is(err, ErrShortBuffer) {
		t.Errorf("short buffer: got %v, want ErrShortBuffer", err)
	}
}

func TestSetSealedBit(t *testing.T) {
	buf := make([]byte, SegmentHeaderLen)
	if err := (SegmentHeader{WriteAlignBytes: 8}).Marshal(buf); err != nil {
		t.Fatal(err)
	}
	if err := SetSealedBit(buf); err != nil {
		t.Fatal(err)
	}
	var h SegmentHeader
	if err := h.Unmarshal(buf); err != nil {
		t.Fatalf("header must stay valid after sealing: %v", err)
	}
	if !h.Sealed() {
		t.Error("SEALED bit not set")
	}
}

func TestBlockHeaderRoundTrip(t *testing.T) {
	in := BlockHeader{
		Compression:     CompressionLZ4,
		CompressedLen:   1234,
		UncompressedLen: 5678,
		RecordCount:     42,
		FirstOffset:     999,
		MinEventTimeUS:  -1, // 장비 시계 오차로 epoch 이전 시각이 올 수 있다
		MaxEventTimeUS:  1764547200000000,
		PayloadCRC32C:   0xDEADBEEF,
	}
	buf := make([]byte, BlockHeaderLen)
	if err := in.Marshal(buf); err != nil {
		t.Fatal(err)
	}
	var out BlockHeader
	if err := out.Unmarshal(buf); err != nil {
		t.Fatal(err)
	}
	if in != out {
		t.Fatalf("round trip mismatch:\n got %+v\nwant %+v", out, in)
	}
	if got := in.NextOffset(); got != 1041 {
		t.Errorf("NextOffset = %d, want 1041", got)
	}
}

func TestSegmentFooterRoundTrip(t *testing.T) {
	in := SegmentFooter{
		BlockCount:     7,
		NextOffset:     131072,
		MinEventTimeUS: 100,
		MaxEventTimeUS: 200,
		DataEnd:        4096,
		SealedTimeUS:   300,
	}
	buf := make([]byte, SegmentFooterLen)
	if err := in.Marshal(buf); err != nil {
		t.Fatal(err)
	}
	var out SegmentFooter
	if err := out.Unmarshal(buf); err != nil {
		t.Fatal(err)
	}
	if in != out {
		t.Fatalf("round trip mismatch:\n got %+v\nwant %+v", out, in)
	}
}

func TestHeadAndConsumerOffsetRoundTrip(t *testing.T) {
	head := Head{NextOffset: 10, SegmentBaseOffset: 0, DataEnd: 4096, UpdatedTimeUS: 5}
	hb := make([]byte, HeadLen)
	if err := head.Marshal(hb); err != nil {
		t.Fatal(err)
	}
	var gotHead Head
	if err := gotHead.Unmarshal(hb); err != nil {
		t.Fatal(err)
	}
	if head != gotHead {
		t.Fatalf("head round trip: got %+v, want %+v", gotHead, head)
	}

	off := ConsumerOffset{CommittedNextOffset: 7, CommitTimeUS: 11, LastEventTimeUS: 13}
	ob := make([]byte, ConsumerOffsetLen)
	if err := off.Marshal(ob); err != nil {
		t.Fatal(err)
	}
	var gotOff ConsumerOffset
	if err := gotOff.Unmarshal(ob); err != nil {
		t.Fatal(err)
	}
	if off != gotOff {
		t.Fatalf("offset round trip: got %+v, want %+v", gotOff, off)
	}

	// 두 파일은 크기가 같다(56B). magic으로 구분되지 않으면 서로를 잘못 읽는다.
	if err := gotHead.Unmarshal(ob); !errors.Is(err, ErrBadMagic) {
		t.Errorf("head decode of offset file: got %v, want ErrBadMagic", err)
	}
}

func TestIndexRoundTrip(t *testing.T) {
	hb := make([]byte, IndexHeaderLen)
	if err := (IndexHeader{BaseOffset: 131072}).Marshal(hb); err != nil {
		t.Fatal(err)
	}
	var ih IndexHeader
	if err := ih.Unmarshal(hb); err != nil {
		t.Fatal(err)
	}
	if ih.BaseOffset != 131072 {
		t.Errorf("BaseOffset = %d, want 131072", ih.BaseOffset)
	}

	in := IndexEntry{FirstOffset: 1, FilePos: 64, MinEventTimeUS: 2, MaxEventTimeUS: 3, RecordCount: 4, CompressedLen: 5}
	eb := make([]byte, IndexEntryLen)
	if err := in.Marshal(eb); err != nil {
		t.Fatal(err)
	}
	var out IndexEntry
	if err := out.Unmarshal(eb); err != nil {
		t.Fatal(err)
	}
	if in != out {
		t.Fatalf("entry round trip: got %+v, want %+v", out, in)
	}
	if got := in.NextOffset(); got != 5 {
		t.Errorf("NextOffset = %d, want 5", got)
	}
}

func TestClassifyMarker(t *testing.T) {
	cases := []struct {
		name string
		in   []byte
		want Marker
	}{
		{"block", []byte("BLK1"), MarkerBlock},
		{"sealed", []byte("SGE1"), MarkerSealed},
		{"zero", []byte{0, 0, 0, 0}, MarkerZero},
		{"eof", []byte{0, 0}, MarkerZero},
		{"garbage", []byte{1, 2, 3, 4}, MarkerCorrupt},
		// magic의 한 비트가 틀린 것은 "데이터 끝"이 아니라 손상이다.
		{"near miss", []byte("BLK2"), MarkerCorrupt},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			if got := ClassifyMarker(c.in); got != c.want {
				t.Errorf("ClassifyMarker(%x) = %v, want %v", c.in, got, c.want)
			}
		})
	}
}

func TestAlign(t *testing.T) {
	cases := []struct {
		n     int64
		align uint32
		want  int64
	}{
		{64, 8, 64}, {65, 8, 72}, {71, 8, 72}, {72, 8, 72},
		{64, 4096, 4096}, {4097, 4096, 8192}, {100, 1, 100},
	}
	for _, c := range cases {
		if got := Align(c.n, c.align); got != c.want {
			t.Errorf("Align(%d, %d) = %d, want %d", c.n, c.align, got, c.want)
		}
	}
	for _, v := range []uint32{8, 16, 4096, 65536} {
		if !ValidWriteAlign(v) {
			t.Errorf("ValidWriteAlign(%d) = false, want true", v)
		}
	}
	for _, v := range []uint32{0, 1, 4, 12, 24, 4095} {
		if ValidWriteAlign(v) {
			t.Errorf("ValidWriteAlign(%d) = true, want false", v)
		}
	}
}

func TestSegmentNames(t *testing.T) {
	if got := SegmentFileName(0); got != "00000000000000000000.seg" {
		t.Errorf("SegmentFileName(0) = %s", got)
	}
	if got := IndexFileName(131072); got != "00000000000000131072.idx" {
		t.Errorf("IndexFileName(131072) = %s", got)
	}
	for _, off := range []uint64{0, 1, 131072, 1 << 62} {
		name := SegmentFileName(off)
		got, err := ParseSegmentName(name)
		if err != nil {
			t.Fatalf("ParseSegmentName(%s): %v", name, err)
		}
		if got != off {
			t.Errorf("ParseSegmentName(%s) = %d, want %d", name, got, off)
		}
	}
	for _, bad := range []string{
		"", "x.seg", "0.seg", "00000000000000131072.idx",
		"0000000000000013107a.seg", "000000000000001310720.seg", "head",
	} {
		if _, err := ParseSegmentName(bad); !errors.Is(err, ErrNotSegmentName) {
			t.Errorf("ParseSegmentName(%q) = %v, want ErrNotSegmentName", bad, err)
		}
	}
}

func TestValidateNames(t *testing.T) {
	for _, ok := range []string{"store", "archive", "realtime", "forward-syslog-a", "a", "0", "a_b-c"} {
		if err := ValidateConsumerName(ok); err != nil {
			t.Errorf("ValidateConsumerName(%q) = %v, want nil", ok, err)
		}
	}
	// 이 이름이 그대로 파일 이름이 되므로 경로 탈출이 불가능해야 한다.
	for _, bad := range []string{"", "_store", "-store", "Store", "a/b", "..", "a.b", "a b"} {
		if err := ValidateConsumerName(bad); !errors.Is(err, ErrInvalidName) {
			t.Errorf("ValidateConsumerName(%q) = %v, want ErrInvalidName", bad, err)
		}
	}
	if err := ValidateConsumerName(string(bytes.Repeat([]byte("a"), 65))); !errors.Is(err, ErrInvalidName) {
		t.Error("65-byte consumer name must be rejected")
	}

	for _, ok := range []string{"received", "event", "a", "a_1"} {
		if err := ValidateStreamName(ok); err != nil {
			t.Errorf("ValidateStreamName(%q) = %v, want nil", ok, err)
		}
	}
	for _, bad := range []string{"", "1stream", "Received", "a-b", "a/b", ".."} {
		if err := ValidateStreamName(bad); !errors.Is(err, ErrInvalidName) {
			t.Errorf("ValidateStreamName(%q) = %v, want ErrInvalidName", bad, err)
		}
	}
}

func TestRecordFraming(t *testing.T) {
	recs := [][]byte{[]byte("one"), []byte("second record"), {0x00, 0xFF}}
	var payload []byte
	for _, r := range recs {
		payload = AppendRecordFrame(payload, r)
	}

	pos := 0
	for i, want := range recs {
		f, err := ReadRecordFrame(payload, pos, DefaultMaxRecordBytes)
		if err != nil {
			t.Fatalf("record %d: %v", i, err)
		}
		if !f.CRCOK {
			t.Errorf("record %d: CRC not OK", i)
		}
		if !bytes.Equal(f.Bytes, want) {
			t.Errorf("record %d: got %q, want %q", i, f.Bytes, want)
		}
		pos = f.Next
	}
	if pos != len(payload) {
		t.Errorf("payload not fully consumed: pos=%d len=%d", pos, len(payload))
	}

	// 레코드 본문 손상은 오류가 아니라 CRCOK로 알린다. reader는 그 레코드만
	// 건너뛰고 블록의 나머지를 계속 읽는다 (segment-format.md §6).
	damaged := bytes.Clone(payload)
	damaged[RecordFrameLen] ^= 0xFF
	f, err := ReadRecordFrame(damaged, 0, DefaultMaxRecordBytes)
	if err != nil {
		t.Fatalf("damaged body must not be a framing error: %v", err)
	}
	if f.CRCOK {
		t.Error("damaged record reported CRCOK")
	}
}

func TestRecordFramingRejectsBadLengths(t *testing.T) {
	payload := AppendRecordFrame(nil, []byte("hello"))

	// payload를 넘는 record_len은 잘림이다.
	trunc := bytes.Clone(payload)
	le.PutUint32(trunc[0:], 1000)
	if _, err := ReadRecordFrame(trunc, 0, DefaultMaxRecordBytes); !errors.Is(err, ErrBadFraming) {
		t.Errorf("overlong record_len: got %v, want ErrBadFraming", err)
	}

	// record_len == 0은 형식 위반이다(최소 1바이트).
	zero := bytes.Clone(payload)
	le.PutUint32(zero[0:], 0)
	if _, err := ReadRecordFrame(zero, 0, DefaultMaxRecordBytes); !errors.Is(err, ErrBadFraming) {
		t.Errorf("zero record_len: got %v, want ErrBadFraming", err)
	}

	// max_record_bytes를 넘으면 **할당하기 전에** 거절해야 한다(역직렬화 폭탄).
	if _, err := ReadRecordFrame(payload, 0, 4); !errors.Is(err, ErrRecordTooLarge) {
		t.Errorf("record over limit: got %v, want ErrRecordTooLarge", err)
	}

	// 프레임 머리 8바이트가 안 들어오는 것도 잘림이다.
	if _, err := ReadRecordFrame(payload[:4], 0, DefaultMaxRecordBytes); !errors.Is(err, ErrBadFraming) {
		t.Errorf("short frame header: got %v, want ErrBadFraming", err)
	}
}
