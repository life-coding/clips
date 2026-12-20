// 세그먼트 파일(.seg)의 세 가지 고정 레이아웃: 헤더(64B), 블록 헤더(56B), 꼬리(56B).
// 기준: spec/journal/segment-format.md §4.
package format

import "fmt"

// SegmentHeader는 .seg 파일 맨 앞 64바이트다 (segment-format.md §4.1).
type SegmentHeader struct {
	BlockBytesTarget   uint32
	BaseOffset         uint64
	CreatedTimeUS      int64
	CompressionDefault Compression
	SegmentFlags       uint8
	WriteAlignBytes    uint32
	FileSizeTarget     uint64
}

// Sealed는 SEALED 비트를 본다.
//
// **세그먼트가 닫혔는지 판단할 때 이 값을 쓰지 마라.** 꼬리를 쓰고 비트를 세우기
// 전에 죽으면 0으로 남는다. 판단 기준은 꼬리 magic이다 (segment-format.md §4.1).
// 이 함수는 writer가 남긴 힌트를 보거나 journal-cli가 상태를 보일 때만 쓴다.
func (h SegmentHeader) Sealed() bool { return h.SegmentFlags&SegmentFlagSealed != 0 }

// Marshal은 h를 dst 앞 SegmentHeaderLen 바이트에 쓴다. 예약 구간을 0으로 채우고
// 마지막에 header_crc32c를 넣는다 (예약 바이트는 0으로 쓴다, §1).
//
// dst가 짧으면 ErrShortBuffer를 돌려주고 dst를 건드리지 않는다.
func (h SegmentHeader) Marshal(dst []byte) error {
	if len(dst) < SegmentHeaderLen {
		return ErrShortBuffer
	}
	b := dst[:SegmentHeaderLen]
	clear(b)
	putMagic8(b, SegmentMagic)
	le.PutUint16(b[8:], FormatVersion)
	le.PutUint16(b[10:], SegmentHeaderLen)
	le.PutUint32(b[12:], h.BlockBytesTarget)
	le.PutUint64(b[16:], h.BaseOffset)
	le.PutUint64(b[24:], uint64(h.CreatedTimeUS))
	b[32] = uint8(h.CompressionDefault)
	b[33] = h.SegmentFlags
	le.PutUint32(b[36:], h.WriteAlignBytes)
	le.PutUint64(b[40:], h.FileSizeTarget)
	le.PutUint32(b[60:], CRC32C(b[0:60]))
	return nil
}

// Unmarshal은 세그먼트 헤더를 읽고 magic·CRC·version·header_len을 검사한다.
//
// 검사 순서가 중요하다: magic → CRC → version. CRC를 먼저 봐야 "손상된 바이트가
// 우연히 모르는 버전으로 보이는" 경우를 버전 오류로 오해하지 않는다.
// header_len이 다르면 이 빌드가 해석할 수 없는 레이아웃이므로 거부한다.
//
// 오류를 돌려줄 때 h는 일부만 채워질 수 있다. 호출자는 오류 시 h를 쓰지 않는다.
func (h *SegmentHeader) Unmarshal(src []byte) error {
	if len(src) < SegmentHeaderLen {
		return ErrShortBuffer
	}
	b := src[:SegmentHeaderLen]
	if !hasMagic8(b, SegmentMagic) {
		return ErrBadMagic
	}
	if got := le.Uint32(b[60:]); got != CRC32C(b[0:60]) {
		return ErrBadCRC
	}
	if v := le.Uint16(b[8:]); v != FormatVersion {
		return fmt.Errorf("%w: 세그먼트 format_version=%d", ErrUnsupportedVersion, v)
	}
	if hl := le.Uint16(b[10:]); hl != SegmentHeaderLen {
		return fmt.Errorf("%w: 세그먼트 header_len=%d", ErrUnsupportedVersion, hl)
	}
	h.BlockBytesTarget = le.Uint32(b[12:])
	h.BaseOffset = le.Uint64(b[16:])
	h.CreatedTimeUS = int64(le.Uint64(b[24:]))
	h.CompressionDefault = Compression(b[32])
	h.SegmentFlags = b[33]
	h.WriteAlignBytes = le.Uint32(b[36:])
	h.FileSizeTarget = le.Uint64(b[40:])
	return nil
}

