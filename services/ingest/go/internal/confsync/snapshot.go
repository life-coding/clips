// Package confsync는 server의 설정 스냅샷을 가져와 검증·컴파일하고 배치 경계에서 바꿔 끼운다
// (docs/spec/ingest-config.md §4.5~§4.7, spec/openapi/ingest-config.yaml, IC-R12~R14, IC-N7~N9, IC-D6).
//
//	기동: 콘텐츠 팩(바닥) → server 최신 스냅샷 → 없으면 로컬에 남긴 마지막 스냅샷 → 없으면 설정 파일 씨앗
//	평상시: GET /internal/config/snapshot?since=<적용 리비전>&wait=30 (long-poll) → 검증·컴파일 → 표 교체 → 리스너 차이
//	        → 로컬 저장 → POST /internal/config/applied
//
// 스냅샷은 통째로 적용하거나 하지 않는다. 하나라도 틀리면 앞 판을 그대로 두고 이유를 보고한다(IC-N9).
package confsync

import (
	"bytes"
	"encoding/json"
	"fmt"
	"strings"

	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/config"
	"github.com/life-coding/clips/services/ingest/go/internal/devtable"
	"github.com/life-coding/clips/services/ingest/go/internal/mapcompile"
)

// 실패 분류(ConfigApplyReport.reason).
const (
	ReasonDigestMismatch  = "digest_mismatch"
	ReasonTooLarge        = "snapshot_too_large"
	ReasonInvalid         = "invalid_snapshot"
	ReasonCompileFailed   = "compile_failed"
	ReasonContentMismatch = "content_mismatch"
	ReasonInternal        = "internal"
)

// 상한 (ingest-config.yaml "상한").
const (
	maxListeners   = 32
	maxDeviceTypes = 1000
	maxLogTypes    = mapcompile.MaxActiveBundles
	maxProblems    = 100
)

// Snapshot은 ConfigSnapshot이다.
type Snapshot struct {
	Revision             uint64       `json:"revision"`
	ContentSchemaVersion uint64       `json:"content_schema_version"`
	CreatedAt            string       `json:"created_at"`
	Listeners            []Listener   `json:"listeners"`
	Devices              []Device     `json:"devices"`
	DeviceTypes          []DeviceType `json:"device_types"`
	LogTypes             []LogType    `json:"log_types"`
	Digest               string       `json:"digest"`
}

// Listener는 SnapshotListener다.
type Listener struct {
	ID              string  `json:"id"`
	Name            string  `json:"name"`
	Protocol        string  `json:"protocol"`
	Bind            string  `json:"bind"`
	Port            int     `json:"port"`
	TLSProfile      *string `json:"tls_profile"`
	RecvBufferBytes *int64  `json:"recv_buffer_bytes"`
	Enabled         bool    `json:"enabled"`
	TargetInstance  *string `json:"target_instance"`
}

// Device는 SnapshotDevice다.
type Device struct {
	ID             uint64      `json:"id"`
	TenantID       uint32      `json:"tenant_id"`
	SiteID         uint32      `json:"site_id"`
	Name           string      `json:"name"`
	DeviceTypeCode uint32      `json:"device_type_code"`
	IdentMode      string      `json:"ident_mode"`
	Match          MatchKeys   `json:"match"`
	LogTypeID      *string     `json:"log_type_id"`
	// LogTypeIDs는 유효 로그 유형 목록이다(S33). nil이면 칸이 없는 옛 스냅샷 — 옛 규칙(log_type_id → 장비 유형 기본)이다.
	LogTypeIDs *[]string `json:"log_type_ids"`
	Timezone   *string   `json:"timezone"`
	Enabled        bool        `json:"enabled"`
	TokenHashes    []TokenHash `json:"token_hashes"`
}

// MatchKeys는 device-registry.yaml MatchKeys다.
type MatchKeys struct {
	SourceIPs      []string `json:"source_ips"`
	Hostnames      []string `json:"hostnames"`
	HeaderIDs      []string `json:"header_ids"`
	AllowedSources []string `json:"allowed_sources"`
}

// TokenHash는 활성 HTTP 토큰 하나의 해시다.
type TokenHash struct {
	ID     string `json:"id"`
	SHA256 string `json:"sha256"`
}

// DeviceType은 SnapshotDeviceType이다(사용자 정의, 코드 1000+).
type DeviceType struct {
	Code             uint32  `json:"code"`
	Name             string  `json:"name"`
	Retired          bool    `json:"retired"`
	DefaultLogTypeID *string `json:"default_log_type_id"`
	OcsfDeviceTypeID *int64  `json:"ocsf_device_type_id"`
}

