package recv

import (
	"bufio"
	"errors"
	"strings"
	"testing"
	"time"

	"github.com/life-coding/clips/tools/internal/gen"
)

func TestParseProbe(t *testing.T) {
	sentAt := time.UnixMicro(1796000000123456)
	line := "a`b" + gen.ProbeMarker + "seq=42 ts=1796000000123456"

	seq, got, ok := parseProbe([]byte(line))
	if !ok {
		t.Fatal("꼬리표를 읽지 못했다")
	}
	if seq != 42 {
		t.Errorf("순번이 %d다. 42를 기대했다", seq)
	}
	if !got.Equal(sentAt) {
		t.Errorf("시각이 %v다. %v를 기대했다", got, sentAt)
	}
}

// TestParseProbeRejectsBadInput은 깨진 꼬리표에 죽지 않는지 본다.
// 입력은 전부 적대적이라고 본다 (docs/coding-rules.md §3.1).
func TestParseProbeRejectsBadInput(t *testing.T) {
	bad := []string{
		"",
		"꼬리표가 없다",
		gen.ProbeMarker,
		gen.ProbeMarker + "seq=",
		gen.ProbeMarker + "seq=abc ts=1",
		gen.ProbeMarker + "seq=1",
		gen.ProbeMarker + "seq=1 ts=",
		gen.ProbeMarker + "seq=1 ts=abc",
		gen.ProbeMarker + "ts=1 seq=2",
		gen.ProbeMarker + "seq=99999999999999999999999 ts=1",
		gen.ProbeMarker + "seq=1 ts=99999999999999999999999",
	}
	for _, s := range bad {
		if _, _, ok := parseProbe([]byte(s)); ok {
			t.Errorf("%q를 받아들였다", s)
		}
	}
}

// TestParseProbeDoesNotAllocate는 수신 경로의 할당을 못박는다.
// 초당 수십만 프레임을 받으므로 프레임당 할당이 측정 자체를 왜곡한다.
func TestParseProbeDoesNotAllocate(t *testing.T) {
	frame := []byte("x" + gen.ProbeMarker + "seq=42 ts=1796000000123456")
	allocs := testing.AllocsPerRun(200, func() {
		if _, _, ok := parseProbe(frame); !ok {
			t.Fatal("꼬리표를 읽지 못했다")
		}
	})
	if allocs != 0 {
		t.Errorf("프레임 하나에 %v번 할당한다. 0을 기대했다", allocs)
	}
}

func TestCounterLossAccounting(t *testing.T) {
	c := NewCounter()
	now := time.Now()
	// 순번 0, 1, 3을 받았다 = 2번이 유실됐다.
	for _, seq := range []string{"0", "1", "3"} {
		c.Observe([]byte("line"+gen.ProbeMarker+"seq="+seq+" ts="+itoa(now.UnixMicro())), now)
	}
	s := c.Snapshot()
	if s.Frames != 3 {
		t.Errorf("수신 건수가 %d다. 3을 기대했다", s.Frames)
	}
	if !s.LossValid {
		t.Fatal("유실을 알 수 있어야 한다")
	}
	if s.Lost != 1 {
		t.Errorf("유실이 %d다. 1을 기대했다 (보낸 4건 중 3건 수신)", s.Lost)
	}
}

// TestCounterLossUnknownWithoutProbe는 꼬리표 없이 보내면 유실을 "모른다"로
// 두는지 본다. 0으로 두면 "유실이 없다"로 잘못 읽힌다
// (spec/openapi/common.yaml §6).
func TestCounterLossUnknownWithoutProbe(t *testing.T) {
	c := NewCounter()
	c.Observe([]byte("꼬리표 없는 줄"), time.Now())
	s := c.Snapshot()
	if s.Frames != 1 {
		t.Errorf("수신 건수가 %d다", s.Frames)
	}
	if s.LossValid {
		t.Error("유실을 알 수 없어야 한다")
	}
}

func TestCounterRateNeedsTwoSamples(t *testing.T) {
	c := NewCounter()
	start := time.Now()
	c.SampleRate(start)
	if s := c.Snapshot(); s.EPSValid {
		t.Error("표본 하나로 EPS를 알 수 없다")
	}
	for i := 0; i < 100; i++ {
		c.Observe([]byte("x"), start)
	}
	c.SampleRate(start.Add(time.Second))
	s := c.Snapshot()
	if !s.EPSValid {
		t.Fatal("표본 두 개면 EPS를 알 수 있어야 한다")
	}
	if s.EPS < 99 || s.EPS > 101 {
		t.Errorf("EPS가 %v다. 100 근처를 기대했다", s.EPS)
	}
}

func TestReadCountedFrame(t *testing.T) {
	r := bufio.NewReader(strings.NewReader("5 hello3 abc"))
	first, err := readFrame(r, FramingOctetCounting, nil)
	if err != nil {
		t.Fatal(err)
	}
	if string(first) != "hello" {
		t.Errorf("첫 프레임이 %q다", first)
	}
	second, err := readFrame(r, FramingOctetCounting, nil)
	if err != nil {
		t.Fatal(err)
	}
	if string(second) != "abc" {
		t.Errorf("두 번째 프레임이 %q다", second)
	}
}

