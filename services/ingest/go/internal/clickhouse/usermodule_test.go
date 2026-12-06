package clickhouse

import (
	"testing"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// fakeModules는 지금 판의 사용자 모듈을 흉내 낸다. calls로 Module이 판마다 한 번만 불리는지 본다.
type fakeModules struct {
	gen     uint64
	modules map[uint32]ModuleShape
	calls   int
}

func (f *fakeModules) Generation() uint64 { return f.gen }

func (f *fakeModules) Module(id uint32) (ModuleShape, bool) {
	f.calls++
	m, ok := f.modules[id]
	return m, ok
}

// userColumns는 server 변환기(H11)가 만드는 모양이다: 블록 시작 base, 원래 이름 base+k, raw base+500+k.
func userColumns(base uint32) []schemagen.Column {
	return []schemagen.Column{
		{Name: "src", FieldID: schemagen.FieldID(base), RawFieldID: schemagen.FieldID(base + 500), Type: schemagen.TypeIP,
			Mapped: true, QueryName: "src", Collation: "n/a"},
		{Name: "syslog.hostname", FieldID: schemagen.FieldID(base + 1), RawFieldID: schemagen.FieldID(base + 501),
			Type: schemagen.TypeString, QueryName: "syslog.hostname", Collation: "ci"},
	}
}

func TestUserModuleLayoutFromSource(t *testing.T) {
	const id, base = 1_000_000_001, 1_000_001_000
	src := &fakeModules{gen: 7, modules: map[uint32]ModuleShape{
		id:            {Key: "user_1000000001", Category: "traffic", Columns: userColumns(base)},
		1_000_000_002: {Key: "user_1000000002", Category: RawCategory, Columns: userColumns(base + 1000)},
		1_000_000_003: {Key: "user_1000000003", Category: "no_such_category", Columns: userColumns(base + 2000)},
	}}
	w, err := New(Config{Modules: src})
	if err != nil {
		t.Fatal(err)
	}
	w.syncModules()
	l := w.userLayout(id)
	if l == nil || l.table.name != "log_traffic" {
		t.Fatalf("사용자 모듈은 그 카테고리 테이블로: %+v", l)
	}
	if dc, ok := l.device(base + 1); !ok || string(dc.name) != "syslog.hostname" || dc.raw || dc.key == foldNone {
		t.Fatalf("장비 고유 칸: %+v %v", dc, ok)
	}
	if dc, ok := l.device(base + 501); !ok || !dc.raw {
		t.Fatalf("raw 칸: %+v %v", dc, ok)
	}
	if w.userLayout(id) != l || src.calls != 1 {
		t.Fatalf("같은 판에서는 다시 묻지 않는다: calls %d", src.calls)
	}
	for _, bad := range []uint32{1_000_000_002, 1_000_000_003, 1_000_000_009} {
		if w.userLayout(bad) != nil {
			t.Fatalf("module %d: 원문 테이블·모르는 카테고리·없는 모듈은 거절(nil)", bad)
		}
	}
	calls := src.calls
	w.userLayout(1_000_000_009)
	if src.calls != calls {
		t.Fatal("없다는 답도 같은 판에서는 기억한다")
	}

	// 판이 바뀌면(로그 유형을 되돌림) 다시 묻고, 빠진 모듈은 거절한다.
	src.gen = 8
	delete(src.modules, id)
	w.syncModules()
	if w.userLayout(id) != nil {
		t.Fatal("새 판에 없는 모듈은 거절한다")
	}
}

func TestNoSourceRejectsUserModule(t *testing.T) {
	w, err := New(Config{})
	if err != nil {
		t.Fatal(err)
	}
	w.syncModules()
	if w.userLayout(1_000_000_001) != nil {
		t.Fatal("ModuleSource가 없으면 빌드 표 밖의 모듈은 거절한다")
	}
}
