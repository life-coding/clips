package clickhouse

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

func repoRoot(t testing.TB) string {
	t.Helper()
	dir, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	for {
		if _, err := os.Stat(filepath.Join(dir, "go.work")); err == nil {
			return dir
		}
		parent := filepath.Dir(dir)
		if parent == dir {
			t.Fatal("저장소 루트를 찾지 못했다")
		}
		dir = parent
	}
}

type ledger struct {
	DeviceMaps []struct {
		Column string `json:"column"`
	} `json:"device_maps"`
	DeviceKeyMaps struct {
		String     string `json:"string"`
		StringList string `json:"string_list"`
	} `json:"device_key_maps"`
	DeviceFields []struct {
		ModuleID   uint32 `json:"module_id"`
		FieldID    uint32 `json:"field_id"`
		RawFieldID uint32 `json:"raw_field_id"`
		QueryName  string `json:"query_name"`
		SourceName string `json:"source_name"`
		Key        string `json:"key"`
	} `json:"device_fields"`
	Tables []struct {
		Name     string `json:"name"`
		Category string `json:"category"`
		Columns  []struct {
			Name    string `json:"name"`
			Type    string `json:"type"`
			Source  string `json:"source"`
			FieldID uint32 `json:"field_id"`
		} `json:"columns"`
	} `json:"tables"`
}

// TestColumnsMatchLedger는 이 writer가 생성물에서 계산한 insert 컬럼이 F9의 컬럼 대장
// (schema/ddl/clickhouse/columns.json)과 같은지 본다. 스키마가 바뀌어 DDL만 다시 만들고 이쪽이
// 따라가지 못하면 여기서 먼저 깨진다.
func TestColumnsMatchLedger(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join(repoRoot(t), "schema", "ddl", "clickhouse", "columns.json"))
	if err != nil {
		t.Fatal(err)
	}
	var lg ledger
	if err := json.Unmarshal(raw, &lg); err != nil {
		t.Fatal(err)
	}
	for i, m := range lg.DeviceMaps {
		if deviceMapColumns[i] != m.Column {
			t.Errorf("device_maps[%d] = %s, writer는 %s", i, m.Column, deviceMapColumns[i])
		}
	}
	tables, err := buildTables()
	if err != nil {
		t.Fatal(err)
	}
	if len(tables) != len(lg.Tables) {
		t.Fatalf("테이블 %d개, 대장 %d개", len(tables), len(lg.Tables))
	}
	for _, lt := range lg.Tables {
		tb, ok := tables[lt.Category]
		if !ok || tb.name != lt.Name {
			t.Fatalf("카테고리 %s의 테이블이 없다(대장 %s)", lt.Category, lt.Name)
		}
		var want []string
		byName := map[string]tableColumn{}
		for _, c := range tb.fields {
			byName[c.name] = c
		}
		for _, c := range lt.Columns {
			if c.Source == "alias" {
				continue
			}
			want = append(want, "`"+c.Name+"`")
			if c.Source != "field" {
				continue
			}
			got, ok := byName[c.Name]
			if !ok || got.fieldID != c.FieldID {
				t.Errorf("%s.%s: field_id %d, writer %+v", lt.Name, c.Name, c.FieldID, got)
				continue
			}
			if !typeCompatible(got.typ, c.Type) {
				t.Errorf("%s.%s: 컬럼 타입 %s와 표준 타입 %d가 맞지 않다", lt.Name, c.Name, c.Type, got.typ)
			}
		}
		if got := strings.Split(tb.insertColumns, ", "); strings.Join(got, ",") != strings.Join(want, ",") {
			t.Errorf("%s insert 컬럼\n writer: %v\n 대장:   %v", lt.Name, got, want)
		}
	}
}

// typeCompatible은 RowBinary로 쓰는 모양과 컬럼 타입이 맞는지 본다.
func typeCompatible(t schemagen.FieldType, col string) bool {
	col = strings.TrimPrefix(col, "LowCardinality(")
	switch t {
	case schemagen.TypeString, schemagen.TypeCountry:
		return strings.HasPrefix(col, "Nullable(String)")
	case schemagen.TypeInt32:
		return col == "Nullable(Int32)"
	case schemagen.TypeInt64:
		return col == "Nullable(Int64)"
	case schemagen.TypeDouble:
		return col == "Nullable(Float64)"
	case schemagen.TypeBool:
		return col == "Nullable(Bool)"
	case schemagen.TypeIP:
		return col == "Nullable(IPv6)"
	case schemagen.TypeTimestamp:
		return col == "Nullable(DateTime64(6, 'UTC'))"
	}
	return false
}