// TestReadCountedFrameRejectsBadLength는 길이 선언만으로 메모리를 늘릴 수
// 없는지 본다 (docs/coding-rules.md §3.1 자원 고갈, 정수 오버플로).
func TestReadCountedFrameRejectsBadLength(t *testing.T) {
	cases := []struct {
		name  string
		input string
		want  error
	}{
		{"숫자가 아니다", "abc hello", errMalformedFrame},
		{"길이 없음", " hello", errMalformedFrame},
		{"자릿수 초과", "999999999999 x", errFrameTooLarge},
		{"상한 초과", "99999999 x", errFrameTooLarge},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			r := bufio.NewReader(strings.NewReader(c.input))
			_, err := readFrame(r, FramingOctetCounting, nil)
			if !errors.Is(err, c.want) {
				t.Errorf("오류가 %v다. %v를 기대했다", err, c.want)
			}
		})
	}
}

func TestReadNewlineFrame(t *testing.T) {
	// 빈 줄은 메시지가 아니다 (RFC 6587 §3.4.2). CR LF도 받는다.
	r := bufio.NewReader(strings.NewReader("one\r\n\ntwo\nthree"))
	want := []string{"one", "two", "three"}
	for _, w := range want {
		got, err := readFrame(r, FramingNewline, nil)
		if err != nil {
			t.Fatalf("%s: %v", w, err)
		}
		if string(got) != w {
			t.Errorf("%q가 나왔다. %q를 기대했다", got, w)
		}
	}
}

// TestReadNewlineFrameRejectsLongLine은 버퍼보다 긴 줄을 거절하는지 본다.
func TestReadNewlineFrameRejectsLongLine(t *testing.T) {
	long := strings.Repeat("x", 128) + "\n"
	r := bufio.NewReaderSize(strings.NewReader(long), 64)
	_, err := readFrame(r, FramingNewline, nil)
	if !errors.Is(err, errFrameTooLarge) {
		t.Errorf("오류가 %v다. errFrameTooLarge를 기대했다", err)
	}
}

func TestDetectFraming(t *testing.T) {
	cases := []struct {
		input string
		want  Framing
	}{
		{"11 hello world", FramingOctetCounting},
		{"<134>1 2026-12-01T00:00:00Z h a - - - msg\n", FramingNewline},
	}
	for _, c := range cases {
		r := bufio.NewReader(strings.NewReader(c.input))
		got, err := detectFraming(r)
		if err != nil {
			t.Fatal(err)
		}
		if got != c.want {
			t.Errorf("%q: %q가 나왔다. %q를 기대했다", c.input, got, c.want)
		}
		// 엿보기만 했으므로 첫 바이트가 그대로 남아 있어야 한다.
		if b, _ := r.Peek(1); b[0] != c.input[0] {
			t.Errorf("%q: 첫 바이트를 소비했다", c.input)
		}
	}
}

// TestEscapeForLog는 수신 내용을 로그에 담을 때 제어문자를 지우는지 본다
// (docs/coding-rules.md §3.2 로그 위조 방지).
func TestEscapeForLog(t *testing.T) {
	in := []byte("a\nb\tc\x01d")
	got := EscapeForLog(in, 0)
	want := `a\x0ab\x09c\x01d`
	if got != want {
		t.Errorf("%q가 나왔다. %q를 기대했다", got, want)
	}
	if got := EscapeForLog([]byte("abcdef"), 3); got != "abc..." {
		t.Errorf("길이 제한이 동작하지 않는다: %q", got)
	}
}

func TestNewServerRejectsBadFailRate(t *testing.T) {
	for _, rate := range []float64{-0.1, 1.1} {
		if _, err := NewServer(Config{FailRate: rate}, NewCounter()); err == nil {
			t.Errorf("fail-rate %v가 받아들여졌다", rate)
		}
	}
}

func TestTrimCR(t *testing.T) {
	if got := string(trimCR([]byte("a\r"))); got != "a" {
		t.Errorf("%q", got)
	}
	if got := string(trimCR([]byte("a"))); got != "a" {
		t.Errorf("%q", got)
	}
	if got := string(trimCR(nil)); got != "" {
		t.Errorf("%q", got)
	}
}

// itoa는 테스트에서 순번·시각을 문자열로 만들 때 쓴다.
func itoa(v int64) string {
	var buf []byte
	return string(appendInt(buf, v))
}

func appendInt(dst []byte, v int64) []byte {
	if v == 0 {
		return append(dst, '0')
	}
	var tmp [20]byte
	i := len(tmp)
	for v > 0 {
		i--
		tmp[i] = byte('0' + v%10)
		v /= 10
	}
	return append(dst, tmp[i:]...)
}
