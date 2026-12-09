// JournalRecord(spec/journal/record.proto)를 protobuf 와이어 형식으로 직접 쓴다.
//
// 왜 proto 메시지 객체를 만들지 않는가: journal.Record에 필드를 담으려면 레코드마다
// *Field 수십 개를 할당해야 한다. 재사용 버퍼에 바로 쓰고 Writer.AppendRaw로 넘기면
// 이벤트당 할당이 없다 (AGENTS.md §5.6). 바이트 모양이 명세와 같은지는 golden_test가
// 생성 코드(proto.Unmarshal)로 다시 읽어서 확인한다.
package parse

import (
	"math"
	"unicode/utf8"

	"google.golang.org/protobuf/encoding/protowire"
)

// JournalRecord 필드 번호 (spec/journal/record.proto). 번호는 계약이라 바뀌지 않는다.
const (
	recEventTimeUS   protowire.Number = 1
	recRecvTimeUS    protowire.Number = 2
	recTenantID      protowire.Number = 3
	recSiteID        protowire.Number = 4
	recDeviceID      protowire.Number = 5
	recDeviceType    protowire.Number = 6
	recModuleID      protowire.Number = 7
	recSchemaVersion protowire.Number = 8
	recFlags         protowire.Number = 9
	recRaw           protowire.Number = 10
	recFields        protowire.Number = 11
	recExpandIndex   protowire.Number = 12 // 펼친 레코드의 순번(spec/journal/expand.md §3.2)
	recExpandCount   protowire.Number = 13 // 같은 줄에서 나온 레코드 수
)

// Field 필드 번호.
const (
	fieldID      protowire.Number = 1
	fieldStr     protowire.Number = 2
	fieldI64     protowire.Number = 3
	fieldF64     protowire.Number = 4
	fieldB       protowire.Number = 5
	fieldIP      protowire.Number = 6
	fieldTsUS    protowire.Number = 7
	fieldStrList protowire.Number = 8
	fieldI64List protowire.Number = 9
	listValues   protowire.Number = 1 // StringList.values, Int64List.values
)

// Flag 비트 (record.proto의 Flag 열거).
const (
	FlagParsePartial  uint32 = 0x0100
	FlagParseFailed   uint32 = 0x0200
	FlagRawTruncated  uint32 = 0x0400
	FlagDeviceUnknown uint32 = 0x0800
)

// valueKind는 Field.value의 oneof 자리다.
type valueKind uint8

const (
	kindStr valueKind = iota
	kindI64
	kindF64
	kindBool
	kindIP
	kindTs
	kindStrList
	kindI64List
)

// outField는 레코드에 담을 필드 하나다. 값의 바이트는 줄(또는 정리 버퍼)이나 정적 표를
// 가리키므로 복사하지 않는다. 파서가 레코드마다 재사용한다.
type outField struct {
	// head면 펼친 레코드 중 머리(expand_index 0)에만 담는다: 장비 고유 필드와 바탕 필드의 raw.<칸>(expand.md §3.1).
	head bool
	id   uint32
	kind valueKind
	b    []byte // str, strList, i64List의 원문. 정적 표·줄·정리 버퍼를 가리킨다
	n    int64  // i64, ts, bool(0/1)
	f    float64
	ip   [16]byte
	ipN  uint8
}

// strLen은 UTF-8로 고친 뒤의 길이다. proto3 string은 올바른 UTF-8이어야 하고(생성 코드의
// Unmarshal이 거절한다), 장비 로그에는 깨진 바이트가 섞여 온다. 깨진 바이트 하나를
// U+FFFD(3바이트) 하나로 바꾼다.
func strLen(b []byte) int {
	if utf8.Valid(b) {
		return len(b)
	}
	n := 0
	for i := 0; i < len(b); {
		r, size := utf8.DecodeRune(b[i:])
		if r == utf8.RuneError && size <= 1 {
			n += utf8.RuneLen(utf8.RuneError)
			i++
			continue
		}
		n += size
		i += size
	}
	return n
}

