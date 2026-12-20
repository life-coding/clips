package mapcompile

import (
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"sync"
	"testing"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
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
			t.Fatal("go.work가 있는 저장소 루트를 찾지 못했다")
		}
		dir = parent
	}
}

var (
	refOnce sync.Once
	refVal  *Reference
	refErr  error
)

// testRef는 저장소의 schema/를 콘텐츠 팩으로 읽는다(테스트마다 다시 읽지 않는다).
func testRef(t testing.TB) *Reference {
	t.Helper()
	refOnce.Do(func() { refVal, refErr = LoadReference(filepath.Join(repoRoot(t), "schema")) })
	if refErr != nil {
		t.Fatalf("LoadReference: %v", refErr)
	}
	return refVal
}

// TestContentMatchesGenerated는 실행 중 컴파일러를 콘텐츠 팩(schema/) 전체에 돌린 결과가 생성물(schemagen)과 같음을
// 본다. 파서 정의·모듈·칸 표·매핑 표·사전이 하나도 다르지 않아야 한다 — 실행 중 표와 생성 코드가 같은 규칙에서
// 나온다는 증거다(ADR-0011 §9-2). 다르면 Java 생성기와 이 컴파일러 중 한쪽 규칙이 바뀐 것이다.
func TestContentMatchesGenerated(t *testing.T) {
	ref := testRef(t)
	got, err := ref.CompileContent()
	if err != nil {
		t.Fatalf("CompileContent: %v", err)
	}
	want := catalog.Generated()
	if ref.SchemaVersion != want.SchemaVersion {
		t.Errorf("schema_version: %d, 생성물 %d", ref.SchemaVersion, want.SchemaVersion)
	}
	if !reflect.DeepEqual(ref.deviceTypes, want.DeviceTypes) {
		t.Errorf("장비 종류 표가 다르다: %v / %v", ref.deviceTypes, want.DeviceTypes)
	}
	if !reflect.DeepEqual(ref.retiredDevices, schemagen.RetiredDeviceTypeCodes) {
		t.Errorf("폐기 장비 코드가 다르다")
	}
	compareSlices(t, "파서", got.Parsers, want.Parsers)
	compareSlices(t, "모듈", got.Modules, want.Modules)
	if len(got.Columns) != len(want.Columns) || len(got.Mappings) != len(want.Mappings) {
		t.Fatalf("모듈 수: 칸 표 %d/%d, 매핑 %d/%d", len(got.Columns), len(want.Columns), len(got.Mappings), len(want.Mappings))
	}
	for id := range want.Columns {
		compareSlices(t, fmt.Sprintf("칸 표 %d", id), got.Columns[id], want.Columns[id])
		compareSlices(t, fmt.Sprintf("매핑 %d", id), got.Mappings[id], want.Mappings[id])
	}
	if !reflect.DeepEqual(got.IntDicts, want.IntDicts) {
		t.Errorf("정수 사전이 다르다:\n받음 %v\n기대 %v", keysOf(got.IntDicts), keysOf(want.IntDicts))
	}
	if !reflect.DeepEqual(got.StringDicts, want.StringDicts) {
		t.Errorf("문자열 사전이 다르다:\n받음 %v\n기대 %v", keysOf(got.StringDicts), keysOf(want.StringDicts))
	}
	// 펼치기 표도 생성물과 같아야 한다(D5). 칸 표의 Mapped(펼치기 칸 포함)는 위 칸 표 비교가 본다.
	if len(got.Expands) != len(want.Expands) {
		t.Errorf("펼치기 모듈 %d개, 생성물 %d개", len(got.Expands), len(want.Expands))
	}
	for id, w := range want.Expands {
		if g, ok := got.Expands[id]; !ok || !reflect.DeepEqual(g, w) {
			t.Errorf("펼치기 표 %d가 다르다\n받음 %+v\n기대 %+v", id, g, w)
		}
	}
}

func compareSlices[T any](t *testing.T, what string, got, want []T) {
	t.Helper()
	if len(got) != len(want) {
		t.Errorf("%s: %d개, 생성물 %d개", what, len(got), len(want))
		return
	}
	for i := range want {
		if !reflect.DeepEqual(got[i], want[i]) {
			t.Errorf("%s[%d]이 다르다\n받음 %+v\n기대 %+v", what, i, got[i], want[i])
		}
	}
}

func keysOf[V any](m map[string]V) []string { return dataKeys(m) }
