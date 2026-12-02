// Package clickhouse는 Journal store 소비자의 ClickHouse 구현(StoreWriter, 이름 "clickhouse")이다.
//
// 테이블은 F9의 DDL(schema/ddl/clickhouse)이다. 이 패키지는 DDL을 만들지 않고, 같은 생성물
// (schemagen)에서 "어느 컬럼에 무엇을 넣는가"를 다시 계산한다. 계산이 columns.json과 같은지는
// TestColumnsMatchLedger가 지킨다 — 둘이 어긋나면 insert가 실패하기 전에 테스트가 먼저 깨진다.
//
// 전송은 ClickHouse HTTP 인터페이스 + RowBinary다. 드라이버 의존성 없이 재사용 버퍼에 직접 쓴다
// (docs/architecture.md §12.1 "RowBinary 직접 작성").
package clickhouse

import (
	"fmt"
	"sort"
	"strings"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// tableColumn은 공통·카테고리 필드 컬럼 하나다(columns.json source = field).
type tableColumn struct {
	name    string
	fieldID uint32
	typ     schemagen.FieldType
}

// table은 카테고리 하나의 원본 테이블이다(log_<카테고리>).
type table struct {
	name     string
	category string
	fields   []tableColumn // field_id 오름차순
	// insertColumns는 INSERT의 컬럼 목록이다. RowBinary는 이 순서로 쓴다.
	insertColumns string
}

// headerColumns는 레코드 헤더에서 오는 컬럼이다(columns.json source = journal_stream·journal_offset·
// header·schema_version·flags). 쓰는 순서가 이것이다.
var headerColumns = []string{
	"journal_stream", "journal_offset", "event_time", "recv_time", "tenant_id", "site_id",
	"device_id", "device_type", "module_id", "schema_version", "flags",
}

// deviceMapColumns는 장비 고유 필드의 타입별 Map이다(columns.json device_maps 순서).
var deviceMapColumns = []string{
	"dev_str", "dev_i64", "dev_f64", "dev_bool", "dev_ip", "dev_ts", "dev_str_list", "dev_i64_list",
}

// tailColumns는 Map 뒤에 오는 컬럼이다.
var tailColumns = []string{"dev_raw", "raw"}

// buildTables는 생성물에서 카테고리별 테이블 모양을 만든다. category 공통 필드는 테이블마다
// 상수(ALIAS)라 넣지 않는다. 헤더 칸(InHeader)은 headerColumns가 맡는다.
func buildTables() map[string]*table {
	tables := map[string]*table{}
	for _, m := range schemagen.Modules {
		if _, ok := tables[m.Category]; ok || m.Category == "" {
			continue
		}
		t := &table{name: "log_" + m.Category, category: m.Category}
		for _, f := range schemagen.ModelFields {
			if f.InHeader || f.ID == schemagen.FieldCategory {
				continue
			}
			if f.Layer == "common" || (f.Layer == "category" && f.Category == m.Category) {
				t.fields = append(t.fields, tableColumn{name: f.Name, fieldID: uint32(f.ID), typ: f.Type})
			}
		}
		sort.Slice(t.fields, func(i, j int) bool { return t.fields[i].fieldID < t.fields[j].fieldID })
		names := append([]string{}, headerColumns...)
		for _, c := range t.fields {
			names = append(names, c.name)
		}
		names = append(names, deviceMapColumns...)
		names = append(names, tailColumns...)
		quoted := make([]string, len(names))
		for i, n := range names {
			quoted[i] = "`" + n + "`"
		}
		t.insertColumns = strings.Join(quoted, ", ")
		tables[m.Category] = t
	}
	return tables
}

// deviceColumn은 장비 고유 field_id 하나의 뜻이다. raw면 dev_raw에, 아니면 값 타입의 Map에 넣는다.
type deviceColumn struct {
	name []byte // Map 키 = 칸 이름 (columns.json device_map: 키는 칸 이름)
	raw  bool
}

// moduleLayout은 모듈 하나의 저장 정보다. 장비 고유 field_id는 모듈마다 연속 블록이라
// (schema/README.md §4: 100000 + 모듈마다 1000칸) map 대신 base 기준 슬라이스로 찾는다.
type moduleLayout struct {
	table   *table
	base    uint32
	devices []deviceColumn // index = field_id - base. name이 nil이면 그 모듈의 칸이 아니다
}

func (l *moduleLayout) device(id uint32) (deviceColumn, bool) {
	if id < l.base || int(id-l.base) >= len(l.devices) {
		return deviceColumn{}, false
	}
	d := l.devices[id-l.base]
	return d, d.name != nil
}

func buildLayouts(tables map[string]*table) (map[uint32]*moduleLayout, error) {
	out := map[uint32]*moduleLayout{}
	for _, m := range schemagen.Modules {
		t, ok := tables[m.Category]
		if !ok {
			continue
		}
		cols := schemagen.ModuleColumns[m.ID]
		if len(cols) == 0 {
			return nil, fmt.Errorf("모듈 %s의 칸 표가 없다", m.Key)
		}
		lo, hi := uint32(cols[0].FieldID), uint32(cols[0].FieldID)
		for _, c := range cols {
			for _, id := range []uint32{uint32(c.FieldID), uint32(c.RawFieldID)} {
				lo, hi = min(lo, id), max(hi, id)
			}
		}
		if hi-lo > 1<<16 {
			return nil, fmt.Errorf("모듈 %s의 field_id 범위가 너무 넓다(%d~%d)", m.Key, lo, hi)
		}
		l := &moduleLayout{table: t, base: lo, devices: make([]deviceColumn, hi-lo+1)}
		for _, c := range cols {
			l.devices[uint32(c.FieldID)-lo] = deviceColumn{name: []byte(c.Name)}
			l.devices[uint32(c.RawFieldID)-lo] = deviceColumn{name: []byte(c.Name), raw: true}
		}
		out[uint32(m.ID)] = l
	}
	return out, nil
}
