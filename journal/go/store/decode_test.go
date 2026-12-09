package store

import (
	"context"
	"errors"
	"slices"
	"testing"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/journal/go/format"
	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"google.golang.org/protobuf/encoding/protowire"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/reflect/protoreflect"
)

// TestDecodeMatchesProto는 손으로 쓴 디코더가 protobuf 표준 디코더와 같은 값을 내는지
// 픽스처의 모든 레코드로 본다. 필드는 field_id 오름차순이어야 한다(store-writer.md §3).
func TestDecodeMatchesProto(t *testing.T) {
	jcfg := scenarioJournalConfig(copyFixture(t), time.Now)
	reader, err := journal.OpenReader(jcfg, journal.ReaderConfig{Consumer: format.ConsumerStore})
	if err != nil {
		t.Fatal(err)
	}
	defer reader.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	var rec StoredRecord
	for i := range scenarioRecordCount {
		if _, err := reader.Next(ctx); err != nil {
			t.Fatalf("Next(%d): %v", i, err)
		}
		var want journalv1alpha1.JournalRecord
		if err := proto.Unmarshal(reader.RecordBytes(), &want); err != nil {
			t.Fatal(err)
		}
		rec.Offset = reader.Offset()
		if err := decodeRecord(reader.RecordBytes(), &rec); err != nil {
			t.Fatalf("decodeRecord(%d): %v", i, err)
		}
		assertSameRecord(t, &want, &rec)
	}
}

func assertSameRecord(t *testing.T, want *journalv1alpha1.JournalRecord, got *StoredRecord) {
	t.Helper()
	if got.EventTimeMicros != want.EventTimeUs || got.RecvTimeMicros != want.RecvTimeUs ||
		got.TenantID != want.TenantId || got.SiteID != want.SiteId || got.DeviceID != want.DeviceId ||
		got.DeviceType != want.DeviceType || got.ModuleID != want.ModuleId ||
		got.SchemaVersion != want.SchemaVersion || got.Flags != want.Flags ||
		got.ExpandIndex != want.ExpandIndex || got.ExpandCount != want.ExpandCount ||
		string(got.Raw) != string(want.Raw) {
		t.Fatalf("offset %d 머리값이 다르다: %+v", got.Offset, got)
	}
	wantFields := slices.Clone(want.Fields)
	slices.SortStableFunc(wantFields, func(a, b *journalv1alpha1.Field) int { return int(a.FieldId) - int(b.FieldId) })
	if len(got.Fields) != len(wantFields) {
		t.Fatalf("offset %d 필드 수 %d, 기대 %d", got.Offset, len(got.Fields), len(wantFields))
	}
	for i, wf := range wantFields {
		gf := got.Fields[i]
		if gf.ID != wf.FieldId {
			t.Fatalf("offset %d 필드 #%d id %d, 기대 %d (오름차순이어야 한다)", got.Offset, i, gf.ID, wf.FieldId)
		}
		if !sameValue(wf, gf) {
			t.Fatalf("offset %d 필드 %d 값이 다르다: %+v / %v", got.Offset, gf.ID, gf, wf)
		}
	}
}

func sameValue(want *journalv1alpha1.Field, got Field) bool {
	switch v := want.Value.(type) {
	case *journalv1alpha1.Field_Str:
		return got.Type == FieldString && string(got.Str) == v.Str
	case *journalv1alpha1.Field_I64:
		return got.Type == FieldInt64 && got.Int == v.I64
	case *journalv1alpha1.Field_F64:
		return got.Type == FieldDouble && got.Float == v.F64
	case *journalv1alpha1.Field_B:
		return got.Type == FieldBool && got.Bool == v.B
	case *journalv1alpha1.Field_Ip:
		return got.Type == FieldIP && string(got.IP) == string(v.Ip)
	case *journalv1alpha1.Field_TsUs:
		return got.Type == FieldTimestamp && got.Int == v.TsUs
	case *journalv1alpha1.Field_StrList:
		if got.Type != FieldStringList || len(got.StrList) != len(v.StrList.Values) {
			return false
		}
		for i, s := range v.StrList.Values {
			if string(got.StrList[i]) != s {
				return false
			}
		}
		return true
	case *journalv1alpha1.Field_I64List:
		return got.Type == FieldInt64List && slices.Equal(got.IntList, v.I64List.Values)
	}
	return false
}

