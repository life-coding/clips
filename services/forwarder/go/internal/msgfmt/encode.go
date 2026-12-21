package msgfmt

import (
	"math"
	"net/netip"
	"slices"
	"strconv"
	"time"
	"unicode/utf8"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/forwarder/go/internal/record"
)

// Kind는 형식이다(forwarding.yaml ForwardFormat.kind).
type Kind uint8

// 형식.
const (
	KindRaw Kind = iota + 1
	KindJSON
	KindSyslog
)

// ParseKind는 형식 이름을 읽는다.
func ParseKind(s string) (Kind, bool) {
	switch s {
	case "raw":
		return KindRaw, true
	case "json":
		return KindJSON, true
	case "syslog":
		return KindSyslog, true
	}
	return 0, false
}

// Options는 형식 옵션이다.
type Options struct {
	Stream     string // 중복 식별자 앞머리(metadata.uid = "<stream>:<offset>", §4.3)
	Kind       Kind
	Facility   int // syslog: 0~23
	RFC3164    bool
	IncludeRaw bool // json: raw_data
}

// Encoder는 레코드 하나를 메시지 하나로 만든다.
//
// 동시성: 고루틴 하나에서만 쓴다(정렬용 스크래치 슬라이스를 가진다). 규칙 러너마다 하나다.
type Encoder struct {
	tables *Tables
	items  []item
	opt    Options
}

type item struct {
	fld  *record.Field
	rank int
	path int
	slot slotKind
}

// NewEncoder는 인코더를 만든다. tables는 읽기만 한다.
func NewEncoder(opt Options, tables *Tables) *Encoder {
	return &Encoder{opt: opt, tables: tables}
}

// Kind는 이 인코더의 형식이다.
func (e *Encoder) Kind() Kind { return e.opt.Kind }

// Skip은 형식상 보내지 않는 레코드인지 본다(§4.3 "펼침 레코드"): 원본 그대로·syslog 감싸기는 한 줄이 여러 레코드로 펼쳐졌을 때
// 머리(expand_index = 0)만 보낸다 — 원문을 한 번만 보낸다. 정규화 JSON은 펼친 행마다 보낸다.
func (e *Encoder) Skip(v *record.View) bool {
	return e.opt.Kind != KindJSON && v.ExpandIndex != 0
}

// Append는 메시지를 dst 뒤에 붙인다(프레이밍 없이). offset은 레코드의 Journal offset이다(중복 식별자).
func (e *Encoder) Append(dst []byte, v *record.View, offset uint64) []byte {
	switch e.opt.Kind {
	case KindJSON:
		return e.appendJSON(dst, v, offset)
	case KindSyslog:
		if e.opt.RFC3164 {
			return e.append3164(dst, v)
		}
		return e.append5424(dst, v, offset)
	default:
		return append(dst, v.Raw...)
	}
}

// ---------- syslog 감싸기 ----------

// rfc3339Micro는 RFC 3339 UTC 마이크로초다(§4.7 "시간").
const rfc3339Micro = "2006-01-02T15:04:05.000000Z07:00"

// syslogSeverity는 정규화 severity_id(OCSF: 0 Unknown, 1 Informational, 2 Low, 3 Medium, 4 High, 5 Critical, 6 Fatal, 99 Other —
// ADR-0011)를 syslog 심각도(RFC 5424 §6.2.1: 0 Emergency … 7 Debug)로 바꾼다. 값이 없거나 모르면 informational(6)이다(§4.7).
//
// 대응 표는 forwarding.md §4.7 FW-D14(lead 결정 2026-12-21)다. 표에 없는 값(0 Unknown·99 Other·그 밖)과 값이 없는 레코드는 6이다.
// 표를 바꾸면 msgfmt_test.go TestSyslogSeverityTable도 함께 바꾼다(명세의 행과 1:1).
func syslogSeverity(v *record.View) int {
	f := v.Find(uint32(schemagen.FieldSeverity))
	if f == nil || f.Kind != record.KindI64 {
		return 6
	}
	switch f.I64() {
	case 2:
		return 5 // Low → Notice
	case 3:
		return 4 // Medium → Warning
	case 4:
		return 3 // High → Error
	case 5:
		return 2 // Critical → Critical
	case 6:
		return 1 // Fatal → Alert
	}
	return 6
}

