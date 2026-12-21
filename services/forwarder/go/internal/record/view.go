// Package record는 Journal 레코드(spec/journal/record.proto JournalRecord)의 와이어 바이트를 객체 없이 읽는다.
//
// 왜 생성 코드(proto.Unmarshal)를 쓰지 않나: 디코딩은 문자열 필드마다 string을 만든다. forwarder는 레코드마다
// 헤더 몇 칸과 raw만 보면 되는 경우가 대부분이라(원본 그대로·syslog 감싸기, 헤더 범위 조건) 레코드마다 객체·문자열을
// 만들지 않는다는 규칙(AGENTS.md §5-6, forwarding.md FW-N7)을 지키려면 바이트 위에서 바로 읽어야 한다.
// 필드 번호는 record.proto와 같아야 한다 — TestFieldNumbersMatchDescriptor가 생성 기술자와 대조한다.
package record

import (
	"errors"
	"math"

	"google.golang.org/protobuf/encoding/protowire"
)

// JournalRecord 필드 번호 (record.proto).
const (
	numEventTimeUS   = 1
	numRecvTimeUS    = 2
	numTenantID      = 3
	numSiteID        = 4
	numDeviceID      = 5
	numDeviceType    = 6
	numModuleID      = 7
	numSchemaVersion = 8
	numFlags         = 9
	numRaw           = 10
	numFields        = 11
	numExpandIndex   = 12
	numExpandCount   = 13
)

// Field 메시지 필드 번호 (record.proto Field).
const (
	numFieldID  = 1
	numStr      = 2
	numI64      = 3
	numF64      = 4
	numBool     = 5
	numIP       = 6
	numTsUS     = 7
	numStrList  = 8
	numI64List  = 9
	numListItem = 1 // StringList.values, Int64List.values
)

// 레코드 플래그 (record.proto Flag). forwarder가 보는 것만 둔다.
const (
	FlagSkipForward  uint32 = 0x0004
	FlagParseFailed  uint32 = 0x0200
	FlagRawTruncated uint32 = 0x0400
)

// MaxFields는 레코드 하나에서 읽는 Field 수 상한이다. 레코드 크기는 Journal의 MaxRecordBytes가 묶지만,
// 빈 Field를 수만 개 담은 레코드가 색인 슬라이스를 키우지 못하게 따로 묶는다(docs/coding-rules.md §3.1 자원 고갈).
// 공통·카테고리·장비 고유 필드를 다 합쳐도 수백 개 아래다(schema/log-schema.json).
const MaxFields = 4096

// ErrMalformed는 와이어 바이트를 해석할 수 없다는 뜻이다. Journal이 CRC를 확인한 뒤라 드물지만, 생산자의 버그나
// 다른 버전의 레코드일 수 있다. 호출자는 그 레코드만 건너뛰고 센다.
var ErrMalformed = errors.New("record: 레코드 와이어 바이트를 해석할 수 없다")

// ErrTooManyFields는 MaxFields를 넘었다는 뜻이다.
var ErrTooManyFields = errors.New("record: Field 수가 상한을 넘었다")

// Kind는 Field 값의 종류(oneof 칸)다.
type Kind uint8

// Field 값 종류. record.proto Field.value의 oneof 칸과 1:1이다.
const (
	KindNone Kind = iota
	KindStr
	KindI64
	KindF64
	KindBool
	KindIP
	KindTS
	KindStrList
	KindI64List
)

// Field는 레코드의 Field 하나다. Bytes는 레코드 바이트를 가리킨다(복사하지 않는다) — 다음 Parse 전까지만 유효하다.
type Field struct {
	Bytes []byte // KindStr·KindIP: 값. KindStrList·KindI64List: 목록 메시지 바이트
	Num   uint64 // KindI64·KindTS: int64 비트, KindF64: float64 비트, KindBool: 0/1
	ID    uint32
	Kind  Kind
}

// I64는 KindI64·KindTS 값이다.
func (f *Field) I64() int64 { return int64(f.Num) } //nolint:gosec // 와이어 varint를 int64로 되돌린다(proto 규칙)

// F64는 KindF64 값이다.
func (f *Field) F64() float64 { return math.Float64frombits(f.Num) }

