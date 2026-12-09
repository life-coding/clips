// StoreWriter 경계 타입. spec/interfaces/store-writer.md §3을 **문서 그대로** 옮겼다.
//
// 문서와 코드가 다르면 문서가 기준이다(docs/plan/tasks/C3.md). 이 파일의 타입·필드를
// 바꾸려면 먼저 spec/ 단독 PR로 문서를 고친다 (store-writer.md §8, AGENTS.md §5.4).
package store

import (
	"context"
	"time"
)

// StoreWriter는 Journal의 store 소비자다.
//
// 구현은 **동시 호출을 가정하지 않는다.** 소비자 하나에 인스턴스 하나, goroutine 하나다.
//
// 런너(Runner)가 이 인터페이스를 부르는 규칙은 doc.go의 "StoreWriter 구현자가 할 일"을 본다.
// 이름이 패키지 이름과 겹치는 것(store.StoreWriter)은 store-writer.md §3이 정한 것이다.
type StoreWriter interface {
	// Info는 구현의 이름과 성질을 돌려준다.
	Info() Info

	// Write는 배치 하나를 저장한다. ctx가 끊기면 RETRY로 돌려준다.
	Write(ctx context.Context, batch *RecordBatch) (WriteResult, error)

	// Flush는 버퍼에 들고 있는 것을 모두 지속시킨다.
	Flush(ctx context.Context) (WriteResult, error)

	// ApplyRetention은 보관 기간이 지난 데이터를 지운다.
	ApplyRetention(ctx context.Context, now time.Time) (RetentionResult, error)

	// Close는 남은 것을 지속시키고 자원을 닫는다.
	Close() error
}

// RecordBatch는 저장할 레코드 묶음이다. 런너가 재사용하므로 구현은 **Write가 돌아간 뒤
// 이 구조체와 그 안의 슬라이스를 들고 있지 않는다**(복사해서 보관한다).
type RecordBatch struct {
	Stream string
	// Generation은 스트림의 세대 ID다(segment-format.md §8.1) — 소문자 16진수 32자. 멱등 키
	// (stream, generation, offset)의 가운데 부분이다(store-writer.md §4). 런너가 언제나 채운다. 빈 값은 "세대 없음"
	// (§4.8 이행 규칙: 이 변경 전 저장소 행)이다.
	Generation        string
	FirstOffset       uint64
	NextOffset        uint64
	Records           []StoredRecord
	SchemaVersionHint uint32
}

// StoredRecord는 Journal 레코드에 그 레코드의 offset을 붙인 것이다.
//
// Fields는 field_id 오름차순이다. 값이 없는 필드는 들어 있지 않다.
// Raw와 Fields의 바이트·문자열은 batch가 재사용하는 버퍼를 가리킬 수 있다.
//
// 런너가 커서 모드(Info.UsesFieldCursor)로 만든 레코드는 Fields가 nil이다. 필드는 Cursor()로 읽는다
// (store-writer.md §3.1).
type StoredRecord struct {
	Offset          uint64
	EventTimeMicros int64
	RecvTimeMicros  int64
	TenantID        uint32
	SiteID          uint32
	DeviceID        uint64
	DeviceType      uint32
	ModuleID        uint32
	SchemaVersion   uint32
	Flags           uint32
	Raw             []byte
	Fields          []Field
	// ExpandIndex·ExpandCount는 펼친 레코드의 묶음 안 순번과 묶음 크기다(record.proto 12·13,
	// spec/journal/expand.md §3.2). 펼치지 않은 레코드는 둘 다 0이다. 디코더가 X2(§4.4)를 이미 걸었으므로
	// 0이 아니면 언제나 ExpandIndex < ExpandCount ≤ 64다. 원문(Raw)은 ExpandIndex 0인 머리에만 있다 —
	// 머리의 offset은 Offset − ExpandIndex다(§4.2). 묶음의 레코드가 모두 있다고 가정하지 않는다(X1).
	ExpandIndex uint32
	ExpandCount uint32

	// 아래는 구현 전용이다(store-writer.md §3.1 "내보내지 않는 필드").

	// encoded는 커서 모드에서 이 레코드의 protobuf 바이트(배치 arena)다. nil이면 Fields 모드다.
	encoded []byte
	// shared는 커서 모드에서 배치가 하나 가진 디코딩 버퍼다.
	shared *cursorShared
	// seq는 배치 안에서 이 레코드를 가리키는 번호다. shared에 지금 누가 풀려 있는지 가린다.
	seq uint64
	// cur는 Cursor()가 돌려주는 커서다. 레코드마다 하나를 재사용한다(할당 없음).
	cur recordCursor
	// expandMalformed는 디코더가 X2 위반으로 펼치기 칸을 0으로 만들었다는 표시다. 런너가 세고 경고한다.
	expandMalformed bool
}

