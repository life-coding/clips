// JournalRecord protobuf 바이트를 StoredRecord에 풀어 넣는다 (spec/journal/record.proto).
//
// 왜 생성 코드(proto.Unmarshal)를 쓰지 않는가: 생성 메시지는 문자열·바이트 필드마다 새로
// 할당하고 Field를 포인터 슬라이스로 만든다. 런너는 레코드마다 객체를 만들지 않아야 하고
// (AGENTS.md §5.6), StoredRecord는 store-writer.md §3이 "배치가 재사용하는 버퍼를 가리킬 수
// 있다"고 정한 평평한 구조체다. 그래서 와이어 바이트를 직접 읽고, 모든 바이트 값은 배치
// 버퍼의 구간을 가리키게 한다.
//
// 입력은 reader가 record_crc32c를 확인한 바이트지만 **그래도 적대적이라고 본다**
// (docs/coding-rules.md §3.1). 모든 길이는 protowire가 남은 입력과 대조하고, 루프는
// 입력 길이로 끝난다.
package store

import (
	"errors"
	"fmt"
	"math"

	"google.golang.org/protobuf/encoding/protowire"
)

// record.proto의 필드 번호.
//
// 손으로 적은 번호라 proto가 바뀌어도 컴파일이 알려 주지 않는다. TestFieldNumbersMatchDescriptor가
// 생성 기술자와 대조한다(C2와 같은 방식).
const (
	recordEventTimeUS   = protowire.Number(1)
	recordRecvTimeUS    = protowire.Number(2)
	recordTenantID      = protowire.Number(3)
	recordSiteID        = protowire.Number(4)
	recordDeviceID      = protowire.Number(5)
	recordDeviceType    = protowire.Number(6)
	recordModuleID      = protowire.Number(7)
	recordSchemaVersion = protowire.Number(8)
	recordFlags         = protowire.Number(9)
	recordRaw           = protowire.Number(10)
	recordFields        = protowire.Number(11)
	recordExpandIndex   = protowire.Number(12)
	recordExpandCount   = protowire.Number(13)

	fieldFieldID = protowire.Number(1)
	fieldStr     = protowire.Number(2)
	fieldI64     = protowire.Number(3)
	fieldF64     = protowire.Number(4)
	fieldB       = protowire.Number(5)
	fieldIP      = protowire.Number(6)
	fieldTsUs    = protowire.Number(7)
	fieldStrList = protowire.Number(8)
	fieldI64List = protowire.Number(9)

	// listValues는 StringList.values와 Int64List.values의 번호다. 둘 다 1이다.
	listValues = protowire.Number(1)
)

// expandMaxCount는 한 줄에서 나오는 레코드 수의 상한이다(spec/journal/expand.md §5: rows 상한 64).
// 이보다 큰 expand_count는 형식 위반이다(X2).
const expandMaxCount = 64

// flagSkipStore는 record.proto의 FLAG_SKIP_STORE(0x0001)다. store 소비자는 이 레코드를
// 건너뛴다 (streams.md §2, store-writer.md §1). 번호 대조는 TestFieldNumbersMatchDescriptor가 한다.
const flagSkipStore uint32 = 0x0001

// errMalformed는 와이어 형식이 깨진 레코드다.
var errMalformed = errors.New("store: JournalRecord 와이어 형식이 깨졌다")

// decodeRecord는 buf(레코드 하나의 protobuf 바이트)를 rec에 풀어 넣는다.
//
// rec.Raw와 Field의 바이트 값은 **buf를 가리킨다.** 호출자는 buf를 rec보다 오래 살려 둔다.
// rec.Fields와 그 안의 StrList·IntList는 길이만 0으로 돌려 재사용한다 — 배치를 거듭해도
// 가장 큰 레코드만큼만 메모리를 잡는다. rec.Offset은 건드리지 않는다.
//
// 모르는 필드 번호와 맞지 않는 와이어 타입은 **건너뛴다**(추가 호환, segment-format.md §10).
// 값이 없는 Field는 담지 않는다(store-writer.md §3 "값이 없는 필드는 들어 있지 않다").
func decodeRecord(buf []byte, rec *StoredRecord) error {
	fields, err := decodeWire(buf, rec, rec.Fields[:0], true)
	if err != nil {
		return err
	}
	sortFieldsByID(fields)
	rec.Fields = fields
	return nil
}