// View는 레코드 하나를 읽은 결과다. **재사용한다** — Parse마다 새로 만들지 않는다.
//
// 동시성: 고루틴 하나가 쓴다(규칙 러너 하나에 View 하나).
type View struct {
	buf []byte

	EventTimeUS   int64
	RecvTimeUS    int64
	DeviceID      uint64
	TenantID      uint32
	SiteID        uint32
	DeviceType    uint32
	ModuleID      uint32
	SchemaVersion uint32
	Flags         uint32
	ExpandIndex   uint32
	ExpandCount   uint32
	// Raw는 원본 바이트다. 레코드 바이트를 가리킨다.
	Raw []byte

	// fieldsParsed가 false면 fields는 아직 비어 있다. 본문 칸이 필요할 때만 푼다(헤더 조건 먼저 — forwarding.md §4.6).
	fieldsParsed bool
	fields       []Field
	fieldsErr    error
}

// Parse는 레코드 바이트를 읽는다. b는 다음 Parse까지 바뀌지 않아야 한다(Journal reader의 버퍼를 그대로 가리킨다).
//
// 헤더 칸과 Raw만 읽고 Field는 Fields를 부를 때 푼다. 해석할 수 없으면 ErrMalformed다.
func (v *View) Parse(b []byte) error {
	*v = View{buf: b, fields: v.fields[:0]}
	for len(b) > 0 {
		num, typ, n := protowire.ConsumeTag(b)
		if n < 0 {
			return ErrMalformed
		}
		b = b[n:]
		switch typ {
		case protowire.VarintType:
			x, m := protowire.ConsumeVarint(b)
			if m < 0 {
				return ErrMalformed
			}
			b = b[m:]
			v.setVarint(num, x)
		case protowire.BytesType:
			x, m := protowire.ConsumeBytes(b)
			if m < 0 {
				return ErrMalformed
			}
			b = b[m:]
			if num == numRaw {
				v.Raw = x
			}
		default:
			m := protowire.ConsumeFieldValue(num, typ, b)
			if m < 0 {
				return ErrMalformed
			}
			b = b[m:]
		}
	}
	return nil
}

//nolint:gosec // proto varint를 선언 타입으로 줄인다. 넘는 값은 생산자 버그이고 잘린 값이 나갈 뿐 경계를 넘지 않는다
func (v *View) setVarint(num protowire.Number, x uint64) {
	switch num {
	case numEventTimeUS:
		v.EventTimeUS = int64(x)
	case numRecvTimeUS:
		v.RecvTimeUS = int64(x)
	case numTenantID:
		v.TenantID = uint32(x)
	case numSiteID:
		v.SiteID = uint32(x)
	case numDeviceID:
		v.DeviceID = x
	case numDeviceType:
		v.DeviceType = uint32(x)
	case numModuleID:
		v.ModuleID = uint32(x)
	case numSchemaVersion:
		v.SchemaVersion = uint32(x)
	case numFlags:
		v.Flags = uint32(x)
	case numExpandIndex:
		v.ExpandIndex = uint32(x)
	case numExpandCount:
		v.ExpandCount = uint32(x)
	}
}

// Fields는 레코드의 Field 전부다(레코드 안 순서). 처음 부를 때 한 번 푼다. 돌려준 슬라이스는 다음 Parse까지만 유효하다.
func (v *View) Fields() ([]Field, error) {
	if v.fieldsParsed {
		return v.fields, v.fieldsErr
	}
	v.fieldsParsed = true
	v.fieldsErr = v.parseFields()
	if v.fieldsErr != nil {
		v.fields = v.fields[:0]
	}
	return v.fields, v.fieldsErr
}

// Find는 field_id가 id인 첫 Field를 찾는다. 없으면 nil.
func (v *View) Find(id uint32) *Field {
	fields, err := v.Fields()
	if err != nil {
		return nil
	}
	for i := range fields {
		if fields[i].ID == id {
			return &fields[i]
		}
	}
	return nil
}

func (v *View) parseFields() error {
	b := v.buf
	for len(b) > 0 {
		num, typ, n := protowire.ConsumeTag(b)
		if n < 0 {
			return ErrMalformed
		}
		b = b[n:]
		if num == numFields && typ == protowire.BytesType {
			msg, m := protowire.ConsumeBytes(b)
			if m < 0 {
				return ErrMalformed
			}
			b = b[m:]
			if len(v.fields) >= MaxFields {
				return ErrTooManyFields
			}
			f, err := parseField(msg)
			if err != nil {
				return err
			}
			v.fields = append(v.fields, f)
			continue
		}
		m := protowire.ConsumeFieldValue(num, typ, b)
		if m < 0 {
			return ErrMalformed
		}
		b = b[m:]
	}
	return nil
}

