// 펼치기(expand): 원문 한 줄 → 레코드 N개 (spec/journal/expand.md §3, 작업 D5).
//
// 줄 단위 처리(헤더, common·category_fields, 장비 고유 필드, 실패한 칸의 raw.<칸>)는 normalize가 한 번 한다 — 그 결과가
// "바탕 필드"다. 여기서는 표(catalog.Expand)의 줄마다 값 칸을 읽고, 낼 줄마다 바탕 필드 + 차원 고정값 + 값을 field_id
// 순서로 엮어 레코드 하나를 쓴다. 머리(expand_index 0)만 원문·장비 고유 필드·바탕 raw.<칸>을 가진다.
//
// 데이터 경로 규칙(AGENTS.md §5.6): 레코드마다 할당하지 않는다. 바탕 필드는 필드마다 미리 인코딩한 바이트 토막을
// 복사하고, 차원·값은 재사용 버퍼(rowOuts)에 담는다. 레코드 수는 콘텐츠(표의 줄 수 ≤ ExpandMaxRows)가 정하고 줄 내용이
// 정하지 않는다 — 공격자가 칸을 늘려도 증폭은 표의 줄 수로 묶인다(expand.md §5).
package parse

import (
	"math"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
)

// baseSeg는 미리 인코딩한 바탕 필드 하나의 위치다(Parser.base 안).
type baseSeg struct {
	start, end int
	id         uint32
	head       bool
}

// encodeBase는 정렬한 바탕 필드(p.outs)를 필드마다 따로 인코딩해 p.base·p.segs에 둔다.
func (p *Parser) encodeBase() {
	p.base = p.base[:0]
	p.segs = p.segs[:0]
	for i := range p.outs {
		f := &p.outs[i]
		start := len(p.base)
		p.base = appendField(p.base, f)
		p.segs = append(p.segs, baseSeg{start: start, end: len(p.base), id: f.id, head: f.head})
	}
}

// expandCount는 낼 줄 수다. 값 칸이 하나라도 비어 있지 않은 줄을 낸다(값이 있거나, 수가 아니어서 raw로 남길 줄).
// 값 칸이 모두 빈 줄은 데이터가 없어 내지 않는다(expand.md §3.3).
func (p *Parser) expandCount(e *catalog.Expand) int {
	n := 0
	for i := range e.Rows {
		if p.rowPresent(&e.Rows[i]) {
			n++
		}
	}
	return n
}

func (p *Parser) rowPresent(r *catalog.ExpandRow) bool {
	for _, col := range r.From {
		if p.vals[col].Start >= 0 {
			return true
		}
	}
	return false
}

// appendExpanded는 바탕 필드(normalize 결과)와 표로 레코드를 dst 뒤에 붙이고 레코드 수와 플래그 합을 돌려준다.
// 레코드마다 끝 위치를 p.ends에 남긴다. h는 줄의 헤더(플래그에 줄 단위 PARTIAL이 이미 있다)이고, raw는 상한으로 자른
// 원문, rawFlags는 원문에 붙는 플래그(FLAG_RAW_TRUNCATED)다 — 원문을 가진 머리에만 붙인다.
func (p *Parser) appendExpanded(dst []byte, h *header, raw []byte, rawFlags uint32, e *catalog.Expand) ([]byte, int, uint32) {
	n := p.expandCount(e)
	if n == 0 {
		// 낼 줄이 없다: 펼치지 않은 레코드 하나(바탕 필드 전부 + 원문, PARTIAL, 0/0). 원문을 잃지 않는다(§3.3).
		p.fields = append(p.fields[:0], p.base...)
		rh := *h
		rh.flags |= rawFlags | FlagParsePartial
		dst = appendRecord(dst, &rh, raw, p.fields)
		p.ends = append(p.ends, len(dst))
		return dst, 1, rh.flags
	}
	if n > schemagen.ExpandMaxRows {
		// catalog이 표의 줄 수를 묶으므로 오지 않는다. 혹시 오면 expand_count가 소비자 상한(X2)을 넘지 않게 자른다.
		n = schemagen.ExpandMaxRows
	}
	var all uint32
	k := 0
	for i := range e.Rows {
		r := &e.Rows[i]
		if !p.rowPresent(r) {
			continue
		}
		partial := p.rowFields(e, r)
		rh := *h
		rh.expandIndex, rh.expandCount = uint32(k), uint32(n)
		if partial {
			rh.flags |= FlagParsePartial
		}
		p.mergeFields(k == 0)
		rec := raw
		if k == 0 {
			rh.flags |= rawFlags
		} else {
			rec = nil // 원문은 머리에만 있다(§4.2). 소비자는 offset − expand_index로 머리를 찾는다
		}
		dst = appendRecord(dst, &rh, rec, p.fields)
		p.ends = append(p.ends, len(dst))
		all |= rh.flags
		k++
		if k == n {
			break
		}
	}
	return dst, n, all
}

