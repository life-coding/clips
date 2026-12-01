// escapeText는 **보안 요구**다. 로그 내용은 공격자가 고를 수 있으므로
// 줄바꿈·ANSI 이스케이프가 그대로 터미널에 나가면 출력을 위조할 수 있다
// (docs/coding-rules.md §3.2 로그 출력). 그 방어를 테스트로 박아 둔다.
package main

import (
	"strings"
	"testing"
)

func TestEscapeTextHidesControlCharacters(t *testing.T) {
	cases := []struct {
		name  string
		input string
		want  string
	}{
		{"줄바꿈", "a\nb", `a\nb`},
		{"캐리지리턴", "a\rb", `a\rb`},
		{"탭", "a\tb", `a\tb`},
		{"역슬래시", `a\nb`, `a\\nb`},
		{"NUL", "a\x00b", `a\x00b`},
		{"벨", "a\x07b", `a\x07b`},
		{"DEL", "a\x7fb", `a\x7fb`},
		{"ANSI 이스케이프", "\x1b[31mRED\x1b[0m", `\x1b[31mRED\x1b[0m`},
		{"한글은 그대로 둔다", "차단된 접속", "차단된 접속"},
		{"ASCII는 그대로 둔다", "deny tcp 10.0.0.1", "deny tcp 10.0.0.1"},
		{"빈 값", "", ""},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got := escapeText([]byte(tc.input), maxTextRunes)
			if got != tc.want {
				t.Errorf("escapeText(%q) = %q, want %q", tc.input, got, tc.want)
			}
		})
	}
}

// TestEscapeTextOutputIsSingleLine은 어떤 입력에도 줄바꿈이 새지 않는지 본다.
//
// 이것이 로그 위조 방어의 핵심이다. 한 레코드가 여러 줄로 보이면 공격자가
// 가짜 레코드를 끼워 넣은 것처럼 출력을 꾸밀 수 있다.
func TestEscapeTextOutputIsSingleLine(t *testing.T) {
	hostile := []string{
		"offset=999 event_time=2025-01-01T00:00:00Z\n  tenant=0 site=0",
		"a\r\nb\r\nc",
		"\n\n\n",
		"정상\x1b[2J\x1b[H위조",
		"\x00\x01\x02\x03\x04\x05\x06\x07\x08\x0b\x0c\x0e\x0f",
	}
	for _, input := range hostile {
		got := escapeText([]byte(input), maxTextRunes)
		if strings.ContainsAny(got, "\n\r") {
			t.Errorf("escapeText(%q) = %q에 줄바꿈이 남았다", input, got)
		}
		if strings.ContainsRune(got, 0x1b) {
			t.Errorf("escapeText(%q) = %q에 ESC가 남았다", input, got)
		}
	}
}

// TestEscapeTextHandlesInvalidUTF8은 잘못된 UTF-8이 터미널 해석을 깨뜨리지
// 않게 \xHH로 나오는지 본다. 장비가 보내는 바이트는 UTF-8이 아닐 수 있다.
func TestEscapeTextHandlesInvalidUTF8(t *testing.T) {
	// 0xff는 어떤 UTF-8 시퀀스의 시작도 될 수 없다.
	got := escapeText([]byte{'a', 0xff, 'b'}, maxTextRunes)
	if got != `a\xffb` {
		t.Errorf("escapeText = %q, want %q", got, `a\xffb`)
	}
	// 잘린 다중바이트 시퀀스(한글 첫 바이트만).
	got = escapeText([]byte{0xed, 0x95}, maxTextRunes)
	if strings.ContainsAny(got, "\n\r") || !strings.Contains(got, `\x`) {
		t.Errorf("잘린 UTF-8이 %q로 나왔다. \\xHH여야 한다", got)
	}
}

// TestEscapeTextTruncatesAndSaysSo는 상한을 넘긴 값이 잘리고, 자른 사실을
// 숨기지 않는지 본다. raw는 max_record_bytes(1MiB)까지 올 수 있다.
func TestEscapeTextTruncatesAndSaysSo(t *testing.T) {
	input := strings.Repeat("x", 1000)
	got := escapeText([]byte(input), 100)
	if len(got) > 200 {
		t.Errorf("상한 100인데 결과가 %d바이트다", len(got))
	}
	if !strings.Contains(got, "...(+900바이트)") {
		t.Errorf("자른 사실이 없다: %q", got)
	}
}

func TestHumanBytes(t *testing.T) {
	cases := []struct {
		in   int64
		want string
	}{
		{0, "0B"},
		{512, "512B"},
		{1024, "1.0KiB"},
		{256 << 10, "256.0KiB"},
		{256 << 20, "256.0MiB"},
		{3 << 30, "3.0GiB"},
	}
	for _, tc := range cases {
		if got := humanBytes(tc.in); got != tc.want {
			t.Errorf("humanBytes(%d) = %q, want %q", tc.in, got, tc.want)
		}
	}
}

func TestParseTimeUS(t *testing.T) {
	// 2025-12-01T00:00:00Z
	const want int64 = 1764547200_000_000
	for _, input := range []string{
		"2025-12-01T00:00:00Z",
		"2025-12-01T00:00:00",
		"2025-12-01 00:00:00",
		"2025-12-01",
		"1764547200000000",
	} {
		got, err := parseTimeUS(input)
		if err != nil {
			t.Errorf("parseTimeUS(%q): %v", input, err)
			continue
		}
		if got != want {
			t.Errorf("parseTimeUS(%q) = %d, want %d", input, got, want)
		}
	}
	for _, bad := range []string{"", "어제", "2025-13-01", "12:00"} {
		if _, err := parseTimeUS(bad); err == nil {
			t.Errorf("parseTimeUS(%q)가 성공했다. 거절해야 한다", bad)
		}
	}
}

// TestPrinterReportsWriteError는 출력 오류가 조용히 사라지지 않는지 본다.
// `journal-cli dump | head`가 EPIPE를 내는 경우다.
func TestPrinterReportsWriteError(t *testing.T) {
	out := newPrinter(failingWriter{})
	// bufio가 버퍼에 담아 두므로 flush에서 드러난다.
	for i := 0; i < 10000; i++ {
		out.printf("%d 긴 줄을 써서 버퍼를 넘긴다\n", i)
	}
	if err := out.flush(); err == nil {
		t.Error("출력이 실패했는데 flush가 성공했다")
	}
}

type failingWriter struct{}

func (failingWriter) Write([]byte) (int, error) {
	return 0, errWriteFailed
}

var errWriteFailed = &writeError{}

type writeError struct{}

func (*writeError) Error() string { return "테스트용 쓰기 실패" }