// TestFieldNumbersMatchDescriptor는 decode.go의 손으로 적은 번호를 생성 기술자와 대조한다(C2 방식).
func TestFieldNumbersMatchDescriptor(t *testing.T) {
	record := (&journalv1alpha1.JournalRecord{}).ProtoReflect().Descriptor()
	field := (&journalv1alpha1.Field{}).ProtoReflect().Descriptor()
	strList := (&journalv1alpha1.StringList{}).ProtoReflect().Descriptor()
	i64List := (&journalv1alpha1.Int64List{}).ProtoReflect().Descriptor()
	cases := []struct {
		msg  protoreflect.MessageDescriptor
		name protoreflect.Name
		num  protowire.Number
	}{
		{record, "event_time_us", recordEventTimeUS},
		{record, "recv_time_us", recordRecvTimeUS},
		{record, "tenant_id", recordTenantID},
		{record, "site_id", recordSiteID},
		{record, "device_id", recordDeviceID},
		{record, "device_type", recordDeviceType},
		{record, "module_id", recordModuleID},
		{record, "schema_version", recordSchemaVersion},
		{record, "flags", recordFlags},
		{record, "raw", recordRaw},
		{record, "fields", recordFields},
		{record, "expand_index", recordExpandIndex},
		{record, "expand_count", recordExpandCount},
		{field, "field_id", fieldFieldID},
		{field, "str", fieldStr},
		{field, "i64", fieldI64},
		{field, "f64", fieldF64},
		{field, "b", fieldB},
		{field, "ip", fieldIP},
		{field, "ts_us", fieldTsUs},
		{field, "str_list", fieldStrList},
		{field, "i64_list", fieldI64List},
		{strList, "values", listValues},
		{i64List, "values", listValues},
	}
	for _, c := range cases {
		fd := c.msg.Fields().ByName(c.name)
		if fd == nil {
			t.Errorf("%s.%s가 record.proto에 없다", c.msg.Name(), c.name)
			continue
		}
		if protowire.Number(fd.Number()) != c.num {
			t.Errorf("%s.%s 번호 %d, decode.go는 %d", c.msg.Name(), c.name, fd.Number(), c.num)
		}
	}
	// 레코드 머리 varint 필드가 1~9에 몰려 있다는 가정(decodeRecord의 범위 검사)도 함께 지킨다.
	if recordFlags-recordEventTimeUS != 8 {
		t.Error("머리 varint 필드 번호가 1~9 연속이 아니다. decodeRecord의 범위 검사를 고친다")
	}
	if uint32(journalv1alpha1.Flag_FLAG_SKIP_STORE) != flagSkipStore {
		t.Errorf("FLAG_SKIP_STORE %d, decode.go는 %d", journalv1alpha1.Flag_FLAG_SKIP_STORE, flagSkipStore)
	}
}

// TestDecodeHostileInput은 깨진 바이트에서 오류를 내고 멈추며, 모르는 것은 건너뛰는지 본다.
func TestDecodeHostileInput(t *testing.T) {
	good, err := proto.Marshal(scenarioRecord(5))
	if err != nil {
		t.Fatal(err)
	}
	var rec StoredRecord
	// 어느 지점에서 잘라도 panic 없이 오류이거나(길이 초과) 앞부분만 읽혀야 한다.
	for cut := range len(good) {
		_ = decodeRecord(good[:cut], &rec)
	}
	// 길이가 입력보다 긴 raw.
	bad := protowire.AppendTag(nil, recordRaw, protowire.BytesType)
	bad = protowire.AppendVarint(bad, 1<<20)
	if err := decodeRecord(bad, &rec); !errors.Is(err, errMalformed) {
		t.Errorf("긴 길이: %v, 기대 errMalformed", err)
	}

	// 모르는 필드(99)는 건너뛰고, 값 없는 Field는 담지 않으며, unpacked i64_list도 읽는다.
	var b []byte
	b = protowire.AppendTag(b, 99, protowire.VarintType)
	b = protowire.AppendVarint(b, 7)
	b = protowire.AppendTag(b, recordSchemaVersion, protowire.VarintType)
	b = protowire.AppendVarint(b, 3)
	empty := protowire.AppendTag(nil, fieldFieldID, protowire.VarintType)
	empty = protowire.AppendVarint(empty, 5)
	b = protowire.AppendTag(b, recordFields, protowire.BytesType)
	b = protowire.AppendBytes(b, empty)
	var list []byte
	list = protowire.AppendTag(list, listValues, protowire.VarintType)
	list = protowire.AppendVarint(list, 4)
	list = protowire.AppendTag(list, listValues, protowire.VarintType)
	negative := int64(-2) // proto3 int64는 2의 보수 varint다
	list = protowire.AppendVarint(list, uint64(negative))
	var withList []byte
	withList = protowire.AppendTag(withList, fieldFieldID, protowire.VarintType)
	withList = protowire.AppendVarint(withList, 9)
	withList = protowire.AppendTag(withList, fieldI64List, protowire.BytesType)
	withList = protowire.AppendBytes(withList, list)
	b = protowire.AppendTag(b, recordFields, protowire.BytesType)
	b = protowire.AppendBytes(b, withList)
	if err := decodeRecord(b, &rec); err != nil {
		t.Fatal(err)
	}
	if rec.SchemaVersion != 3 || len(rec.Fields) != 1 || rec.Fields[0].ID != 9 ||
		!slices.Equal(rec.Fields[0].IntList, []int64{4, -2}) {
		t.Errorf("결과가 다르다: %+v", rec)
	}
}

