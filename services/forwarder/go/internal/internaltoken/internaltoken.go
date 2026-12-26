// Package internaltoken은 프로세스 사이 내부 API(/internal/...)의 공유 토큰이다(작업 FX10, spec/openapi/common.yaml internalToken·§5).
//
// 루프백 바인드만으로는 같은 장비의 다른 계정·프로세스를 막지 못해서 둔다. 같은 규칙의 Java 쪽:
// services/server/platform-internal-auth(InternalToken). ingest·forwarder는 Go 모듈이 따로라 이 패키지를 하나씩 둔다.
package internaltoken

import (
	"crypto/sha256"
	"crypto/subtle"
	"errors"
	"fmt"
	"net/http"
)

const (
	// Header는 요청 헤더 이름이다.
	Header = "X-Internal-Token"
	// EnvToken은 토큰 환경 변수다. 설정 파일·명령 인자로는 받지 않는다.
	EnvToken = "PLATFORM_INTERNAL_TOKEN" // gitleaks:allow — 환경 변수 이름(값 아님)
	// EnvRequired가 "true"면 토큰이 없거나 개발 기본값일 때 기동을 거절한다(설치물의 systemd 단위가 켠다).
	EnvRequired = "PLATFORM_INTERNAL_TOKEN_REQUIRED"
	// DevelopmentDefault는 개발 기본값이다. 명백한 가짜 값이다 — 개발 실행·시험이 설정 없이 서로 부를 수 있게.
	DevelopmentDefault = "dev-not-a-real-internal-api-token"

	// 길이 범위(common.yaml §5). 설치는 16진수 64자를 만든다.
	minLength = 32
	maxLength = 256
)

// Token은 검사를 마친 토큰이다. 만든 뒤 바뀌지 않아 여러 고루틴이 함께 써도 된다.
// String은 값을 담지 않는다 — 설정을 통째로 찍어도 새지 않게(coding-rules §3.4).
type Token struct {
	value       string
	digest      [sha256.Size]byte
	development bool
}

// FromEnv는 환경 변수에서 읽는다. lookup은 보통 os.LookupEnv다.
// EnvToken이 없거나 비면 개발 기본값(Development가 참)이다. 오류 메시지에 값을 넣지 않는다.
func FromEnv(lookup func(string) (string, bool)) (Token, error) {
	required := false
	if v, ok := lookup(EnvRequired); ok && v == "true" {
		required = true
	}
	given, _ := lookup(EnvToken)
	if given == "" {
		if required {
			return Token{}, errors.New(EnvToken + "가 없다 — 설치물은 /etc/clips/secrets의 환경 파일로 받는다(clips-upgrade 또는 clips-install을 다시 실행하면 만든다)")
		}
		return newToken(DevelopmentDefault, true), nil
	}
	if len(given) < minLength || len(given) > maxLength || !visibleASCII(given) {
		return Token{}, fmt.Errorf("%s는 %d~%d자 보이는 ASCII다", EnvToken, minLength, maxLength)
	}
	if required && given == DevelopmentDefault {
		return Token{}, errors.New(EnvToken + "가 개발 기본값이다 — 설치물에서는 쓰지 않는다")
	}
	return newToken(given, given == DevelopmentDefault), nil
}

// Of는 주어진 값으로 만든다(시험). 모양 검사는 FromEnv와 같다.
func Of(value string) (Token, error) {
	return FromEnv(func(name string) (string, bool) {
		if name == EnvToken {
			return value, true
		}
		return "", false
	})
}

func newToken(value string, development bool) Token {
	return Token{value: value, digest: sha256.Sum256([]byte(value)), development: development}
}

// OrDevelopment는 비어 있는 Token(설정하지 않은 구조체 칸)이면 개발 기본값을 돌려준다. 시험이 설정 구조체를 직접 만들 때를 위해서다 —
// 기동 경로는 FromEnv로 채우므로(필수면 거기서 거절한다) 설치물이 이 길로 개발 기본값을 얻지 않는다.
func (t Token) OrDevelopment() Token {
	if t.value == "" {
		return newToken(DevelopmentDefault, true)
	}
	return t
}

// Value는 보낼 헤더 값이다. 로그·오류·응답에 쓰지 않는다.
func (t Token) Value() string { return t.value }

// Development는 개발 기본값인가(기동 때 경고한다).
func (t Token) Development() bool { return t.development }

// String은 값을 담지 않는다.
func (t Token) String() string {
	if t.development {
		return "internaltoken(개발 기본값)"
	}
	return "internaltoken(설정됨)"
}

// Set은 나가는 요청에 토큰 헤더를 단다.
func (t Token) Set(h http.Header) { h.Set(Header, t.value) }

// Matches는 받은 헤더 값이 이 토큰인가. SHA-256 요약을 상수 시간으로 비교한다 — 길이나 앞부분이 맞는지가 시간으로 새지 않는다.
// 없을 때(빈 값)도 같은 일을 한다.
func (t Token) Matches(presented string) bool {
	other := sha256.Sum256([]byte(presented))
	return subtle.ConstantTimeCompare(t.digest[:], other[:]) == 1 && presented != ""
}

// unauthorizedBody는 401 problem이다. 없음과 틀림을 가르지 않고 이유를 적지 않는다(common.yaml internalToken).
const unauthorizedBody = `{"type":"urn:problem:common.unauthorized","title":"인증이 없거나 유효하지 않다","status":401}`

// Require는 토큰이 맞을 때만 next를 부르는 처리기다. 틀리면 본문을 읽지 않고 401이다.
func (t Token) Require(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !t.Matches(r.Header.Get(Header)) {
			w.Header().Set("Content-Type", "application/problem+json")
			w.WriteHeader(http.StatusUnauthorized)
			_, _ = w.Write([]byte(unauthorizedBody)) //nolint:errcheck // 응답을 못 쓰면 연결이 끊긴 것이다 — 더 할 일이 없다
			return
		}
		next.ServeHTTP(w, r)
	})
}

func visibleASCII(s string) bool {
	for i := 0; i < len(s); i++ {
		if s[i] < '!' || s[i] > '~' {
			return false
		}
	}
	return true
}
