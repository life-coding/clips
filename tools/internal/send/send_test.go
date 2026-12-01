package send

import (
	"bytes"
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestAppendFramed(t *testing.T) {
	msg := []byte("hello world")
	cases := []struct {
		framing Framing
		want    string
	}{
		// RFC 6587 §3.4.1: "<길이> <메시지>"
		{FramingOctetCounting, "11 hello world"},
		// RFC 6587 §3.4.2: 메시지 뒤에 LF
		{FramingNewline, "hello world\n"},
	}
	for _, c := range cases {
		got := string(appendFramed(nil, msg, c.framing))
		if got != c.want {
			t.Errorf("%s: %q가 나왔다. %q를 기대했다", c.framing, got, c.want)
		}
	}
}

func TestAppendJSONString(t *testing.T) {
	cases := []struct {
		in   string
		want string
	}{
		{"plain", `"plain"`},
		{"quote\"inside", `"quote\"inside"`},
		{"back\\slash", `"back\\slash"`},
		{"line\nbreak", `"line\nbreak"`},
		{"tab\there", `"tab\there"`},
		{"cr\rhere", `"cr\rhere"`},
		{"null" + string(rune(0)) + "byte", `"null\u0000byte"`},
		{"한글", `"한글"`},
	}
	for _, c := range cases {
		got := string(appendJSONString(nil, []byte(c.in)))
		if got != c.want {
			t.Errorf("%q -> %s. %s를 기대했다", c.in, got, c.want)
		}
	}
}

// TestAppendRawNDJSON은 CSV 구분자인 백틱이 그대로 남는지도 함께 본다
// (JSON에서 이스케이프가 필요 없는 문자다).
func TestAppendRawNDJSON(t *testing.T) {
	got := string(appendRawNDJSON(nil, []byte("a`b")))
	want := "{\"raw\":\"a`b\"}"
	if got != want {
		t.Errorf("%s가 나왔다. %s를 기대했다", got, want)
	}
}

func TestFileSink(t *testing.T) {
	path := filepath.Join(t.TempDir(), "out.log")
	sink, err := Open(context.Background(), Config{Kind: KindFile, FilePath: path})
	if err != nil {
		t.Fatal(err)
	}
	frames := [][]byte{[]byte("one"), []byte("two")}
	events, bytesWritten, err := sink.SendBatch(context.Background(), frames)
	if err != nil {
		t.Fatal(err)
	}
	if events != 2 {
		t.Errorf("이벤트 수가 %d다. 2를 기대했다", events)
	}
	// 줄바꿈을 포함한 바이트 수여야 한다.
	if bytesWritten != int64(len("one\ntwo\n")) {
		t.Errorf("바이트 수가 %d다. %d를 기대했다", bytesWritten, len("one\ntwo\n"))
	}
	if closeErr := sink.Close(); closeErr != nil {
		t.Fatal(closeErr)
	}
	// Close를 두 번 불러도 안전해야 한다.
	if closeErr := sink.Close(); closeErr != nil {
		t.Errorf("두 번째 Close: %v", closeErr)
	}

	content, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if string(content) != "one\ntwo\n" {
		t.Errorf("파일 내용이 %q다", content)
	}
}

func TestOpenRejectsBadConfig(t *testing.T) {
	cases := []struct {
		name string
		cfg  Config
	}{
		{"모르는 방식", Config{Kind: "quic"}},
		{"파일 경로 없음", Config{Kind: KindFile}},
		{"HTTP 스킴", Config{Kind: KindHTTP, Host: "127.0.0.1", Port: 1, HTTPScheme: "ftp"}},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			if _, err := Open(context.Background(), c.cfg); err == nil {
				t.Error("오류를 기대했는데 통과했다")
			}
		})
	}
}

// TestTLSConfigHasNoInsecureOption은 검증을 끄는 경로가 없는지 못박는다
// (docs/coding-rules.md §3.6).
func TestTLSConfigHasNoInsecureOption(t *testing.T) {
	conf, err := tlsConfig(Config{Kind: KindTLS, Host: "example.test"})
	if err != nil {
		t.Fatal(err)
	}
	if conf.InsecureSkipVerify {
		t.Fatal("InsecureSkipVerify가 켜져 있다")
	}
	if conf.ServerName != "example.test" {
		t.Errorf("ServerName이 %q다", conf.ServerName)
	}
	// RFC 5425는 TLS 1.2 이상을 요구한다. tls.VersionTLS12 = 0x0303.
	if conf.MinVersion < 0x0303 {
		t.Errorf("MinVersion이 %x다. TLS 1.2 이상이어야 한다", conf.MinVersion)
	}
}

func TestTLSConfigRejectsBadCA(t *testing.T) {
	path := filepath.Join(t.TempDir(), "ca.pem")
	if err := os.WriteFile(path, []byte("not a certificate"), 0o600); err != nil {
		t.Fatal(err)
	}
	_, err := tlsConfig(Config{Kind: KindTLS, Host: "h", TLSCAFile: path})
	if err == nil {
		t.Fatal("PEM이 아닌 CA 파일이 받아들여졌다")
	}
	if !strings.Contains(err.Error(), "PEM") {
		t.Errorf("오류 메시지에 이유가 없다: %v", err)
	}

	missing := filepath.Join(t.TempDir(), "없는-파일.pem")
	if _, err := tlsConfig(Config{Kind: KindTLS, Host: "h", TLSCAFile: missing}); err == nil {
		t.Error("없는 CA 파일이 받아들여졌다")
	}
}

// TestSendBatchDoesNotRetainFrames는 Sink가 넘겨받은 버퍼를 보관하지 않는지
// 본다. 보관하면 다음 배치가 그 메모리를 덮어써 깨진 데이터를 보낸다.
func TestSendBatchDoesNotRetainFrames(t *testing.T) {
	path := filepath.Join(t.TempDir(), "out.log")
	sink, err := Open(context.Background(), Config{Kind: KindFile, FilePath: path})
	if err != nil {
		t.Fatal(err)
	}
	shared := []byte("first")
	if _, _, sendErr := sink.SendBatch(context.Background(), [][]byte{shared}); sendErr != nil {
		t.Fatal(sendErr)
	}
	copy(shared, "XXXXX")
	if _, _, sendErr := sink.SendBatch(context.Background(), [][]byte{shared}); sendErr != nil {
		t.Fatal(sendErr)
	}
	if closeErr := sink.Close(); closeErr != nil {
		t.Fatal(closeErr)
	}
	content, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(content, []byte("first\nXXXXX\n")) {
		t.Errorf("파일 내용이 %q다. 두 배치가 각각 그대로 남아야 한다", content)
	}
}