func parseField(b []byte) (Field, error) {
	var f Field
	for len(b) > 0 {
		num, typ, n := protowire.ConsumeTag(b)
		if n < 0 {
			return Field{}, ErrMalformed
		}
		b = b[n:]
		switch typ {
		case protowire.VarintType:
			x, m := protowire.ConsumeVarint(b)
			if m < 0 {
				return Field{}, ErrMalformed
			}
			b = b[m:]
			switch num {
			case numFieldID:
				f.ID = uint32(x) //nolint:gosec // field_id는 uint32다(record.proto)
			case numI64:
				f.Kind, f.Num = KindI64, x
			case numBool:
				f.Kind, f.Num = KindBool, min(x, 1)
			case numTsUS:
				f.Kind, f.Num = KindTS, x
			}
		case protowire.Fixed64Type:
			x, m := protowire.ConsumeFixed64(b)
			if m < 0 {
				return Field{}, ErrMalformed
			}
			b = b[m:]
			if num == numF64 {
				f.Kind, f.Num = KindF64, x
			}
		case protowire.BytesType:
			x, m := protowire.ConsumeBytes(b)
			if m < 0 {
				return Field{}, ErrMalformed
			}
			b = b[m:]
			switch num {
			case numStr:
				f.Kind, f.Bytes = KindStr, x
			case numIP:
				f.Kind, f.Bytes = KindIP, x
			case numStrList:
				f.Kind, f.Bytes = KindStrList, x
			case numI64List:
				f.Kind, f.Bytes = KindI64List, x
			}
		default:
			m := protowire.ConsumeFieldValue(num, typ, b)
			if m < 0 {
				return Field{}, ErrMalformed
			}
			b = b[m:]
		}
	}
	return f, nil
}

// StrIter는 StringList 메시지의 원소를 차례로 돌려준다. 값 타입이라 할당이 없다.
type StrIter struct{ b []byte }

// NewStrIter는 KindStrList Field의 Bytes로 반복자를 만든다.
func NewStrIter(list []byte) StrIter { return StrIter{b: list} }

// Next는 다음 원소를 돌려준다. 끝이거나 깨졌으면 false.
func (it *StrIter) Next() ([]byte, bool) {
	for len(it.b) > 0 {
		num, typ, n := protowire.ConsumeTag(it.b)
		if n < 0 {
			it.b = nil
			return nil, false
		}
		it.b = it.b[n:]
		if num == numListItem && typ == protowire.BytesType {
			x, m := protowire.ConsumeBytes(it.b)
			if m < 0 {
				it.b = nil
				return nil, false
			}
			it.b = it.b[m:]
			return x, true
		}
		m := protowire.ConsumeFieldValue(num, typ, it.b)
		if m < 0 {
			it.b = nil
			return nil, false
		}
		it.b = it.b[m:]
	}
	return nil, false
}

// I64Iter는 Int64List 메시지의 원소를 차례로 돌려준다. packed(proto3 기본)와 풀어 쓴 꼴을 둘 다 읽는다.
type I64Iter struct {
	b      []byte
	packed []byte
}

// NewI64Iter는 KindI64List Field의 Bytes로 반복자를 만든다.
func NewI64Iter(list []byte) I64Iter { return I64Iter{b: list} }

// Next는 다음 원소를 돌려준다. 끝이거나 깨졌으면 false.
func (it *I64Iter) Next() (int64, bool) {
	for {
		if len(it.packed) > 0 {
			x, m := protowire.ConsumeVarint(it.packed)
			if m < 0 {
				it.packed, it.b = nil, nil
				return 0, false
			}
			it.packed = it.packed[m:]
			return int64(x), true //nolint:gosec // proto int64 varint
		}
		if len(it.b) == 0 {
			return 0, false
		}
		num, typ, n := protowire.ConsumeTag(it.b)
		if n < 0 {
			it.b = nil
			return 0, false
		}
		it.b = it.b[n:]
		switch {
		case num == numListItem && typ == protowire.BytesType:
			x, m := protowire.ConsumeBytes(it.b)
			if m < 0 {
				it.b = nil
				return 0, false
			}
			it.b, it.packed = it.b[m:], x
		case num == numListItem && typ == protowire.VarintType:
			x, m := protowire.ConsumeVarint(it.b)
			if m < 0 {
				it.b = nil
				return 0, false
			}
			it.b = it.b[m:]
			return int64(x), true //nolint:gosec // proto int64 varint
		default:
			m := protowire.ConsumeFieldValue(num, typ, it.b)
			if m < 0 {
				it.b = nil
				return 0, false
			}
			it.b = it.b[m:]
		}
	}
}