func (e *Encoder) appendPRI(dst []byte, v *record.View) []byte {
	dst = append(dst, '<')
	dst = strconv.AppendInt(dst, int64(e.opt.Facility*8+syslogSeverity(v)), 10)
	return append(dst, '>')
}

func (e *Encoder) hostname(v *record.View) []byte {
	return e.tables.hostnames[deviceKey{id: v.DeviceID, tenant: v.TenantID}]
}

// append5424: `<PRI>1 <event_time> <HOSTNAME> <APP-NAME> - - [fwd@0 off="…"] <raw>` (§4.7, §4.3 중복 식별).
func (e *Encoder) append5424(dst []byte, v *record.View, offset uint64) []byte {
	dst = e.appendPRI(dst, v)
	dst = append(dst, '1', ' ')
	if v.EventTimeUS > 0 {
		dst = time.UnixMicro(v.EventTimeUS).UTC().AppendFormat(dst, rfc3339Micro)
	} else {
		dst = append(dst, '-') // RFC 5424 NILVALUE: 장비 시각을 모른다
	}
	dst = append(dst, ' ')
	dst = appendOrNil(dst, e.hostname(v))
	dst = append(dst, ' ')
	dst = appendOrNil(dst, e.tables.appNames[v.DeviceType])
	dst = append(dst, ` - - [fwd@0 off="`...)
	dst = strconv.AppendUint(dst, offset, 10)
	dst = append(dst, `"] `...)
	return append(dst, v.Raw...)
}

// append3164: `<PRI>Mmm dd hh:mm:ss HOSTNAME TAG: <raw>` (RFC 3164 §4.1). 구조화 데이터가 없어 중복 식별자를 넣지 않는다.
func (e *Encoder) append3164(dst []byte, v *record.View) []byte {
	dst = e.appendPRI(dst, v)
	ts := v.EventTimeUS
	if ts <= 0 {
		ts = v.RecvTimeUS
	}
	dst = time.UnixMicro(ts).UTC().AppendFormat(dst, time.Stamp)
	dst = append(dst, ' ')
	dst = appendOrNil(dst, e.hostname(v))
	dst = append(dst, ' ')
	if app := e.tables.appNames[v.DeviceType]; len(app) > 0 {
		n := 0
		for _, c := range app {
			// TAG는 영숫자만(RFC 3164 §4.1.3).
			if n < maxTag3164 && (c >= '0' && c <= '9' || c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z') {
				dst = append(dst, c)
				n++
			}
		}
		if n > 0 {
			dst = append(dst, ':', ' ')
		}
	}
	return append(dst, v.Raw...)
}

func appendOrNil(dst, s []byte) []byte {
	if len(s) == 0 {
		return append(dst, '-')
	}
	return append(dst, s...)
}

// ---------- 정규화 JSON ----------

// maxDepth는 OCSF 경로 깊이 상한이다. 생성 표의 경로는 4단을 넘지 않는다.
const maxDepth = 16

