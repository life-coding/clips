package confsync

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"strings"
	"testing"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
)

// TestCanonical는 RFC 8785의 정규화 규칙(멤버 순서, 문자열 이스케이프, 숫자 형식)을 본다. 기대값은 RFC 8785 §3.2.2·
// 부록 B의 예다. 비 ASCII 글자는 소스에서 이스케이프로만 적는다(편집기가 정규화를 바꾸지 않게).
func TestCanonical(t *testing.T) {
	cases := []struct{ in, want string }{
		{`{"b": 1, "a": [true, null, "x"], "€": 0}`, "{\"a\":[true,null,\"x\"],\"b\":1,\"€\":0}"},
		{`{"s": "\u000f\n\"\\/é"}`, "{\"s\":\"\\u000f\\n\\\"\\\\/é\"}"},
		{`{"n": [333333333.33333329, 1E30, 4.50, 2e-3, 0.000001, 1e-7, -0, 9007199254740991]}`,
			`{"n":[333333333.3333333,1e+30,4.5,0.002,0.000001,1e-7,0,9007199254740991]}`},
		// UTF-16 코드 단위 순: U+10000(서로게이트 D800...)은 U+FB33보다 앞이다(RFC 8785 §3.2.3 예의 요지).
		{`{"דּ": 1, "𐀀": 2}`, "{\"\U00010000\":2,\"דּ\":1}"},
	}
	for _, c := range cases {
		var v any
		dec := json.NewDecoder(strings.NewReader(c.in))
		dec.UseNumber()
		if err := dec.Decode(&v); err != nil {
			t.Fatal(err)
		}
		var buf bytes.Buffer
		if err := canonical(&buf, v); err != nil {
			t.Fatal(err)
		}
		if buf.String() != c.want {
			t.Errorf("%s\n -> %q\n 기대 %q", c.in, buf.String(), c.want)
		}
	}
}

// TestDigestIgnoresDigestMember: digest는 digest 멤버를 뺀 객체의 값이다. 공백·멤버 순서가 달라도 같다.
func TestDigestIgnoresDigestMember(t *testing.T) {
	a, err := Digest([]byte(`{"revision": 4, "digest": "x", "b": [1, 2]}`))
	if err != nil {
		t.Fatal(err)
	}
	b, _ := Digest([]byte(`{"b":[1,2],"revision":4}`))
	sum := sha256.Sum256([]byte(`{"b":[1,2],"revision":4}`))
	if a != b || a != hex.EncodeToString(sum[:]) {
		t.Fatalf("%s / %s", a, b)
	}
	for _, bad := range []string{`[]`, `{"a":1} {"b":2}`, `{"a": 1e999}`, `{`} {
		if _, err := Digest([]byte(bad)); err == nil {
			t.Errorf("%s를 받았다", bad)
		}
	}
}

func snapshotJSON(t *testing.T, mutate func(map[string]any)) []byte {
	t.Helper()
	s := map[string]any{"revision": 4, "content_schema_version": schemagen.SchemaVersion, "created_at": "2026-12-07T00:00:00Z",
		"listeners": []any{}, "devices": []any{}, "device_types": []any{}, "log_types": []any{}}
	if mutate != nil {
		mutate(s)
	}
	body, _ := json.Marshal(s)
	d, err := Digest(body)
	if err != nil {
		t.Fatal(err)
	}
	s["digest"] = d
	body, _ = json.Marshal(s)
	return body
}