// TestDeviceFieldsMatchLedger는 장비 고유 칸의 Map 키(질의 이름, A5 dev.<이름>)와 비교 키 방식이 F9 대장과
// 같은지 본다. Java writer(F9)는 레지스트리의 이름별 규칙을, 이 writer는 칸 표의 규칙을 쓰므로 둘이 같아야 한다.
func TestDeviceFieldsMatchLedger(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join(repoRoot(t), "schema", "ddl", "clickhouse", "columns.json"))
	if err != nil {
		t.Fatal(err)
	}
	var lg ledger
	if err := json.Unmarshal(raw, &lg); err != nil {
		t.Fatal(err)
	}
	if lg.DeviceKeyMaps.String != deviceKeyColumns[0] || lg.DeviceKeyMaps.StringList != deviceKeyColumns[1] {
		t.Fatalf("device_key_maps %+v, writer %v", lg.DeviceKeyMaps, deviceKeyColumns)
	}
	tables, err := buildTables()
	if err != nil {
		t.Fatal(err)
	}
	layouts, err := buildLayouts(tables)
	if err != nil {
		t.Fatal(err)
	}
	if len(lg.DeviceFields) == 0 {
		t.Fatal("대장에 device_fields가 없다")
	}
	for _, d := range lg.DeviceFields {
		l, ok := layouts[d.ModuleID]
		if !ok {
			t.Fatalf("모듈 %d의 배치가 없다", d.ModuleID)
		}
		dc, ok := l.device(d.FieldID)
		if !ok || string(dc.name) != d.QueryName || dc.raw {
			t.Errorf("모듈 %d field %d: 대장 %s, writer %+v", d.ModuleID, d.FieldID, d.QueryName, dc)
			continue
		}
		if dc.key.String() != d.Key && !(d.Key == "none" && dc.key == foldNone) {
			t.Errorf("%s(%d): 비교 키 방식 대장 %s, writer %s", d.QueryName, d.ModuleID, d.Key, dc.key)
		}
		rc, ok := l.device(d.RawFieldID)
		if !ok || !rc.raw || string(rc.name) != d.QueryName {
			t.Errorf("%s(%d): raw 칸 %d가 맞지 않다: %+v", d.QueryName, d.ModuleID, d.RawFieldID, rc)
		}
	}
}

// TestEqualityKeysMatchJava는 비교 키의 Go 이식이 Java StringEquality와 같은 키를 만드는지 F9 생성물
// (equality-keys.json, Java가 만든 시험 벡터)으로 본다. İ·어말 시그마·Kelvin 기호처럼 ClickHouse lowerUTF8과
// 갈리는 글자를 담고 있다.
func TestEqualityKeysMatchJava(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join(repoRoot(t), "schema", "ddl", "clickhouse", "equality-keys.json"))
	if err != nil {
		t.Fatal(err)
	}
	var vectors map[string]json.RawMessage
	if err := json.Unmarshal(raw, &vectors); err != nil {
		t.Fatal(err)
	}
	folds := map[string]fold{"lower": foldLower, "upper_ascii": foldUpperASCII}
	checked := 0
	for name, f := range folds {
		var pairs [][2]string
		if err := json.Unmarshal(vectors[name], &pairs); err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		for _, p := range pairs {
			got, differs := appendKey(nil, f, []byte(p[0]))
			if !differs {
				got = []byte(p[0])
			}
			if string(got) != p[1] {
				t.Errorf("%s(%q) = %q, Java %q", name, p[0], got, p[1])
			}
			if differs != (p[0] != p[1]) {
				t.Errorf("%s(%q): 다름 표시 %v가 틀렸다", name, p[0], differs)
			}
			checked++
		}
	}
	if checked < 20 {
		t.Fatalf("벡터가 너무 적다: %d", checked)
	}
}
