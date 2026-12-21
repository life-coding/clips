package scope

import (
	"errors"
	"testing"

	"google.golang.org/protobuf/proto"

	jv1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"github.com/life-coding/clips/services/forwarder/go/internal/record"
)

func view(t *testing.T, rec *jv1.JournalRecord) *record.View {
	t.Helper()
	b, err := proto.Marshal(rec)
	if err != nil {
		t.Fatal(err)
	}
	var v record.View
	if err := v.Parse(b); err != nil {
		t.Fatal(err)
	}
	return &v
}

func fwRecord() *jv1.JournalRecord {
	return &jv1.JournalRecord{
		EventTimeUs: 1_766_000_000_000_000, TenantId: 0, DeviceId: 12, DeviceType: 1, ModuleId: 1001,
		Raw: []byte("raw"),
		Fields: []*jv1.Field{
			{FieldId: 9, Value: &jv1.Field_Str{Str: "Deny"}},             // action (ci)
			{FieldId: 10, Value: &jv1.Field_I64{I64: 4}},                 // severity
			{FieldId: 11, Value: &jv1.Field_Ip{Ip: []byte{10, 1, 2, 3}}}, // src_ip
			{FieldId: 15, Value: &jv1.Field_I64{I64: 443}},               // dst_port
			{FieldId: 13, Value: &jv1.Field_Str{Str: "kr"}},              // src_country (cs + upper_ascii)
			{FieldId: 22, Value: &jv1.Field_Str{Str: "AbC"}},             // session_id (cs)
			{FieldId: 7000, Value: &jv1.Field_F64{F64: 42.5}},            // cpu_usage
			{FieldId: 7009, Value: &jv1.Field_B{B: true}},                // summary
			{FieldId: 900001, Value: &jv1.Field_Str{Str: "UserVal"}},     // 사용자 필드
			{FieldId: 900002, Value: &jv1.Field_StrList{StrList: &jv1.StringList{Values: []string{"x", "Y"}}}},
		},
	}
}

func compile(t *testing.T, js string) *Filter {
	t.Helper()
	f, err := Compile([]byte(js), NewNames(map[string]uint32{"my_field": 900001, "my_list": 900002}))
	if err != nil {
		t.Fatalf("%s: %v", js, err)
	}
	return f
}

