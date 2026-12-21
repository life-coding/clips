// Package msgfmt는 레코드를 나가는 메시지로 만든다: 원본 그대로 / 정규화 JSON / syslog 감싸기(forwarding.md §4.7, FW-D5),
// 그리고 메시지 경계를 지키는 프레이밍(§4.8, RFC 6587·5425·5426).
//
// 데이터 경로다(AGENTS.md §5-6, FW-N7). 메시지는 호출자의 버퍼에 이어 쓰고 레코드마다 객체·문자열을 만들지 않는다.
// "원본 그대로"·"syslog 감싸기"는 본문 칸을 풀지 않는다(헤더 + raw만). 이름 표(Tables)는 스냅샷마다 한 번 만든다.
package msgfmt

import (
	"slices"
	"strings"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/forwarder/go/internal/snapshot"
)

// 출력 이름 길이 상한 (RFC 5424 §6: HOSTNAME 255, APP-NAME 48 PRINTUSASCII).
const (
	maxHostname = 255
	maxAppName  = 48
	// maxTag3164는 RFC 3164 §4.1.3 TAG 길이 상한이다.
	maxTag3164 = 32
)

type deviceKey struct {
	id     uint64
	tenant uint32
}

// Tables는 스냅샷의 이름 표다(forwarding.yaml ForwardingSnapshot.devices·device_types·log_type_fields).
// 만든 뒤에는 읽기만 하므로 여러 규칙 러너가 함께 써도 안전하다.
type Tables struct {
	// hostnames·appNames는 이미 RFC 5424 PRINTUSASCII로 거르고 길이를 자른 바이트다(레코드마다 거르지 않으려고).
	hostnames map[deviceKey][]byte
	appNames  map[uint32][]byte
	// deviceNames·typeNames는 JSON용 원래 이름이다.
	deviceNames map[deviceKey][]byte
	typeNames   map[uint32][]byte
	plan        jsonPlan
}

// NewTables는 스냅샷으로 이름 표를 만든다. snap이 nil이면 내장 필드만 아는 빈 표다(미리 보기 시험 등).
func NewTables(snap *snapshot.Snapshot) *Tables {
	t := &Tables{
		hostnames: map[deviceKey][]byte{}, appNames: map[uint32][]byte{},
		deviceNames: map[deviceKey][]byte{}, typeNames: map[uint32][]byte{},
	}
	var user []snapshot.LogTypeField
	if snap != nil {
		for _, d := range snap.Devices {
			k := deviceKey{id: d.ID, tenant: d.TenantID}
			t.deviceNames[k] = []byte(d.Name)
			// HOSTNAME = 등록 장비 이름, 없으면 출발지 IP(§4.7).
			host := printUSASCII(d.Name, maxHostname)
			if len(host) == 0 && d.SourceIP != nil {
				host = printUSASCII(*d.SourceIP, maxHostname)
			}
			if len(host) > 0 {
				t.hostnames[k] = host
			}
		}
		for _, dt := range snap.DeviceTypes {
			t.typeNames[dt.Code] = []byte(dt.Name)
			if app := printUSASCII(dt.Name, maxAppName); len(app) > 0 {
				t.appNames[dt.Code] = app
			}
		}
		user = snap.LogTypeFields
	}
	t.plan = buildPlan(user)
	return t
}

// printUSASCII는 RFC 5424 PRINTUSASCII(33~126)만 남기고 n바이트에서 자른다(§4.8 "syslog HOSTNAME·APP-NAME에 공백·제어 문자").
func printUSASCII(s string, n int) []byte {
	out := make([]byte, 0, min(len(s), n))
	for i := 0; i < len(s) && len(out) < n; i++ {
		if c := s[i]; c >= 33 && c <= 126 {
			out = append(out, c)
		}
	}
	return out
}

// ---------- 정규화 JSON 계획 ----------

// 값의 출처. 헤더 칸과 덧붙이는 칸은 Field가 아니므로 따로 번호를 둔다.
type slotKind uint8

const (
	slotField slotKind = iota
	slotEventTime
	slotRecvTime
	slotTenant
	slotSite
	slotDeviceID
	slotDeviceType
	slotModule
	slotUID
	slotDeviceName
	slotTypeName
	slotFlags
	slotRaw
)

// pathEntry는 OCSF 경로 하나다. rank는 경로를 조각별 사전순으로 늘어놓은 순번이다 — 같은 부모를 가진 경로가 붙어 있어야
// 중첩 객체를 한 번에 열고 닫을 수 있다.
type pathEntry struct {
	segs []string
	rank int
}

type jsonPlan struct {
	fields map[uint32]int // field_id → paths 색인
	slots  [slotRaw + 1]int
	paths  []pathEntry
}

