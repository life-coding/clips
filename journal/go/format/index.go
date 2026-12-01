// 색인 파일(.idx)의 레이아웃. 기준: spec/journal/segment-format.md §5.
//
// .idx는 **파생 파일**이다. .seg를 스캔하면 언제든 다시 만들 수 있으므로 손상이나
// 부재는 오류가 아니라 재생성 신호다.
package format

import "fmt"

// IndexHeader는 .idx 파일 앞 32바이트다 (segment-format.md §5).
type IndexHeader struct {
	BaseOffset uint64
}

// Marshal은 h를 dst 앞 IndexHeaderLen 바이트에 쓴다.
func (h IndexHeader) Marshal(dst []byte) error {
	if len(dst) < IndexHeaderLen {
		return ErrShortBuffer
	}
	b := dst[:IndexHeaderLen]
	clear(b)
	putMagic8(b, IndexMagic)
	le.PutUint16(b[8:], FormatVersion)
	le.PutUint16(b[10:], IndexEntryLen)
	le.PutUint64(b[16:], h.BaseOffset)
	le.PutUint32(b[28:], CRC32C(b[0:28]))
	return nil
}

// Unmarshal은 색인 헤더를 읽고 magic·CRC·version·entry_len을 검사한다.
//
// 호출자는 여기서 나온 오류에 **열기를 실패시키지 않고 .seg로 .idx를 재생성**한다
// (segment-format.md §5). 색인은 파생 파일이고, 색인 하나 때문에 스트림을
// 못 열면 복구할 방법이 없어진다.
func (h *IndexHeader) Unmarshal(src []byte) error {
	if len(src) < IndexHeaderLen {
		return ErrShortBuffer
	}
	b := src[:IndexHeaderLen]
	if !hasMagic8(b, IndexMagic) {
		return ErrBadMagic
	}
	if got := le.Uint32(b[28:]); got != CRC32C(b[0:28]) {
		return ErrBadCRC
	}
	if v := le.Uint16(b[8:]); v != FormatVersion {
		return fmt.Errorf("%w: 색인 format_version=%d", ErrUnsupportedVersion, v)
	}
	if el := le.Uint16(b[10:]); el != IndexEntryLen {
		return fmt.Errorf("%w: 색인 entry_len=%d", ErrUnsupportedVersion, el)
	}
	h.BaseOffset = le.Uint64(b[16:])
	return nil
}

// IndexEntry는 블록 하나에 대응하는 40바이트 항목이다. 블록 순서대로 들어간다.
//
// 항목에는 체크섬이 없다. append-only이고 모든 값이 가리키는 블록 헤더에서 다시
// 뽑을 수 있으므로, 찢어진 항목은 색인을 재생성해서 처리한다. 항목마다 CRC를 두면
// 쓰기 비용만 늘고 복구 능력은 그대로다.
type IndexEntry struct {
	FirstOffset    uint64
	FilePos        uint64
	MinEventTimeUS int64
	MaxEventTimeUS int64
	RecordCount    uint32
	CompressedLen  uint32
}

// Marshal은 e를 dst 앞 IndexEntryLen 바이트에 쓴다.
func (e IndexEntry) Marshal(dst []byte) error {
	if len(dst) < IndexEntryLen {
		return ErrShortBuffer
	}
	b := dst[:IndexEntryLen]
	le.PutUint64(b[0:], e.FirstOffset)
	le.PutUint64(b[8:], e.FilePos)
	le.PutUint64(b[16:], uint64(e.MinEventTimeUS))
	le.PutUint64(b[24:], uint64(e.MaxEventTimeUS))
	le.PutUint32(b[32:], e.RecordCount)
	le.PutUint32(b[36:], e.CompressedLen)
	return nil
}

// Unmarshal은 항목 하나를 읽는다.
//
// 항목에는 magic도 CRC도 없으므로 **값을 검증할 방법이 없다.** FilePos를 믿고
// 읽기 위치로 쓰기 전에 호출자가 파일 범위 안인지 확인해야 한다.
func (e *IndexEntry) Unmarshal(src []byte) error {
	if len(src) < IndexEntryLen {
		return ErrShortBuffer
	}
	b := src[:IndexEntryLen]
	e.FirstOffset = le.Uint64(b[0:])
	e.FilePos = le.Uint64(b[8:])
	e.MinEventTimeUS = int64(le.Uint64(b[16:]))
	e.MaxEventTimeUS = int64(le.Uint64(b[24:]))
	e.RecordCount = le.Uint32(b[32:])
	e.CompressedLen = le.Uint32(b[36:])
	return nil
}

// NextOffset은 색인된 블록의 마지막 레코드 다음 offset이다.
func (e IndexEntry) NextOffset() uint64 { return e.FirstOffset + uint64(e.RecordCount) }
