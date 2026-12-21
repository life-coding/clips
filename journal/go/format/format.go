// Package format은 세그먼트·블록·.idx·head·소비자 offset 파일의 **디스크 바이트
// 레이아웃**만 담는다. 기준은 spec/journal/segment-format.md이고, 이 패키지는 그
// 문서의 유일한 Go 번역이다. 레이아웃을 두 곳에 적으면 반드시 어긋나므로
// writer·reader·journal-cli가 전부 이 패키지를 거친다.
//
// 파일 I/O를 하지 않고, 호출자가 준 버퍼 밖으로 할당하지 않는다. 쓰기 경로가
// 레코드마다 할당하지 않아야 하기 때문이다 (AGENTS.md §5.6).
//
// 바이트 순서는 리틀 엔디언, 체크섬은 CRC-32C로 고정이다 (segment-format.md §1).
package format

import (
	"encoding/binary"
	"errors"
	"fmt"
	"hash/crc32"
)

// FormatVersion은 모든 파일 헤더에 쓰는 디스크 레이아웃 버전이다.
// 모르는 값을 만나면 reader는 하위 호환을 **추측하지 않고 거부**한다
// (segment-format.md §10).
const FormatVersion uint16 = 1

// magic 값. 전부 ASCII 고정 길이다 (segment-format.md §4, §5, §8, §9).
var (
	SegmentMagic = [8]byte{'J', 'R', 'N', 'L', 'S', 'E', 'G', '1'}
	BlockMagic   = [4]byte{'B', 'L', 'K', '1'}
	FooterMagic  = [4]byte{'S', 'G', 'E', '1'}
	IndexMagic   = [8]byte{'J', 'R', 'N', 'L', 'I', 'D', 'X', '1'}
	HeadMagic    = [8]byte{'J', 'R', 'N', 'L', 'H', 'E', 'A', 'D'}
	OffsetMagic  = [8]byte{'J', 'R', 'N', 'L', 'O', 'F', 'F', 'S'}
	// WrittenMagic은 written 파일(§8.2, S23)이다. 레이아웃은 head와 같고 magic만 다르다.
	WrittenMagic = [8]byte{'J', 'R', 'N', 'L', 'W', 'R', 'T', 'N'}
)

// 고정 크기(바이트). segment-format.md의 각 표와 1:1로 대응한다.
const (
	SegmentHeaderLen  = 64 // §4.1
	BlockHeaderLen    = 56 // §4.2
	SegmentFooterLen  = 56 // §4.5
	IndexHeaderLen    = 32 // §5
	IndexEntryLen     = 40 // §5
	HeadLen           = 56 // §8
	ConsumerOffsetLen = 56 // §9

	// RecordFrameLen은 블록 payload 안 레코드 하나의 앞머리다:
	// u32 record_len | u32 record_crc32c (§4.3).
	RecordFrameLen = 8
)

// SegmentFlagSealed는 세그먼트 헤더 segment_flags의 비트 0이다.
//
// 이 비트는 꼬리를 지속시킨 **뒤** 세운다. 그래서 꼬리가 있는데도 0일 수 있다
// (그 사이에 죽은 경우). sealed 판단의 기준은 이 비트가 아니라 **꼬리 magic**이다
// (segment-format.md §4.1).
const SegmentFlagSealed uint8 = 1 << 0

// Compression은 블록 payload의 압축 코덱이다 (segment-format.md §4.4).
// 세그먼트 하나 안에서 블록마다 다를 수 있으므로 reader는 항상 블록 헤더를 따른다.
type Compression uint8

const (
	CompressionNone Compression = 0
	CompressionLZ4  Compression = 1
	CompressionZstd Compression = 2
)

// String은 로그·journal-cli 출력용 이름을 준다. 모르는 값도 숨기지 않고 번호를 보인다.
func (c Compression) String() string {
	switch c {
	case CompressionNone:
		return "none"
	case CompressionLZ4:
		return "lz4"
	case CompressionZstd:
		return "zstd"
	default:
		return fmt.Sprintf("unknown(%d)", uint8(c))
	}
}

// ErrBadMagic은 앞머리 magic이 맞지 않는 버퍼다.
//
// 복구 절차는 이것을 "블록 영역이 여기서 끝났다"로 해석하므로 CRC 불일치
// (= 실제 손상)와 **반드시 구분되어야 한다** (segment-format.md §6 3번).
var ErrBadMagic = errors.New("journal/format: magic이 맞지 않는다")

// ErrBadCRC는 체크섬 불일치, 즉 실제 손상이다.
var ErrBadCRC = errors.New("journal/format: CRC가 맞지 않는다")

// ErrShortBuffer는 고정 레이아웃보다 작은 버퍼다.
var ErrShortBuffer = errors.New("journal/format: 버퍼가 레이아웃보다 짧다")

// ErrUnsupportedVersion은 이 빌드가 모르는 format_version이다.
var ErrUnsupportedVersion = errors.New("journal/format: 지원하지 않는 format_version")

var crc32cTable = crc32.MakeTable(crc32.Castagnoli)

// CRC32C는 b의 CRC-32C(Castagnoli) 체크섬을 돌려준다.
//
// segment-format.md §1의 검증 벡터로 테스트한다. Go와 Java 구현이 같은 값을 내는지
// 먼저 확인하는 것이 세그먼트를 주고받기 전 가장 싼 검사다. Java 쪽에도 같은
// 테스트가 있다 (Crc32cVectorTest).
//
// 여러 고루틴에서 동시에 불러도 안전하다(테이블은 읽기 전용이다).
func CRC32C(b []byte) uint32 { return crc32.Checksum(b, crc32cTable) }

// Align은 n을 align의 배수로 올린다. 블록은 이 경계에서 시작한다
// (segment-format.md §4.2). align은 8의 배수인 2의 거듭제곱이어야 한다
// (ValidWriteAlign으로 먼저 검사한다).
func Align(n int64, align uint32) int64 {
	a := int64(align)
	if a <= 1 {
		return n
	}
	return (n + a - 1) / a * a
}

// ValidWriteAlign은 v를 write_align_bytes로 쓸 수 있는지 본다.
// 8의 배수이고 2의 거듭제곱이어야 한다. RAID stripe에 맞추기 위한 설정 값이므로
// (segment-format.md §4.1) 잘못된 값이 쓰기 경로까지 내려가면 읽을 수 없는
// 세그먼트가 만들어진다. 설정 검증에서 먼저 막는다.
func ValidWriteAlign(v uint32) bool {
	return v >= 8 && v%8 == 0 && v&(v-1) == 0
}

func putMagic8(b []byte, m [8]byte) { copy(b[0:8], m[:]) }
func putMagic4(b []byte, m [4]byte) { copy(b[0:4], m[:]) }

// hasMagic8·hasMagic4는 호출 전에 길이가 보장된 버퍼만 받는다.
// 각 Unmarshal이 맨 앞에서 ErrShortBuffer를 걸러낸다.
func hasMagic8(b []byte, m [8]byte) bool { return string(b[0:8]) == string(m[:]) }
func hasMagic4(b []byte, m [4]byte) bool { return string(b[0:4]) == string(m[:]) }

var le = binary.LittleEndian