// appendJSON은 OCSF 경로를 키로 하는 중첩 JSON 객체 하나를 쓴다(§4.7, ADR-0011 "전송 경계에서만 OCSF JSON").
// 파싱 실패 레코드는 헤더 + raw_data + metadata.flags만 담는다(§4.7 "빠뜨리지 않는다").
func (e *Encoder) appendJSON(dst []byte, v *record.View, offset uint64) []byte {
	p := &e.tables.plan
	e.items = e.items[:0]
	add := func(slot slotKind, fld *record.Field, path int) {
		if path >= 0 {
			e.items = append(e.items, item{slot: slot, fld: fld, path: path, rank: p.paths[path].rank})
		}
	}
	for s := slotEventTime; s <= slotUID; s++ {
		add(s, nil, p.slots[s])
	}
	key := deviceKey{id: v.DeviceID, tenant: v.TenantID}
	if _, ok := e.tables.deviceNames[key]; ok {
		add(slotDeviceName, nil, p.slots[slotDeviceName])
	}
	if _, ok := e.tables.typeNames[v.DeviceType]; ok {
		add(slotTypeName, nil, p.slots[slotTypeName])
	}
	parseFailed := v.Flags&record.FlagParseFailed != 0
	if v.Flags != 0 {
		add(slotFlags, nil, p.slots[slotFlags])
	}
	if e.opt.IncludeRaw || parseFailed {
		add(slotRaw, nil, p.slots[slotRaw])
	}
	if !parseFailed {
		fields, _ := v.Fields() //nolint:errcheck // 풀 수 없으면 본문 칸 없이 헤더만 보낸다(빠뜨리지 않는다)
		for i := range fields {
			// 표에 없는 field_id(콘텐츠 판이 어긋났을 때만)는 이름을 몰라 싣지 않는다. raw_data로 원문을 실을 수 있다.
			if path, ok := p.fields[fields[i].ID]; ok {
				add(slotField, &fields[i], path)
			}
		}
	}
	slices.SortFunc(e.items, func(a, b item) int { return a.rank - b.rank })

	var open [maxDepth]string
	var wrote [maxDepth + 1]bool
	depth := 0
	dst = append(dst, '{')
	lastRank := -1
	for i := range e.items {
		it := &e.items[i]
		if it.rank == lastRank {
			continue // 같은 경로(먼저 온 것을 쓴다)
		}
		lastRank = it.rank
		segs := p.paths[it.path].segs
		if len(segs) > maxDepth {
			continue
		}
		objs := segs[:len(segs)-1]
		common := 0
		for common < depth && common < len(objs) && open[common] == objs[common] {
			common++
		}
		for depth > common {
			dst = append(dst, '}')
			depth--
		}
		for depth < len(objs) {
			if wrote[depth] {
				dst = append(dst, ',')
			}
			wrote[depth] = true
			dst = appendJSONString(dst, objs[depth])
			dst = append(dst, ':', '{')
			open[depth] = objs[depth]
			depth++
			wrote[depth] = false
		}
		if wrote[depth] {
			dst = append(dst, ',')
		}
		wrote[depth] = true
		dst = appendJSONString(dst, segs[len(segs)-1])
		dst = append(dst, ':')
		dst = e.appendValue(dst, it, v, offset, key)
	}
	for depth > 0 {
		dst = append(dst, '}')
		depth--
	}
	return append(dst, '}')
}

func (e *Encoder) appendValue(dst []byte, it *item, v *record.View, offset uint64, key deviceKey) []byte {
	switch it.slot {
	case slotEventTime:
		return appendTime(dst, v.EventTimeUS)
	case slotRecvTime:
		return appendTime(dst, v.RecvTimeUS)
	case slotTenant:
		return strconv.AppendUint(dst, uint64(v.TenantID), 10)
	case slotSite:
		return strconv.AppendUint(dst, uint64(v.SiteID), 10)
	case slotDeviceID:
		return strconv.AppendUint(dst, v.DeviceID, 10)
	case slotDeviceType:
		return strconv.AppendUint(dst, uint64(v.DeviceType), 10)
	case slotModule:
		return strconv.AppendUint(dst, uint64(v.ModuleID), 10)
	case slotUID:
		dst = append(dst, '"')
		dst = appendEscaped(dst, e.opt.Stream)
		dst = append(dst, ':')
		dst = strconv.AppendUint(dst, offset, 10)
		return append(dst, '"')
	case slotDeviceName:
		return appendJSONBytes(dst, e.tables.deviceNames[key])
	case slotTypeName:
		return appendJSONBytes(dst, e.tables.typeNames[v.DeviceType])
	case slotFlags:
		return strconv.AppendUint(dst, uint64(v.Flags), 10)
	case slotRaw:
		return appendJSONBytes(dst, v.Raw)
	}
	return appendFieldValue(dst, it.fld)
}

func appendTime(dst []byte, us int64) []byte {
	if us <= 0 {
		return append(dst, "null"...)
	}
	dst = append(dst, '"')
	dst = time.UnixMicro(us).UTC().AppendFormat(dst, rfc3339Micro)
	return append(dst, '"')
}

