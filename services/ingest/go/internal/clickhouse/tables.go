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
	// key는 비교 키 방식이다. foldNone이 아니면 <name>__key 컬럼이 있다(columns.json source = field_key).
	key fold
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
// header·schema_version·flags·expand_index). 쓰는 순서가 이것이다.
var headerColumns = []string{
	"journal_stream", "journal_generation", "journal_offset", "event_time", "recv_time", "tenant_id", "site_id",
	"device_id", "device_type", "module_id", "schema_version", "flags", "expand_index",
}

// deviceMapColumns는 장비 고유 필드의 타입별 Map이다(columns.json device_maps 순서).
var deviceMapColumns = []string{
	"dev_str", "dev_i64", "dev_f64", "dev_bool", "dev_ip", "dev_ts", "dev_str_list", "dev_i64_list",
}

// deviceKeyColumns는 장비 문자열·문자열 목록의 비교 키 Map이다(columns.json source = device_key_map).
var deviceKeyColumns = []string{"dev_str_key", "dev_str_list_key"}

// keySuffix는 비교 키 컬럼 이름의 접미어다(columns.json field_key, F9 EqualityKeys.KEY_SUFFIX).
const keySuffix = "__key"

// tailColumns는 Map 뒤에 오는 컬럼이다.
var tailColumns = []string{"dev_raw", "raw"}

// RawCategory는 원문 테이블(log_raw)의 카테고리 이름이다. 카테고리가 없는 레코드(module_id 0 — 미등록 장비,
// 로그 유형 없는 장비, 파싱 실패)를 담는다(lead 결정 2026-12-07, 작업 F10, schema/ddl/clickhouse/README.md).
// 컬럼은 다른 원본 테이블에서 카테고리 필드만 뺀 것(헤더·공통·Map·원문)이다.
const RawCategory = "raw"

// buildTables는 생성물에서 카테고리별 테이블 모양을 만든다. category 공통 필드는 테이블마다
// 상수(ALIAS)라 넣지 않는다. 헤더 칸(InHeader)은 headerColumns가 맡는다. 원문 테이블(RawCategory)도 만든다.
func buildTables() (map[string]*table, error) {
	tables := map[string]*table{}
	categories := []string{}
	for _, m := range schemagen.Modules {
		if _, ok := tables[m.Category]; ok || m.Category == "" {
			continue
		}
		tables[m.Category] = nil
		categories = append(categories, m.Category)
	}
	categories = append(categories, RawCategory)
	for _, category := range categories {
		t := &table{name: "log_" + category, category: category}
		for _, f := range schemagen.ModelFields {
			if f.InHeader || f.ID == schemagen.FieldCategory {
				continue
			}
			if f.Layer == "common" || (f.Layer == "category" && f.Category == category) {
				key := foldNone
				if f.Type == schemagen.TypeString || f.Type == schemagen.TypeCountry {
					k, err := foldFor(f.Collation, f.Normalize, f.Type == schemagen.TypeCountry)
					if err != nil {
						return nil, fmt.Errorf("필드 %s: %w", f.Name, err)
					}
					key = k
				}
				t.fields = append(t.fields, tableColumn{name: f.Name, fieldID: uint32(f.ID), typ: f.Type, key: key})
			}
		}
		sort.Slice(t.fields, func(i, j int) bool { return t.fields[i].fieldID < t.fields[j].fieldID })
		names := append([]string{}, headerColumns...)
		for _, c := range t.fields {
			names = append(names, c.name)
		}
		for _, c := range t.fields {
			if c.key != foldNone {
				names = append(names, c.name+keySuffix)
			}
		}
		names = append(names, deviceMapColumns...)
		names = append(names, deviceKeyColumns...)
		names = append(names, tailColumns...)
		quoted := make([]string, len(names))
		for i, n := range names {
			quoted[i] = "`" + n + "`"
		}
		t.insertColumns = strings.Join(quoted, ", ")
		tables[category] = t
	}
	return tables, nil
}

// deviceColumn은 장비 고유 field_id 하나의 뜻이다. raw면 dev_raw에, 아니면 값 타입의 Map에 넣는다.
type deviceColumn struct {
	// name은 Map 키 = 칸의 질의 이름(columns.json device_fields[].query_name). 공통·카테고리·헤더 이름과 겹치는
	// 칸은 "dev.<원래 이름>"이다(A5). 원래 이름(source_name)은 파싱 키라 저장에 쓰지 않는다.
	name []byte
	raw  bool
	key  fold // 문자열·문자열 목록 값의 비교 키 방식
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
		l, err := newModuleLayout(t, m.Key, schemagen.ModuleColumns[m.ID])
		if err != nil {
			return nil, err
		}
		out[uint32(m.ID)] = l
	}
	// module_id 0 = 카테고리 없는 레코드(파싱하지 않은 원문: 미등록 장비, 로그 유형 없는 장비, 파싱 실패). 원문 테이블에
	// 넣는다(F10, schema/ddl/clickhouse/README.md §3 "원문 테이블"). 장비 칸이 없으므로 장비 칸 표는 비어 있다 — 레코드에
	// 필드가 있으면 그 칸은 모르는 칸이라 dev_* Map에 들어가지 않는다(원문 레코드는 필드가 없다).
	if raw, ok := tables[RawCategory]; ok {
		out[0] = &moduleLayout{table: raw}
	}
	return out, nil
}

// newModuleLayout은 모듈 하나의 칸 표로 저장 정보를 만든다. 빌드 표의 모듈과 실행 중 등록한 사용자 모듈(ModuleSource)이
// 같은 규칙을 쓴다 — 장비 고유 필드의 Map 이름·비교 키가 모듈 출처에 따라 달라지지 않게.
func newModuleLayout(t *table, key string, cols []schemagen.Column) (*moduleLayout, error) {
	if len(cols) == 0 {
		return nil, fmt.Errorf("모듈 %s의 칸 표가 없다", key)
	}
	lo, hi := uint32(cols[0].FieldID), uint32(cols[0].FieldID)
	for _, c := range cols {
		for _, id := range []uint32{uint32(c.FieldID), uint32(c.RawFieldID)} {
			lo, hi = min(lo, id), max(hi, id)
		}
	}
	if hi-lo > 1<<16 {
		return nil, fmt.Errorf("모듈 %s의 field_id 범위가 너무 넓다(%d~%d)", key, lo, hi)
	}
	l := &moduleLayout{table: t, base: lo, devices: make([]deviceColumn, hi-lo+1)}
	for _, c := range cols {
		k := foldNone
		// 매핑된 칸은 장비 고유 이름으로 질의되지 않는다(공통 필드로 옮겨진다). 비교 키를 두지 않는다(F9와 같다).
		if !c.Mapped && (c.Type == schemagen.TypeString || c.Type == schemagen.TypeCountry || c.Type == schemagen.TypeStringList) {
			f, err := foldFor(c.Collation, c.Normalize, c.Type == schemagen.TypeCountry)
			if err != nil {
				return nil, fmt.Errorf("모듈 %s 칸 %s: %w", key, c.QueryName, err)
			}
			k = f
		}
		l.devices[uint32(c.FieldID)-lo] = deviceColumn{name: []byte(c.QueryName), key: k}
		l.devices[uint32(c.RawFieldID)-lo] = deviceColumn{name: []byte(c.QueryName), raw: true}
	}
	return l, nil
}