// SetSealedBit은 이미 인코딩된 헤더 버퍼의 SEALED 비트를 세우고 header_crc32c를
// 다시 계산한다.
//
// seal의 마지막 단계는 헤더 64바이트만 덮어쓰는 것이므로(segment-format.md §4.5)
// 헤더 전체를 다시 만들지 않고 제자리에서 고친다. 그래야 그 사이에 죽어도
// 다른 필드가 바뀌지 않는다.
func SetSealedBit(hdr []byte) error {
	if len(hdr) < SegmentHeaderLen {
		return ErrShortBuffer
	}
	hdr[33] |= SegmentFlagSealed
	le.PutUint32(hdr[60:], CRC32C(hdr[0:60]))
	return nil
}

// BlockHeader는 모든 블록 payload 앞 56바이트다 (segment-format.md §4.2).
//
// MinEventTimeUS·MaxEventTimeUS는 시간 기준 탐색(.idx)에 쓴다. 레코드가 시간순으로
// 정렬되어 있다고 가정하지 않는다 — 장비 시계 오차와 늦게 도착한 로그 때문이다.
type BlockHeader struct {
	Compression     Compression
	BlockFlags      uint8
	CompressedLen   uint32
	UncompressedLen uint32
	RecordCount     uint32
	FirstOffset     uint64
	MinEventTimeUS  int64
	MaxEventTimeUS  int64
	PayloadCRC32C   uint32
}

// Marshal은 h를 dst 앞 BlockHeaderLen 바이트에 쓴다.
func (h BlockHeader) Marshal(dst []byte) error {
	if len(dst) < BlockHeaderLen {
		return ErrShortBuffer
	}
	b := dst[:BlockHeaderLen]
	clear(b)
	putMagic4(b, BlockMagic)
	b[4] = uint8(h.Compression)
	b[5] = h.BlockFlags
	le.PutUint32(b[8:], h.CompressedLen)
	le.PutUint32(b[12:], h.UncompressedLen)
	le.PutUint32(b[16:], h.RecordCount)
	le.PutUint64(b[24:], h.FirstOffset)
	le.PutUint64(b[32:], uint64(h.MinEventTimeUS))
	le.PutUint64(b[40:], uint64(h.MaxEventTimeUS))
	le.PutUint32(b[48:], h.PayloadCRC32C)
	le.PutUint32(b[52:], CRC32C(b[0:52]))
	return nil
}

// Unmarshal은 블록 헤더를 읽고 magic과 header_crc32c를 검사한다.
//
// **길이 필드를 여기서 검사하지 않는다.** CompressedLen·UncompressedLen이 파일
// 범위나 상한을 넘는지는 호출자가 본다. 여기서 막으면 "잘린 꼬리"와 "손상"을
// 구분할 수 없고(segment-format.md §6 3번), 상한은 설정 값이라 이 패키지가 모른다.
// 호출자는 이 값으로 **바로 할당하지 말고** 반드시 상한을 먼저 검사해야 한다.
func (h *BlockHeader) Unmarshal(src []byte) error {
	if len(src) < BlockHeaderLen {
		return ErrShortBuffer
	}
	b := src[:BlockHeaderLen]
	if !hasMagic4(b, BlockMagic) {
		return ErrBadMagic
	}
	if got := le.Uint32(b[52:]); got != CRC32C(b[0:52]) {
		return ErrBadCRC
	}
	h.Compression = Compression(b[4])
	h.BlockFlags = b[5]
	h.CompressedLen = le.Uint32(b[8:])
	h.UncompressedLen = le.Uint32(b[12:])
	h.RecordCount = le.Uint32(b[16:])
	h.FirstOffset = le.Uint64(b[24:])
	h.MinEventTimeUS = int64(le.Uint64(b[32:]))
	h.MaxEventTimeUS = int64(le.Uint64(b[40:]))
	h.PayloadCRC32C = le.Uint32(b[48:])
	return nil
}

