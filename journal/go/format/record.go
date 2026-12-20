// 블록 payload 안의 레코드 프레이밍.
// 기준: spec/journal/segment-format.md §4.3
//
//	레코드 := u32 record_len | u32 record_crc32c | u8[record_len] protobuf
//
// **여기가 신뢰 경계다.** payload는 손상되었거나 조작되었을 수 있는 파일에서
// 왔다고 가정한다. record_len을 그대로 믿고 슬라이스를 자르거나 할당하면
// 역직렬화 폭탄 경로가 된다 (docs/coding-rules.md §3.1).
package format

import (
	"errors"
	"fmt"
)

// ErrBadFraming은 블록 헤더와 맞지 않는 프레이밍이다: payload를 넘는 길이,
// 0 길이, 또는 어긋난 레코드 수 (segment-format.md §4.3).
var ErrBadFraming = errors.New("journal/format: 레코드 프레이밍이 깨졌다")

// ErrRecordTooLarge는 max_record_bytes를 넘는 record_len이다.
//
// 이 상한이 있어야 손상된(또는 악의적인) 길이 값으로 임의 크기 버퍼를 잡는 일을
// 막을 수 있다 (segment-format.md §4.3).
var ErrRecordTooLarge = errors.New("journal/format: record_len이 max_record_bytes를 넘는다")

// AppendRecordFrame은 프레임 하나를 dst 뒤에 붙이고 커진 슬라이스를 돌려준다.
//
// dst는 호출자가 재사용하는 블록 버퍼다. 용량이 남아 있으면 **아무것도 할당하지
// 않는다** — 쓰기 경로가 레코드마다 할당하지 않기 위한 핵심이다 (AGENTS.md §5.6).
//
// rec의 길이 상한은 호출자가 먼저 검사한다. 쓰기 경로는 자기가 직렬화한 바이트를
// 넘기므로 여기서 다시 검사하면 레코드마다 중복 비용만 생긴다.
func AppendRecordFrame(dst []byte, rec []byte) []byte {
	var frame [RecordFrameLen]byte
	le.PutUint32(frame[0:], uint32(len(rec)))
	le.PutUint32(frame[4:], CRC32C(rec))
	dst = append(dst, frame[:]...)
	return append(dst, rec...)
}

// RecordFrame은 압축 해제된 payload 안 레코드 하나의 위치다.
type RecordFrame struct {
	// Bytes는 protobuf 바이트이고 호출자의 payload 버퍼를 **가리킨다(복사 아님)**.
	// 다음 블록을 읽으면 무효가 되므로 보관하려면 복사해야 한다.
	Bytes []byte

	// CRCOK는 record_crc32c가 맞았는지다.
	//
	// false는 오류가 아니다. reader는 그 레코드 하나만 건너뛰고(경고) 블록의
	// 나머지는 계속 읽는다 (segment-format.md §6 마지막 단락). 한 건이 깨져도
	// 블록 전체를 버리지 않는 것이 이 구분의 목적이다.
	CRCOK bool

	// Next는 이 레코드 다음 payload 인덱스다.
	Next int
}

// ReadRecordFrame은 payload의 pos 위치에서 프레임 하나를 읽는다.
//
// maxRecordBytes가 record_len의 상한이다. 돌려주는 Bytes는 payload를 가리키므로
// 다음 블록 읽기 전까지만 유효하다.
//
// 검사 순서가 안전의 핵심이다: 프레임 머리 8바이트가 들어오는지 → record_len이
// 양수인지 → **상한 이내인지** → 그 길이가 payload 안에 들어오는지. 상한 검사를
// 범위 검사보다 먼저 하는 이유는, 호출자가 payload 자체를 블록 헤더의
// uncompressed_len으로 잡는 경우에도 상한이 독립적으로 걸리게 하기 위함이다.
func ReadRecordFrame(payload []byte, pos int, maxRecordBytes int) (RecordFrame, error) {
	if pos < 0 {
		return RecordFrame{}, fmt.Errorf("%w: 음수 위치 %d", ErrBadFraming, pos)
	}
	// int64로 계산해 pos + 8이 넘치는 경우까지 막는다.
	if int64(pos)+RecordFrameLen > int64(len(payload)) {
		return RecordFrame{}, fmt.Errorf("%w: %d 위치의 프레임 머리가 payload(%d바이트)를 넘는다",
			ErrBadFraming, pos, len(payload))
	}
	// record_len은 u32다. 64비트 int로 올려 받아 음수가 될 수 없게 한다.
	recordLen := int64(le.Uint32(payload[pos:]))
	wantCRC := le.Uint32(payload[pos+4:])
	if recordLen == 0 {
		return RecordFrame{}, fmt.Errorf("%w: %d 위치의 record_len이 0이다(최소 1)", ErrBadFraming, pos)
	}
	if recordLen > int64(maxRecordBytes) {
		return RecordFrame{}, fmt.Errorf("%w: %d 위치 record_len=%d 상한=%d",
			ErrRecordTooLarge, pos, recordLen, maxRecordBytes)
	}
	end := int64(pos) + RecordFrameLen + recordLen
	if end > int64(len(payload)) {
		return RecordFrame{}, fmt.Errorf("%w: %d 위치의 %d바이트 레코드가 payload(%d바이트)를 넘는다",
			ErrBadFraming, pos, recordLen, len(payload))
	}
	body := payload[pos+RecordFrameLen : end]
	return RecordFrame{Bytes: body, CRCOK: CRC32C(body) == wantCRC, Next: int(end)}, nil
}
