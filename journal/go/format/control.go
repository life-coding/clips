// head 파일과 소비자 offset 파일의 레이아웃.
// 기준: spec/journal/segment-format.md §8, §9.
//
// 둘 다 56바이트 고정이고 임시 파일 + rename으로 교체한다. 그래서 부분 갱신이
// 보이지 않고, 둘 다 CRC로 자기 검증한다.
package format

import "fmt"

// Head는 writer가 "여기까지 지속되었다"고 공개하는 위치다.
// reader는 **head까지만** 읽는다 (segment-format.md §8).
type Head struct {
	NextOffset        uint64
	SegmentBaseOffset uint64
	DataEnd           uint64
	UpdatedTimeUS     int64
}

// Marshal은 h를 dst 앞 HeadLen 바이트에 쓴다.
func (h Head) Marshal(dst []byte) error {
	if len(dst) < HeadLen {
		return ErrShortBuffer
	}
	b := dst[:HeadLen]
	clear(b)
	putMagic8(b, HeadMagic)
	le.PutUint16(b[8:], FormatVersion)
	le.PutUint64(b[16:], h.NextOffset)
	le.PutUint64(b[24:], h.SegmentBaseOffset)
	le.PutUint64(b[32:], h.DataEnd)
	le.PutUint64(b[40:], uint64(h.UpdatedTimeUS))
	le.PutUint32(b[52:], CRC32C(b[0:52]))
	return nil
}

// Unmarshal은 head 파일을 읽고 magic·CRC·version을 검사한다.
//
// head는 rename으로 교체하므로 부분 파일은 원칙적으로 생기지 않는다. 그래도
// ErrBadCRC를 만나면 reader는 **직전에 읽은 값을 유지하고 다음 polling에서
// 다시 읽는다**(방어적 처리, segment-format.md §8). head 하나 때문에 소비를
// 멈추면 안 된다.
func (h *Head) Unmarshal(src []byte) error {
	if len(src) < HeadLen {
		return ErrShortBuffer
	}
	b := src[:HeadLen]
	if !hasMagic8(b, HeadMagic) {
		return ErrBadMagic
	}
	if got := le.Uint32(b[52:]); got != CRC32C(b[0:52]) {
		return ErrBadCRC
	}
	if v := le.Uint16(b[8:]); v != FormatVersion {
		return fmt.Errorf("%w: head format_version=%d", ErrUnsupportedVersion, v)
	}
	h.NextOffset = le.Uint64(b[16:])
	h.SegmentBaseOffset = le.Uint64(b[24:])
	h.DataEnd = le.Uint64(b[32:])
	h.UpdatedTimeUS = int64(le.Uint64(b[40:]))
	return nil
}

// ConsumerOffset은 consumers/<name>.offset 파일이다 (segment-format.md §9).
//
// CommittedNextOffset은 **다음에 읽을** offset(배타적)이다. 소비자는 처리한 뒤
// 커밋하므로 커밋 전에 죽으면 같은 레코드를 다시 받는다 — 최소 1회 전달이다.
// 중복을 거를 책임은 소비자에게 있고 멱등 키는 (stream, offset)이다.
type ConsumerOffset struct {
	CommittedNextOffset uint64
	CommitTimeUS        int64

	// LastEventTimeUS는 lag을 시간으로 보여주기 위한 **정보값**이다.
	// 판단 기준은 언제나 offset이다. 모르면 0이다.
	LastEventTimeUS int64
}

// Marshal은 o를 dst 앞 ConsumerOffsetLen 바이트에 쓴다.
func (o ConsumerOffset) Marshal(dst []byte) error {
	if len(dst) < ConsumerOffsetLen {
		return ErrShortBuffer
	}
	b := dst[:ConsumerOffsetLen]
	clear(b)
	putMagic8(b, OffsetMagic)
	le.PutUint16(b[8:], FormatVersion)
	le.PutUint64(b[16:], o.CommittedNextOffset)
	le.PutUint64(b[24:], uint64(o.CommitTimeUS))
	le.PutUint64(b[32:], uint64(o.LastEventTimeUS))
	le.PutUint32(b[52:], CRC32C(b[0:52]))
	return nil
}

// Unmarshal은 소비자 offset 파일을 읽고 magic·CRC·version을 검사한다.
func (o *ConsumerOffset) Unmarshal(src []byte) error {
	if len(src) < ConsumerOffsetLen {
		return ErrShortBuffer
	}
	b := src[:ConsumerOffsetLen]
	if !hasMagic8(b, OffsetMagic) {
		return ErrBadMagic
	}
	if got := le.Uint32(b[52:]); got != CRC32C(b[0:52]) {
		return ErrBadCRC
	}
	if v := le.Uint16(b[8:]); v != FormatVersion {
		return fmt.Errorf("%w: offset format_version=%d", ErrUnsupportedVersion, v)
	}
	o.CommittedNextOffset = le.Uint64(b[16:])
	o.CommitTimeUS = int64(le.Uint64(b[24:]))
	o.LastEventTimeUS = int64(le.Uint64(b[32:]))
	return nil
}
