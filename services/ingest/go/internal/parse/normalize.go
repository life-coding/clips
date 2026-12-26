// 정규화: 가른 칸 → 공통·카테고리·장비 고유 필드.
//
// 규칙의 원천은 생성물의 매핑 표(schemagen.ModuleMappings, catalog가 컴파일한 Rule)와
// schema/README.md §11의 실행 순서다. 변환에 실패하거나 사전에 없는 코드를 만나면 값을 버리지 않는다 —
// 원래 문자열을 raw.<칸>(RawFieldID)으로 보존하고 FLAG_PARSE_PARTIAL을 세운다
// (schema/model/transforms.json).
package parse

import (
	"math"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
)

// kindCountry는 국가 코드다. 값이 outField.ip 앞 두 바이트에 있고 str로 쓴다.
const kindCountry valueKind = 100

func (p *Parser) normalize(mod *catalog.Module, h *header) {
	p.outs = p.outs[:0]
	p.rawSet = p.rawSet[:0]
	for range mod.Columns {
		p.rawSet = append(p.rawSet, false)
	}

	// category는 module_id로 정해지는 공통 필드다. ingest가 채운다.
	p.outs = append(p.outs, outField{id: uint32(schemagen.FieldCategory), kind: kindStr, b: mod.Category})

	for i := range mod.Rules {
		p.applyRule(&mod.Rules[i], h)
	}

	// 매핑이 쓰지 않은 칸은 원래 이름을 유지한 장비 고유 필드가 된다 (3계층).
	for i := range mod.Columns {
		col := &mod.Columns[i]
		if col.Mapped {
			continue
		}
		v := p.vals[i]
		if v.Start < 0 {
			continue
		}
		var f outField
		var ok bool
		if col.Type == schemagen.TypeTimestamp {
			f.n, ok = convertTime(p.at(v), col.Time, p.tz)
			f.kind = kindTs
		} else {
			ok = p.convert(&f, col.Type, p.at(v))
		}
		if !ok {
			p.addRaw(i, col.RawFieldID)
			continue
		}
		f.id = uint32(col.FieldID)
		f.head = true
		p.outs = append(p.outs, f)
	}

	sortOuts(p.outs)
	for i := range p.outs {
		f := &p.outs[i]
		if f.kind == kindCountry {
			f.kind, f.b = kindStr, f.ip[:2]
		}
	}
	if mod.Expand != nil {
		// 펼치기: 바탕 필드를 필드마다 따로 인코딩해 둔다. 레코드마다 차원·값과 field_id 순서로 엮어 바이트만 복사한다
		// (바탕 필드를 레코드 N개마다 다시 변환하지 않는다 — 줄 단위 처리는 한 번, expand.md §3.1).
		p.encodeBase()
		return
	}
	for i := range p.outs {
		p.fields = appendField(p.fields, &p.outs[i])
	}
}

// sortOuts는 field_id 오름차순으로 정렬한다(spec/journal/README.md §2 권고).
// 대부분 이미 정렬되어 있어(규칙·칸이 번호 순) 삽입 정렬이 거의 선형이고 할당이 없다.
func sortOuts(outs []outField) {
	for i := 1; i < len(outs); i++ {
		for j := i; j > 0 && outs[j-1].id > outs[j].id; j-- {
			outs[j-1], outs[j] = outs[j], outs[j-1]
		}
	}
}

// addRaw는 칸 col의 원래 값을 raw.<칸>으로 담는다. 같은 칸을 두 규칙이 쓰다 둘 다 실패해도
// 한 번만 담는다(같은 field_id를 두 번 담지 않는다, spec/journal/README.md §2).
func (p *Parser) addRaw(col int, rawID schemagen.FieldID) {
	p.partial = true
	if p.rawSet[col] {
		return
	}
	p.rawSet[col] = true
	p.outs = append(p.outs, outField{
		head: true,
		id:   uint32(rawID),
		kind: kindStr,
		b:    p.at(p.vals[col]),
	})
}

func (p *Parser) value(col int) ([]byte, bool) {
	v := p.vals[col]
	if v.Start < 0 {
		return nil, false
	}
	return p.at(v), true
}