func TestEval(t *testing.T) {
	v := view(t, fwRecord())
	cases := []struct {
		js   string
		want bool
	}{
		{`null`, true},
		{`{"op":"in","field":"device_id","values":[{"type":"int64","value":12},{"type":"int64","value":13}]}`, true},
		{`{"op":"in","field":"device_type","values":[{"type":"int64","value":4}]}`, false},
		{`{"op":"eq","field":"module_id","value":{"type":"int64","value":1001}}`, true},
		{`{"op":"eq","field":"action","value":{"type":"string","value":"deny"}}`, true},     // ci
		{`{"op":"eq","field":"session_id","value":{"type":"string","value":"abc"}}`, false}, // cs
		{`{"op":"eq","field":"src_country","value":{"type":"country","value":"KR"}}`, true}, // upper_ascii
		{`{"op":"ne","field":"action","value":{"type":"string","value":"allow"}}`, true},
		{`{"op":"ne","field":"user","value":{"type":"string","value":"x"}}`, false}, // 3.1 값 없으면 ne도 거짓
		{`{"op":"not","node":{"op":"eq","field":"user","value":{"type":"string","value":"x"}}}`, true},
		{`{"op":"gte","field":"severity","value":{"type":"int64","value":4}}`, true},
		{`{"op":"gt","field":"severity","value":{"type":"int64","value":4}}`, false},
		{`{"op":"range","field":"dst_port","from":{"type":"int64","value":1},"to":{"type":"int64","value":443}}`, false}, // [from,to)
		{`{"op":"range","field":"dst_port","from":{"type":"int64","value":1},"to":{"type":"int64","value":443},"include_to":true}`, true},
		{`{"op":"eq","field":"src_ip","value":{"type":"ip","value":"10.1.2.3"}}`, true},
		{`{"op":"eq","field":"src_ip","value":{"type":"ip","value":"::ffff:10.1.2.3"}}`, false}, // 3.7
		{`{"op":"range","field":"src_ip","from":{"type":"ip","value":"10.0.0.0"},"to":{"type":"ip","value":"10.255.255.255"},"include_to":true}`, true},
		{`{"op":"in","field":"src_ip","values":[{"type":"ip","value":"1.1.1.1"},{"type":"ip","value":"10.1.2.3"}]}`, true},
		{`{"op":"gt","field":"cpu_usage","value":{"type":"double","value":40}}`, true},
		{`{"op":"eq","field":"summary","value":{"type":"bool","value":true}}`, true},
		{`{"op":"exists","field":"user"}`, false},
		{`{"op":"exists","field":"src_ip"}`, true},
		{`{"op":"exists","field":"device_id"}`, true},
		{`{"op":"eq","field":"my_field","value":{"type":"string","value":"userval"}}`, true}, // 사용자 필드: string 기본 ci
		{`{"op":"in","field":"my_list","values":[{"type":"string","value":"y"}]}`, true},     // 목록: 원소 하나라도
		{`{"op":"gte","field":"event_time","value":{"type":"timestamp","value":"2025-12-17T00:00:00Z"}}`, true},
		{`{"op":"and","nodes":[{"op":"eq","field":"device_type","value":{"type":"int64","value":1}},{"op":"or","nodes":[{"op":"eq","field":"dst_port","value":{"type":"int64","value":22}},{"op":"eq","field":"dst_port","value":{"type":"int64","value":443}}]}]}`, true},
		{`{"op":"eq","field":"dst_port","value":{"type":"string","value":"443"}}`, false}, // 타입이 다르면 거짓
		// cidr(README §3.8, FW-D8): src_ip = 10.1.2.3
		{`{"op":"eq","field":"src_ip","value":{"type":"cidr","value":"10.0.0.0/8"}}`, true},
		{`{"op":"eq","field":"src_ip","value":{"type":"cidr","value":"10.9.9.9/8"}}`, true}, // 3.52 호스트 비트는 0으로
		{`{"op":"eq","field":"src_ip","value":{"type":"cidr","value":"10.1.2.3/32"}}`, true},
		{`{"op":"eq","field":"src_ip","value":{"type":"cidr","value":"10.1.2.4/32"}}`, false},
		{`{"op":"eq","field":"src_ip","value":{"type":"cidr","value":"192.168.0.0/16"}}`, false},
		{`{"op":"eq","field":"src_ip","value":{"type":"cidr","value":"0.0.0.0/0"}}`, true},
		{`{"op":"eq","field":"src_ip","value":{"type":"cidr","value":"::/0"}}`, false},               // 3.51 체계가 다르다
		{`{"op":"eq","field":"src_ip","value":{"type":"cidr","value":"::ffff:10.0.0.0/104"}}`, false}, // 3.51 IPv4-mapped는 IPv6 대역
		{`{"op":"ne","field":"src_ip","value":{"type":"cidr","value":"192.168.0.0/16"}}`, true},
		{`{"op":"ne","field":"src_ip","value":{"type":"cidr","value":"10.0.0.0/8"}}`, false},
		{`{"op":"ne","field":"dst_ip","value":{"type":"cidr","value":"10.0.0.0/8"}}`, false}, // 3.2 값이 없으면 거짓
		{`{"op":"in","field":"src_ip","values":[{"type":"cidr","value":"172.16.0.0/12"},{"type":"cidr","value":"10.1.0.0/16"}]}`, true},
		{`{"op":"in","field":"src_ip","values":[{"type":"cidr","value":"172.16.0.0/12"},{"type":"cidr","value":"2001:db8::/32"}]}`, false},
		{`{"op":"not","node":{"op":"eq","field":"src_ip","value":{"type":"cidr","value":"10.0.0.0/8"}}}`, false},
	}
	for _, c := range cases {
		if got := compile(t, c.js).Eval(v); got != c.want {
			t.Errorf("%s: got %v want %v", c.js, got, c.want)
		}
	}
}