// decodeWire는 buf를 rec의 머리(Offset·Fields·구현 전용 필드는 건드리지 않는다)와 fields에 푼다.
//
// keepFields가 false면 필드를 **검증만** 하고 담지 않는다 — 커서 모드가 배치에 넣기 전에 깨진 레코드를
// 거르는 데 쓴다(store-writer.md §3.1.4). 그때는 fields의 첫 슬롯 하나만 되풀이해 쓰고 fields[:0]을
// 돌려준다(용량 유지). keepFields가 true면 정렬하지 않은 채 돌려준다.
func decodeWire(buf []byte, rec *StoredRecord, fields []Field, keepFields bool) ([]Field, error) {
	resetHeader(rec)
	for len(buf) > 0 {
		num, typ, n := protowire.ConsumeTag(buf)
		if n < 0 {
			return fields, fmt.Errorf("%w: 태그: %w", errMalformed, protowire.ParseError(n))
		}
		buf = buf[n:]
		if typ == protowire.VarintType && (num >= recordEventTimeUS && num <= recordFlags ||
			num == recordExpandIndex || num == recordExpandCount) {
			v, m := protowire.ConsumeVarint(buf)
			if m < 0 {
				return fields, fmt.Errorf("%w: 필드 %d: %w", errMalformed, num, protowire.ParseError(m))
			}
			buf = buf[m:]
			setHeaderVarint(rec, num, v)
			continue
		}
		if typ == protowire.BytesType && (num == recordRaw || num == recordFields) {
			v, m := protowire.ConsumeBytes(buf)
			if m < 0 {
				return fields, fmt.Errorf("%w: 필드 %d: %w", errMalformed, num, protowire.ParseError(m))
			}
			buf = buf[m:]
			if num == recordRaw {
				rec.Raw = v
				continue
			}
			var err error
			if keepFields {
				if fields, err = appendField(fields, v); err != nil {
					return fields, err
				}
				continue
			}
			checked, err := appendField(fields[:0], v)
			fields = checked[:0]
			if err != nil {
				return fields, err
			}
			continue
		}
		m := protowire.ConsumeFieldValue(num, typ, buf)
		if m < 0 {
			return fields, fmt.Errorf("%w: 필드 %d 건너뛰기: %w", errMalformed, num, protowire.ParseError(m))
		}
		buf = buf[m:]
	}
	normalizeExpand(rec)
	return fields, nil
}

// normalizeExpand는 펼치기 칸에 expand.md §4.4 X2를 건다: expand_index ≥ expand_count이거나
// expand_count > 64이면 두 값을 0(펼치지 않은 레코드)으로 본다. 레코드는 버리지 않는다(X1).
//
// 왜 디코더에서 하는가: 이 값으로 원문 줄 키(offset − expand_index, §4.2)를 만드는 저장소가 손상 값을 받으면
// 엉뚱한 레코드를 머리로 가리킨다. 경계에서 한 번 막으면 writer마다 검사를 되풀이하지 않는다.
// 둘 다 0이면 펼치지 않은 레코드라 위반이 아니다.
func normalizeExpand(rec *StoredRecord) {
	if rec.ExpandIndex == 0 && rec.ExpandCount == 0 {
		return
	}
	if rec.ExpandCount > expandMaxCount || rec.ExpandIndex >= rec.ExpandCount {
		rec.ExpandIndex = 0
		rec.ExpandCount = 0
		rec.expandMalformed = true
	}
}

// sortFieldsByID는 Fields를 field_id 오름차순으로 맞춘다.
//
// 왜 런너가 정렬하는가: store-writer.md §3은 Fields가 오름차순이라고 **보장**하지만
// record.proto는 오름차순을 **권고**만 한다. 그 차이를 경계에서 메운다. ingest가 이미
// 정렬해서 쓰면 한 번 훑고 끝난다(삽입 정렬, 할당 없음). 같은 id는 원래 순서를 지킨다.
func sortFieldsByID(fields []Field) {
	for i := 1; i < len(fields); i++ {
		if fields[i-1].ID <= fields[i].ID {
			continue
		}
		moving := fields[i]
		j := i
		for j > 0 && fields[j-1].ID > moving.ID {
			fields[j] = fields[j-1]
			j--
		}
		fields[j] = moving
	}
}

// setHeaderVarint는 레코드 머리의 varint 필드 하나를 채운다.
//
// proto3의 uint32 필드에 32비트를 넘는 값이 오면 하위 32비트만 취한다 — protobuf 표준
// 디코더와 같은 동작이다. int64는 2의 보수 varint다(zigzag가 아니다).
func setHeaderVarint(rec *StoredRecord, num protowire.Number, v uint64) {
	switch num {
	case recordEventTimeUS:
		rec.EventTimeMicros = int64(v)
	case recordRecvTimeUS:
		rec.RecvTimeMicros = int64(v)
	case recordTenantID:
		rec.TenantID = uint32(v)
	case recordSiteID:
		rec.SiteID = uint32(v)
	case recordDeviceID:
		rec.DeviceID = v
	case recordDeviceType:
		rec.DeviceType = uint32(v)
	case recordModuleID:
		rec.ModuleID = uint32(v)
	case recordSchemaVersion:
		rec.SchemaVersion = uint32(v)
	case recordFlags:
		rec.Flags = uint32(v)
	case recordExpandIndex:
		rec.ExpandIndex = uint32(v)
	case recordExpandCount:
		rec.ExpandCount = uint32(v)
	}
}

