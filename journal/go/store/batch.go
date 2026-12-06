// 배치 버퍼: reader가 준 레코드 바이트를 복사해 두고 StoredRecord로 풀어 RecordBatch를 만든다.
//
// 왜 복사하는가: reader의 RecordBytes는 다음 Next에서 덮어쓰인다(journal.Reader 계약).
// 배치는 여러 레코드를 모아야 하고, RETRY면 같은 배치를 그대로 다시 줘야 하므로
// (store-writer.md §5) 레코드 바이트를 배치가 소유하는 버퍼(arena)에 옮겨 둔다.
//
// 두 가지 모드가 있다(store-writer.md §3.1):
//   - 커서 모드(Info.UsesFieldCursor): 레코드 머리만 풀고 필드는 담지 않는다. 필드는 Cursor()가
//     arena에서 배치의 공유 버퍼(cursorShared)로 그때 푼다. 배치 메모리 ≈ arena + 레코드 수 × StoredRecord.
//   - Fields 모드(옛 구현): 지금처럼 Fields를 모두 풀어 둔다. Field 하나가 128바이트라 메모리가 크다.
//
// 할당: arena, Records, (Fields 모드) 각 레코드의 Fields는 **배치를 거듭해도 재사용한다.** 가장 큰 배치만큼
// 커진 뒤에는 레코드마다 할당이 없다 (AGENTS.md §5.6).
package store

import "unsafe"

// recordBytes·fieldBytes는 bytes()가 상한 계산에 더하는 구조체 크기다(store-writer.md §3.1.5).
const (
	recordBytes = int(unsafe.Sizeof(StoredRecord{}))
	fieldBytes  = int(unsafe.Sizeof(Field{}))
)

// batchBuilder는 RecordBatch 하나와 그 바이트를 소유한다. 런너 goroutine 하나만 쓴다.
type batchBuilder struct {
	batch RecordBatch

	// cursorMode면 Fields를 채우지 않고 커서로 읽게 한다(구현이 Info.UsesFieldCursor를 신고했을 때).
	cursorMode bool

	// generation은 배치마다 넣을 스트림 세대 ID다(NewRunner가 정한다).
	generation string

	// arena는 저장할 레코드들의 protobuf 바이트를 이어 붙인 것이다.
	// Records[i]의 Raw·Fields(또는 커서가 읽는) 바이트는 arena[spans[i].start:spans[i].end]를 가리킨다.
	arena []byte
	spans []span

	// fieldCount는 Fields 모드에서 배치에 풀어 둔 필드 수다. bytes()가 센다.
	fieldCount int

	// shared는 커서 모드의 공유 디코딩 버퍼, scratch는 검증용 슬롯, seq는 레코드 번호를 매기는 수다.
	shared  cursorShared
	scratch []Field
	seq     uint64

	// lastEventTimeUS는 이 배치에서 마지막으로 **읽은** 레코드의 event_time_us다.
	// 건너뛴 레코드도 포함한다 — 커밋 위치가 그 레코드 다음까지 가기 때문이다.
	lastEventTimeUS int64
}

// span은 arena 안의 레코드 하나의 구간이다.
type span struct{ start, end int }

// reset은 새 배치를 시작한다. firstOffset은 지금 reader가 다음에 읽을 위치다.
func (b *batchBuilder) reset(stream string, firstOffset uint64) {
	b.batch.Stream = stream
	b.batch.Generation = b.generation
	b.batch.FirstOffset = firstOffset
	b.batch.NextOffset = firstOffset
	b.batch.Records = b.batch.Records[:0]
	b.batch.SchemaVersionHint = 0
	b.arena = b.arena[:0]
	b.spans = b.spans[:0]
	b.fieldCount = 0
	b.shared.invalidate()
	b.lastEventTimeUS = 0
}

// empty는 이 배치가 아무 레코드도 지나가지 않았는지 본다(건너뛴 것도 없다).
func (b *batchBuilder) empty() bool { return b.batch.NextOffset == b.batch.FirstOffset }

// passed는 레코드 하나가 배치를 **지나갔다**고 적는다. 저장하든 건너뛰든 offset은 진행한다
// (streams.md §2: 건너뛴 레코드도 offset은 진행한다).
func (b *batchBuilder) passed(offset uint64, eventTimeUS int64) {
	b.batch.NextOffset = offset + 1
	b.lastEventTimeUS = eventTimeUS
}