func TestCompileRejects(t *testing.T) {
	bad := []string{
		`{"op":"regex","field":"user","pattern":"a.*"}`,
		`{"op":"wildcard","field":"user","pattern":"a*"}`,
		`{"op":"contains","field":"user","value":"a"}`,
		`{"op":"eq","field":"nope_field","value":{"type":"int64","value":1}}`,
		// cidr(README §3.8·4.20): ip 필드에만, eq·ne·in만, in 값은 모두 cidr, 모양이 맞아야 한다
		`{"op":"eq","field":"dst_port","value":{"type":"cidr","value":"10.0.0.0/8"}}`,
		`{"op":"eq","field":"device_id","value":{"type":"cidr","value":"10.0.0.0/8"}}`,
		`{"op":"gt","field":"src_ip","value":{"type":"cidr","value":"10.0.0.0/8"}}`,
		`{"op":"range","field":"src_ip","from":{"type":"cidr","value":"10.0.0.0/8"}}`,
		`{"op":"in","field":"src_ip","values":[{"type":"cidr","value":"10.0.0.0/8"},{"type":"ip","value":"1.1.1.1"}]}`,
		`{"op":"eq","field":"src_ip","value":{"type":"cidr","value":"10.0.0.0"}}`,
		`{"op":"eq","field":"src_ip","value":{"type":"cidr","value":"10.0.0.0/33"}}`,
		`{"op":"eq","field":"src_ip","value":{"type":"cidr","value":"fe80::%eth0/64"}}`,
		`{"op":"eq","field":"src_ip","value":{"type":"cidr","value":10}}`,
		`{"op":"in","field":"dst_port","values":[{"type":"int64","value":1},{"type":"string","value":"x"}]}`,
		`{"op":"eq","field":"device_id","value":{"type":"string","value":"12"}}`,
		`{"op":"lt","field":"summary","value":{"type":"bool","value":true}}`,
		`{"op":"eq","field":"user","value":{"type":"string","value":"x"},"extra":1}`,
		`{"op":"and","nodes":[]}`,
	}
	for _, js := range bad {
		if _, err := Compile([]byte(js), nil); !errors.Is(err, ErrUnsupported) {
			t.Errorf("%s: 거절하지 않았다 (%v)", js, err)
		}
	}
	// 노드 상한
	js := `{"op":"or","nodes":[`
	for i := range MaxNodes {
		if i > 0 {
			js += ","
		}
		js += `{"op":"exists","field":"user"}`
	}
	js += `]}`
	if _, err := Compile([]byte(js), nil); !errors.Is(err, ErrUnsupported) {
		t.Errorf("노드 %d개 초과를 받아들였다", MaxNodes)
	}
}

func TestEvalDoesNotAllocate(t *testing.T) {
	v := view(t, fwRecord())
	f := compile(t, `{"op":"and","nodes":[
		{"op":"in","field":"device_type","values":[{"type":"int64","value":1}]},
		{"op":"in","field":"action","values":[{"type":"string","value":"DENY"},{"type":"string","value":"drop"}]},
		{"op":"range","field":"src_ip","from":{"type":"ip","value":"10.0.0.0"}},
		{"op":"in","field":"src_ip","values":[{"type":"cidr","value":"172.16.0.0/12"},{"type":"cidr","value":"10.0.0.0/8"}]},
		{"op":"gt","field":"cpu_usage","value":{"type":"double","value":1}},
		{"op":"eq","field":"src_country","value":{"type":"country","value":"KR"}}]}`)
	if !f.Eval(v) {
		t.Fatal("맞아야 한다")
	}
	allocs := testing.AllocsPerRun(200, func() { _ = f.Eval(v) })
	if allocs != 0 {
		t.Fatalf("Eval이 할당한다: %v", allocs)
	}
}

// IPv6 값과 IPv4-mapped 값(16바이트로 저장)은 IPv6 대역에만 맞는다(README §3.51).
func TestCIDRIPv6(t *testing.T) {
	rec := fwRecord()
	mapped := []byte{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff, 10, 1, 2, 3}
	v6 := []byte{0x20, 0x01, 0x0d, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1}
	rec.Fields = append(rec.Fields,
		&jv1.Field{FieldId: 14, Value: &jv1.Field_Ip{Ip: v6}},     // dst_ip 2001:db8::1
		&jv1.Field{FieldId: 1006, Value: &jv1.Field_Ip{Ip: mapped}}, // nat_src_ip ::ffff:10.1.2.3
	)
	v := view(t, rec)
	cases := []struct {
		js   string
		want bool
	}{
		{`{"op":"eq","field":"dst_ip","value":{"type":"cidr","value":"2001:db8::/32"}}`, true},
		{`{"op":"eq","field":"dst_ip","value":{"type":"cidr","value":"2001:db9::/32"}}`, false},
		{`{"op":"eq","field":"dst_ip","value":{"type":"cidr","value":"::/0"}}`, true},
		{`{"op":"eq","field":"dst_ip","value":{"type":"cidr","value":"0.0.0.0/0"}}`, false},
		{`{"op":"eq","field":"nat_src_ip","value":{"type":"cidr","value":"10.0.0.0/8"}}`, false},
		{`{"op":"eq","field":"nat_src_ip","value":{"type":"cidr","value":"::ffff:10.0.0.0/104"}}`, true},
		{`{"op":"eq","field":"nat_src_ip","value":{"type":"cidr","value":"::ffff:10.0.0.0/120"}}`, false},
	}
	for _, c := range cases {
		if got := compile(t, c.js).Eval(v); got != c.want {
			t.Errorf("%s: got %v want %v", c.js, got, c.want)
		}
	}
}
