package record

import (
	"testing"

	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/reflect/protoreflect"

	jv1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
)

func sample() *jv1.JournalRecord {
	return &jv1.JournalRecord{
		EventTimeUs: 1_766_000_000_123_456, RecvTimeUs: 1_766_000_001_000_000,
		TenantId: 7, SiteId: 2, DeviceId: 42, DeviceType: 1, ModuleId: 1001, SchemaVersion: 12,
		Flags: FlagRawTruncated, Raw: []byte("hello raw"), ExpandIndex: 1, ExpandCount: 3,
		Fields: []*jv1.Field{
			{FieldId: 9, Value: &jv1.Field_Str{Str: "deny"}},
			{FieldId: 12, Value: &jv1.Field_I64{I64: -5}},
			{FieldId: 7000, Value: &jv1.Field_F64{F64: 1.5}},
			{FieldId: 7009, Value: &jv1.Field_B{B: true}},
			{FieldId: 11, Value: &jv1.Field_Ip{Ip: []byte{10, 0, 0, 1}}},
			{FieldId: 2, Value: &jv1.Field_TsUs{TsUs: 99}},
			{FieldId: 500, Value: &jv1.Field_StrList{StrList: &jv1.StringList{Values: []string{"a", "b"}}}},
			{FieldId: 501, Value: &jv1.Field_I64List{I64List: &jv1.Int64List{Values: []int64{1, -2, 3}}}},
		},
	}
}

func TestParseHeaderAndFields(t *testing.T) {
	b, err := proto.Marshal(sample())
	if err != nil {
		t.Fatal(err)
	}
	var v View
	if err = v.Parse(b); err != nil {
		t.Fatal(err)
	}
	if v.EventTimeUS != 1_766_000_000_123_456 || v.RecvTimeUS != 1_766_000_001_000_000 || v.TenantID != 7 || v.SiteID != 2 ||
		v.DeviceID != 42 || v.DeviceType != 1 || v.ModuleID != 1001 || v.SchemaVersion != 12 || v.Flags != FlagRawTruncated ||
		string(v.Raw) != "hello raw" || v.ExpandIndex != 1 || v.ExpandCount != 3 {
		t.Fatalf("헤더가 틀렸다: %+v", v)
	}
	fs, err := v.Fields()
	if err != nil || len(fs) != 8 {
		t.Fatalf("fields=%d err=%v", len(fs), err)
	}
	if f := v.Find(9); f == nil || f.Kind != KindStr || string(f.Bytes) != "deny" {
		t.Fatalf("str: %+v", f)
	}
	if f := v.Find(12); f == nil || f.Kind != KindI64 || f.I64() != -5 {
		t.Fatalf("i64: %+v", f)
	}
	if f := v.Find(7000); f == nil || f.Kind != KindF64 || f.F64() != 1.5 {
		t.Fatalf("f64: %+v", f)
	}
	if f := v.Find(7009); f == nil || f.Kind != KindBool || f.Num != 1 {
		t.Fatalf("bool: %+v", f)
	}
	if f := v.Find(11); f == nil || f.Kind != KindIP || len(f.Bytes) != 4 {
		t.Fatalf("ip: %+v", f)
	}
	if f := v.Find(2); f == nil || f.Kind != KindTS || f.I64() != 99 {
		t.Fatalf("ts: %+v", f)
	}
	it := NewStrIter(v.Find(500).Bytes)
	var got []string
	for s, ok := it.Next(); ok; s, ok = it.Next() {
		got = append(got, string(s))
	}
	if len(got) != 2 || got[0] != "a" || got[1] != "b" {
		t.Fatalf("str list: %v", got)
	}
	ii := NewI64Iter(v.Find(501).Bytes)
	var nums []int64
	for x, ok := ii.Next(); ok; x, ok = ii.Next() {
		nums = append(nums, x)
	}
	if len(nums) != 3 || nums[1] != -2 {
		t.Fatalf("i64 list: %v", nums)
	}
	if v.Find(9999) != nil {
		t.Fatal("없는 필드를 찾았다")
	}
}

func TestParseMalformed(t *testing.T) {
	b, _ := proto.Marshal(sample())
	// 잘린 바이트: 어디서 잘려도 패닉 없이 오류이거나 정상이어야 한다(적대적 입력).
	var v View
	for i := range b {
		_ = v.Parse(b[:i])
		_, _ = v.Fields()
	}
	if err := v.Parse([]byte{0xff, 0xff, 0xff}); err == nil {
		t.Fatal("깨진 태그를 받아들였다")
	}
}

func TestParseDoesNotAllocate(t *testing.T) {
	b, _ := proto.Marshal(sample())
	var v View
	_ = v.Parse(b)
	_, _ = v.Fields() // 색인 슬라이스 용량을 한 번 잡는다
	allocs := testing.AllocsPerRun(100, func() {
		_ = v.Parse(b)
		_, _ = v.Fields()
		_ = v.Find(11)
	})
	if allocs != 0 {
		t.Fatalf("레코드마다 할당한다: %v", allocs)
	}
}

// 손으로 적은 필드 번호가 생성 기술자와 같아야 한다. record.proto가 바뀌면 여기서 알린다.
func TestFieldNumbersMatchDescriptor(t *testing.T) {
	check := func(md protoreflect.MessageDescriptor, name string, want int) {
		t.Helper()
		f := md.Fields().ByName(protoreflect.Name(name))
		if f == nil || int(f.Number()) != want {
			t.Fatalf("%s.%s 번호가 %d가 아니다", md.Name(), name, want)
		}
	}
	rec := (&jv1.JournalRecord{}).ProtoReflect().Descriptor()
	for name, n := range map[string]int{
		"event_time_us": numEventTimeUS, "recv_time_us": numRecvTimeUS, "tenant_id": numTenantID, "site_id": numSiteID,
		"device_id": numDeviceID, "device_type": numDeviceType, "module_id": numModuleID, "schema_version": numSchemaVersion,
		"flags": numFlags, "raw": numRaw, "fields": numFields, "expand_index": numExpandIndex, "expand_count": numExpandCount,
	} {
		check(rec, name, n)
	}
	fd := (&jv1.Field{}).ProtoReflect().Descriptor()
	for name, n := range map[string]int{
		"field_id": numFieldID, "str": numStr, "i64": numI64, "f64": numF64, "b": numBool, "ip": numIP, "ts_us": numTsUS,
		"str_list": numStrList, "i64_list": numI64List,
	} {
		check(fd, name, n)
	}
	check((&jv1.StringList{}).ProtoReflect().Descriptor(), "values", numListItem)
	check((&jv1.Int64List{}).ProtoReflect().Descriptor(), "values", numListItem)
	if uint32(jv1.Flag_FLAG_SKIP_FORWARD) != FlagSkipForward || uint32(jv1.Flag_FLAG_PARSE_FAILED) != FlagParseFailed ||
		uint32(jv1.Flag_FLAG_RAW_TRUNCATED) != FlagRawTruncated {
		t.Fatal("플래그 값이 record.proto와 다르다")
	}
}