// add는 레코드 바이트를 arena에 복사하고 StoredRecord로 푼다.
//
// 돌려준 포인터는 다음 add까지만 유효하다(Records가 자랄 수 있다). 디코딩에 실패하면
// 레코드를 배치에 남기지 않고 오류를 돌려준다. 커서 모드도 여기서 필드까지 한 번 풀어 검증한다
// (store-writer.md §3.1.4) — 그래서 Cursor()의 두 번째 디코딩은 실패하지 않는다.
//
// arena가 자라서 새 배열로 옮겨 가면 앞서 푼 레코드들의 바이트 참조가 낡는다. 그때는
// 그 레코드들을 새 arena에서 **다시 푼다.** arena는 배치를 거듭해도 줄지 않으므로 이 일은
// 가장 큰 배치를 처음 만날 때만 생긴다 — 매 레코드 복사본을 따로 할당하는 것보다 싸다.
func (b *batchBuilder) add(offset uint64, recordBytes []byte) (*StoredRecord, error) {
	start := len(b.arena)
	moved := cap(b.arena)-len(b.arena) < len(recordBytes) && len(b.batch.Records) > 0
	b.arena = append(b.arena, recordBytes...)
	if moved {
		if err := b.redecode(); err != nil {
			b.arena = b.arena[:start]
			return nil, err
		}
	}
	end := len(b.arena)

	records := b.batch.Records
	if len(records) < cap(records) {
		records = records[:len(records)+1]
	} else {
		records = append(records, StoredRecord{})
	}
	rec := &records[len(records)-1]
	rec.Offset = offset
	if err := b.decode(b.arena[start:end], rec); err != nil {
		b.arena = b.arena[:start]
		return nil, err
	}
	b.batch.Records = records
	b.spans = append(b.spans, span{start: start, end: end})
	b.fieldCount += len(rec.Fields)
	return rec, nil
}

// decode는 모드에 맞게 buf를 rec에 푼다.
func (b *batchBuilder) decode(buf []byte, rec *StoredRecord) error {
	if !b.cursorMode {
		rec.encoded = nil
		return decodeRecord(buf, rec)
	}
	checked, err := decodeWire(buf, rec, b.scratch[:0], false)
	b.scratch = checked[:0]
	if err != nil {
		return err
	}
	rec.Fields = nil
	rec.encoded = buf
	rec.shared = &b.shared
	b.seq++
	rec.seq = b.seq
	return nil
}

// drop은 방금 add한 레코드를 배치에서 뺀다. FLAG_SKIP_STORE를 add 뒤에 알게 되기 때문이다
// — flags는 디코딩해야 보이고, 디코딩은 arena 안에서 한다.
func (b *batchBuilder) drop() {
	last := len(b.spans) - 1
	b.fieldCount -= len(b.batch.Records[last].Fields)
	b.arena = b.arena[:b.spans[last].start]
	b.spans = b.spans[:last]
	b.batch.Records = b.batch.Records[:last]
	b.shared.invalidate()
}

// redecode는 arena가 옮겨 간 뒤 앞서 푼 레코드들을 새 arena에서 다시 푼다.
// 이미 한 번 성공한 바이트이므로 실패하면 불변식 위반이지만, panic하지 않고 오류로 올린다.
func (b *batchBuilder) redecode() error {
	b.shared.invalidate()
	for i := range b.spans {
		if err := b.decode(b.arena[b.spans[i].start:b.spans[i].end], &b.batch.Records[i]); err != nil {
			return err
		}
	}
	return nil
}

// recordCount는 저장할 레코드 수다(건너뛴 것은 빠진다).
func (b *batchBuilder) recordCount() int { return len(b.batch.Records) }

// bytes는 배치가 잡는 메모리다: arena 바이트 + 레코드 수 × StoredRecord + (Fields 모드) 필드 수 × Field.
// 런너가 MaxBatchBytes와 견준다(store-writer.md §3.1.5). 예전에는 arena만 세어 Fields 모드의 풀어 둔
// 필드(필드 98개 레코드 1만 건에 약 200MB)를 묶지 못했다(C6).
func (b *batchBuilder) bytes() int {
	return len(b.arena) + len(b.batch.Records)*recordBytes + b.fieldCount*fieldBytes
}

// seal은 SchemaVersionHint를 채운다. 레코드가 모두 같은 schema_version이면 그 값이고,
// 섞여 있거나 비어 있으면 0이다 — 구현은 0이면 레코드마다 본다(store-writer.md §2 "섞여 있으면
// 레코드마다 보고").
func (b *batchBuilder) seal() {
	records := b.batch.Records
	if len(records) == 0 {
		b.batch.SchemaVersionHint = 0
		return
	}
	hint := records[0].SchemaVersion
	for i := 1; i < len(records); i++ {
		if records[i].SchemaVersion != hint {
			hint = 0
			break
		}
	}
	b.batch.SchemaVersionHint = hint
}

// schemaVersionOf는 offset 레코드의 schema_version을 찾는다. 거절 레코드를 로그에 남길 때
// 쓴다(store-writer.md §5 "schema_version과 함께 기록한다"). 없으면 false다.
func (b *batchBuilder) schemaVersionOf(offset uint64) (uint32, bool) {
	records := b.batch.Records
	lo, hi := 0, len(records)
	for lo < hi {
		mid := int(uint(lo+hi) >> 1)
		if records[mid].Offset < offset {
			lo = mid + 1
		} else {
			hi = mid
		}
	}
	if lo < len(records) && records[lo].Offset == offset {
		return records[lo].SchemaVersion, true
	}
	return 0, false
}