func appendStr(dst, b []byte) []byte {
	if utf8.Valid(b) {
		return append(dst, b...)
	}
	for i := 0; i < len(b); {
		r, size := utf8.DecodeRune(b[i:])
		if r == utf8.RuneError && size <= 1 {
			dst = utf8.AppendRune(dst, utf8.RuneError)
			i++
			continue
		}
		dst = append(dst, b[i:i+size]...)
		i += size
	}
	return dst
}

func appendStrField(dst []byte, num protowire.Number, b []byte) []byte {
	dst = protowire.AppendTag(dst, num, protowire.BytesType)
	dst = protowire.AppendVarint(dst, uint64(strLen(b)))
	return appendStr(dst, b)
}

// forEachListItem은 쉼표로 가르고 앞뒤 공백(제어문자 포함, ≤ ' ')을 벗긴 빈 아닌 항목마다
// fn을 부른다. 기준 구현의 splitList(Java String.trim)와 같다.
func forEachListItem(b []byte, fn func(item []byte)) {
	start := 0
	for i := 0; i <= len(b); i++ {
		if i < len(b) && b[i] != ',' {
			continue
		}
		item := b[start:i]
		for len(item) > 0 && item[0] <= ' ' {
			item = item[1:]
		}
		for len(item) > 0 && item[len(item)-1] <= ' ' {
			item = item[:len(item)-1]
		}
		if len(item) > 0 {
			fn(item)
		}
		start = i + 1
	}
}

// listBodyLen은 StringList·Int64List 메시지 본문 길이다. Int64List는 proto3 기본인
// packed 인코딩으로 쓴다.
func listBodyLen(f *outField) int {
	n := 0
	if f.kind == kindStrList {
		forEachListItem(f.b, func(item []byte) {
			l := strLen(item)
			n += protowire.SizeTag(listValues) + protowire.SizeBytes(l)
		})
		return n
	}
	packed := 0
	forEachListItem(f.b, func(item []byte) {
		v, _ := parseInt64(item) // 담기 전에 검사를 통과한 값이다
		packed += protowire.SizeVarint(uint64(v))
	})
	if packed == 0 {
		return 0
	}
	return protowire.SizeTag(listValues) + protowire.SizeBytes(packed)
}

// fieldBodyLen은 Field 메시지 본문 길이다.
func fieldBodyLen(f *outField) int {
	n := protowire.SizeTag(fieldID) + protowire.SizeVarint(uint64(f.id))
	switch f.kind {
	case kindStr:
		n += protowire.SizeTag(fieldStr) + protowire.SizeBytes(strLen(f.b))
	case kindI64:
		n += protowire.SizeTag(fieldI64) + protowire.SizeVarint(uint64(f.n))
	case kindTs:
		n += protowire.SizeTag(fieldTsUS) + protowire.SizeVarint(uint64(f.n))
	case kindF64:
		n += protowire.SizeTag(fieldF64) + protowire.SizeFixed64()
	case kindBool:
		n += protowire.SizeTag(fieldB) + protowire.SizeVarint(uint64(f.n))
	case kindIP:
		n += protowire.SizeTag(fieldIP) + protowire.SizeBytes(int(f.ipN))
	case kindStrList:
		n += protowire.SizeTag(fieldStrList) + protowire.SizeBytes(listBodyLen(f))
	case kindI64List:
		n += protowire.SizeTag(fieldI64List) + protowire.SizeBytes(listBodyLen(f))
	}
	return n
}

