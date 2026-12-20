package clickhouse

import (
	"encoding/binary"
	"math"

	"github.com/life-coding/clips/journal/go/store"
	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// RowBinary 인코딩 (ClickHouse "RowBinary" 형식). 정수·실수는 리틀 엔디언, 문자열은
// varint 길이 + 바이트, Nullable은 앞에 1바이트(1 = NULL), Map·Array는 varint 개수 + 원소,
// IPv6은 네트워크 바이트 순서 16바이트, DateTime64(6)은 Int64 마이크로초다.
// LowCardinality는 와이어에서 안쪽 타입과 같다.

func putString(b, s []byte) []byte {
	b = binary.AppendUvarint(b, uint64(len(s)))
	return append(b, s...)
}

func putU64(b []byte, v uint64) []byte { return binary.LittleEndian.AppendUint64(b, v) }
func putU32(b []byte, v uint32) []byte { return binary.LittleEndian.AppendUint32(b, v) }
func putI64(b []byte, v int64) []byte  { return binary.LittleEndian.AppendUint64(b, uint64(v)) }

func putBool(b []byte, v bool) []byte {
	if v {
		return append(b, 1)
	}
	return append(b, 0)
}

// v4Prefix는 IPv4-mapped IPv6(::ffff:a.b.c.d)의 앞 12바이트다. DDL은 IPv4도 IPv6 컬럼에 넣는다
// (schema/ddl/clickhouse/README.md §4 "IP").
var v4Prefix = [12]byte{10: 0xff, 11: 0xff}

// putIP는 4바이트·16바이트 주소를 16바이트로 쓴다. 다른 길이는 형식 위반이라 false다.
func putIP(b, ip []byte) ([]byte, bool) {
	switch len(ip) {
	case 4:
		b = append(b, v4Prefix[:]...)
		return append(b, ip...), true
	case 16:
		return append(b, ip...), true
	}
	return b, false
}

// putNullableField는 공통·카테고리 컬럼 하나를 쓴다. 레코드에 값이 없거나(f == nil) 컬럼과
// 값의 타입이 맞지 않으면 NULL이다 — 빈 값과 "없음"을 가른다(README §4 field: 없으면 NULL).
func putNullableField(b []byte, col tableColumn, f *store.Field) []byte {
	if f == nil {
		return append(b, 1)
	}
	switch col.typ {
	case schemagen.TypeString, schemagen.TypeCountry:
		if f.Type == store.FieldString {
			return putString(append(b, 0), f.Str)
		}
	case schemagen.TypeInt32:
		if f.Type == store.FieldInt64 && f.Int >= math.MinInt32 && f.Int <= math.MaxInt32 {
			return putU32(append(b, 0), uint32(int32(f.Int)))
		}
	case schemagen.TypeInt64:
		if f.Type == store.FieldInt64 {
			return putI64(append(b, 0), f.Int)
		}
	case schemagen.TypeDouble:
		if f.Type == store.FieldDouble {
			return putU64(append(b, 0), math.Float64bits(f.Float))
		}
	case schemagen.TypeBool:
		if f.Type == store.FieldBool {
			return putBool(append(b, 0), f.Bool)
		}
	case schemagen.TypeIP:
		if f.Type == store.FieldIP {
			if out, ok := putIP(append(b, 0), f.IP); ok {
				return out
			}
			return append(b, 1) // 4·16바이트가 아닌 주소는 형식 위반이다. 값을 모른다
		}
	case schemagen.TypeTimestamp:
		if f.Type == store.FieldTimestamp {
			return putI64(append(b, 0), f.Int)
		}
	}
	return append(b, 1)
}

// deviceMapIndex는 장비 고유 값의 타입이 들어갈 Map(deviceMapColumns의 자리)이다.
// 레코드에 실제로 담긴 타입으로 고른다(README §4 "왜 타입별 Map인가"). 모르면 -1.
func deviceMapIndex(t store.FieldType) int {
	switch t {
	case store.FieldString:
		return 0
	case store.FieldInt64:
		return 1
	case store.FieldDouble:
		return 2
	case store.FieldBool:
		return 3
	case store.FieldIP:
		return 4
	case store.FieldTimestamp:
		return 5
	case store.FieldStringList:
		return 6
	case store.FieldInt64List:
		return 7
	}
	return -1
}

// putDeviceValue는 Map 값 하나를 쓴다. Map 값은 Nullable이 아니다.
func putDeviceValue(b []byte, f *store.Field) []byte {
	switch f.Type {
	case store.FieldString:
		return putString(b, f.Str)
	case store.FieldInt64, store.FieldTimestamp:
		return putI64(b, f.Int)
	case store.FieldDouble:
		return putU64(b, math.Float64bits(f.Float))
	case store.FieldBool:
		return putBool(b, f.Bool)
	case store.FieldIP:
		out, _ := putIP(b, f.IP) // 길이는 호출 전에 걸렀다
		return out
	case store.FieldStringList:
		b = binary.AppendUvarint(b, uint64(len(f.StrList)))
		for _, s := range f.StrList {
			b = putString(b, s)
		}
		return b
	case store.FieldInt64List:
		b = binary.AppendUvarint(b, uint64(len(f.IntList)))
		for _, v := range f.IntList {
			b = putI64(b, v)
		}
		return b
	}
	return b
}

func appendUvarint(b []byte, v uint64) []byte { return binary.AppendUvarint(b, v) }
