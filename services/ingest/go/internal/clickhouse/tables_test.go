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
	tables := buildTables()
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
