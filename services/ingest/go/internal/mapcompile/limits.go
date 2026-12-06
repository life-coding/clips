package mapcompile

import (
	"fmt"
	"strings"

	"github.com/life-coding/clips/services/ingest/go/internal/parse/scan"
)

// 사용자 등록 콘텐츠의 상한. 설정이 아니라 코드 상수다(docs/plan/tasks/D3.md 산출물 1: 상한은 코드 상수 + 문서화).
// 등록 묶음은 관리자가 화면에서 만들지만 적대적 입력으로 본다(ADR-0011 §9-7). 넘으면 거절하고 이유를 남긴다.
const (
	// MaxDocumentBytes는 등록 묶음 안 JSON 문서 하나의 상한이다. 원천 log-schema.json 전체(159개 모듈)가 약 1 MB이고
	// 등록 묶음은 모듈 몇 개라 넉넉하다.
	MaxDocumentBytes = 1 << 20
	// MaxBundleBytes는 등록 묶음 하나의 문서 합계 상한이다.
	MaxBundleBytes = 4 << 20
	// MaxModulesPerBundle은 등록 묶음 하나의 모듈 수 상한이다(파서 정의 하나가 다루는 로그 종류).
	MaxModulesPerBundle = 64
	// MaxColumnsPerModule은 모듈 하나의 칸 수 상한이다. 칸마다 field_id 둘(원래 이름, raw.<칸>)을 1,000개 블록 안에서
	// 쓰므로 500을 넘을 수 없다(ADR-0011 §9-5, FieldIdLedger.DEVICE_BLOCK_SIZE). 파서의 max_fields도 함께 본다.
	MaxColumnsPerModule = UserFieldBlockSize / 2
	// MaxMappingRows는 모듈 하나의 매핑 줄 수(common + category_fields) 상한이다. 대상 필드는 공통 29개 + 카테고리
	// 필드라 같은 대상을 두 번 쓸 수 없는 이상 이 수를 넘지 않는다.
	MaxMappingRows = 256
	// MaxDictTables는 등록 묶음 하나의 사전 표 수 상한이다.
	MaxDictTables = 64
	// MaxDictEntries는 사전 표 하나의 항목 수 상한이다. 원천의 가장 큰 코드표(국가·프로토콜)가 수백 개다.
	MaxDictEntries = 10_000
	// MaxDictValueBytes는 사전 키·값 하나의 길이 상한이다.
	MaxDictValueBytes = 256
	// MaxNameBytes는 칸 이름의 상한이다. 스캐너의 동적 이름 상한과 같다 — 더 긴 이름의 칸은 줄에서 찾을 수 없다.
	MaxNameBytes = scan.MaxNameBytes
	// MaxIDBytes는 식별자(모듈 키, 파서 id, 사전 이름, 포맷 버전, logId)의 길이 상한이다.
	MaxIDBytes = 64
	// MaxActiveBundles는 한 번에 활성인 등록 묶음 수 상한이다(Applier). 적용마다 전체를 다시 컴파일하므로 시간을 묶는다.
	MaxActiveBundles = 1024
	// maxProblems는 돌려줄 이유 목록의 상한이다. 깨진 묶음 하나가 수만 줄의 이유를 만들지 않게 한다.
	maxProblems = 100
)

// 사용자 등록 번호 범위 (ADR-0011 미결정 7의 결정: 10억 이상, 모듈당 field_id 1,000개 블록).
const (
	// UserIDFrom은 사용자 등록 module_id·field_id의 시작이다. 빌드 대장(field-ids.json, module-id.json)은 이보다 작다.
	UserIDFrom uint32 = 1_000_000_000
	// UserFieldBlockSize는 사용자 모듈 하나의 field_id 블록 폭이다. 빌드 대장의 device_block_size와 같다.
	UserFieldBlockSize = 1_000
)

