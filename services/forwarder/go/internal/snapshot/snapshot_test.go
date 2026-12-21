package snapshot

import (
	"encoding/json"
	"strings"
	"testing"
)

// Build는 시험용: 본문 맵에 digest를 붙여 JSON을 만든다(server가 하는 일).
func build(t *testing.T, m map[string]any) []byte {
	t.Helper()
	delete(m, "digest")
	body, err := json.Marshal(m)
	if err != nil {
		t.Fatal(err)
	}
	d, err := Digest(body)
	if err != nil {
		t.Fatal(err)
	}
	m["digest"] = d
	body, err = json.Marshal(m)
	if err != nil {
		t.Fatal(err)
	}
	return body
}

func baseSnap() map[string]any {
	return map[string]any{
		"revision": 3, "created_at": "2026-12-21T00:00:00Z", "max_enabled_rules": 1,
		"rules": []any{map[string]any{
			"rule_id": 5, "tenant_id": 0, "name": "siem", "enabled": true, "stream": "received",
			"dest":  map[string]any{"host": "127.0.0.1", "port": 514, "protocol": "tcp", "tls": nil},
			"scope": nil, "format": map[string]any{"kind": "raw"}, "framing": "lf", "max_message_bytes": 65536, "catchup_max_eps": 0,
		}},
		"devices": []any{}, "device_types": []any{}, "log_type_fields": []any{},
		"future_field": "새 server가 더한 칸", // 같은 메이저에서 칸 추가는 허용한다
	}
}

func TestDecodeVerifiesDigest(t *testing.T) {
	body := build(t, baseSnap())
	s, f := Decode(body, DefaultMaxBytes)
	if f != nil {
		t.Fatalf("정상 스냅샷을 거절했다: %v", f)
	}
	if s.Revision != 3 || len(s.Rules) != 1 || s.Rules[0].RuleID != 5 {
		t.Fatalf("%+v", s)
	}
	tampered := strings.Replace(string(body), `"port":514`, `"port":515`, 1)
	if _, f := Decode([]byte(tampered), DefaultMaxBytes); f == nil || f.Reason != ReasonDigestMismatch {
		t.Fatalf("바뀐 본문을 받아들였다: %v", f)
	}
	if _, f := Decode(body, 10); f == nil || f.Reason != ReasonTooLarge {
		t.Fatalf("상한을 보지 않았다: %v", f)
	}
}

func TestDecodeChecksEnabledLimitAndDuplicates(t *testing.T) {
	m := baseSnap()
	rules := m["rules"].([]any)
	second := map[string]any{}
	for k, v := range rules[0].(map[string]any) {
		second[k] = v
	}
	second["rule_id"] = 6
	m["rules"] = append(rules, second)
	if _, f := Decode(build(t, m), DefaultMaxBytes); f == nil || f.Reason != ReasonInvalid || !strings.Contains(f.Detail, "상한") {
		t.Fatalf("켜진 규칙 상한(FW-D4)을 보지 않았다: %v", f)
	}
	second["rule_id"] = 5
	second["enabled"] = false
	if _, f := Decode(build(t, m), DefaultMaxBytes); f == nil || !strings.Contains(f.Detail, "두 번") {
		t.Fatalf("겹친 rule_id를 받아들였다: %v", f)
	}
}

func TestTLSStringHidesKey(t *testing.T) {
	key := "dev-not-a-real-key"
	s := TLS{ClientKeyPEM: &key}.String()
	if strings.Contains(s, key) {
		t.Fatal("키가 문자열에 나온다")
	}
}