// NextOffset은 블록의 마지막 레코드 다음 offset이다(배타적 경계).
func (h BlockHeader) NextOffset() uint64 { return h.FirstOffset + uint64(h.RecordCount) }

// SegmentFooter는 seal 할 때 마지막 블록 뒤에 쓰는 56바이트다
// (segment-format.md §4.5).
type SegmentFooter struct {
	BlockCount     uint32
	NextOffset     uint64
	MinEventTimeUS int64
	MaxEventTimeUS int64
	DataEnd        uint64
	SealedTimeUS   int64
}

// Marshal은 f를 dst 앞 SegmentFooterLen 바이트에 쓴다.
func (f SegmentFooter) Marshal(dst []byte) error {
	if len(dst) < SegmentFooterLen {
		return ErrShortBuffer
	}
	b := dst[:SegmentFooterLen]
	clear(b)
	putMagic4(b, FooterMagic)
	le.PutUint32(b[4:], f.BlockCount)
	le.PutUint64(b[8:], f.NextOffset)
	le.PutUint64(b[16:], uint64(f.MinEventTimeUS))
	le.PutUint64(b[24:], uint64(f.MaxEventTimeUS))
	le.PutUint64(b[32:], f.DataEnd)
	le.PutUint64(b[40:], uint64(f.SealedTimeUS))
	le.PutUint32(b[52:], CRC32C(b[0:52]))
	return nil
}

// Unmarshal은 꼬리를 읽고 magic과 footer_crc32c를 검사한다.
// 꼬리가 온전하면 세그먼트 전체 요약(next_offset, 시간 범위, data_end)을 스캔 없이
// 얻을 수 있다. 마지막이 아닌 세그먼트는 이것만 확인한다 (segment-format.md §6 2번).
func (f *SegmentFooter) Unmarshal(src []byte) error {
	if len(src) < SegmentFooterLen {
		return ErrShortBuffer
	}
	b := src[:SegmentFooterLen]
	if !hasMagic4(b, FooterMagic) {
		return ErrBadMagic
	}
	if got := le.Uint32(b[52:]); got != CRC32C(b[0:52]) {
		return ErrBadCRC
	}
	f.BlockCount = le.Uint32(b[4:])
	f.NextOffset = le.Uint64(b[8:])
	f.MinEventTimeUS = int64(le.Uint64(b[16:]))
	f.MaxEventTimeUS = int64(le.Uint64(b[24:]))
	f.DataEnd = le.Uint64(b[32:])
	f.SealedTimeUS = int64(le.Uint64(b[40:]))
	return nil
}

// Marker는 블록 헤더가 있어야 할 자리의 4바이트를 분류한 결과다
// (segment-format.md §4.5 "다음 4바이트로 상태를 판단한다").
type Marker int

const (
	// MarkerBlock: 블록이 더 있다.
	MarkerBlock Marker = iota
	// MarkerSealed: 여기서 꼬리가 시작한다. 세그먼트의 끝이다.
	MarkerSealed
	// MarkerZero: 사전 할당된 0 영역. 쓰는 중인 세그먼트의 끝이다.
	MarkerZero
	// MarkerCorrupt: 그 밖. 복구 절차가 여기서 끊는다.
	MarkerCorrupt
)

func (m Marker) String() string {
	switch m {
	case MarkerBlock:
		return "block"
	case MarkerSealed:
		return "sealed"
	case MarkerZero:
		return "zero"
	default:
		return "corrupt"
	}
}

// ClassifyMarker는 블록 영역의 다음 4바이트를 분류한다.
//
// 4바이트가 안 되게 남았으면 파일의 끝이고, 그것은 0 영역과 같게 다룬다
// (사전 할당 크기에 딱 맞게 쓴 경우).
func ClassifyMarker(b []byte) Marker {
	if len(b) < 4 {
		return MarkerZero
	}
	switch {
	case hasMagic4(b, BlockMagic):
		return MarkerBlock
	case hasMagic4(b, FooterMagic):
		return MarkerSealed
	case b[0] == 0 && b[1] == 0 && b[2] == 0 && b[3] == 0:
		return MarkerZero
	default:
		return MarkerCorrupt
	}
}
