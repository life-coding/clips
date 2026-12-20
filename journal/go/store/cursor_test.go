package store

import (
	"bytes"
	"fmt"
	"slices"
	"testing"

	"google.golang.org/protobuf/encoding/protowire"
	"google.golang.org/protobuf/proto"

	"github.com/life-coding/clips/journal/go/format"
)

// scenarioEncoded는 픽스처 레코드 전부의 protobuf 바이트다. i%4==1 레코드는 필드가 역순이다.
func scenarioEncoded(t *testing.T) [][]byte {
	t.Helper()
	out := make([][]byte, scenarioRecordCount)
	for i := range out {
		b, err := proto.Marshal(scenarioRecord(i))
		if err != nil {
			t.Fatal(err)
		}
		out[i] = b
	}
	return out
}

// fillBuilder는 레코드들을 모드에 맞는 배치에 넣는다.
func fillBuilder(t testing.TB, b *batchBuilder, encoded [][]byte) {
	t.Helper()
	b.reset(format.StreamReceived, 0)
	for i, rec := range encoded {
		b.passed(uint64(i), 0)
		if _, err := b.add(uint64(i), rec); err != nil {
			t.Fatal(err)
		}
	}
	b.seal()
}

// describeField는 Field 값을 비교용 문자열로 만든다(바이트 내용까지).
func describeField(f *Field) string {
	return fmt.Sprintf("%d/%d str=%q int=%d f=%v b=%v ip=%v sl=%q il=%v",
		f.ID, f.Type, f.Str, f.Int, f.Float, f.Bool, f.IP, f.StrList, f.IntList)
}

func cursorValues(rec *StoredRecord) []string {
	var out []string
	for c := rec.Cursor(); c.Next(); {
		out = append(out, describeField(c.Field()))
	}
	return out
}

// TestCursorMatchesFields는 커서 모드 Cursor()가 Fields 모드의 Fields와 같은 값·같은 순서를 주는지,
// Fields 모드의 Cursor()도 Fields를 그대로 주는지 본다(store-writer.md §3.1.3).
func TestCursorMatchesFields(t *testing.T) {
	encoded := scenarioEncoded(t)
	var fieldsMode, cursorMode batchBuilder
	cursorMode.cursorMode = true
	fillBuilder(t, &fieldsMode, encoded)
	fillBuilder(t, &cursorMode, encoded)

	for i := range encoded {
		want := make([]string, 0, len(fieldsMode.batch.Records[i].Fields))
		for j := range fieldsMode.batch.Records[i].Fields {
			want = append(want, describeField(&fieldsMode.batch.Records[i].Fields[j]))
		}
		if len(want) == 0 {
			t.Fatalf("레코드 %d에 필드가 없다(픽스처가 바뀌었나)", i)
		}
		cr := &cursorMode.batch.Records[i]
		if cr.Fields != nil {
			t.Errorf("레코드 %d: 커서 모드인데 Fields가 채워졌다", i)
		}
		if got := cursorValues(cr); !slices.Equal(got, want) {
			t.Errorf("레코드 %d 커서 모드 값이 다르다\n got %q\nwant %q", i, got, want)
		}
		if got := cursorValues(&fieldsMode.batch.Records[i]); !slices.Equal(got, want) {
			t.Errorf("레코드 %d Fields 모드 커서 값이 다르다", i)
		}
		// 머리 값은 두 모드가 같다.
		fr := fieldsMode.batch.Records[i]
		if fr.Offset != cr.Offset || fr.EventTimeMicros != cr.EventTimeMicros || fr.ModuleID != cr.ModuleID ||
			fr.Flags != cr.Flags || fr.SchemaVersion != cr.SchemaVersion || !bytes.Equal(fr.Raw, cr.Raw) {
			t.Errorf("레코드 %d 머리가 다르다", i)
		}
	}
}

// TestCursorInterleaved는 두 레코드의 커서를 번갈아 써도(공유 버퍼를 다시 풂) 값이 섞이지 않는지 본다.
// 목록 값(StrList·IntList)이 있는 레코드라 커서가 목록을 따로 복사하는지도 함께 본다.
func TestCursorInterleaved(t *testing.T) {
	encoded := scenarioEncoded(t)
	var b batchBuilder
	b.cursorMode = true
	fillBuilder(t, &b, encoded)
	r0, r1 := &b.batch.Records[0], &b.batch.Records[1]
	want0, want1 := cursorValues(r0), cursorValues(r1)

	c0, c1 := r0.Cursor(), r1.Cursor()
	var got0, got1 []string
	for {
		ok0 := c0.Next()
		var f0 *Field
		if ok0 {
			f0 = c0.Field()
		}
		ok1 := c1.Next() // 레코드 1을 공유 버퍼에 다시 푼다. f0은 그래도 그대로여야 한다
		if !ok0 && !ok1 {
			break
		}
		if ok0 {
			got0 = append(got0, describeField(f0))
		}
		if ok1 {
			got1 = append(got1, describeField(c1.Field()))
		}
	}
	if !slices.Equal(got0, want0) {
		t.Errorf("레코드 0 번갈아 읽은 값이 다르다\n got %q\nwant %q", got0, want0)
	}
	if !slices.Equal(got1, want1) {
		t.Errorf("레코드 1 번갈아 읽은 값이 다르다\n got %q\nwant %q", got1, want1)
	}
}