// LogType은 LogTypeBundle이다(D3 mapcompile.Bundle의 전송 모양).
type LogType struct {
	LogTypeID    string            `json:"log_type_id"`
	Version      int64             `json:"version"`
	Name         string            `json:"name"`
	Parser       json.RawMessage   `json:"parser"`
	LogSchema    json.RawMessage   `json:"log_schema"`
	Mappings     []json.RawMessage `json:"mappings"`
	Dictionaries []json.RawMessage `json:"dictionaries"`
	FieldIDs     json.RawMessage   `json:"field_ids"`
	ModuleIDs    json.RawMessage   `json:"module_ids"`
}

// Problem은 사람이 읽는 이유 하나다(ConfigApplyReport.problems).
type Problem struct {
	Where  string `json:"where,omitempty"`
	Reason string `json:"reason"`
}

// Failure는 적용하지 못한 이유다.
type Failure struct {
	Reason   string
	Problems []Problem
}

func (f *Failure) Error() string {
	if len(f.Problems) == 0 {
		return f.Reason
	}
	var b strings.Builder
	b.WriteString(f.Reason)
	for i, p := range f.Problems {
		if i == 3 {
			fmt.Fprintf(&b, " 외 %d건", len(f.Problems)-3)
			break
		}
		b.WriteString("; ")
		if p.Where != "" {
			b.WriteString(p.Where)
			b.WriteString(": ")
		}
		b.WriteString(p.Reason)
	}
	return b.String()
}

func fail(reason string, problems ...Problem) *Failure {
	if len(problems) > maxProblems {
		problems = problems[:maxProblems]
	}
	for i := range problems {
		problems[i].Where = clipN(problems[i].Where, 256)
		problems[i].Reason = clipN(problems[i].Reason, 512)
	}
	return &Failure{Reason: reason, Problems: problems}
}

func clipN(s string, n int) string {
	if len(s) <= n {
		return s
	}
	// UTF-8 글자 중간에서 자르지 않는다.
	for n > 0 && s[n]&0xC0 == 0x80 {
		n--
	}
	return s[:n]
}

var requiredTop = []string{"revision", "content_schema_version", "created_at", "listeners", "devices", "device_types", "log_types", "digest"}

// Decode는 본문을 읽고 모양·상한·무결성을 본다. 컴파일은 하지 않는다. maxBytes는 호출자가 이미 읽을 때 묶었지만 다시 본다.
// 실패(f != nil)여도 모양을 읽었으면 스냅샷을 함께 돌려준다 — 리비전 번호만 믿고 쓴다(보고용).
func Decode(body []byte, maxBytes int64) (*Snapshot, *Failure) {
	if int64(len(body)) > maxBytes {
		return nil, fail(ReasonTooLarge, Problem{Reason: fmt.Sprintf("본문 %d바이트가 상한 %d를 넘는다", len(body), maxBytes)})
	}
	var top map[string]json.RawMessage
	if err := json.Unmarshal(body, &top); err != nil {
		return nil, fail(ReasonInvalid, Problem{Reason: "JSON 객체가 아니다: " + err.Error()})
	}
	// 보고에 적을 리비전만 먼저 읽는다(모양이 틀려도 어느 판이 실패했는지 server가 알게).
	peek := &Snapshot{}
	_ = json.Unmarshal(top["revision"], &peek.Revision) //nolint:errcheck // 못 읽으면 0이다
	var ps []Problem
	for _, k := range requiredTop {
		if _, ok := top[k]; !ok {
			ps = append(ps, Problem{Where: k, Reason: "필수 칸이 없다"})
		}
	}
	if len(ps) > 0 {
		return peek, fail(ReasonInvalid, ps...)
	}
	var s Snapshot
	dec := json.NewDecoder(bytes.NewReader(body))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&s); err != nil {
		return peek, fail(ReasonInvalid, Problem{Reason: "스냅샷 모양이 맞지 않다: " + err.Error()})
	}
	// 여기부터는 모양은 읽었다 — 실패해도 스냅샷을 함께 돌려준다(보고에 리비전을 적으려고). 호출자는 f가 nil일 때만 쓴다.
	digest, err := Digest(body)
	if err != nil {
		return &s, fail(ReasonInvalid, Problem{Where: "digest", Reason: err.Error()})
	}
	if digest != s.Digest {
		return &s, fail(ReasonDigestMismatch, Problem{Where: "digest", Reason: "다시 계산한 값과 다르다"})
	}
	if f := s.validate(); f != nil {
		return &s, f
	}
	return &s, nil
}

