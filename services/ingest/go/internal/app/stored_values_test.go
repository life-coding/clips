//go:build integration

package app

import (
	"bytes"
	"encoding/json"
	"fmt"
	"slices"
	"strconv"
	"strings"
	"testing"

	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/clickhouse"
)

// storedValueCounts는 값 대조에서 실제로 본 칸 수다. 0이면 그 종류를 증명하지 못한 것이다.
type storedValueCounts struct {
	modelKeys       int // 공통·카테고리 필드의 비교 키(값과 달라 저장된 것)
	modelKeyNulls   int // 비교 키가 값과 같아 NULL인 것
	deviceStrings   int // 장비 문자열 값
	deviceStrKeys   int // 장비 문자열의 비교 키(dev_str_key)
	devDotNames     int // dev.<이름> 질의 이름으로 저장된 값(A5)
	deviceLists     int // 장비 문자열·정수 목록 값
	deviceListKeys  int // 장비 문자열 목록의 비교 키(dev_str_list_key)
	deviceRawValues int // 변환 실패 원문(dev_raw)
}

// verifyStoredValues는 loggen이 만든 Journal 레코드를 기대값으로, ClickHouse에 저장된 값을 레코드마다 조회해
// 대조한다: 공통·카테고리 필드의 비교 키 컬럼(<필드>__key), 장비 고유 Map(질의 이름 = dev.* 포함), 비교 키 Map,
// 목록 값. 런너가 커서 모드(C6 후속)라 writer가 필드를 하나라도 놓치면 여기서 그 칸이 어긋난다.
//
// 기대 키는 writer와 같은 함수(clickhouse.ComparisonKey)로 만든다. 그 함수가 Java StringEquality와 같은지는
// clickhouse 패키지의 TestEqualityKeysMatchJava가 지킨다.
func verifyStoredValues(t *testing.T, ch *chClient, recs []*journalv1alpha1.JournalRecord) storedValueCounts {
	t.Helper()
	type row map[string]json.RawMessage
	stored := map[uint64]row{}
	keyColumns := map[string][]string{}
	for _, tb := range []string{"log_traffic", "log_threat", "log_ddos"} {
		cols := ch.query(t, "SELECT name FROM system.columns WHERE database = currentDatabase() AND table = '"+tb+
			"' AND name LIKE '%\\_\\_key' ORDER BY position FORMAT TSVRaw")
		keyColumns[tb] = strings.Fields(cols)
		sel := append([]string{"journal_offset", "dev_str", "dev_str_key", "dev_i64", "dev_str_list",
			"dev_str_list_key", "dev_i64_list", "dev_raw"}, keyColumns[tb]...)
		out := ch.query(t, "SELECT "+strings.Join(sel, ", ")+" FROM "+tb+
			" FORMAT JSONEachRow SETTINGS output_format_json_quote_64bit_integers = 0, output_format_json_escape_forward_slashes = 0")
		for _, line := range strings.Split(strings.TrimSpace(out), "\n") {
			if line == "" {
				continue
			}
			var r row
			if err := json.Unmarshal([]byte(line), &r); err != nil {
				t.Fatalf("%s: %v", tb, err)
			}
			off, err := strconv.ParseUint(string(r["journal_offset"]), 10, 64)
			if err != nil {
				t.Fatal(err)
			}
			r["__table"] = json.RawMessage(strconv.Quote(tb))
			stored[off] = r
		}
	}

	models := map[uint32]schemagen.FieldMeta{}
	for _, f := range schemagen.ModelFields {
		models[uint32(f.ID)] = f
	}
	var c storedValueCounts
	errs := 0
	fail := func(format string, args ...any) {
		if errs < 20 {
			t.Errorf(format, args...)
		}
		errs++
	}
	mapOf := func(r row, col string) map[string]json.RawMessage {
		m := map[string]json.RawMessage{}
		if err := json.Unmarshal(r[col], &m); err != nil {
			t.Fatalf("%s: %v", col, err)
		}
		return m
	}
	jsonString := func(b []byte) string {
		s, _ := json.Marshal(string(b)) //nolint:errcheck // 문자열 인코딩은 실패하지 않는다
		return string(s)
	}
	for off, rec := range recs {
		r, ok := stored[uint64(off)]
		if !ok {
			continue // 카테고리 없는 모듈은 거절된다(행 수 대조는 위에서 이미 했다)
		}
		cols := map[uint32]schemagen.Column{}
		raws := map[uint32]schemagen.Column{}
		for _, col := range schemagen.ModuleColumns[schemagen.ModuleID(rec.GetModuleId())] {
			cols[uint32(col.FieldID)] = col
			raws[uint32(col.RawFieldID)] = col
		}
		devStr, devStrKey := mapOf(r, "dev_str"), mapOf(r, "dev_str_key")
		devI64, devList, devListKey := mapOf(r, "dev_i64"), mapOf(r, "dev_str_list"), mapOf(r, "dev_str_list_key")
		devI64List, devRaw := mapOf(r, "dev_i64_list"), mapOf(r, "dev_raw")
		for _, f := range rec.GetFields() {
			id := f.GetFieldId()
			if m, ok := models[id]; ok {
				col := m.Name + "__key"
				if !slices.Contains(keyColumnsFor(keyColumns, r), col) {
					continue
				}
				key, differs, err := clickhouse.ComparisonKey(m.Collation, m.Normalize, m.Type == schemagen.TypeCountry,
					[]byte(f.GetStr()))
				if err != nil {
					t.Fatal(err)
				}
				want := "null"
				if differs {
					want = jsonString(key)
					c.modelKeys++
				} else {
					c.modelKeyNulls++
				}
				if got := string(r[col]); got != want {
					fail("offset %d %s = %s, 기대 %s (값 %q)", off, col, got, want, f.GetStr())
				}
				continue
			}
			if col, ok := raws[id]; ok {
				if got := string(devRaw[col.QueryName]); got != jsonString([]byte(f.GetStr())) {
					fail("offset %d dev_raw[%s] = %s, 기대 %q", off, col.QueryName, got, f.GetStr())
				}
				c.deviceRawValues++
				continue
			}
			col, ok := cols[id]
			if !ok {
				continue
			}
			name := col.QueryName
			if strings.HasPrefix(name, "dev.") {
				c.devDotNames++
			}
			switch v := f.GetValue().(type) {
			case *journalv1alpha1.Field_Str:
				if got := string(devStr[name]); got != jsonString([]byte(v.Str)) {
					fail("offset %d dev_str[%s] = %s, 기대 %q", off, name, got, v.Str)
				}
				c.deviceStrings++
				if col.Mapped {
					continue
				}
				key, differs, err := clickhouse.ComparisonKey(col.Collation, col.Normalize,
					col.Type == schemagen.TypeCountry, []byte(v.Str))
				if err != nil {
					t.Fatal(err)
				}
				got, present := devStrKey[name]
				switch {
				case differs && string(got) != jsonString(key):
					fail("offset %d dev_str_key[%s] = %s, 기대 %q", off, name, got, key)
				case !differs && present:
					fail("offset %d dev_str_key[%s]가 있다(값과 같은 키는 저장하지 않는다)", off, name)
				case differs:
					c.deviceStrKeys++
				}
			case *journalv1alpha1.Field_I64:
				if got := string(devI64[name]); got != strconv.FormatInt(v.I64, 10) {
					fail("offset %d dev_i64[%s] = %s, 기대 %d", off, name, got, v.I64)
				}
			case *journalv1alpha1.Field_StrList:
				want, _ := json.Marshal(v.StrList.GetValues()) //nolint:errcheck // 문자열 목록 인코딩
				if got := string(devList[name]); got != string(want) {
					fail("offset %d dev_str_list[%s] = %s, 기대 %s", off, name, got, want)
				}
				c.deviceLists++
				var keys []string
				differsAny := false
				for _, s := range v.StrList.GetValues() {
					key, d, err := clickhouse.ComparisonKey(col.Collation, col.Normalize, false, []byte(s))
					if err != nil {
						t.Fatal(err)
					}
					if d {
						differsAny = true
						keys = append(keys, string(key))
					} else {
						keys = append(keys, s)
					}
				}
				got, present := devListKey[name]
				if differsAny {
					wantKeys, _ := json.Marshal(keys) //nolint:errcheck // 문자열 목록 인코딩
					if !bytes.Equal(got, wantKeys) {
						fail("offset %d dev_str_list_key[%s] = %s, 기대 %s", off, name, got, wantKeys)
					}
					c.deviceListKeys++
				} else if present {
					fail("offset %d dev_str_list_key[%s]가 있다(모든 원소의 키가 값과 같다)", off, name)
				}
			case *journalv1alpha1.Field_I64List:
				want, _ := json.Marshal(v.I64List.GetValues()) //nolint:errcheck // 정수 목록 인코딩
				if got := string(devI64List[name]); got != string(want) {
					fail("offset %d dev_i64_list[%s] = %s, 기대 %s", off, name, got, want)
				}
				c.deviceLists++
			}
		}
	}
	if errs > 0 {
		t.Fatalf("저장 값 불일치 %d건", errs)
	}
	t.Logf("저장 값 대조: %s", fmt.Sprintf("%+v", c))
	return c
}

// keyColumnsFor는 그 행이 온 테이블의 비교 키 컬럼 목록이다(카테고리 필드가 테이블마다 다르다).
func keyColumnsFor(byTable map[string][]string, r map[string]json.RawMessage) []string {
	tb, err := strconv.Unquote(string(r["__table"]))
	if err != nil {
		return nil
	}
	return byTable[tb]
}