// Problem은 컴파일을 거절한 이유 하나다.
type Problem struct {
	// Where는 문제 위치다(묶음 이름 / 모듈 / 매핑 대상 …). 화면이 위치로 이동하는 데 쓴다.
	Where string
	// Reason은 사람이 읽는 이유다. 입력 값을 담을 때는 길이를 자르고 제어문자를 지운다(quote).
	Reason string
}

// Error는 컴파일 실패다. 이유를 모두(상한 maxProblems까지) 담는다. 실패하면 아무 표도 바꾸지 않는다.
type Error struct {
	Problems []Problem
	// Truncated면 이유가 상한을 넘어 일부만 담았다.
	Truncated bool
}

func (e *Error) Error() string {
	var b strings.Builder
	fmt.Fprintf(&b, "매핑 컴파일 실패(이유 %d개", len(e.Problems))
	if e.Truncated {
		b.WriteString(" 이상")
	}
	b.WriteString(")")
	for i, p := range e.Problems {
		if i == 3 {
			b.WriteString("; …")
			break
		}
		fmt.Fprintf(&b, "; %s: %s", p.Where, p.Reason)
	}
	return b.String()
}

// problems는 이유를 모은다.
type problems struct {
	list      []Problem
	truncated bool
}

func (ps *problems) add(where, format string, args ...any) {
	if len(ps.list) >= maxProblems {
		ps.truncated = true
		return
	}
	ps.list = append(ps.list, Problem{Where: where, Reason: fmt.Sprintf(format, args...)})
}

func (ps *problems) empty() bool { return len(ps.list) == 0 && !ps.truncated }

func (ps *problems) err() error {
	if ps.empty() {
		return nil
	}
	return &Error{Problems: ps.list, Truncated: ps.truncated}
}

// quote는 입력에서 온 문자열을 이유 문장에 넣을 모양으로 만든다. 길이를 자르고 제어문자를 바꾼다 — 이유는 로그·화면에
// 그대로 나가므로 로그 위조·화면 깨짐을 막는다(docs/coding-rules.md §3.2).
func quote(s string) string {
	const maxQuoted = 80
	var b strings.Builder
	b.WriteByte('\'')
	n := 0
	for _, r := range s {
		if n == maxQuoted {
			b.WriteString("…")
			break
		}
		if r < 0x20 || r == 0x7f {
			fmt.Fprintf(&b, "\\x%02x", r)
		} else {
			b.WriteRune(r)
		}
		n++
	}
	b.WriteByte('\'')
	return b.String()
}

// validID는 사용자 식별자(모듈 키, 파서 id, 사전 이름)의 모양이다: 1~MaxIDBytes 바이트, [A-Za-z0-9_-].
// 점은 쓰지 않는다 — 파생 사전 이름(<사전>.<대상>)과 칸 키(<모듈>.<칸>)가 점으로 이어 붙이기 때문이다.
func validID(s string) bool {
	if len(s) == 0 || len(s) > MaxIDBytes {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		ok := c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '-'
		if !ok {
			return false
		}
	}
	return true
}

// validToken은 줄 안에서 비교하는 값(logId, 포맷 버전)의 모양이다: 1~MaxIDBytes 바이트, 제어문자 없음.
func validToken(s string) bool {
	if len(s) == 0 || len(s) > MaxIDBytes {
		return false
	}
	for i := 0; i < len(s); i++ {
		if s[i] < 0x20 || s[i] == 0x7f {
			return false
		}
	}
	return true
}

// validName은 칸 이름의 모양이다: 1~MaxNameBytes 바이트, 제어문자 없음. JSON 경로·CEF 키처럼 점·공백이 들어갈 수 있다.
func validName(s string) bool {
	if len(s) == 0 || len(s) > MaxNameBytes {
		return false
	}
	for i := 0; i < len(s); i++ {
		if s[i] < 0x20 || s[i] == 0x7f {
			return false
		}
	}
	return true
}
