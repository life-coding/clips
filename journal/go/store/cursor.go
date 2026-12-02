// 필드 커서(store-writer.md §3.1): 커서 모드 레코드의 필드를 배치 arena에서 그때 푼다.
//
// 왜 필요한가: Fields 모드는 레코드마다 필드를 모두 풀어 둔다. Field 하나가 128바이트라 필드 98개짜리
// 레코드 1만 건이면 배치 하나가 힙 약 216MiB를 썼고, 배치 바이트 상한(arena만 셈)이 그것을 묶지
// 못했다(C6). 커서 모드는 레코드 바이트(arena)와 레코드 머리만 들고, 필드는 배치에 하나뿐인 버퍼
// (cursorShared)에 필요한 레코드를 다시 푼다. Java 런너(BatchBuffer)와 같은 방식이다.
package store

// cursorShared는 배치 하나에 하나 있는 디코딩 버퍼다. 런너 goroutine 하나만 쓴다.
type cursorShared struct {
	// fields는 ownerSeq 레코드의 필드를 field_id 오름차순으로 담는다. 가장 필드가 많은 레코드만큼 자라
	// 재사용한다.
	fields []Field
	// ownerSeq는 fields에 풀려 있는 레코드의 seq다. 0이면 없거나 낡았다.
	ownerSeq uint64
	// header는 다시 풀 때 머리 값을 받는 자리다(쓰지 않는다). 레코드의 머리를 덮지 않으려고 따로 둔다.
	header StoredRecord
}

// invalidate는 풀어 둔 것을 버린다. arena가 옮겨 가거나 배치가 바뀔 때 부른다.
func (s *cursorShared) invalidate() { s.ownerSeq = 0 }

// fieldsOf는 rec의 필드를 풀어(이미 풀려 있으면 그대로) 돌려준다.
//
// 레코드는 배치에 넣을 때 한 번 다 풀어 검증했다(store-writer.md §3.1.4). 그래서 여기서 실패하면 arena가
// 깨졌다는 뜻이고 구현 결함이다 — 오류를 돌려줄 자리가 없는 인터페이스라 panic한다.
func (s *cursorShared) fieldsOf(rec *StoredRecord) []Field {
	if s.ownerSeq == rec.seq && rec.seq != 0 {
		return s.fields
	}
	s.ownerSeq = 0
	s.header.Offset = rec.Offset
	fields, err := decodeWire(rec.encoded, &s.header, s.fields[:0], true)
	if err != nil {
		panic("store: 검증한 레코드를 다시 풀지 못했다: " + err.Error())
	}
	sortFieldsByID(fields)
	s.fields = fields
	s.ownerSeq = rec.seq
	return fields
}

// recordCursor는 FieldCursor 구현이다. StoredRecord마다 하나를 두고 Cursor()가 되돌려 쓴다.
type recordCursor struct {
	rec *StoredRecord
	// pos는 지금 필드의 위치다. -1은 Next를 아직 안 불렀다는 뜻이다.
	pos int
	// cur는 커서 모드에서 지금 필드의 사본이다. 다른 레코드의 커서가 공유 버퍼를 다시 풀어도 이 커서의
	// Field()가 바뀌지 않게 복사해 둔다(128바이트 복사, 할당 없음).
	cur Field
	// strList·intList는 목록 값의 사본 저장소다. 공유 버퍼의 목록 배열은 다시 풀면 덮어쓰이기 때문이다.
	// 한 번 훑는 동안은 필드마다 **덧붙이기만** 한다 — 호출자가 Field를 복사해 레코드 하나 동안 들고 있어도
	// 앞 목록 필드의 StrList·IntList가 덮어쓰이지 않게 한다. Cursor()가 처음으로 되돌릴 때 비운다.
	strList [][]byte
	intList []int64
}

func (c *recordCursor) reset(rec *StoredRecord) {
	c.rec = rec
	c.pos = -1
	c.strList = c.strList[:0]
	c.intList = c.intList[:0]
}

// fields는 이 레코드의 필드(field_id 오름차순)다.
func (c *recordCursor) fields() []Field {
	r := c.rec
	if r.encoded == nil {
		return r.Fields
	}
	return r.shared.fieldsOf(r)
}

// Next는 FieldCursor.Next다.
func (c *recordCursor) Next() bool {
	if c.rec == nil {
		return false
	}
	fields := c.fields()
	if c.pos+1 >= len(fields) {
		c.pos = len(fields)
		return false
	}
	c.pos++
	if c.rec.encoded != nil {
		c.copyCurrent(&fields[c.pos])
	}
	return true
}

// Field는 FieldCursor.Field다. Next가 true를 돌려주지 않은 상태에서 부르면 panic한다(호출자 결함).
func (c *recordCursor) Field() *Field {
	if c.rec == nil || c.pos < 0 {
		panic("store: FieldCursor.Field를 Next가 true를 돌려주기 전에 불렀다")
	}
	if c.rec.encoded == nil {
		if c.pos >= len(c.rec.Fields) {
			panic("store: FieldCursor.Field를 Next가 false를 돌려준 뒤에 불렀다")
		}
		return &c.rec.Fields[c.pos]
	}
	if c.pos >= len(c.rec.shared.fieldsOf(c.rec)) {
		panic("store: FieldCursor.Field를 Next가 false를 돌려준 뒤에 불렀다")
	}
	return &c.cur
}

func (c *recordCursor) copyCurrent(f *Field) {
	c.cur = *f
	switch f.Type {
	case FieldStringList:
		start := len(c.strList)
		c.strList = append(c.strList, f.StrList...)
		c.cur.StrList = c.strList[start:len(c.strList):len(c.strList)]
		c.cur.IntList = nil
	case FieldInt64List:
		start := len(c.intList)
		c.intList = append(c.intList, f.IntList...)
		c.cur.IntList = c.intList[start:len(c.intList):len(c.intList)]
		c.cur.StrList = nil
	default:
		c.cur.StrList = nil
		c.cur.IntList = nil
	}
}