// TestBatchAddDoesNotAllocateAfterWarmup은 배치를 한 번 채운 뒤에는 레코드마다 할당이 없는지 본다
// (AGENTS.md §5.6).
func TestBatchAddDoesNotAllocateAfterWarmup(t *testing.T) {
	encoded := make([][]byte, scenarioRecordCount)
	for i := range encoded {
		b, err := proto.Marshal(scenarioRecord(i))
		if err != nil {
			t.Fatal(err)
		}
		encoded[i] = b
	}
	var b batchBuilder
	fill := func() {
		b.reset(format.StreamReceived, 0)
		for i, rec := range encoded {
			b.passed(uint64(i), 0)
			if _, err := b.add(uint64(i), rec); err != nil {
				t.Fatal(err)
			}
		}
		b.seal()
	}
	fill() // 가장 큰 배치만큼 키운다
	if allocs := testing.AllocsPerRun(20, fill); allocs != 0 {
		t.Errorf("배치 하나에 할당 %.1f번, 기대 0", allocs)
	}
}

// TestDecodeExpandFields는 펼치기 칸(record.proto 12·13)을 풀고 X2(spec/journal/expand.md §4.4)를 거는지 본다.
// 위반 레코드는 버리지 않고 두 값을 0으로 본다.
func TestDecodeExpandFields(t *testing.T) {
	cases := []struct {
		name               string
		index, count       uint32
		wantIndex, wantCnt uint32
		malformed          bool
	}{
		{"펼치지 않음", 0, 0, 0, 0, false},
		{"머리", 0, 30, 0, 30, false},
		{"마지막", 29, 30, 29, 30, false},
		{"상한 그대로", 63, 64, 63, 64, false},
		{"순번 = 크기", 30, 30, 0, 0, true},
		{"크기 없는 순번", 3, 0, 0, 0, true},
		{"상한 초과", 1, 65, 0, 0, true},
		{"아주 큰 크기", 0, 1 << 31, 0, 0, true},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			buf, err := proto.Marshal(&journalv1alpha1.JournalRecord{
				EventTimeUs: 1, ModuleId: 3014, Raw: []byte("x"),
				ExpandIndex: c.index, ExpandCount: c.count,
				Fields: []*journalv1alpha1.Field{{FieldId: 18, Value: &journalv1alpha1.Field_I64{I64: 7}}},
			})
			if err != nil {
				t.Fatal(err)
			}
			// 앞 레코드의 값이 남지 않는지도 본다: 같은 StoredRecord를 재사용한다.
			rec := StoredRecord{ExpandIndex: 9, ExpandCount: 9, expandMalformed: !c.malformed}
			if err := decodeRecord(buf, &rec); err != nil {
				t.Fatal(err)
			}
			if rec.ExpandIndex != c.wantIndex || rec.ExpandCount != c.wantCnt || rec.expandMalformed != c.malformed {
				t.Fatalf("(%d/%d) → (%d/%d, 위반 %v), 기대 (%d/%d, 위반 %v)", c.index, c.count,
					rec.ExpandIndex, rec.ExpandCount, rec.expandMalformed, c.wantIndex, c.wantCnt, c.malformed)
			}
			if len(rec.Fields) != 1 || rec.Fields[0].Int != 7 || string(rec.Raw) != "x" {
				t.Fatalf("위반이어도 레코드는 그대로 풀어야 한다: %+v", rec)
			}
		})
	}
}
