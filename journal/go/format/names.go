// 파일 이름 생성·해석과 이름 문자 규칙, 그리고 형식이 정한 기본값·한계값.
// 기준: spec/journal/segment-format.md §2, §7 · spec/journal/streams.md §1, §2.
//
// 세그먼트 파일 이름은 **숫자로만 생성한다.** 외부 입력으로 경로를 만들지 않기
// 위한 것이다 (docs/coding-rules.md §3.1 경로 조작).
package format

import (
	"errors"
	"fmt"
	"strconv"
)

// 형식이 정한 기본값과 경계 (segment-format.md §7).
const (
	// DefaultSegmentBytes는 세그먼트 사전 할당 크기(file_size_target)다.
	DefaultSegmentBytes int64 = 256 << 20
	// DefaultBlockBytes는 목표 블록 크기(block_bytes_target)다. 압축 단위이기도 하다.
	DefaultBlockBytes int = 256 << 10
	// MinBlockBytes·MaxBlockBytes는 docs/architecture.md §4.3이 정한 64KiB~1MiB다.
	MinBlockBytes int = 64 << 10
	MaxBlockBytes int = 1 << 20
	// DefaultWriteAlignBytes는 블록 시작 정렬 단위다. RAID stripe에 맞추려면 키운다.
	DefaultWriteAlignBytes uint32 = 8
	// DefaultMaxRecordBytes는 record_len 상한이다. 손상되거나 악의적인 길이로
	// 큰 메모리를 잡지 않기 위한 값이다 (§4.3).
	DefaultMaxRecordBytes int = 1 << 20

	// 이름 길이 상한. 이 이름들은 경로 구성요소가 되므로 파일을 건드리기 전에
	// 검사한다 (§7, streams.md §1).
	MaxConsumerNameLen = 64
	MaxStreamNameLen   = 32
)

// 스트림 이름은 streams.md §1이 **고정**한다. 새 스트림은 spec/ 변경 PR이 필요하므로
// 설정이 아니라 상수로 둔다.
const (
	StreamReceived = "received"
	StreamEvent    = "event"
)

// Streams는 v0 계약이 정의한 스트림 이름 전부를 돌려준다.
// 돌려주는 슬라이스는 호출자 소유다(매번 새로 만든다).
func Streams() []string { return []string{StreamReceived, StreamEvent} }

// 소비자 이름 (streams.md §2). store와 archive가 필수 소비자이고, 필수 소비자가
// 지나가야 세그먼트를 일반 삭제할 수 있다.
const (
	ConsumerStore    = "store"
	ConsumerArchive  = "archive"
	ConsumerRealtime = "realtime"
)

// SegmentFileDigits는 세그먼트 파일 이름의 0 채움 10진수 폭이다
// (segment-format.md §2: base_offset을 10진수 20자리로 0 채움).
// uint64 최대값이 20자리이므로 모든 offset이 같은 폭으로 들어가고, 이름 정렬이
// 곧 offset 정렬이 된다.
const SegmentFileDigits = 20

// SegmentName은 baseOffset을 담은 세그먼트의 확장자 없는 이름을 돌려준다.
func SegmentName(baseOffset uint64) string {
	return fmt.Sprintf("%0*d", SegmentFileDigits, baseOffset)
}

// SegmentFileName은 baseOffset의 ".seg" 파일 이름이다.
func SegmentFileName(baseOffset uint64) string { return SegmentName(baseOffset) + ".seg" }

// IndexFileName은 baseOffset의 ".idx" 파일 이름이다.
func IndexFileName(baseOffset uint64) string { return SegmentName(baseOffset) + ".idx" }

// ErrNotSegmentName은 세그먼트 파일 이름이 아닌 디렉터리 항목이다.
var ErrNotSegmentName = errors.New("journal/format: 세그먼트 파일 이름이 아니다")

