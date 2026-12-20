// generation 파일의 레이아웃. 기준: spec/journal/segment-format.md §8.1.
//
// 스트림을 만들 때 한 번 쓰는 32바이트 파일이다. 멱등 키 (stream, generation, offset)의 가운데 부분이다 —
// Journal을 다시 만들면 offset이 0부터 다시 시작하므로 offset만으로는 "어느 Journal의 레코드인가"를 가를 수 없다(C7).

package format

import (
	"encoding/hex"
	"fmt"
)

// GenerationMagic은 generation 파일의 magic이다(§8.1).
var GenerationMagic = [8]byte{'J', 'R', 'N', 'L', 'G', 'E', 'N', '1'}

// GenerationLen은 generation 파일 크기다(§8.1).
const GenerationLen = 32

// Generation은 스트림의 세대 ID다. 무작위 128비트.
type Generation [16]byte

// String은 텍스트 표기(소문자 16진수 32자, 바이트 순서 그대로)다.
func (g Generation) String() string { return hex.EncodeToString(g[:]) }

// IsZero는 값이 비었는가다(정상 세대는 무작위라 0이 아니다).
func (g Generation) IsZero() bool { return g == Generation{} }

// Marshal은 g를 dst 앞 GenerationLen 바이트에 쓴다.
func (g Generation) Marshal(dst []byte) error {
	if len(dst) < GenerationLen {
		return ErrShortBuffer
	}
	b := dst[:GenerationLen]
	clear(b)
	putMagic8(b, GenerationMagic)
	le.PutUint16(b[8:], FormatVersion)
	copy(b[12:28], g[:])
	le.PutUint32(b[28:], CRC32C(b[0:28]))
	return nil
}

// Unmarshal은 generation 파일을 읽고 magic·CRC·version을 검사한다. 하나라도 틀리면 오류다 —
// writer는 새 세대를 만들고(빠짐보다 중복), reader는 소비를 시작하지 않는다(§8.1).
func (g *Generation) Unmarshal(src []byte) error {
	if len(src) < GenerationLen {
		return ErrShortBuffer
	}
	b := src[:GenerationLen]
	if !hasMagic8(b, GenerationMagic) {
		return ErrBadMagic
	}
	if got := le.Uint32(b[28:]); got != CRC32C(b[0:28]) {
		return ErrBadCRC
	}
	if v := le.Uint16(b[8:]); v != FormatVersion {
		return fmt.Errorf("%w: generation format_version=%d", ErrUnsupportedVersion, v)
	}
	copy(g[:], b[12:28])
	return nil
}
