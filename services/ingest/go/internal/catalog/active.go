// 지금 쓰는 표 하나를 가리키는 참조. 실행 중 매핑 적용(작업 D3, ADR-0011 §9-3)이 이것을 바꿔 끼운다.

package catalog

import "sync/atomic"

// Active는 파싱 일꾼이 쓰는 Catalog의 참조다. copy-on-write다 — Catalog는 만든 뒤 바뀌지 않으므로 새 표를
// 다 만든 뒤 참조만 원자적으로 바꾼다.
//
// 쓰는 법: 파싱 일꾼은 **배치를 시작할 때 Load를 한 번** 부르고 그 배치 끝까지 그 표만 쓴다. 그래서 배치 하나는
// 한 버전의 표로만 처리된다(배치 중간에 Store가 와도 그 배치에는 영향이 없다).
//
// 스레드 안전: Load·Store를 여러 고루틴이 함께 불러도 된다. Store끼리의 순서는 호출자(mapcompile.Applier)가
// 정한다.
type Active struct {
	cur atomic.Pointer[Catalog]
}

// NewActive는 c를 가리키는 참조를 만든다. c는 nil이 아니어야 한다.
func NewActive(c *Catalog) *Active {
	a := &Active{}
	a.cur.Store(c)
	return a
}

// Load는 지금 표를 돌려준다. nil이 아니다.
func (a *Active) Load() *Catalog { return a.cur.Load() }

// Store는 표를 바꾼다. 이미 Load한 배치는 앞 표로 끝까지 간다.
func (a *Active) Store(c *Catalog) { a.cur.Store(c) }
