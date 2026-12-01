// 생성물(schemagen)에 아직 없는 표의 경계.
//
// 정규화 매핑, 모듈의 원천 logId, 장비 종류 이름 → 코드, LEEF 모듈·속성 구분자 헤더 칸은
// schema/의 콘텐츠에는 있지만 Go 생성물에는 없다. lead 결정(a): A4가 생성기에 이 표들을
// 더한다. 그때까지 엔진은 Content 구조체만 보고, 값은 Generated()가 생성물에서 얻을 수
// 있는 만큼만 채운다. **콘텐츠 JSON을 기동 시 읽지 않는다**(결정 (b)를 택하지 않았다).
//
// TODO(A4): A4가 병합되면 Generated()가 생성물의 매핑 표·SourceLogID·장비 종류 표·LEEF 헤더
// 칸을 그대로 옮기게 바꾸고, 아래의 임시 유도 규칙(numeric logId, 상수 표)을 지운다.
package catalog

import (
	"strconv"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// Content는 catalog.Build가 생성물 밖에서 받는 표다.
type Content struct {
	// Mappings는 모듈 키(원천 moduleId, 예: traffic_allow) → 매핑이다. 없는 모듈은
	// 공통·카테고리 필드 없이 category와 장비 고유 필드만 담는다.
	Mappings map[string]Mapping
	// SourceLogIDs는 모듈 키 → 원천 logId 토막이다. CSV는 module_id 칸, LEEF는 eventid
	// 헤더 칸의 원문이 이 값과 같아야 그 모듈이다. 없는 모듈은 줄에서 식별할 수 없다.
	SourceLogIDs map[string]string
	// DeviceTypes는 장비 종류 이름(파서 정의의 device_types 값) → 코드다.
	DeviceTypes map[string]uint32
	// LEEFBodies는 파서 ID → LEEF 헤더 칸 정보다. LEEF가 아닌 파서는 없다.
	LEEFBodies map[string]LEEFBody
}

// LEEFBody는 LEEF 본문 정의 중 생성물에 없는 칸이다.
type LEEFBody struct {
	ModuleIDSource      string // "header:<칸>"
	PairDelimiterSource string // "header:<칸>", 없으면 빈 문자열
}

// Mapping은 모듈 하나의 정규화 매핑이다 (schema/model/mappings/<모듈>.json의 모양).
type Mapping struct {
	Category       string
	Common         []MappingRule
	CategoryFields []MappingRule
}

// MappingRule은 대상 필드 하나를 채우는 규칙이다. 변환 종류는 schema/model/transforms.json의
// 닫힌 목록(copy, const, dict, time, sum)이다.
type MappingRule struct {
	Target    string
	Transform string
	From      []string
	Value     string
	Table     string
	OnUnknown string
	Format    string
	Timezone  string
}

// Generated는 지금 생성물에서 얻을 수 있는 Content를 만든다.
//
// 매핑은 비어 있다(A4 대기). 원천 logId는 module_id가 원천 logId 숫자 그대로인 모듈만
// 채운다 — module-id 사전 규칙상 숫자 logId는 그 숫자를 module_id로 쓰고, 부여 블록
// (1,000,000 이상)만 다른 토막을 가진다(schema/README.md §8 J4). 그래서 부여 블록 모듈
// (예: LEEF eventid "event")은 A4 전까지 식별되지 않고 unknown_module로 보존된다.
func Generated() *Content {
	c := &Content{
		Mappings:     map[string]Mapping{},
		SourceLogIDs: map[string]string{},
		DeviceTypes:  generatedDeviceTypes(),
		LEEFBodies:   map[string]LEEFBody{},
	}
	for _, m := range schemagen.Modules {
		if uint32(m.ID) < assignedModuleIDBlock {
			c.SourceLogIDs[m.Key] = strconv.FormatUint(uint64(m.ID), 10)
		}
	}
	return c
}

// assignedModuleIDBlock은 module-id 사전의 assigned_block_from이다.
const assignedModuleIDBlock = 1_000_000

// generatedDeviceTypes는 생성물의 장비 종류 상수를 이름으로 묶는다. 이름은 device-type
// 사전의 name 값이다. 생성물에 이름 표가 생기면(A4) 지운다.
func generatedDeviceTypes() map[string]uint32 {
	return map[string]uint32{
		"XTG":    schemagen.DeviceTypeXTG,
		"NGFW_C": schemagen.DeviceTypeNGFWC,
		"TG":     schemagen.DeviceTypeTG,
		"DPX":    schemagen.DeviceTypeDPX,
		"AIPS":   schemagen.DeviceTypeAIPS,
		"IPS":    schemagen.DeviceTypeIPS,
		"TMS":    schemagen.DeviceTypeTMS,
		"MDS":    schemagen.DeviceTypeMDS,
		"EPP":    schemagen.DeviceTypeEPP,
	}
}
