// Package ingestapi는 spec/openapi/ingest.yaml(HTTP 수집 API v0)을 Go로 옮긴 것이다.
//
// **이 파일은 명세를 따라간다. 반대가 아니다.** 경로·상한·이름을 여기서 바꾸면
// 안 된다. 바꿔야 하면 spec/ 단독 PR을 먼저 올린다 (AGENTS.md §5.4).
// speccheck_test.go가 명세 파일과 대조한다.
//
// 보내는 쪽(internal/send)과 받는 흉내(internal/recv)가 함께 쓴다. 두 쪽이 같은
// 상수를 보므로 한쪽만 계약에서 벗어나는 일이 없다.
package ingestapi

import "time"

// Path는 원본 줄 수집 경로다 (ingest.yaml paths./api/v1/ingest/raw).
const Path = "/api/v1/ingest/raw"

// ContentType은 요청 본문 형식이다. 다른 형식은 415다.
const ContentType = "application/x-ndjson"

// EncodingGzip은 받는 유일한 Content-Encoding이다. 그 밖은 415다.
const EncodingGzip = "gzip"

// ProblemContentType은 오류 응답 본문 형식이다 (RFC 9457, common.yaml Problem).
const ProblemContentType = "application/problem+json"

// 상한 기본값 (ingest.yaml info.description "상한").
const (
	// DefaultMaxRequestBytes는 요청 본문 상한이다. 압축된 채로도, 푼 뒤에도 적용한다.
	// 설정 키 data.ingest.http.max_request_bytes.
	DefaultMaxRequestBytes = 8 << 20
	// DefaultMaxLines는 요청당 줄 수 상한이다. data.ingest.http.max_lines.
	DefaultMaxLines = 10000
	// DefaultMaxLineBytes는 JSON 줄 하나의 전체 바이트 상한이다(줄바꿈 제외).
	// 넘은 줄만 line_too_long으로 거절된다. data.ingest.http.max_line_bytes.
	DefaultMaxLineBytes = 256 << 10
)

// Limits는 수집 상한이다. 서버 설정값이라 대상마다 다를 수 있다.
//
// 0인 필드는 기본값이다. Normalize를 거친 값만 쓴다.
type Limits struct {
	MaxRequestBytes int
	MaxLines        int
	MaxLineBytes    int
}

// Normalize는 0인 필드를 기본값으로 채운 복사본을 돌려준다. 음수는 기본값으로 본다.
func (l Limits) Normalize() Limits {
	if l.MaxRequestBytes <= 0 {
		l.MaxRequestBytes = DefaultMaxRequestBytes
	}
	if l.MaxLines <= 0 {
		l.MaxLines = DefaultMaxLines
	}
	if l.MaxLineBytes <= 0 {
		l.MaxLineBytes = DefaultMaxLineBytes
	}
	return l
}

// 줄 거절 사유 (ingest.yaml IngestRejectReason의 examples).
//
// 열거가 아니다 — 서버는 같은 메이저 버전에서 값을 더할 수 있다. 클라이언트는
// 모르는 값을 "거절됨"으로만 다룬다.
const (
	ReasonInvalidJSON  = "invalid_json"
	ReasonNotAnObject  = "not_an_object"
	ReasonRawMissing   = "raw_missing"
	ReasonRawNotString = "raw_not_string"
	ReasonRawEmpty     = "raw_empty"
	ReasonLineTooLong  = "line_too_long"
)

// Reasons는 v0 서버가 쓰는 사유 전부다. logsink가 이 순서로 응답한다.
var Reasons = []string{
	ReasonInvalidJSON, ReasonNotAnObject, ReasonRawMissing,
	ReasonRawNotString, ReasonRawEmpty, ReasonLineTooLong,
}

// MaxRejectionLines는 IngestRejection.lines의 maxItems다.
const MaxRejectionLines = 10

// MaxRejections는 IngestResult.rejections의 maxItems다.
const MaxRejections = 64

// Rejection은 IngestRejection이다.
type Rejection struct {
	Reason string `json:"reason"`
	Count  int64  `json:"count"`
	Lines  []int  `json:"lines"`
}

// Result는 IngestResult다 (200 응답 본문).
//
// UnprocessedFromLine이 nil이면 끝까지 처리했다는 뜻이다(명세가 "생략"이라 했다).
type Result struct {
	Accepted            int64       `json:"accepted"`
	Rejected            int64       `json:"rejected"`
	Rejections          []Rejection `json:"rejections"`
	UnprocessedFromLine *int        `json:"unprocessed_from_line,omitempty"`
}

// Problem은 common.yaml Problem 중 이 API가 쓰는 멤버다.
type Problem struct {
	Type   string `json:"type"`
	Title  string `json:"title"`
	Status int    `json:"status"`
	Detail string `json:"detail,omitempty"`
}

// Problem 유형 (ingest.yaml 예시).
const (
	ProblemPayloadTooLarge = "urn:problem:data.ingest.payload-too-large"
	ProblemBackpressure    = "urn:problem:data.ingest.backpressure"
)

// 재시도 규칙 (ingest.yaml "역압과 클라이언트 재시도 규칙" 2).
const (
	// BackoffMin은 Retry-After가 없을 때 첫 대기다.
	BackoffMin = 1 * time.Second
	// BackoffMax는 Retry-After가 없을 때 대기의 상한이다.
	BackoffMax = 60 * time.Second
)