// ParseSegmentName은 ".seg" 파일 이름에서 base offset을 뽑는다.
//
// 20자리 숫자 + ".seg"가 **정확히** 아니면 거절한다. segments/에 들어온 임시
// 파일이나 남은 파일이 유령 세그먼트로 잡히면 복구가 엉뚱한 곳을 읽는다.
// 자릿수를 직접 검사하므로 "+1", " 12", "0x10" 같은 것도 전부 걸러진다.
func ParseSegmentName(name string) (uint64, error) {
	const suffix = ".seg"
	if len(name) != SegmentFileDigits+len(suffix) || name[SegmentFileDigits:] != suffix {
		return 0, fmt.Errorf("%w: %q", ErrNotSegmentName, name)
	}
	digits := name[:SegmentFileDigits]
	for i := 0; i < len(digits); i++ {
		if digits[i] < '0' || digits[i] > '9' {
			return 0, fmt.Errorf("%w: %q", ErrNotSegmentName, name)
		}
	}
	// 20자리라도 uint64를 넘을 수 있다(최대 18446744073709551615).
	v, err := strconv.ParseUint(digits, 10, 64)
	if err != nil {
		return 0, fmt.Errorf("%w: %q: %w", ErrNotSegmentName, name, err)
	}
	return v, nil
}

// ErrInvalidName은 문자 규칙을 어긴 스트림·소비자 이름이다. 경로로 만들면 안 된다.
var ErrInvalidName = errors.New("journal/format: 이름 규칙 위반")

// ValidateConsumerName은 [a-z0-9][a-z0-9_-]{0,63}을 강제한다 (segment-format.md §7).
//
// 이 이름이 그대로 파일 이름이 되므로 경로 구분자와 "."이 **문법적으로** 들어갈 수
// 없다. 따라서 "..", "a/b", 절대 경로가 자동으로 막힌다. 별도의 경로 정규화에
// 의존하지 않는 것이 핵심이다.
func ValidateConsumerName(name string) error {
	if len(name) == 0 || len(name) > MaxConsumerNameLen {
		return fmt.Errorf("%w: 소비자 %q: 길이는 1..%d여야 한다", ErrInvalidName, name, MaxConsumerNameLen)
	}
	if !isLowerAlnum(name[0]) {
		return fmt.Errorf("%w: 소비자 %q: 첫 글자는 [a-z0-9]여야 한다", ErrInvalidName, name)
	}
	for i := 1; i < len(name); i++ {
		c := name[i]
		if !isLowerAlnum(c) && c != '_' && c != '-' {
			return fmt.Errorf("%w: 소비자 %q: %d번째 바이트가 [a-z0-9_-]가 아니다", ErrInvalidName, name, i)
		}
	}
	return nil
}

// ValidateStreamName은 [a-z][a-z0-9_]{0,31}을 강제한다 (streams.md §1).
//
// 정의된 두 스트림으로 **제한하지는 않는다.** 디렉터리 레이아웃 자체는 이름과
// 무관하게 동작하고, 값 공간을 닫는 것은 journal 패키지(설정 검증)의 판단이다.
func ValidateStreamName(name string) error {
	if len(name) == 0 || len(name) > MaxStreamNameLen {
		return fmt.Errorf("%w: 스트림 %q: 길이는 1..%d여야 한다", ErrInvalidName, name, MaxStreamNameLen)
	}
	if name[0] < 'a' || name[0] > 'z' {
		return fmt.Errorf("%w: 스트림 %q: 첫 글자는 [a-z]여야 한다", ErrInvalidName, name)
	}
	for i := 1; i < len(name); i++ {
		c := name[i]
		if !isLowerAlnum(c) && c != '_' {
			return fmt.Errorf("%w: 스트림 %q: %d번째 바이트가 [a-z0-9_]가 아니다", ErrInvalidName, name, i)
		}
	}
	return nil
}

func isLowerAlnum(c byte) bool {
	return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
}
