package confsync

// 장비의 유효 로그 유형 목록(S33·D9, ingest-config.md §4.15·§4.16): 스냅샷의 log_type_ids를 받아들이고, 없으면 옛 규칙으로
// 같은 결과를 내며, 겹침·모양이 틀리면 스냅샷 전체를 적용하지 않는다(IC-N9).

import (
	"strings"
	"testing"

	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
)

func listDevice(id int, code uint32, ip string, logTypeID any, list []any) map[string]any {
	d := map[string]any{"id": id, "tenant_id": 0, "site_id": 0, "name": "d", "device_type_code": code, "ident_mode": "ip",
		"match": map[string]any{"source_ips": []any{ip}}, "log_type_id": logTypeID, "timezone": nil, "enabled": true,
		"token_hashes": []any{}}
	if list != nil {
		d["log_type_ids"] = list
	}
	return d
}

func buildDevices(t *testing.T, devices ...any) (*Built, *Failure) {
	t.Helper()
	tables := catalog.Generated()
	cat, err := catalog.BuildFrom(tables)
	if err != nil {
		t.Fatal(err)
	}
	body := snapshotJSON(t, func(s map[string]any) { s["devices"] = devices })
	snap, f := Decode(body, 1<<20)
	if f != nil {
		return nil, f
	}
	return NewBase(tables, cat, nil).Build(snap, "go")
}

func code(t *testing.T, name string) uint32 {
	t.Helper()
	cat, _ := catalog.BuildFrom(catalog.Generated())
	c, ok := cat.DeviceTypeCode(name)
	if !ok {
		t.Fatalf("장비 유형 %s", name)
	}
	return c
}

// TestSnapshotLogTypeIDs: 새 칸이 있으면 그 목록을 쓰고 log_type_id·장비 유형 기본을 보지 않는다. 같은 목록의 장비는 표 하나를 함께 쓴다.
func TestSnapshotLogTypeIDs(t *testing.T) {
	ngfw, atp := code(t, "NGFW"), code(t, "ATP")
	built, f := buildDevices(t,
		// log_type_id가 다른 것을 가리켜도 목록이 이긴다
		listDevice(1, ngfw, "10.0.0.1", "dpx-csv-v3", []any{"xtg-syslog-csv-v1"}),
		listDevice(2, ngfw, "10.0.0.2", nil, []any{"xtg-syslog-csv-v1"}),
		// 빈 목록 = 로그 유형 없음(장비 유형 기본도 쓰지 않는다)
		listDevice(3, ngfw, "10.0.0.3", nil, []any{}),
		listDevice(4, atp, "10.0.0.4", nil, []any{"mds-csv-v3"}),
	)
	if f != nil {
		t.Fatal(f)
	}
	devs := built.State.Devices
	d1, d2, d3, d4 := devs.ByID(1), devs.ByID(2), devs.ByID(3), devs.ByID(4)
	if d1.Selector == nil || d1.Selector != d2.Selector || strings.Join(d1.Selector.OwnerIDs(), ",") != "xtg-syslog-csv-v1" {
		t.Fatalf("같은 목록의 장비가 표 하나를 쓰지 않거나 목록이 틀렸다: %v / %v", d1.LogTypeIDs, d2.LogTypeIDs)
	}
	if d3.Selector != nil || len(d3.LogTypeIDs) != 0 {
		t.Fatalf("빈 목록 장비: %+v", d3)
	}
	if d4.Selector.Formats() != 2 {
		t.Fatalf("ATP mds 묶음의 형식 칸 %d", d4.Selector.Formats())
	}
}

// TestSnapshotWithoutListUsesOldRule: log_type_ids가 없는 스냅샷(H40 전 server)은 옛 규칙(장비 → 장비 유형 기본)이다(§4.16).
func TestSnapshotWithoutListUsesOldRule(t *testing.T) {
	ngfw, atp, epp := code(t, "NGFW"), code(t, "ATP"), code(t, "EPP")
	built, f := buildDevices(t,
		listDevice(1, ngfw, "10.0.0.1", nil, nil),
		listDevice(2, ngfw, "10.0.0.2", "dpx-csv-v3", nil),
		listDevice(3, atp, "10.0.0.3", nil, nil),
		listDevice(4, epp, "10.0.0.4", nil, nil),
	)
	if f != nil {
		t.Fatal(f)
	}
	devs := built.State.Devices
	for id, want := range map[uint64]string{1: "xtg-syslog-csv-v1", 2: "dpx-csv-v3", 3: "mds-csv-v3"} {
		d := devs.ByID(id)
		if len(d.LogTypeIDs) != 1 || d.LogTypeIDs[0] != want || d.Selector == nil {
			t.Errorf("장비 %d: 목록 %v, 기대 [%s]", id, d.LogTypeIDs, want)
		}
	}
	if d := devs.ByID(4); d.Selector != nil {
		t.Errorf("EPP(콘텐츠 정의 없음)에 로그 유형이 생겼다: %v", d.LogTypeIDs)
	}
}

// TestSnapshotListRejects: 목록의 모양·상한·모르는 ID·겹침(R5)이면 스냅샷 전체를 적용하지 않는다(invalid_snapshot, 앞 판 유지).
func TestSnapshotListRejects(t *testing.T) {
	ngfw := code(t, "NGFW")
	many := make([]any, 33)
	for i := range many {
		many[i] = "x" + strings.Repeat("a", i+1)
	}
	cases := map[string]struct {
		list []any
		want string
	}{
		"겹침 R5-a(조건 없는 칸 둘)": {[]any{"xtg-syslog-csv-v1", "dpx-csv-v3"}, catalog.RuleTwoUnconditioned},
		"모르는 ID":             {[]any{"no-such-type"}, "이 판에 없다"},
		"두 번 나온다":            {[]any{"xtg-syslog-csv-v1", "xtg-syslog-csv-v1"}, "두 번"},
		"ID 모양":              {[]any{"-bad"}, "모양"},
		"33개":                {many, "상한"},
	}
	for name, tc := range cases {
		t.Run(name, func(t *testing.T) {
			_, f := buildDevices(t, listDevice(1, ngfw, "10.0.0.1", nil, tc.list))
			if f == nil || f.Reason != ReasonInvalid || !strings.Contains(f.Error(), tc.want) {
				t.Fatalf("%v, 기대 %s·%q", f, ReasonInvalid, tc.want)
			}
		})
	}
}
