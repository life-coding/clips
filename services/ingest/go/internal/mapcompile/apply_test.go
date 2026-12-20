package mapcompile

import (
	"errors"
	"strings"
	"testing"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// acmeAction은 acme 줄을 그 표로 처리했을 때의 action과 schema_version이다.
func acmeAction(t *testing.T, ap *Applier) (string, uint32) {
	t.Helper()
	rec, _ := parseOne(t, ap.active.Load(), acmeParserID, acmeLine)
	return fieldsByID(rec)[uint32(schemagen.FieldAction)].GetStr(), rec.GetSchemaVersion()
}

// TestRollback은 되돌리기를 본다: 버전 1 → 버전 2(사전이 바뀜) → 버전 1을 새 리비전으로 다시 적용하면 버전 1의 결과가
// 돌아오고, 레코드의 schema_version은 그때마다의 전역 리비전이다(ADR-0011 §9-6, 미결정 6의 결정).
func TestRollback(t *testing.T) {
	ap, _ := newApplier(t)
	base := testRef(t).SchemaVersion
	v1 := newFixture(t).bundle(t)
	f2 := newFixture(t)
	f2.dict["tables"].(map[string]any)["acme_action"].(map[string]any)["values"].(map[string]any)["ACCEPT"] = "deny"
	v2 := f2.bundle(t)

	steps := []struct {
		bundle  *Bundle
		action  string
		version uint32
	}{{v1, "allow", base + 1}, {v2, "deny", base + 2}, {v1, "allow", base + 3}}
	for _, s := range steps {
		if _, err := ap.Apply(s.version, []*Bundle{s.bundle}); err != nil {
			t.Fatalf("리비전 %d: %v", s.version, err)
		}
		if action, v := acmeAction(t, ap); action != s.action || v != s.version {
			t.Fatalf("리비전 %d: action %s, schema_version %d, 기대 %s, %d", s.version, action, v, s.action, s.version)
		}
	}
	// 묶음을 모두 내리면 콘텐츠 팩만 남는다. 그 파서의 줄은 표에 없다.
	cat, err := ap.Apply(base+4, nil)
	if err != nil {
		t.Fatal(err)
	}
	if cat.ParserByID(acmeParserID) != nil || len(cat.Modules) != len(schemagen.Modules) {
		t.Fatal("묶음을 내렸는데 등록 모듈이 남았다")
	}
}

// TestStaleRevision은 지금보다 크지 않은 리비전을 거절하고 표를 그대로 두는지 본다(늦게 도착한 앞 리비전이 새 표를
// 덮지 않게).
func TestStaleRevision(t *testing.T) {
	ap, active := newApplier(t)
	base := testRef(t).SchemaVersion
	if _, err := ap.Apply(base+2, []*Bundle{newFixture(t).bundle(t)}); err != nil {
		t.Fatal(err)
	}
	cur := active.Load()
	for _, rev := range []uint32{base + 2, base + 1, 0} {
		if _, err := ap.Apply(rev, nil); !errors.Is(err, ErrStaleRevision) {
			t.Fatalf("리비전 %d: %v, 기대 ErrStaleRevision", rev, err)
		}
	}
	if active.Load() != cur || ap.Revision() != base+2 {
		t.Fatal("거절했는데 표가 바뀌었다")
	}
}

// TestApplyCollectsAllProblems는 여러 묶음의 이유를 모두 모으는지 본다(화면이 한 번에 고칠 수 있게).
func TestApplyCollectsAllProblems(t *testing.T) {
	ap, _ := newApplier(t)
	a := newFixture(t)
	a.mapping["ocsf"] = map[string]any{"class_uid": 4999, "activity_id": 6}
	b := newFixture(t)
	b.moduleIDs[0]["module_id"] = 5
	_, err := ap.Apply(testRef(t).SchemaVersion+1, []*Bundle{a.bundle(t), b.bundle(t)})
	var ce *Error
	if !errors.As(err, &ce) || len(ce.Problems) < 2 || !strings.Contains(err.Error(), "이유") {
		t.Fatalf("이유를 모두 모으지 않았다: %v", err)
	}
}
