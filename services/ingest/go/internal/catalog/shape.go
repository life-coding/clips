package catalog

// 형식 묶음(S16, docs/spec/ingest-config.md §4.3.1): 한 장비가 로그 종류마다 다른 형식(CSV·LEEF 등)으로 보낼 때, 콘텐츠 정의들을
// 묶음 하나로 묶는다. 줄마다 고르는 일은 장비 목록의 고르기 표(selector.go)가 한다 — 묶음 멤버 각각이 형식 칸이다.
// 정규식·되돌림이 없고 비교 길이에 상한이 있다(적대적 입력, docs/coding-rules.md §3.1). 고르기는 할당하지 않는다.

import (
	"bytes"
	"fmt"
	"regexp"
	"sort"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// 상한(ingest-config.md §4.3.1, 생성기 ParserDef와 같다).
const (
	shapeOrderMax = 1000
	shapeWhenMax  = 4
	shapeBytesMax = 32
	shapeWithin   = 1024
	shapeGroupMin = 2
	shapeGroupMax = 8
)

// 묶음 이름 모양. 설정을 읽을 때 한 번만 쓰고 데이터 경로에서는 쓰지 않는다.
var shapeGroupName = regexp.MustCompile(`^[a-z][a-z0-9_-]{0,31}$`)

// shapeCheck는 미리 []byte로 바꾼 비교 하나다. within이 0이면 starts_with, 양수면 contains(앞 within 바이트 안).
type shapeCheck struct {
	bytes  []byte
	within int
}

// match는 줄 머리가 비교에 맞는가. 할당하지 않는다.
func (c *shapeCheck) match(line []byte) bool {
	if c.within == 0 {
		return bytes.HasPrefix(line, c.bytes)
	}
	head := line
	if len(head) > c.within {
		head = head[:c.within]
	}
	// bytes.Contains는 head 안에서 시작해 끝나는 경우만 찾는다 — within 경계를 넘어 걸친 바이트열은 맞지 않는다.
	return bytes.Contains(head, c.bytes)
}

// shapeMember는 묶음의 조건 있는 정의 하나다. 조건은 parser.when이다.
type shapeMember struct {
	parser *Parser
}

// ShapeGroup은 형식 묶음 하나다. 만든 뒤에는 읽기만 한다.
type ShapeGroup struct {
	Name    string
	members []shapeMember // order 순
	Default *Parser       // when 없는 정의. 없으면 nil
}

// First는 조건 있는 정의 중 order가 가장 작은 것이다(묶음은 정의 2개 이상·기본 ≤ 1이라 늘 하나 있다). 묶음을 대표할
// 정의가 필요할 때(장비 유형 기본, 기본 정의가 없는 묶음) 쓴다. 데이터 경로가 아니다.
func (g *ShapeGroup) First() *Parser {
	if len(g.members) == 0 {
		return g.Default
	}
	return g.members[0].parser
}

// checkShapeOne은 정의 하나 안의 묶음 칸을 본다(생성기 ParserDef.readShape와 같은 규칙). 묶음이 없으면 nil.
func checkShapeOne(p *schemagen.Parser) error {
	if p.ShapeGroup == "" {
		// 묶음 없이 when만 있는 정의는 사용자 형식 주인의 줄 모양 조건이다(S33 §4.12 — 순서는 장비 목록이 정하므로 order가 없다).
		if p.ShapeOrder != 0 {
			return fmt.Errorf("묶음 이름 없이 order를 적었다")
		}
	} else {
		if !shapeGroupName.MatchString(p.ShapeGroup) {
			return fmt.Errorf("묶음 이름 %q는 ^[a-z][a-z0-9_-]{0,31}$ 꼴이어야 한다", p.ShapeGroup)
		}
		if p.ShapeOrder < 0 || p.ShapeOrder > shapeOrderMax {
			return fmt.Errorf("묶음 order는 0~%d다", shapeOrderMax)
		}
	}
	if len(p.ShapeWhen) > shapeWhenMax {
		return fmt.Errorf("when은 %d개까지다", shapeWhenMax)
	}
	for i, c := range p.ShapeWhen {
		if len(c.Bytes) == 0 || len(c.Bytes) > shapeBytesMax {
			return fmt.Errorf("when[%d]: 비교 바이트는 1~%d바이트다", i, shapeBytesMax)
		}
		for k := 0; k < len(c.Bytes); k++ {
			if c.Bytes[k] < 0x20 || c.Bytes[k] > 0x7E {
				return fmt.Errorf("when[%d]: 비교 바이트는 출력 가능한 ASCII만 쓴다", i)
			}
		}
		if c.Within < 0 || c.Within > shapeWithin {
			return fmt.Errorf("when[%d]: within은 0(starts_with) 또는 1~%d다", i, shapeWithin)
		}
		if c.Within > 0 && c.Within < len(c.Bytes) {
			return fmt.Errorf("when[%d]: within이 비교 바이트보다 짧다", i)
		}
	}
	return nil
}

// linkShapes는 정의들을 묶음으로 잇는다(묶음 크기 2~8, 같은 장비 종류, order 유일, 기본 ≤ 1). 각 멤버의 Shape가 같은 묶음을 가리킨다.
func linkShapes(parsers []*Parser) error {
	groups := map[string][]*Parser{}
	var names []string
	for _, p := range parsers {
		if p.ShapeGroup == "" {
			continue
		}
		if _, ok := groups[p.ShapeGroup]; !ok {
			names = append(names, p.ShapeGroup)
		}
		groups[p.ShapeGroup] = append(groups[p.ShapeGroup], p)
	}
	sort.Strings(names)
	for _, name := range names {
		members := groups[name]
		if len(members) < shapeGroupMin || len(members) > shapeGroupMax {
			return fmt.Errorf("형식 묶음 %s: 정의 %d개 — %d~%d개여야 한다", name, len(members), shapeGroupMin, shapeGroupMax)
		}
		g := &ShapeGroup{Name: name}
		orders := map[int]bool{}
		for _, p := range members {
			if !sameCodes(p.DeviceTypeCodes, members[0].DeviceTypeCodes) {
				return fmt.Errorf("형식 묶음 %s: 정의 %s의 장비 종류가 다른 정의와 다르다", name, p.ID)
			}
			if orders[p.ShapeOrder] {
				return fmt.Errorf("형식 묶음 %s: order %d가 겹친다", name, p.ShapeOrder)
			}
			orders[p.ShapeOrder] = true
			if len(p.ShapeWhen) == 0 {
				if g.Default != nil {
					return fmt.Errorf("형식 묶음 %s: 기본 정의(when 없음)가 둘이다(%s, %s)", name, g.Default.ID, p.ID)
				}
				g.Default = p
				continue
			}
			g.members = append(g.members, shapeMember{parser: p})
		}
		sort.Slice(g.members, func(i, j int) bool { return g.members[i].parser.ShapeOrder < g.members[j].parser.ShapeOrder })
		for _, p := range members {
			p.Shape = g
		}
	}
	return nil
}

func sameCodes(a, b []uint32) bool {
	if len(a) != len(b) {
		return false
	}
	seen := map[uint32]int{}
	for _, x := range a {
		seen[x]++
	}
	for _, x := range b {
		seen[x]--
		if seen[x] < 0 {
			return false
		}
	}
	return true
}

// linkFormatOf는 format_of 정의를 주인 정의에 잇는다(S33, §4.12). 주인이 표에 있어야 하고, 주인 자신은 format_of가 아니어야
// 한다(사슬을 두지 않는다 — 형식의 원본은 하나다). 형식 칸 값의 일치는 mapcompile이 옮겨 적으며 보장했다.
func linkFormatOf(byID map[string]*Parser, formatOf map[string]string) error {
	ids := make([]string, 0, len(formatOf))
	for id := range formatOf {
		ids = append(ids, id)
	}
	sort.Strings(ids)
	for _, id := range ids {
		p, owner := byID[id], byID[formatOf[id]]
		switch {
		case p == nil:
			return fmt.Errorf("format_of 정의 %s가 표에 없다", id)
		case owner == nil:
			return fmt.Errorf("파서 %s의 format_of 주인 %s가 표에 없다", id, formatOf[id])
		case owner == p:
			return fmt.Errorf("파서 %s가 자기를 format_of로 가리킨다", id)
		case formatOf[owner.ID] != "":
			return fmt.Errorf("파서 %s의 format_of 주인 %s도 format_of다 — 주인은 자기 형식을 가진 정의여야 한다", id, owner.ID)
		case p.Shape != nil || len(p.when) > 0:
			return fmt.Errorf("파서 %s: format_of 정의는 줄 모양(select.shape)을 갖지 않는다 — 주인의 조건을 쓴다", id)
		}
		p.FormatOwner = owner
	}
	return nil
}