// appendField는 Field 메시지 하나를 풀어 fields 끝에 붙인다. 값이 없으면 붙이지 않는다.
//
// 슬롯을 새로 만들지 않고 fields의 용량 안에 남아 있는 옛 슬롯을 재사용한다. 그 슬롯의
// StrList·IntList 용량도 함께 재사용된다.
func appendField(fields []Field, buf []byte) ([]Field, error) {
	var slot *Field
	if len(fields) < cap(fields) {
		fields = fields[:len(fields)+1]
		slot = &fields[len(fields)-1]
		*slot = Field{StrList: slot.StrList[:0], IntList: slot.IntList[:0]}
	} else {
		fields = append(fields, Field{})
		slot = &fields[len(fields)-1]
	}
	if err := decodeField(buf, slot); err != nil {
		return fields[:len(fields)-1], err
	}
	if slot.Type == 0 {
		// 값이 없는 Field다. 형식 위반이지만 레코드 전체를 버릴 이유는 없다.
		// 슬롯은 남겨 두되(용량 재사용) 길이에서 뺀다.
		return fields[:len(fields)-1], nil
	}
	return fields, nil
}

// decodeField는 Field 메시지 하나를 f에 풀어 넣는다.
//
// oneof value는 마지막에 온 값이 이긴다(protobuf 규칙). 리스트 값이 거듭 오면 이어 붙인다
// (반복 메시지 병합 규칙). 다른 종류로 바뀌면 리스트를 비운다.
func decodeField(buf []byte, f *Field) error {
	for len(buf) > 0 {
		num, typ, n := protowire.ConsumeTag(buf)
		if n < 0 {
			return fmt.Errorf("%w: Field 태그: %w", errMalformed, protowire.ParseError(n))
		}
		buf = buf[n:]
		m, err := decodeFieldValue(buf, num, typ, f)
		if err != nil {
			return err
		}
		buf = buf[m:]
	}
	return nil
}

// decodeFieldValue는 Field 안의 값 하나를 읽고 소비한 바이트 수를 돌려준다.
func decodeFieldValue(buf []byte, num protowire.Number, typ protowire.Type, f *Field) (int, error) {
	switch {
	case typ == protowire.VarintType && (num == fieldFieldID || num == fieldI64 || num == fieldB || num == fieldTsUs):
		v, m := protowire.ConsumeVarint(buf)
		if m < 0 {
			return 0, fmt.Errorf("%w: Field %d: %w", errMalformed, num, protowire.ParseError(m))
		}
		switch num {
		case fieldFieldID:
			f.ID = uint32(v)
		case fieldI64:
			setScalarType(f, FieldInt64)
			f.Int = int64(v)
		case fieldB:
			setScalarType(f, FieldBool)
			f.Bool = v != 0
		default: // fieldTsUs
			setScalarType(f, FieldTimestamp)
			f.Int = int64(v)
		}
		return m, nil
	case typ == protowire.Fixed64Type && num == fieldF64:
		v, m := protowire.ConsumeFixed64(buf)
		if m < 0 {
			return 0, fmt.Errorf("%w: Field f64: %w", errMalformed, protowire.ParseError(m))
		}
		setScalarType(f, FieldDouble)
		f.Float = math.Float64frombits(v)
		return m, nil
	case typ == protowire.BytesType && (num == fieldStr || num == fieldIP || num == fieldStrList || num == fieldI64List):
		v, m := protowire.ConsumeBytes(buf)
		if m < 0 {
			return 0, fmt.Errorf("%w: Field %d: %w", errMalformed, num, protowire.ParseError(m))
		}
		return m, decodeFieldBytes(v, num, f)
	}
	m := protowire.ConsumeFieldValue(num, typ, buf)
	if m < 0 {
		return 0, fmt.Errorf("%w: Field %d 건너뛰기: %w", errMalformed, num, protowire.ParseError(m))
	}
	return m, nil
}