// appendField는 JournalRecord.fields 원소 하나(태그 포함)를 쓴다.
func appendField(dst []byte, f *outField) []byte {
	dst = protowire.AppendTag(dst, recFields, protowire.BytesType)
	dst = protowire.AppendVarint(dst, uint64(fieldBodyLen(f)))
	dst = protowire.AppendTag(dst, fieldID, protowire.VarintType)
	dst = protowire.AppendVarint(dst, uint64(f.id))
	switch f.kind {
	case kindStr:
		dst = appendStrField(dst, fieldStr, f.b)
	case kindI64:
		dst = protowire.AppendTag(dst, fieldI64, protowire.VarintType)
		dst = protowire.AppendVarint(dst, uint64(f.n))
	case kindTs:
		dst = protowire.AppendTag(dst, fieldTsUS, protowire.VarintType)
		dst = protowire.AppendVarint(dst, uint64(f.n))
	case kindF64:
		dst = protowire.AppendTag(dst, fieldF64, protowire.Fixed64Type)
		dst = protowire.AppendFixed64(dst, math.Float64bits(f.f))
	case kindBool:
		dst = protowire.AppendTag(dst, fieldB, protowire.VarintType)
		dst = protowire.AppendVarint(dst, uint64(f.n))
	case kindIP:
		dst = protowire.AppendTag(dst, fieldIP, protowire.BytesType)
		dst = protowire.AppendBytes(dst, f.ip[:f.ipN])
	case kindStrList:
		dst = protowire.AppendTag(dst, fieldStrList, protowire.BytesType)
		dst = protowire.AppendVarint(dst, uint64(listBodyLen(f)))
		forEachListItem(f.b, func(item []byte) {
			dst = appendStrField(dst, listValues, item)
		})
	case kindI64List:
		dst = protowire.AppendTag(dst, fieldI64List, protowire.BytesType)
		body := listBodyLen(f)
		dst = protowire.AppendVarint(dst, uint64(body))
		if body > 0 {
			packed := body - protowire.SizeTag(listValues)
			packed -= protowire.SizeVarint(uint64(packed)) // SizeBytes = 길이 varint + 내용
			dst = protowire.AppendTag(dst, listValues, protowire.BytesType)
			dst = protowire.AppendVarint(dst, uint64(packed))
			forEachListItem(f.b, func(item []byte) {
				v, _ := parseInt64(item)
				dst = protowire.AppendVarint(dst, uint64(v))
			})
		}
	}
	return dst
}

// header는 레코드의 고정 헤더다.
type header struct {
	eventTimeUS   int64
	recvTimeUS    int64
	tenantID      uint32
	siteID        uint32
	deviceID      uint64
	deviceType    uint32
	moduleID      uint32
	schemaVersion uint32
	flags         uint32
	// expandIndex·expandCount는 펼친 레코드의 순번·묶음 크기다. 펼치지 않은 레코드는 둘 다 0이라 쓰지 않는다(proto3 기본값).
	expandIndex uint32
	expandCount uint32
}

// appendVarintField는 0이 아닌 정수 필드를 쓴다. proto3는 기본값(0)을 쓰지 않는다.
func appendVarintField(dst []byte, num protowire.Number, v uint64) []byte {
	if v == 0 {
		return dst
	}
	dst = protowire.AppendTag(dst, num, protowire.VarintType)
	return protowire.AppendVarint(dst, v)
}

// appendRecord는 헤더, raw, 미리 인코딩한 fields 바이트를 이어 레코드 하나를 쓴다.
// fields는 appendField로 쓴 원소들의 연결이다. 칸 번호 순서(…10 raw, 11 fields, 12·13 펼치기)로 쓴다.
func appendRecord(dst []byte, h *header, raw, fields []byte) []byte {
	dst = appendVarintField(dst, recEventTimeUS, uint64(h.eventTimeUS))
	dst = appendVarintField(dst, recRecvTimeUS, uint64(h.recvTimeUS))
	dst = appendVarintField(dst, recTenantID, uint64(h.tenantID))
	dst = appendVarintField(dst, recSiteID, uint64(h.siteID))
	dst = appendVarintField(dst, recDeviceID, h.deviceID)
	dst = appendVarintField(dst, recDeviceType, uint64(h.deviceType))
	dst = appendVarintField(dst, recModuleID, uint64(h.moduleID))
	dst = appendVarintField(dst, recSchemaVersion, uint64(h.schemaVersion))
	dst = appendVarintField(dst, recFlags, uint64(h.flags))
	if len(raw) > 0 {
		dst = protowire.AppendTag(dst, recRaw, protowire.BytesType)
		dst = protowire.AppendBytes(dst, raw)
	}
	dst = append(dst, fields...)
	dst = appendVarintField(dst, recExpandIndex, uint64(h.expandIndex))
	return appendVarintField(dst, recExpandCount, uint64(h.expandCount))
}
