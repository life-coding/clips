package app

import (
	"testing"

	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/live"
)

// liveModules는 지금 판의 모듈을 카테고리·칸 표와 함께 알려 주고, 판이 바뀌면 Generation이 바뀐다(H12).
func TestLiveModulesFollowsActiveState(t *testing.T) {
	cat, err := catalog.Build()
	if err != nil {
		t.Fatal(err)
	}
	active := live.NewActive(&live.State{Revision: 4, Catalog: cat})
	src := liveModules{active}
	m := cat.Modules[0]
	shape, ok := src.Module(m.ID)
	if !ok || shape.Category != string(m.Category) || shape.Key != m.Key || len(shape.Columns) != len(m.Columns) {
		t.Fatalf("모듈 %d 모양: %+v %v", m.ID, shape, ok)
	}
	if shape.Columns[0].FieldID != m.Columns[0].FieldID {
		t.Fatal("칸 표는 판의 것과 같다")
	}
	if _, ok := src.Module(4_000_000_000); ok {
		t.Fatal("없는 모듈")
	}
	if src.Generation() != 4 {
		t.Fatal("Generation은 판의 리비전")
	}
	active.Store(&live.State{Revision: 5, Catalog: cat})
	if src.Generation() != 5 {
		t.Fatal("판이 바뀌면 Generation도 바뀐다")
	}
}
