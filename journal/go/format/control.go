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
func (h Head) Marshal(dst []byte) error { return h.marshalAs(dst, HeadMagic) }

// MarshalWritten은 h를 written 파일(segment-format.md §8.2)로 쓴다. 레이아웃은 head와 같고 magic만 `JRNLWRTN`이다.
// written은 "쓰였다(아직 지속되었다고 보장하지 않는다)"이고 head는 "지속되었다"라서, 같은 값 타입을 쓰되 magic으로
// 섞이지 않게 한다 — head 자리에 written 바이트가 들어가면 Unmarshal이 거절한다.
func (h Head) MarshalWritten(dst []byte) error { return h.marshalAs(dst, WrittenMagic) }

func (h Head) marshalAs(dst []byte, magic [8]byte) error {
	if len(dst) < HeadLen {
		return ErrShortBuffer
	}
	b := dst[:HeadLen]
	clear(b)
	putMagic8(b, magic)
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
func (h *Head) Unmarshal(src []byte) error { return h.unmarshalAs(src, HeadMagic) }

// UnmarshalWritten은 written 파일을 읽는다. writer가 fsync·rename 없이 제자리에 덮어쓰므로 reader는 반쯤 바뀐 56B를
// 볼 수 있다 — magic·CRC·version 중 하나라도 틀리면 오류이고, reader는 직전 값을 유지한다(segment-format.md §8.2 찢어진 읽기).
func (h *Head) UnmarshalWritten(src []byte) error { return h.unmarshalAs(src, WrittenMagic) }

func (h *Head) unmarshalAs(src []byte, magic [8]byte) error {
	if len(src) < HeadLen {
		return ErrShortBuffer
	}
	b := src[:HeadLen]
	if !hasMagic8(b, magic) {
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
