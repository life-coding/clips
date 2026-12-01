// HTTP(S) 전송. OCSF JSON/NDJSON 수집 API 대상이다 (docs/architecture.md §4.1).
//
// 본문 계약이 아직 spec/openapi에 없다. BodyKind 주석을 본다.
package send

import (
	"bytes"
	"context"
	"crypto/tls"
	"fmt"
	"io"
	"net/http"
)

// httpResponseDrainLimit는 응답 본문을 버리며 읽을 최대 바이트다.
//
// 연결을 재사용하려면 본문을 끝까지 읽어야 하지만, 대상이 큰 본문을 돌려줘도
// 메모리를 쓰지 않도록 상한을 둔다 (docs/coding-rules.md §3.1 자원 고갈).
const httpResponseDrainLimit = 4 << 10

type httpSink struct {
	cfg     Config
	client  *http.Client
	url     string
	ctype   string
	scratch []byte
}

func openHTTP(cfg Config) (Sink, error) {
	scheme := cfg.HTTPScheme
	if scheme == "" {
		scheme = "http"
	}
	if scheme != "http" && scheme != "https" {
		return nil, fmt.Errorf("HTTP 스킴은 http 또는 https여야 한다: %q", scheme)
	}
	path := cfg.HTTPPath
	if path == "" {
		path = "/"
	}
	if path[0] != '/' {
		path = "/" + path
	}

	tr := &http.Transport{
		MaxIdleConnsPerHost: 1, // Sink 하나는 goroutine 하나 전용이다
		ForceAttemptHTTP2:   true,
	}
	if scheme == "https" {
		conf, err := tlsConfig(cfg)
		if err != nil {
			return nil, err
		}
		tr.TLSClientConfig = conf.Clone()
		tr.TLSClientConfig.MinVersion = tls.VersionTLS12
	}

	s := &httpSink{
		cfg:    cfg,
		client: &http.Client{Transport: tr, Timeout: cfg.Timeout},
		url:    scheme + "://" + cfg.address() + path,
		ctype:  "application/x-ndjson",
	}
	if cfg.HTTPBody == BodyLines {
		s.ctype = "text/plain; charset=utf-8"
	}
	return s, nil
}

// SendBatch는 배치 하나를 요청 하나로 보낸다.
//
// 2xx가 아니면 배치 전체를 실패로 센다(부분 성공을 알 방법이 없다).
func (s *httpSink) SendBatch(ctx context.Context, frames [][]byte) (int, int64, error) {
	s.scratch = s.scratch[:0]
	for _, f := range frames {
		if s.cfg.HTTPBody == BodyLines {
			s.scratch = append(s.scratch, f...)
		} else {
			s.scratch = appendRawNDJSON(s.scratch, f)
		}
		s.scratch = append(s.scratch, '\n')
	}

	req, err := http.NewRequestWithContext(ctx, http.MethodPost, s.url, bytes.NewReader(s.scratch))
	if err != nil {
		return 0, 0, fmt.Errorf("HTTP 요청 만들기: %w", err)
	}
	req.Header.Set("Content-Type", s.ctype)
	req.ContentLength = int64(len(s.scratch))

	resp, err := s.client.Do(req)
	if err != nil {
		return 0, 0, fmt.Errorf("HTTP %s: %w", s.url, err)
	}
	// 응답 본문은 쓰기 결과가 아니다. 닫기·비우기가 실패하면 그 연결만
	// 버려지고 다음 배치가 새로 연결한다.
	defer func() { _ = resp.Body.Close() }() //nolint:errcheck // 위 주석 참고
	// 연결을 재사용하려면 본문을 읽어 비워야 한다.
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, httpResponseDrainLimit)) //nolint:errcheck // 위 주석 참고

	if resp.StatusCode/100 != 2 {
		return 0, 0, fmt.Errorf("HTTP %s: 상태 %d", s.url, resp.StatusCode)
	}
	return len(frames), int64(len(s.scratch)), nil
}

func (s *httpSink) Close() error {
	s.client.CloseIdleConnections()
	return nil
}

// appendRawNDJSON은 {"raw":"<줄>"}을 붙인다.
func appendRawNDJSON(dst, line []byte) []byte {
	dst = append(dst, `{"raw":`...)
	dst = appendJSONString(dst, line)
	return append(dst, '}')
}

// appendJSONString은 바이트열을 JSON 문자열로 붙인다.
//
// encoding/json.Marshal을 쓰지 않는 이유: 배치마다 []byte를 새로 만들고
// 버리게 된다. 로컬 측정에서 이 경로가 HTTP 전송 CPU의 30% 가까이를 차지했다.
// 이스케이프 규칙은 RFC 8259 §7이다.
func appendJSONString(dst, src []byte) []byte {
	const hexDigits = "0123456789abcdef"
	dst = append(dst, '"')
	for _, c := range src {
		switch {
		case c == '"':
			dst = append(dst, '\\', '"')
		case c == '\\':
			dst = append(dst, '\\', '\\')
		case c == '\n':
			dst = append(dst, '\\', 'n')
		case c == '\r':
			dst = append(dst, '\\', 'r')
		case c == '\t':
			dst = append(dst, '\\', 't')
		case c < 0x20:
			dst = append(dst, '\\', 'u', '0', '0', hexDigits[c>>4], hexDigits[c&0xf])
		default:
			// UTF-8 바이트는 그대로 통과시킨다. 생성기는 유효한 UTF-8만 만든다
			// (원천 example이 UTF-8이다).
			dst = append(dst, c)
		}
	}
	return append(dst, '"')
}