func (p *Parser) applyRule(r *catalog.Rule, h *header) {
	f := outField{id: uint32(r.Target)}
	switch r.Transform {
	case schemagen.TransformConst:
		switch {
		case r.ConstStr != nil:
			f.kind, f.b = kindStr, r.ConstStr
		case r.Type == schemagen.TypeBool:
			f.kind, f.n = kindBool, r.ConstInt // 1·0 (catalog이 검사했다)
		default:
			f.kind, f.n = kindI64, r.ConstInt
			if r.Type == schemagen.TypeTimestamp {
				f.kind = kindTs
			}
		}

	case schemagen.TransformCopy:
		v, ok := p.value(r.From[0])
		if !ok {
			return
		}
		if !p.convert(&f, r.Type, v) {
			p.addRaw(r.From[0], r.RawFieldIDs[0])
			return
		}

	case schemagen.TransformDict:
		v, ok := p.value(r.From[0])
		if !ok {
			return
		}
		if !p.lookup(&f, r, v) {
			p.addRaw(r.From[0], r.RawFieldIDs[0])
			return
		}

	case schemagen.TransformTime:
		us, ok, present := p.timeRule(r)
		if !present {
			return
		}
		if !ok {
			p.addRaw(r.From[0], r.RawFieldIDs[0])
			return
		}
		if r.EventTime {
			if p.eventTimeOutOfRange(us, h.recvTimeUS) {
				// 장비 시계가 틀렸다(SetEventTimeBounds). 발생 시각을 모르는 것으로 두면 수신 시각으로 채워진다. 원래 값은
				// 변환 실패와 같이 raw.<시각 칸>으로 남긴다(spec/journal/README.md §2.2).
				p.timeOutOfRange = true
				p.addRaw(r.From[0], r.RawFieldIDs[0])
				return
			}
			h.eventTimeUS = us // 헤더 칸이다. Field로 중복해 담지 않는다
			p.eventTimeKnown = true
			return
		}
		f.kind, f.n = kindTs, us

	case schemagen.TransformSum:
		var total int64
		any := false
		for k, col := range r.From {
			v, ok := p.value(col)
			if !ok {
				continue
			}
			n, ok := parseInt64(v)
			// 적대적 입력이 합계를 넘치게 할 수 있다. 그 필드만 비우고 원값을 남긴다.
			if !ok || (n > 0 && total > math.MaxInt64-n) || (n < 0 && total < math.MinInt64-n) {
				p.addRaw(col, r.RawFieldIDs[k])
				return
			}
			total += n
			any = true
		}
		if !any {
			return
		}
		f.kind, f.n = kindI64, total
	}
	if r.EventTime {
		// time이 아닌 변환으로 event_time을 채우는 매핑은 catalog가 만들지 않지만,
		// 혹시 오면 헤더에 담는다(Field로 담지 않는다).
		h.eventTimeUS = f.n
		p.eventTimeKnown = true
		return
	}
	p.outs = append(p.outs, f)
}

// timeRule은 time 변환을 적용한다. present가 false면 첫 칸이 비어 아무것도 담지 않는다.
func (p *Parser) timeRule(r *catalog.Rule) (us int64, ok, present bool) {
	first, present := p.value(r.From[0])
	if !present {
		return 0, false, false
	}
	if r.Time != schemagen.TimeFormatYYYYMMDDHHMMSS {
		us, ok = convertTime(first, r.Time, p.tz)
		return us, ok, true
	}
	clock, okClock := p.value(r.From[1])
	if !okClock {
		return 0, false, true
	}
	var millis []byte
	if len(r.From) > 2 {
		millis, _ = p.value(r.From[2]) // 밀리초 칸은 선택이다. 비어 있으면 nil
	}
	us, ok = parseYMDHMS(first, clock, millis)
	if ok {
		us, ok = localize(us, p.tz)
	}
	return us, ok, true
}

// lookup은 코드값 사전으로 바꾼다. 사전에 없으면 false.
func (p *Parser) lookup(f *outField, r *catalog.Rule, v []byte) bool {
	key := v
	if r.Dict.CaseInsensitive {
		p.upper = p.upper[:0]
		for _, c := range v {
			if c >= 'a' && c <= 'z' {
				c -= 'a' - 'A'
			}
			p.upper = append(p.upper, c)
		}
		key = p.upper
	}
	if r.Dict.Strings != nil {
		mapped, ok := r.Dict.Strings[string(key)]
		if !ok {
			return false
		}
		return p.convert(f, r.Type, mapped)
	}
	n, ok := r.Dict.Ints[string(key)]
	if !ok {
		return false
	}
	switch r.Type {
	case schemagen.TypeInt32:
		if n < math.MinInt32 || n > math.MaxInt32 {
			return false
		}
		f.kind, f.n = kindI64, n
	case schemagen.TypeInt64:
		f.kind, f.n = kindI64, n
	case schemagen.TypeTimestamp:
		f.kind, f.n = kindTs, n
	default:
		return false
	}
	return true
}

// convert는 원문을 표준 타입으로 바꿔 f에 담는다. 실패하면 false.
func (p *Parser) convert(f *outField, t schemagen.FieldType, v []byte) bool {
	var ok bool
	switch t {
	case schemagen.TypeString:
		f.kind, f.b, ok = kindStr, v, true
	case schemagen.TypeCountry:
		var c [2]byte
		c, ok = parseCountry(v)
		f.kind = kindCountry
		f.ip[0], f.ip[1] = c[0], c[1]
	case schemagen.TypeInt32:
		f.kind = kindI64
		f.n, ok = parseInt32(v)
	case schemagen.TypeInt64:
		f.kind = kindI64
		f.n, ok = parseInt64(v)
	case schemagen.TypeTimestamp:
		// 매핑의 copy로 timestamp를 채우면 값을 이미 마이크로초로 본다(기준 구현과 같다).
		f.kind = kindTs
		f.n, ok = parseInt64(v)
	case schemagen.TypeDouble:
		f.kind = kindF64
		f.f, ok = parseDouble(v)
	case schemagen.TypeBool:
		var b bool
		b, ok = parseBool(v)
		f.kind = kindBool
		if b {
			f.n = 1
		}
	case schemagen.TypeIP:
		var n int
		n, ok = parseIP(v, &f.ip)
		f.kind, f.ipN = kindIP, uint8(n)
	case schemagen.TypeStringList:
		f.kind, f.b, ok = kindStrList, v, true
	case schemagen.TypeInt64List:
		ok = true
		forEachListItem(v, func(item []byte) {
			if _, okItem := parseInt64(item); !okItem {
				ok = false
			}
		})
		f.kind, f.b = kindI64List, v
	}
	return ok
}
