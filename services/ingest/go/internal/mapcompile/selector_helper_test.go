package mapcompile

import (
	"testing"

	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
)

// selectorOf는 정의 하나만 든 유효 목록의 고르기 표다.
func selectorOf(t testing.TB, p *catalog.Parser) *catalog.Selector {
	t.Helper()
	s, err := catalog.NewSelector([]catalog.ListEntry{{LogTypeID: p.ID, Parser: p}})
	if err != nil {
		t.Fatalf("고르기 표 %s: %v", p.ID, err)
	}
	return s
}