// Field는 field_id 하나와 그 값이다. Type이 어느 칸이 유효한지 정한다.
type Field struct {
	ID      uint32
	Type    FieldType
	Str     []byte // STRING: UTF-8. 문자열로 변환하지 않는다
	Int     int64  // INT64, TIMESTAMP(마이크로초)
	Float   float64
	Bool    bool
	IP      []byte // 4바이트 또는 16바이트
	StrList [][]byte
	IntList []int64
}

// FieldType은 Field의 어느 칸이 유효한지 나타낸다.
type FieldType uint8

// FieldType 값. 0은 "값 없음"이고 Field에 담기지 않는다.
const (
	FieldString FieldType = iota + 1
	FieldInt64
	FieldDouble
	FieldBool
	FieldIP
	FieldTimestamp
	FieldStringList
	FieldInt64List
)

// WriteStatus는 Write·Flush 결과의 종류다. 런너가 할 일은 store-writer.md §5 표가 정한다.
type WriteStatus uint8

// WriteStatus 값. 0은 쓰지 않는다 — 구현이 채우지 않은 결과를 런너가 계약 위반으로 잡게 한다.
const (
	WriteOK      WriteStatus = iota + 1 // 모두 받았다
	WriteRetry                          // 같은 배치를 그대로 다시 준다
	WritePartial                        // 일부는 영구히 저장할 수 없다
)

// WriteResult는 Write·Flush의 결과다.
type WriteResult struct {
	Status            WriteStatus
	DurableNextOffset uint64 // 이 값까지는 지속되어 조회된다
	Written           int
	Rejected          []RejectedRecord
	RetryAfter        time.Duration
}

// RejectedRecord는 영구히 저장할 수 없는 레코드 하나와 그 이유다.
type RejectedRecord struct {
	Offset uint64
	Reason string
}

// RetentionResult는 ApplyRetention 한 번의 결과다. More가 true면 런너가 곧 다시 부른다.
type RetentionResult struct {
	DeletedRecords uint64
	DeletedBytes   uint64
	More           bool
}

// Info는 구현의 이름과 성질이다. 런너가 커밋 주기와 배치 크기를 정할 때 쓴다.
type Info struct {
	Name             string
	Idempotent       bool
	ReadAfterWrite   bool
	MaxBatchRecords  int
	SupportedStreams []string

	// UsesFieldCursor는 구현이 필드를 StoredRecord.Cursor()로만 읽는다는 신고다(store-writer.md §3.1).
	// true면 런너가 Fields를 채우지 않는다(nil). false(기본값)면 지금처럼 Fields를 채운다 — 신고하지 않은
	// 옛 구현이 빈 Fields를 조용히 받아 값을 잃지 않게 하는 장치다.
	UsesFieldCursor bool
}

// FieldCursor는 레코드의 필드를 field_id 오름차순으로 하나씩 준다. 값이 없는 필드는 주지 않는다.
// Java FieldCursor와 같은 값·같은 순서다. 동시 사용을 가정하지 않는다 (store-writer.md §3.1).
type FieldCursor interface {
	// Next는 다음 필드로 간다. 처음 부르면 첫 필드로 간다. 더 없으면 false.
	Next() bool

	// Field는 현재 필드다. Next가 true를 돌려준 뒤에만 부른다.
	//
	// 돌려준 *Field는 이 커서의 다음 Next까지 유효하다. 그 안의 Str·IP·StrList 바이트는 Write가
	// 돌아갈 때까지 유효하다(Raw와 같은 규약). 보관하려면 복사한다.
	Field() *Field
}

// Cursor는 이 레코드의 필드 커서를 돌려준다(store-writer.md §3.1).
//
// 런너가 커서 모드로 만든 레코드면 배치의 원본 바이트에서 필드를 그때 푼다. 그 밖의 레코드(Fields를
// 채운 레코드, 테스트에서 손으로 만든 레코드)면 Fields를 차례로 준다.
//
// 같은 레코드에서 다시 부르면 처음부터 다시 훑는다 — 레코드마다 같은 커서를 되돌려 쓰므로, 한 레코드를
// 커서 둘로 동시에 훑을 수 없다. 다른 레코드의 커서와 번갈아 써도 된다(바꿀 때마다 다시 푼다).
// 할당하지 않는다.
func (r *StoredRecord) Cursor() FieldCursor {
	r.cur.reset(r)
	return &r.cur
}