// rowFields는 줄 하나의 차원 고정값과 값을 p.rowOuts에 field_id 순서로 담는다. 값 칸 하나라도 실패하면 true다.
//
// 값 칸 규칙(expand.md §3.3): 0 이상의 정수(int64)·유한 실수(double)만 담는다. 빈 칸은 담지 않는다. 수가 아니거나 음수·
// NaN·무한대면 그 값 필드를 비우고 원래 문자열을 raw.<칸>으로 담는다 — 음수 하나가 sum을 조용히 깎지 않게 한다.
func (p *Parser) rowFields(e *catalog.Expand, r *catalog.ExpandRow) bool {
	p.rowOuts = p.rowOuts[:0]
	for k := range e.Dims {
		d := &e.Dims[k]
		f := outField{id: uint32(d.Field)}
		switch d.Type {
		case schemagen.TypeString:
			f.kind, f.b = kindStr, r.SetStr[k]
		case schemagen.TypeBool:
			f.kind, f.n = kindBool, r.SetInt[k]
		default:
			f.kind, f.n = kindI64, r.SetInt[k]
		}
		p.rowOuts = append(p.rowOuts, f)
	}
	partial := false
	for k := range e.Values {
		v := p.vals[r.From[k]]
		if v.Start < 0 {
			continue
		}
		b := p.at(v)
		f := outField{id: uint32(e.Values[k].Field)}
		ok := false
		if e.Values[k].Type == schemagen.TypeDouble {
			f.kind = kindF64
			f.f, ok = parseDouble(b)
			ok = ok && f.f >= 0 && !math.IsInf(f.f, 0) && !math.IsNaN(f.f)
		} else {
			f.kind = kindI64
			f.n, ok = parseInt64(b)
			ok = ok && f.n >= 0
		}
		if !ok {
			p.rowOuts = append(p.rowOuts, outField{id: uint32(r.RawFieldIDs[k]), kind: kindStr, b: b})
			partial = true
			continue
		}
		p.rowOuts = append(p.rowOuts, f)
	}
	sortOuts(p.rowOuts)
	return partial
}

// mergeFields는 바탕 필드 토막과 줄의 필드(p.rowOuts)를 field_id 오름차순으로 엮어 p.fields에 쓴다. head가 false면
// 머리 전용 바탕 필드(장비 고유 필드, 바탕 raw.<칸>)를 건너뛴다. 같은 field_id는 오지 않는다(catalog.compileExpand가
// 차원·값과 바탕 대상의 겹침을, 생성기 E2·E5가 칸 겹침을 막았다).
func (p *Parser) mergeFields(head bool) {
	p.fields = p.fields[:0]
	i, j := 0, 0
	for i < len(p.segs) || j < len(p.rowOuts) {
		if j >= len(p.rowOuts) || (i < len(p.segs) && p.segs[i].id < p.rowOuts[j].id) {
			s := &p.segs[i]
			i++
			if s.head && !head {
				continue
			}
			p.fields = append(p.fields, p.base[s.start:s.end]...)
			continue
		}
		p.fields = appendField(p.fields, &p.rowOuts[j])
		j++
	}
}