// TestCursorModeDoesNotAllocateAfterWarmup은 커서 모드에서 배치를 채우고 모든 필드를 읽는 데 예열 뒤
// 할당이 없는지 본다(AGENTS.md §5.6).
func TestCursorModeDoesNotAllocateAfterWarmup(t *testing.T) {
	encoded := scenarioEncoded(t)
	var b batchBuilder
	b.cursorMode = true
	var sink uint64
	run := func() {
		fillBuilder(t, &b, encoded)
		for i := range b.batch.Records {
			for c := b.batch.Records[i].Cursor(); c.Next(); {
				f := c.Field()
				sink += uint64(f.ID) + uint64(len(f.Str)) + uint64(len(f.StrList)) + uint64(len(f.IntList))
			}
		}
	}
	run()
	if allocs := testing.AllocsPerRun(20, run); allocs != 0 {
		t.Errorf("배치 하나에 할당 %.1f번, 기대 0", allocs)
	}
	_ = sink
}

// TestFieldPanicsBeforeNext는 Next 전에 Field를 부르면 조용히 낡은 값을 주지 않고 panic하는지 본다.
func TestFieldPanicsBeforeNext(t *testing.T) {
	encoded := scenarioEncoded(t)
	var b batchBuilder
	b.cursorMode = true
	fillBuilder(t, &b, encoded)
	defer func() {
		if recover() == nil {
			t.Error("Next 전 Field가 panic하지 않았다")
		}
	}()
	b.batch.Records[0].Cursor().Field()
}

// TestCursorFieldCopiesKeepListsWithinRecord는 Field를 복사해 레코드 하나 동안 들고 있어도(ingest
// ClickHouse writer가 그렇게 쓴다) 뒤 목록 필드가 앞 목록 필드의 StrList·IntList를 덮지 않는지 본다.
func TestCursorFieldCopiesKeepListsWithinRecord(t *testing.T) {
	var rec []byte
	appendList := func(id uint64, num protowire.Number, values ...string) {
		var list []byte
		for _, v := range values {
			list = protowire.AppendTag(list, listValues, protowire.BytesType)
			list = protowire.AppendString(list, v)
		}
		var f []byte
		f = protowire.AppendTag(f, fieldFieldID, protowire.VarintType)
		f = protowire.AppendVarint(f, id)
		f = protowire.AppendTag(f, num, protowire.BytesType)
		f = protowire.AppendBytes(f, list)
		rec = protowire.AppendTag(rec, recordFields, protowire.BytesType)
		rec = protowire.AppendBytes(rec, f)
	}
	appendList(10, fieldStrList, "a", "b")
	appendList(11, fieldStrList, "c", "d", "e")
	var ints []byte
	ints = protowire.AppendVarint(ints, 7)
	ints = protowire.AppendVarint(ints, 8)
	for _, id := range []uint64{12, 13} {
		var list []byte
		list = protowire.AppendTag(list, listValues, protowire.BytesType)
		list = protowire.AppendBytes(list, ints)
		var f []byte
		f = protowire.AppendTag(f, fieldFieldID, protowire.VarintType)
		f = protowire.AppendVarint(f, id)
		f = protowire.AppendTag(f, fieldI64List, protowire.BytesType)
		f = protowire.AppendBytes(f, list)
		rec = protowire.AppendTag(rec, recordFields, protowire.BytesType)
		rec = protowire.AppendBytes(rec, f)
	}

	var b batchBuilder
	b.cursorMode = true
	fillBuilder(t, &b, [][]byte{rec})
	var copies []Field
	for c := b.batch.Records[0].Cursor(); c.Next(); {
		copies = append(copies, *c.Field())
	}
	got := make([]string, 0, len(copies))
	for i := range copies {
		got = append(got, describeField(&copies[i]))
	}
	want := []string{
		describeField(&Field{ID: 10, Type: FieldStringList, StrList: [][]byte{[]byte("a"), []byte("b")}}),
		describeField(&Field{ID: 11, Type: FieldStringList, StrList: [][]byte{[]byte("c"), []byte("d"), []byte("e")}}),
		describeField(&Field{ID: 12, Type: FieldInt64List, IntList: []int64{7, 8}}),
		describeField(&Field{ID: 13, Type: FieldInt64List, IntList: []int64{7, 8}}),
	}
	if !slices.Equal(got, want) {
		t.Errorf("복사해 둔 목록 값이 덮어쓰였다\n got %q\nwant %q", got, want)
	}
}