// decodeFieldBytes는 길이 구분 값(str, ip, str_list, i64_list)을 f에 넣는다.
func decodeFieldBytes(v []byte, num protowire.Number, f *Field) error {
	switch num {
	case fieldStr:
		setScalarType(f, FieldString)
		f.Str = v
	case fieldIP:
		setScalarType(f, FieldIP)
		// 길이가 4·16이 아니어도 거절하지 않는다. 길이를 그대로 넘겨 저장소가 판단하게 한다
		// — 깨진 한 건 때문에 소비를 멈추지 않는다 (Java FieldView.ipBytes와 같은 규칙).
		f.IP = v
	case fieldStrList:
		if f.Type != FieldStringList {
			setScalarType(f, FieldStringList)
		}
		return decodeStringList(v, f)
	case fieldI64List:
		if f.Type != FieldInt64List {
			setScalarType(f, FieldInt64List)
		}
		return decodeInt64List(v, f)
	}
	return nil
}

// setScalarType은 oneof의 종류를 바꾼다. 앞서 담긴 리스트 값은 버린다(용량은 남긴다).
func setScalarType(f *Field, t FieldType) {
	f.Type = t
	f.StrList = f.StrList[:0]
	f.IntList = f.IntList[:0]
}

// decodeStringList는 StringList 메시지를 f.StrList에 이어 붙인다.
func decodeStringList(buf []byte, f *Field) error {
	for len(buf) > 0 {
		num, typ, n := protowire.ConsumeTag(buf)
		if n < 0 {
			return fmt.Errorf("%w: StringList 태그: %w", errMalformed, protowire.ParseError(n))
		}
		buf = buf[n:]
		if num == listValues && typ == protowire.BytesType {
			v, m := protowire.ConsumeBytes(buf)
			if m < 0 {
				return fmt.Errorf("%w: StringList 값: %w", errMalformed, protowire.ParseError(m))
			}
			buf = buf[m:]
			f.StrList = append(f.StrList, v)
			continue
		}
		m := protowire.ConsumeFieldValue(num, typ, buf)
		if m < 0 {
			return fmt.Errorf("%w: StringList 건너뛰기: %w", errMalformed, protowire.ParseError(m))
		}
		buf = buf[m:]
	}
	return nil
}

// decodeInt64List는 Int64List 메시지를 f.IntList에 이어 붙인다.
//
// packed와 unpacked를 **둘 다** 읽는다. proto3 기본은 packed지만 둘 다 올바른 인코딩이고,
// 한쪽만 읽으면 다른 구현이 쓴 레코드에서 값을 조용히 잃는다 (journal/java/README.md §2와 같다).
func decodeInt64List(buf []byte, f *Field) error {
	for len(buf) > 0 {
		num, typ, n := protowire.ConsumeTag(buf)
		if n < 0 {
			return fmt.Errorf("%w: Int64List 태그: %w", errMalformed, protowire.ParseError(n))
		}
		buf = buf[n:]
		switch {
		case num == listValues && typ == protowire.VarintType:
			v, m := protowire.ConsumeVarint(buf)
			if m < 0 {
				return fmt.Errorf("%w: Int64List 값: %w", errMalformed, protowire.ParseError(m))
			}
			buf = buf[m:]
			f.IntList = append(f.IntList, int64(v))
		case num == listValues && typ == protowire.BytesType:
			packed, m := protowire.ConsumeBytes(buf)
			if m < 0 {
				return fmt.Errorf("%w: Int64List packed: %w", errMalformed, protowire.ParseError(m))
			}
			buf = buf[m:]
			for len(packed) > 0 {
				v, k := protowire.ConsumeVarint(packed)
				if k < 0 {
					return fmt.Errorf("%w: Int64List packed 값: %w", errMalformed, protowire.ParseError(k))
				}
				packed = packed[k:]
				f.IntList = append(f.IntList, int64(v))
			}
		default:
			m := protowire.ConsumeFieldValue(num, typ, buf)
			if m < 0 {
				return fmt.Errorf("%w: Int64List 건너뛰기: %w", errMalformed, protowire.ParseError(m))
			}
			buf = buf[m:]
		}
	}
	return nil
}

// resetHeader는 레코드 머리 값과 Raw를 0으로 돌린다. Offset·Fields와 구현 전용 필드(커서)는 두어
// 재사용한다.
func resetHeader(rec *StoredRecord) {
	rec.EventTimeMicros = 0
	rec.RecvTimeMicros = 0
	rec.TenantID = 0
	rec.SiteID = 0
	rec.DeviceID = 0
	rec.DeviceType = 0
	rec.ModuleID = 0
	rec.SchemaVersion = 0
	rec.Flags = 0
	rec.ExpandIndex = 0
	rec.ExpandCount = 0
	rec.expandMalformed = false
	rec.Raw = nil
}
