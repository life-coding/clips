package confsync

// 장비 유형 기본 로그 유형(ingest-config.md §4.3 2단계, IC-Q36 — S33 §5.2 #5).
//
// 왜 이 시험이 있나: ATP는 콘텐츠 정의가 둘(mds-csv-v3·mds-leef2-v1, 형식 묶음 mds)이라 ingest는 "정의가 하나일 때만 기본"
// 규칙으로 기본을 없앴고, server(ContentPack)는 첫 정의를 기본으로 보였다. 그래서 "장비 유형 기본"으로 등록한 ATP 장비의
// 본문을 ingest가 읽지 않았다. 두 쪽이 같은 규칙(형식 묶음은 한 단위, 단위가 하나면 그 묶음의 기본 정의)을 쓴다 —
// server 쪽 같은 표는 data-ingest-config ContentPackTest.builtinDefaultsMatchIngest다. 하나를 바꾸면 둘 다 바꾼다.

import (
	"bytes"
	"os"
	"path/filepath"
	"testing"

	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/parse"
)

// builtinDefaults는 내장 장비 유형 → 기본 로그 유형이다(빈 값 = 기본 없음). server 시험의 표와 같아야 한다.
var builtinDefaults = map[string]string{
	"NGFW": "xtg-syslog-csv-v1",
	"IPS":  "aips-leef2-v1",
	"DDOS": "dpx-csv-v3",
	"ATP":  "mds-csv-v3", // 형식 묶음 mds의 기본 정의(when 없음)
	"EPP":  "",           // 콘텐츠 정의가 없다
}

func TestBuiltinDeviceTypeDefaults(t *testing.T) {
	tables := catalog.Generated()
	cat, err := catalog.BuildFrom(tables)
	if err != nil {
		t.Fatal(err)
	}
	r := NewBase(tables, cat, nil).newResolver(cat, nil, nil)
	for name, want := range builtinDefaults {
		code, ok := cat.DeviceTypeCode(name)
		if !ok {
			t.Fatalf("장비 유형 %s가 없다", name)
		}
		id, p := r.DefaultLogType(code)
		if id != want {
			t.Errorf("%s 기본 로그 유형 %q, 기대 %q", name, id, want)
		}
		if (p != nil) != (want != "") {
			t.Errorf("%s 기본 파서 있음=%v", name, p != nil)
		}
	}
}

func goldenInput(t *testing.T, module string) []byte {
	t.Helper()
	b, err := os.ReadFile(filepath.Join("..", "..", "..", "..", "..", "schema", "golden", module, "input.txt"))
	if err != nil {
		t.Fatal(err)
	}
	return bytes.TrimRight(b, "\r\n")
}

// TestATPDeviceTypeDefaultReadsBody: log_type_id 없이 등록한 ATP 장비는 장비 유형 기본(mds 묶음)으로 본문을 읽는다 —
// CSV 탐지 로그와 LEEF 콜백 로그 모두(형식 묶음이 줄마다 고른다).
func TestATPDeviceTypeDefaultReadsBody(t *testing.T) {
	tables := catalog.Generated()
	cat, err := catalog.BuildFrom(tables)
	if err != nil {
		t.Fatal(err)
	}
	atp, _ := cat.DeviceTypeCode("ATP")
	body := snapshotJSON(t, func(s map[string]any) {
		s["devices"] = []any{map[string]any{"id": 7, "tenant_id": 0, "site_id": 0, "name": "mds", "device_type_code": atp,
			"ident_mode": "ip", "match": map[string]any{"source_ips": []any{"10.0.0.7"}}, "log_type_id": nil, "timezone": nil,
			"enabled": true, "token_hashes": []any{}}}
	})
	snap, f := Decode(body, 1<<20)
	if f != nil {
		t.Fatal(f)
	}
	built, f := NewBase(tables, cat, nil).Build(snap, "go")
	if f != nil {
		t.Fatal(f)
	}
	d := built.State.Devices.ByID(7)
	if d == nil || d.Selector == nil {
		t.Fatalf("ATP 장비에 로그 유형이 풀리지 않았다: %+v", d)
	}
	if len(d.LogTypeIDs) != 1 || d.LogTypeIDs[0] != builtinDefaults["ATP"] {
		t.Fatalf("로그 유형 %q", d.LogTypeIDs)
	}
	// 옛 규칙의 장비 유형 기본 = 그 장비 유형의 콘텐츠 정의 전부(형식 묶음 mds 하나 — 형식 칸 둘, D9 §5.2 #5).
	if d.Selector.Formats() != 2 {
		t.Fatalf("형식 칸 %d개, 기대 2(mds-leef2-v1, mds-csv-v3)", d.Selector.Formats())
	}
	p := parse.New(built.State.Catalog, 1<<20)
	src := &parse.Source{Selector: d.Selector, DeviceID: d.ID, DeviceType: d.DeviceType, RecvTimeUS: 1}
	for module, line := range map[string][]byte{"1001": goldenInput(t, "1001"), "vmCallback": goldenInput(t, "vmCallback")} {
		_, out := p.AppendRecord(nil, line, src)
		if out.Failed || out.Module == nil || out.Module.Key != module {
			t.Errorf("%s 줄을 읽지 못했다: %+v", module, out)
		}
	}
}
