package rule

import (
	"github.com/life-coding/clips/services/forwarder/go/internal/msgfmt"
	"github.com/life-coding/clips/services/forwarder/go/internal/record"
)

// Picker는 읽은 레코드 하나를 보낼지, 보낸다면 어느 레코드를 보낼지 정한다. 전송 러너와 미리 보기가 같은 규칙을 쓴다.
// 고루틴 하나에서만 쓴다. 0 값으로 쓴다.
//
// 펼침 묶음(forwarding.md §4.3 "펼침 레코드"): 정규화 JSON은 행마다 보낸다. 원본 그대로·syslog 감싸기는 원문을 한 번만 보내는데,
// 묶음의 행 중 **하나라도** 범위에 맞으면 머리(원문) 하나를 보낸다. 범위는 행마다 다를 수 있어서(예: 프로토콜별 행) 머리만 보고
// 거르면 맞는 행이 있어도 원문이 한 번도 나가지 않는다. 묶음의 레코드는 offset이 이어지고(머리 = offset − expand_index) 머리가
// 먼저 오므로, 맞지 않은 머리를 들고 있다가 같은 묶음의 행이 맞으면 그때 보낸다. 범위 밖 셈은 레코드마다 한다.
type Picker struct {
	// head는 범위에 맞지 않아 들고 있는 머리 레코드의 바이트다(버퍼 재사용). reader의 다음 Next가 원래 버퍼를 덮어쓰므로 복사한다.
	head        []byte
	headView    record.View
	headOffset  uint64
	headPending bool
}

// Pick은 v(= rec를 읽은 것, offset의 레코드)를 본다. send면 out(offset outOffset)을 보낸다 — 펼침 묶음에서는 들고 있던 머리일 수
// 있다. filtered면 범위 밖(테넌트·FLAG_SKIP_FORWARD·범위 필터)으로 센다. 할당하지 않는다(머리 버퍼가 자라는 것 빼고).
func (p *Picker) Pick(c *Compiled, v *record.View, rec []byte, offset uint64) (out *record.View, outOffset uint64, send, filtered bool) {
	// ADR-0002: 규칙의 tenant_id와 레코드 tenant_id가 같을 때만. FW-R16: FLAG_SKIP_FORWARD는 보내지 않는다(위치는 진행).
	if v.TenantID != c.Rule.TenantID || v.Flags&record.FlagSkipForward != 0 {
		return nil, 0, false, true
	}
	if v.ExpandCount <= 1 || c.Encoder.Kind() == msgfmt.KindJSON {
		if !c.Filter.Eval(v) {
			return nil, 0, false, true
		}
		if c.Encoder.Skip(v) {
			return nil, 0, false, false
		}
		return v, offset, true, false
	}
	if v.ExpandIndex == 0 {
		if c.Filter.Eval(v) {
			p.headPending = false
			return v, offset, true, false
		}
		p.head = append(p.head[:0], rec...)
		p.headOffset, p.headPending = offset, true
		return nil, 0, false, true
	}
	if !c.Filter.Eval(v) {
		return nil, 0, false, true
	}
	if !p.headPending || offset-uint64(v.ExpandIndex) != p.headOffset {
		// 머리를 이미 보냈거나, 머리를 보지 못한 묶음이다(잃은 구간·미리 보기 창 뒤에서 시작). 원문이 없으니 보낼 것이 없다.
		return nil, 0, false, false
	}
	p.headPending = false
	if err := p.headView.Parse(p.head); err != nil {
		return nil, 0, false, false // 앞에서 이미 한 번 읽은 바이트다. 여기 오지 않는다
	}
	return &p.headView, p.headOffset, true, false
}