// TestDecodeRejects: 크기·모양·상한·무결성을 어긴 스냅샷은 이유와 함께 거절한다. 모양이 틀려도 보고용 리비전은 읽는다.
func TestDecodeRejects(t *testing.T) {
	ok := snapshotJSON(t, nil)
	if _, f := Decode(ok, 1<<20); f != nil {
		t.Fatalf("정상 스냅샷 거절: %v", f)
	}
	if _, f := Decode(ok, 10); f == nil || f.Reason != ReasonTooLarge {
		t.Fatalf("크기 %v", f)
	}
	listeners := make([]any, 33)
	for i := range listeners {
		listeners[i] = map[string]any{"id": "l" + string(rune('a'+i%26)) + string(rune('a'+i/26)), "name": "", "protocol": "udp",
			"bind": "", "port": 1000 + i, "enabled": true}
	}
	cases := map[string]func(map[string]any){
		"missing":   func(s map[string]any) { delete(s, "devices") },
		"unknown":   func(s map[string]any) { s["x"] = 1 },
		"rev-range": func(s map[string]any) { s["revision"] = int64(1) << 33 },
		"listeners": func(s map[string]any) { s["listeners"] = listeners },
		"listener-id": func(s map[string]any) {
			s["listeners"] = []any{map[string]any{"id": "../x", "name": "", "protocol": "udp", "bind": "", "port": 1, "enabled": true}}
		},
		"builtin-type": func(s map[string]any) {
			s["device_types"] = []any{map[string]any{"code": 5, "name": "X", "retired": false, "default_log_type_id": nil}}
		},
		"log-type-id": func(s map[string]any) {
			s["log_types"] = []any{map[string]any{"log_type_id": "../x", "version": 1, "name": "", "parser": map[string]any{},
				"log_schema": map[string]any{}, "mappings": []any{map[string]any{}}, "field_ids": map[string]any{}, "module_ids": map[string]any{}}}
		},
	}
	for name, m := range cases {
		snap, f := Decode(snapshotJSON(t, m), 1<<30)
		if f == nil || f.Reason != ReasonInvalid {
			t.Errorf("%s: %v", name, f)
		}
		if name != "rev-range" && (snap == nil || snap.Revision != 4) {
			t.Errorf("%s: 보고용 리비전을 읽지 못했다 %+v", name, snap)
		}
	}
	tampered := bytes.Replace(ok, []byte(`"revision":4`), []byte(`"revision":5`), 1)
	if snap, f := Decode(tampered, 1<<20); f == nil || f.Reason != ReasonDigestMismatch || snap.Revision != 5 {
		t.Fatalf("digest %v", f)
	}
}

// TestBuildInstanceAndDefaults: 다른 인스턴스용·꺼진 리스너는 열지 않고, 장비 유형의 기본 로그 유형(콘텐츠 파서)을 푼다.
// enabled=false 장비도 식별·저장한다(lead 결정 2026-12-07: 끊김 알림만 끈다).
func TestBuildInstanceAndDefaults(t *testing.T) {
	tables := catalog.Generated()
	cat, err := catalog.BuildFrom(tables)
	if err != nil {
		t.Fatal(err)
	}
	base := NewBase(tables, cat, nil)
	body := snapshotJSON(t, func(s map[string]any) {
		s["listeners"] = []any{
			map[string]any{"id": "a", "name": "a", "protocol": "udp", "bind": "", "port": 5514, "enabled": true},
			map[string]any{"id": "b", "name": "b", "protocol": "udp", "bind": "", "port": 5515, "enabled": false},
			map[string]any{"id": "c", "name": "c", "protocol": "udp", "bind": "", "port": 5516, "enabled": true, "target_instance": "java"},
			map[string]any{"id": "d", "name": "d", "protocol": "udp", "bind": "", "port": 5517, "enabled": true, "target_instance": "go"},
		}
		s["devices"] = []any{map[string]any{"id": 1, "tenant_id": 0, "site_id": 0, "name": "fw", "device_type_code": 1,
			"ident_mode": "ip", "match": map[string]any{"source_ips": []any{"10.0.0.1"}}, "log_type_id": nil, "timezone": "Asia/Seoul",
			"enabled": false, "token_hashes": []any{}}}
	})
	snap, f := Decode(body, 1<<20)
	if f != nil {
		t.Fatal(f)
	}
	built, f := base.Build(snap, "go")
	if f != nil {
		t.Fatal(f)
	}
	var ids []string
	for _, l := range built.Listeners {
		ids = append(ids, l.ID)
	}
	if strings.Join(ids, ",") != "a,d" {
		t.Fatalf("열 리스너 %v", ids)
	}
	d := built.State.Devices.ByID(1)
	if len(d.LogTypeIDs) != 1 || d.LogTypeIDs[0] != "xtg-syslog-csv-v1" || d.Selector == nil || d.TZ == nil || d.Enabled {
		t.Fatalf("장비 %+v", d)
	}
	if built.State.Revision != 4 || built.State.Catalog.SchemaVersion != 4 || built.ContentMismatch {
		t.Fatalf("판 %d / %d, 콘텐츠 불일치 %v", built.State.Revision, built.State.Catalog.SchemaVersion, built.ContentMismatch)
	}
}
