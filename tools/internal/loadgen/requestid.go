// 요청 추적 ID 생성 (spec/openapi/common.yaml §4).
package loadgen

import (
	"crypto/rand"
	"encoding/hex"
)

// requestIDBytes는 요청 ID의 길이다. 16바이트면 충돌을 걱정하지 않아도 된다.
const requestIDBytes = 16

// newRequestID는 X-Request-Id 값을 만든다.
//
// 추적용 식별자이므로 암호학적 난수원을 쓴다 (docs/coding-rules.md §3.6).
// crypto/rand.Read는 Go 1.24부터 실패하지 않는다.
func newRequestID() string {
	var b [requestIDBytes]byte
	_, _ = rand.Read(b[:])
	return hex.EncodeToString(b[:])
}