func appendFieldValue(dst []byte, f *record.Field) []byte {
	switch f.Kind {
	case record.KindStr:
		return appendJSONBytes(dst, f.Bytes)
	case record.KindI64:
		return strconv.AppendInt(dst, f.I64(), 10)
	case record.KindF64:
		return appendFloat(dst, f.F64())
	case record.KindBool:
		return strconv.AppendBool(dst, f.Num == 1)
	case record.KindTS:
		return appendTime(dst, f.I64())
	case record.KindIP:
		return appendIP(dst, f.Bytes)
	case record.KindStrList:
		dst = append(dst, '[')
		it := record.NewStrIter(f.Bytes)
		first := true
		for s, ok := it.Next(); ok; s, ok = it.Next() {
			if !first {
				dst = append(dst, ',')
			}
			first = false
			dst = appendJSONBytes(dst, s)
		}
		return append(dst, ']')
	case record.KindI64List:
		dst = append(dst, '[')
		it := record.NewI64Iter(f.Bytes)
		first := true
		for x, ok := it.Next(); ok; x, ok = it.Next() {
			if !first {
				dst = append(dst, ',')
			}
			first = false
			dst = strconv.AppendInt(dst, x, 10)
		}
		return append(dst, ']')
	}
	return append(dst, "null"...)
}

func appendFloat(dst []byte, f float64) []byte {
	if math.IsNaN(f) || math.IsInf(f, 0) {
		return append(dst, "null"...) // JSON에는 NaN·Inf가 없다
	}
	return strconv.AppendFloat(dst, f, 'g', -1, 64)
}

func appendIP(dst, b []byte) []byte {
	var addr netip.Addr
	switch len(b) {
	case 4:
		addr = netip.AddrFrom4([4]byte(b))
	case 16:
		addr = netip.AddrFrom16([16]byte(b))
	default:
		return append(dst, "null"...)
	}
	dst = append(dst, '"')
	dst = addr.AppendTo(dst)
	return append(dst, '"')
}

func appendJSONString(dst []byte, s string) []byte {
	dst = append(dst, '"')
	dst = appendEscaped(dst, s)
	return append(dst, '"')
}

func appendJSONBytes(dst, b []byte) []byte {
	dst = append(dst, '"')
	dst = appendEscapedBytes(dst, b)
	return append(dst, '"')
}

const hexDigits = "0123456789abcdef"

func appendEscaped(dst []byte, s string) []byte {
	for i := 0; i < len(s); {
		r, size := utf8.DecodeRuneInString(s[i:])
		dst = appendRune(dst, r, size, s[i:i+size])
		i += size
	}
	return dst
}

// appendEscapedBytes는 JSON 문자열 본문을 쓴다(§4.8): 표준 이스케이프, 잘못된 UTF-8은 U+FFFD.
// 원본은 적대적이다 — 따옴표·역슬래시·제어 문자가 JSON 경계를 깨지 못하게 한다.
func appendEscapedBytes(dst, b []byte) []byte {
	for i := 0; i < len(b); {
		c := b[i]
		if c < utf8.RuneSelf && c >= 0x20 && c != '"' && c != '\\' {
			dst = append(dst, c)
			i++
			continue
		}
		r, size := utf8.DecodeRune(b[i:])
		dst = appendRuneBytes(dst, r, size, b[i:i+size])
		i += size
	}
	return dst
}

func appendRune(dst []byte, r rune, size int, raw string) []byte {
	if r == utf8.RuneError && size == 1 {
		return append(dst, `�`...)
	}
	if esc, ok := escapeASCII(r); ok {
		return append(dst, esc...)
	}
	if r < 0x20 {
		return append(dst, '\\', 'u', '0', '0', hexDigits[r>>4], hexDigits[r&0xf])
	}
	return append(dst, raw...)
}

func appendRuneBytes(dst []byte, r rune, size int, raw []byte) []byte {
	if r == utf8.RuneError && size == 1 {
		return append(dst, `�`...)
	}
	if esc, ok := escapeASCII(r); ok {
		return append(dst, esc...)
	}
	if r < 0x20 {
		return append(dst, '\\', 'u', '0', '0', hexDigits[r>>4], hexDigits[r&0xf])
	}
	if r == 0x2028 || r == 0x2029 {
		// JSON으로는 문제없지만 JavaScript 문자열 끝으로 읽는 수신기가 있다. 이스케이프해 둔다.
		return append(dst, '\\', 'u', '2', '0', '2', hexDigits[r&0xf])
	}
	return append(dst, raw...)
}

func escapeASCII(r rune) (string, bool) {
	switch r {
	case '"':
		return `\"`, true
	case '\\':
		return `\\`, true
	case '\n':
		return `\n`, true
	case '\r':
		return `\r`, true
	case '\t':
		return `\t`, true
	case '\b':
		return `\b`, true
	case '\f':
		return `\f`, true
	}
	return "", false
}