// 헤더·덧붙이는 칸의 OCSF 경로. 헤더 칸은 생성 표(schemagen.ModelFields)의 OCSFPath를 그대로 쓴다.
// device.name·device.type은 OCSF device 객체의 칸이고 이름 표에서 채운다. metadata.uid는 중복 식별자(§4.3),
// metadata.flags·raw_data는 §4.7("파싱 실패 레코드", include_raw)이다.
var extraSlots = map[slotKind]string{
	slotUID: "metadata.uid", slotDeviceName: "device.name", slotTypeName: "device.type",
	slotFlags: "metadata.flags", slotRaw: "raw_data",
}

var headerSlots = map[schemagen.FieldID]slotKind{
	schemagen.FieldEventTime: slotEventTime, schemagen.FieldRecvTime: slotRecvTime, schemagen.FieldTenantID: slotTenant,
	schemagen.FieldSiteID: slotSite, schemagen.FieldDeviceID: slotDeviceID, schemagen.FieldDeviceType: slotDeviceType,
	schemagen.FieldModuleID: slotModule,
}

// buildPlan은 field_id·헤더 칸 → OCSF 경로 표를 만든다.
//
// 경로 규칙: 생성 표의 OCSFPath, 비었으면 `unmapped.<이름>`(forwarding.yaml log_type_fields.ocsf_path "생성 표와 같은 규칙").
// 장비 고유 칸은 OCSF 대응이 없어 `unmapped.<질의 이름>`이다. 같은 경로를 두 필드가 가지면 먼저 온 것(작은 field_id)을 쓴다.
// 한 경로가 다른 경로의 앞부분이면(잎과 객체가 겹침) 잎을 `unmapped.<이름>`으로 옮긴다 — 같은 키를 두 번 쓰는 JSON을 내지 않는다.
func buildPlan(user []snapshot.LogTypeField) jsonPlan {
	type cand struct {
		path, name string
		id         uint32
		slot       slotKind
	}
	var cands []cand
	for _, m := range schemagen.ModelFields {
		if s, ok := headerSlots[m.ID]; ok {
			cands = append(cands, cand{path: m.OCSFPath, name: m.Name, slot: s})
			continue
		}
		path := m.OCSFPath
		if path == "" {
			path = "unmapped." + m.Name
		}
		cands = append(cands, cand{path: path, name: m.Name, id: uint32(m.ID)})
	}
	seenCol := map[uint32]bool{}
	for _, mod := range sortedModules() {
		for _, c := range schemagen.ModuleColumns[mod] {
			if c.Mapped || seenCol[uint32(c.FieldID)] {
				continue
			}
			seenCol[uint32(c.FieldID)] = true
			cands = append(cands, cand{path: "unmapped." + c.QueryName, name: c.QueryName, id: uint32(c.FieldID)})
		}
	}
	for _, u := range user {
		path := "unmapped." + u.Name
		if u.OCSFPath != nil && *u.OCSFPath != "" {
			path = *u.OCSFPath
		}
		cands = append(cands, cand{path: path, name: u.Name, id: u.FieldID})
	}
	for s := slotUID; s <= slotRaw; s++ {
		cands = append(cands, cand{path: extraSlots[s], slot: s})
	}

	// 잎·객체 겹침을 찾는다: 어떤 경로 p에 대해 p + "."로 시작하는 다른 경로가 있으면 p는 잎이 될 수 없다.
	prefixes := map[string]bool{}
	for _, c := range cands {
		for i := 0; i < len(c.path); i++ {
			if c.path[i] == '.' {
				prefixes[c.path[:i]] = true
			}
		}
	}
	p := jsonPlan{fields: map[uint32]int{}}
	for i := range p.slots {
		p.slots[i] = -1
	}
	byPath := map[string]int{}
	for _, c := range cands {
		path := c.path
		if prefixes[path] {
			path = "unmapped." + c.name
			if prefixes[path] || c.name == "" {
				continue // 옮길 곳도 겹친다. 내보내지 않는다(생성 표가 바뀌지 않는 한 일어나지 않는다)
			}
		}
		idx, ok := byPath[path]
		if !ok {
			idx = len(p.paths)
			byPath[path] = idx
			p.paths = append(p.paths, pathEntry{segs: strings.Split(path, ".")})
		} else if c.slot == slotField {
			if _, dup := p.fields[c.id]; dup {
				continue
			}
		}
		if c.slot == slotField {
			if _, dup := p.fields[c.id]; !dup {
				p.fields[c.id] = idx
			}
		} else if p.slots[c.slot] < 0 {
			p.slots[c.slot] = idx
		}
	}
	order := make([]int, len(p.paths))
	for i := range order {
		order[i] = i
	}
	slices.SortFunc(order, func(a, b int) int { return slices.Compare(p.paths[a].segs, p.paths[b].segs) })
	for rank, idx := range order {
		p.paths[idx].rank = rank
	}
	return p
}

func sortedModules() []schemagen.ModuleID {
	mods := make([]schemagen.ModuleID, 0, len(schemagen.ModuleColumns))
	for m := range schemagen.ModuleColumns {
		mods = append(mods, m)
	}
	slices.Sort(mods)
	return mods
}
