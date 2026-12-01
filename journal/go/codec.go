// 블록 payload 압축. 기준: spec/journal/segment-format.md §4.4
//
// v0는 none(0)과 LZ4(1)만 구현한다. 형식은 zstd(2)를 예약하지만 Go와 Java가
// **둘 다** 지원해야 의미가 있고(이 흐름의 핵심은 언어 호환이다), zstd-jni는
// 네이티브 의존성이라 PoC 범위를 넘는다. 설정에서 zstd를 거절하므로 writer가
// Java reader가 못 읽는 세그먼트를 만들 수 없다.
//
// LZ4는 프레임이 아니라 **raw block**이다. 길이는 블록 헤더가 가지므로 프레임
// 헤더가 필요 없고, 프레임 magic이 보이면 형식 위반이다 (§4.4).
package journal

import (
	"fmt"

	"github.com/life-coding/clips/journal/go/format"
	"github.com/pierrec/lz4/v4"
)

// blockCompressor는 블록 하나를 압축한다.
//
// lz4.Compressor를 들고 있는 이유는 **해시 테이블 재사용**이다. 패키지 함수
// lz4.CompressBlock은 호출마다 64KiB 해시 테이블을 새로 할당하므로 블록마다
// 할당이 생긴다 (AGENTS.md §5.6: 데이터 경로에서 할당하지 않는다).
//
// **여러 고루틴에서 동시에 쓰면 안 된다**(lz4.Compressor의 제약이다).
// writer가 자기 잠금 안에서만 쓰므로 그 제약이 지켜진다.
type blockCompressor struct {
	lz4 lz4.Compressor
}

// compress는 src를 압축해 dst 뒤에 붙이고, 실제로 쓴 코덱을 함께 돌려준다.
//
// 돌려준 코덱이 want와 다를 수 있다. 압축해도 줄지 않으면 비압축으로 저장하는데,
// 형식이 블록마다 다른 compression을 허용하므로(§4.4) 그게 가장 싼 처리다.
// 이미 압축된 로그(gzip 본문 등)가 섞여 들어올 때 CPU만 쓰고 커지는 것을 막는다.
//
// dst는 호출자가 재사용하는 버퍼다. 용량이 충분하면 할당하지 않는다.
func (c *blockCompressor) compress(dst, src []byte, want format.Compression) ([]byte, format.Compression, error) {
	switch want {
	case format.CompressionNone:
		return append(dst, src...), format.CompressionNone, nil

	case format.CompressionLZ4:
		start := len(dst)
		// CompressBlockBound만큼 자리를 주면 압축은 **항상 성공한다**(라이브러리
		// 계약). 자리를 아끼면 "더 큰 버퍼면 될 수도 있다"는 애매한 오류를
		// 처리해야 하므로 상한을 그대로 준다.
		bound := lz4.CompressBlockBound(len(src))
		dst = growTo(dst, start+bound)

		n, err := c.lz4.CompressBlock(src, dst[start:start+bound])
		if err != nil {
			return nil, 0, fmt.Errorf("LZ4 블록 압축 실패(입력 %d바이트): %w", len(src), err)
		}
		// (0, nil)은 "압축해도 줄지 않는다"는 뜻이다. n >= len(src)도 같으므로
		// 함께 비압축으로 내린다.
		if n == 0 || n >= len(src) {
			return append(dst[:start], src...), format.CompressionNone, nil
		}
		return dst[:start+n], format.CompressionLZ4, nil

	default:
		// 설정 검증(Config.validate)이 먼저 막으므로 여기 오면 프로그래밍 실수다.
		// 그래도 라이브러리 코드이므로 panic하지 않고 오류를 돌려준다.
		return nil, 0, fmt.Errorf("journal: 지원하지 않는 압축 코덱 %s", want)
	}
}

// decompressBlock은 블록 payload를 dst에 풀어 넣는다.
//
// **dst의 길이가 기대 크기다.** 호출자가 블록 헤더의 uncompressed_len을 상한과
// 비교한 뒤 그 길이로 버퍼를 잡아 넘긴다. 여기서 uncompressed_len을 직접 받지
// 않는 이유가 그것이다 — 신뢰할 수 없는 길이로 할당하는 책임을 한 곳
// (segmentReader)에 모은다 (docs/coding-rules.md §3.1 압축 폭탄).
//
// 풀어낸 길이가 dst 길이와 다르면 손상으로 본다 (segment-format.md §4.4).
// 상태가 없으므로 여러 고루틴에서 동시에 불러도 안전하다.
func decompressBlock(dst, src []byte, codec format.Compression) error {
	switch codec {
	case format.CompressionNone:
		if len(src) != len(dst) {
			return fmt.Errorf("비압축 블록 길이 불일치: compressed_len=%d uncompressed_len=%d",
				len(src), len(dst))
		}
		copy(dst, src)
		return nil

	case format.CompressionLZ4:
		// UncompressBlock은 dst 범위를 넘겨 쓰지 않고 오류를 돌려준다.
		// 즉 조작된 LZ4 스트림이 압축 폭탄이 될 수 없다 — dst 크기가 상한이다.
		n, err := lz4.UncompressBlock(src, dst)
		if err != nil {
			return fmt.Errorf("LZ4 블록 압축 해제 실패(%d -> %d바이트): %w", len(src), len(dst), err)
		}
		if n != len(dst) {
			return fmt.Errorf("LZ4 압축 해제 결과 %d바이트, uncompressed_len=%d", n, len(dst))
		}
		return nil

	case format.CompressionZstd:
		// 형식에는 있으나 v0 미구현이다. 조용히 건너뛰지 않고 명확히 거절한다.
		return fmt.Errorf("journal: zstd 블록은 v0에서 읽을 수 없다 (spec/journal/segment-format.md §4.4)")

	default:
		return fmt.Errorf("journal: 모르는 압축 코덱 %s", codec)
	}
}

// growTo는 b의 길이를 n으로 늘린다. 용량이 있으면 재슬라이싱만 하므로
// 쓰기 경로에서 할당이 생기지 않는다.
func growTo(b []byte, n int) []byte {
	if cap(b) >= n {
		return b[:n]
	}
	grown := make([]byte, n)
	copy(grown, b)
	return grown
}
