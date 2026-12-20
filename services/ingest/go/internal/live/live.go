// Package live는 데이터 경로가 지금 쓰는 설정 한 판(로그 유형 표 + 장비 식별 표)을 가리키는 참조다
// (docs/spec/ingest-config.md §4.6 실행 중 반영).
//
// 두 표를 한 포인터로 묶는 이유: 장비가 가리키는 로그 유형과 로그 유형 정의가 언제나 같은 판에서 와야 한다(IC-D11).
// 따로 바꾸면 배치 하나가 새 장비 표와 옛 파서 표를 함께 볼 수 있다.
package live

import (
	"sync/atomic"

	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/devtable"
)

// State는 설정 한 판이다. 만든 뒤 바뀌지 않는다.
type State struct {
	// Revision은 이 판의 설정 리비전이다. 스냅샷을 아직 적용하지 않았으면 콘텐츠 schema_version이다.
	Revision uint64
	Catalog  *catalog.Catalog
	Devices  *devtable.Table
}

// Active는 파싱 일꾼이 읽는 판의 참조다. copy-on-write다.
//
// 쓰는 법: 파싱 일꾼은 **배치를 시작할 때 Load를 한 번** 부르고 그 배치 끝까지 그 판만 쓴다. 그래서 배치 하나는 한 판으로만
// 처리된다(IC-R13). 스레드 안전: Load·Store를 여러 고루틴이 함께 불러도 된다. Store의 순서는 호출자(confsync)가 정한다.
type Active struct {
	cur atomic.Pointer[State]
}

// NewActive는 s를 가리키는 참조를 만든다. s와 그 안의 두 표는 nil이 아니어야 한다.
func NewActive(s *State) *Active {
	a := &Active{}
	a.cur.Store(s)
	return a
}

// Load는 지금 판이다. nil이 아니다.
func (a *Active) Load() *State { return a.cur.Load() }

// Store는 판을 바꾼다. 이미 Load한 배치는 앞 판으로 끝까지 간다.
func (a *Active) Store(s *State) { a.cur.Store(s) }