// validate는 모양·상한을 본다(server가 저장할 때 강제한 것을 다시 본다, ingest-config.yaml "상한").
func (s *Snapshot) validate() *Failure {
	var ps []Problem
	add := func(where, format string, args ...any) {
		ps = append(ps, Problem{Where: where, Reason: fmt.Sprintf(format, args...)})
	}
	if s.Revision > 1<<32-1 {
		// 레코드의 schema_version(uint32)에 리비전을 적는다(§4.5 리비전 규칙).
		add("revision", "리비전 %d가 레코드 schema_version(uint32)에 들어가지 않는다", s.Revision)
	}
	if len(s.Listeners) > maxListeners {
		add("listeners", "%d개가 상한 %d를 넘는다", len(s.Listeners), maxListeners)
	}
	if len(s.Devices) > devtable.MaxDevices {
		add("devices", "%d대가 상한 %d를 넘는다", len(s.Devices), devtable.MaxDevices)
	}
	if len(s.DeviceTypes) > maxDeviceTypes {
		add("device_types", "%d개가 상한 %d를 넘는다", len(s.DeviceTypes), maxDeviceTypes)
	}
	if len(s.LogTypes) > maxLogTypes {
		add("log_types", "%d개가 상한 %d를 넘는다", len(s.LogTypes), maxLogTypes)
	}
	ids := map[string]bool{}
	for i, l := range s.Listeners {
		w := fmt.Sprintf("listeners[%d]", i)
		if !config.ValidListenerID(l.ID) {
			add(w, "id 모양이 맞지 않다")
		} else if ids[l.ID] {
			add(w, "id %s가 겹친다", l.ID)
		}
		ids[l.ID] = true
		switch l.Protocol {
		case "udp", "tcp", "tls", "http":
		default:
			add(w, "모르는 protocol %q", clip(l.Protocol))
		}
		if l.Port < 1 || l.Port > 65535 {
			add(w, "port %d", l.Port)
		}
		if len(l.Name) > 64 || len(l.Bind) > 64 {
			add(w, "name·bind는 64바이트 이하다")
		}
		if l.RecvBufferBytes != nil && (*l.RecvBufferBytes < 0 || *l.RecvBufferBytes > 1<<28) {
			add(w, "recv_buffer_bytes 범위 밖")
		}
	}
	for i, d := range s.Devices {
		w := fmt.Sprintf("devices[%d]", i)
		if len(d.TokenHashes) > devtable.MaxTokens {
			add(w, "토큰 %d개가 상한 %d를 넘는다", len(d.TokenHashes), devtable.MaxTokens)
		}
		if d.LogTypeIDs != nil {
			checkList(*d.LogTypeIDs, w, add)
		}
	}
	codes := map[uint32]bool{}
	for i, t := range s.DeviceTypes {
		w := fmt.Sprintf("device_types[%d]", i)
		if t.Code < 1000 {
			add(w, "사용자 정의 장비 유형 코드는 1000 이상이다")
		}
		if codes[t.Code] {
			add(w, "코드 %d가 겹친다", t.Code)
		}
		codes[t.Code] = true
		if t.Name == "" || len(t.Name) > 32 {
			add(w, "이름은 1~32바이트다")
		}
	}
	lts := map[string]bool{}
	for i, lt := range s.LogTypes {
		w := fmt.Sprintf("log_types[%d]", i)
		if !validLogTypeID(lt.LogTypeID) {
			add(w, "log_type_id 모양이 맞지 않다")
		} else if lts[lt.LogTypeID] {
			add(w, "log_type_id %s가 겹친다", lt.LogTypeID)
		}
		lts[lt.LogTypeID] = true
		if len(lt.Mappings) == 0 || len(lt.Mappings) > mapcompile.MaxModulesPerBundle {
			add(w, "mappings는 1~%d개다", mapcompile.MaxModulesPerBundle)
		}
	}
	if len(ps) > 0 {
		return fail(ReasonInvalid, ps...)
	}
	return nil
}

// checkList는 유효 목록의 모양을 본다(S33): ID 모양(LogTypeRef), 유일, 상한 32(IC-N17). 모르는 ID·겹침(§4.12 R5)은
// 컴파일한 표로 고르기 표를 만들 때 본다.
func checkList(ids []string, where string, add func(where, format string, args ...any)) {
	if len(ids) > catalog.MaxListLogTypes {
		add(where+".log_type_ids", "%d개가 상한 %d를 넘는다", len(ids), catalog.MaxListLogTypes)
		return
	}
	seen := make(map[string]bool, len(ids))
	for j, id := range ids {
		switch {
		case !validLogTypeID(id):
			add(fmt.Sprintf("%s.log_type_ids[%d]", where, j), "로그 유형 ID 모양이 맞지 않다")
		case seen[id]:
			add(fmt.Sprintf("%s.log_type_ids[%d]", where, j), "로그 유형 %s가 두 번 나온다", id)
		}
		seen[id] = true
	}
}

// validLogTypeID는 ^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$ 이다(device-registry.yaml LogTypeRef).
func validLogTypeID(s string) bool {
	if len(s) == 0 || len(s) > 64 {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		alnum := c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9'
		if !alnum && (i == 0 || (c != '_' && c != '.' && c != '-')) {
			return false
		}
	}
	return true
}
