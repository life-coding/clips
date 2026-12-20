// 출력 도우미: 오류를 한 번만 기억하는 printer와 사람이 읽을 수 있게 만드는 변환.
//
// escapeText가 **보안 요구**를 담당한다: 로그 내용은 공격자가 조작할 수 있으므로
// 줄바꿈·제어문자를 그대로 터미널에 흘리면 출력을 위조할 수 있다
// (docs/coding-rules.md §3.2 로그 출력).
package main

import (
	"bufio"
	"fmt"
	"io"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf8"
)

// printer는 쓰기 오류를 한 번만 기억하는 버퍼 출력이다.
//
// 왜 이렇게 두는가: 출력 한 줄마다 오류를 검사하면 명령 코드가 읽히지 않는다.
// 그런데 오류를 **버려도 안 된다** — `journal-cli dump | head`는 EPIPE를 내고,
// 그것을 무시하면 도구가 성공으로 끝나며 조용히 출력을 잃는다. 그래서 첫 오류를
// 기억하고 그 뒤 쓰기를 건너뛴 다음 flush에서 한 번 보고한다.
type printer struct {
	w   *bufio.Writer
	err error
}

func newPrinter(w io.Writer) *printer {
	return &printer{w: bufio.NewWriter(w)}
}

func (p *printer) printf(format string, args ...any) {
	if p.err != nil {
		return
	}
	if _, err := fmt.Fprintf(p.w, format, args...); err != nil {
		p.err = err
	}
}

// flush는 남은 바이트를 내보내고 그동안의 첫 오류를 돌려준다.
// 호출자는 **반드시 이 오류를 확인해야 한다.** 여기가 출력 오류가 드러나는 곳이다.
func (p *printer) flush() error {
	if p.err != nil {
		return fmt.Errorf("출력 실패: %w", p.err)
	}
	if err := p.w.Flush(); err != nil {
		return fmt.Errorf("출력 flush 실패: %w", err)
	}
	return nil
}

// maxTextRunes는 escapeText가 한 값에서 내보낼 최대 문자 수다.
//
// 상한을 두는 이유: raw 로그 한 줄이 max_record_bytes(기본 1MiB)까지 올 수 있고
// (segment-format.md §7), 그것을 한 줄로 쏟으면 터미널이 멈춘다. 운영자가 전체를
// 봐야 하면 -max-text로 늘린다.
const maxTextRunes = 512

// escapeText는 신뢰할 수 없는 바이트를 **한 줄로, 눈에 보이게** 바꾼다.
//
// 로그 내용은 공격자가 고를 수 있다. 줄바꿈을 그대로 내보내면 한 레코드가 여러
// 줄처럼 보여 출력을 위조할 수 있고(로그 위조), ANSI 이스케이프는 터미널을
// 조작한다. 그래서
//
//   - 줄바꿈·탭·캐리지리턴은 \n, \t, \r로
//   - 그 밖의 제어문자(ESC 0x1b, NUL 등)와 삭제문자(0x7f)는 \xHH로
//   - 잘못된 UTF-8 바이트도 \xHH로 (터미널이 해석하다 깨지지 않게)
//   - 역슬래시는 \\로 (이스케이프가 모호해지지 않게)
//
// 출력 가능한 비ASCII(한글 등)는 그대로 둔다. 장비 로그에 한글 메시지가 들어오고,
// 그것을 \xHH로 바꾸면 읽을 수 없게 된다.
//
// limit보다 길면 자르고 "...(+N바이트)"를 붙인다. 자른 사실을 숨기지 않는다.
func escapeText(b []byte, limit int) string {
	if limit <= 0 {
		limit = maxTextRunes
	}
	var sb strings.Builder
	sb.Grow(len(b))
	runes := 0
	for i := 0; i < len(b); {
		if runes >= limit {
			fmt.Fprintf(&sb, "...(+%d바이트)", len(b)-i)
			break
		}
		c := b[i]
		if c < utf8.RuneSelf {
			sb.WriteString(escapeASCII(c))
			i++
			runes++
			continue
		}
		r, size := utf8.DecodeRune(b[i:])
		if r == utf8.RuneError && size == 1 {
			// 잘못된 UTF-8이다. 바이트를 그대로 내보내면 터미널 해석이 깨진다.
			fmt.Fprintf(&sb, `\x%02x`, c)
			i++
			runes++
			continue
		}
		if !unicode.IsPrint(r) {
			// 출력 불가 비ASCII(방향 재정의 문자 등). 보이게 만든다.
			fmt.Fprintf(&sb, `\u%04x`, r)
			i += size
			runes++
			continue
		}
		sb.WriteRune(r)
		i += size
		runes++
	}
	return sb.String()
}

// escapeASCII는 ASCII 한 바이트를 안전한 표기로 바꾼다.
func escapeASCII(c byte) string {
	switch c {
	case '\n':
		return `\n`
	case '\r':
		return `\r`
	case '\t':
		return `\t`
	case '\\':
		return `\\`
	}
	// 제어문자와 DEL. ESC(0x1b)가 여기 들어오는 것이 핵심이다 — ANSI
	// 이스케이프가 터미널을 조작하는 것을 막는다.
	if c < 0x20 || c == 0x7f {
		return fmt.Sprintf(`\x%02x`, c)
	}
	return string(c)
}

// humanBytes는 바이트 수를 읽기 쉽게 바꾼다. 세그먼트가 256MiB 단위이므로
// 숫자를 그대로 보면 자릿수를 세게 된다.
func humanBytes(n int64) string {
	const unit = 1024
	if n < unit {
		return strconv.FormatInt(n, 10) + "B"
	}
	value := float64(n)
	for _, suffix := range []string{"KiB", "MiB", "GiB", "TiB"} {
		value /= unit
		if value < unit {
			return fmt.Sprintf("%.1f%s", value, suffix)
		}
	}
	return fmt.Sprintf("%.1fPiB", value/unit)
}

// isAllDigits는 문자열이 10진수 숫자만으로 되어 있는지 본다.
// 시간 플래그가 "epoch 마이크로초인가"를 가를 때 쓴다.
func isAllDigits(s string) bool {
	if s == "" {
		return false
	}
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return false
		}
	}
	return true
}

func parseInt64(s string) (int64, error) { return strconv.ParseInt(s, 10, 64) }
