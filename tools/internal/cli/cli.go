// Package cli는 loggen과 bench가 함께 쓰는 설정 해석을 담는다.
//
// 모듈 구성(--module, --mix)과 분포 지정("값=가중치") 문법이 두 도구에서
// 같아야 하므로 한곳에 둔다.
package cli

import (
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"github.com/life-coding/clips/tools/internal/gen"
	"github.com/life-coding/clips/tools/internal/logschema"
	"github.com/life-coding/clips/tools/internal/opsapi"
)

// ParseWeighted는 "KR=40,US=20" 또는 "KR,US"를 가중치 목록으로 읽는다.
//
// 가중치를 생략하면 1이다. 빈 문자열은 nil을 돌려준다(= 기본값을 쓴다).
func ParseWeighted(s string) ([]gen.WeightedValue, error) {
	s = strings.TrimSpace(s)
	if s == "" {
		return nil, nil
	}
	var out []gen.WeightedValue
	for _, item := range strings.Split(s, ",") {
		item = strings.TrimSpace(item)
		if item == "" {
			continue
		}
		value, weight := item, 1.0
		if i := strings.LastIndex(item, "="); i >= 0 {
			value = strings.TrimSpace(item[:i])
			w, err := strconv.ParseFloat(strings.TrimSpace(item[i+1:]), 64)
			if err != nil {
				return nil, fmt.Errorf("가중치 %q를 숫자로 읽을 수 없다: %w", item, err)
			}
			weight = w
		}
		if value == "" {
			return nil, fmt.Errorf("값이 비어 있다: %q", item)
		}
		if weight <= 0 {
			return nil, fmt.Errorf("가중치는 0보다 커야 한다: %q", item)
		}
		out = append(out, gen.WeightedValue{Value: value, Weight: weight})
	}
	if len(out) == 0 {
		return nil, fmt.Errorf("쓸 수 있는 값이 없다: %q", s)
	}
	return out, nil
}

// ModuleMix는 해석한 모듈 구성이다.
//
// APIModules가 nil이면 **제어 API로 표현할 수 없는 구성**이다. 숫자가 아닌
// moduleId를 가진 모듈(Aips_Event)이 섞인 경우다. 명세의
// LoadgenModule.module_id가 integer이기 때문이다.
type ModuleMix struct {
	Mix        []gen.ModuleWeight
	APIModules []opsapi.Module
}

// ParseModuleMix는 --module과 --mix를 해석한다.
//
// 둘 다 비어 있으면 PoC 대상 10개 모듈을 같은 비율로 쓴다. 둘을 함께 주면
// 오류다(어느 쪽 비율을 따를지 모호하다).
func ParseModuleMix(reg *logschema.Registry, modules, mix string) (ModuleMix, error) {
	modules, mix = strings.TrimSpace(modules), strings.TrimSpace(mix)
	if modules != "" && mix != "" {
		return ModuleMix{}, fmt.Errorf("--module과 --mix는 함께 쓸 수 없다")
	}

	spec := mix
	if spec == "" {
		spec = modules
	}
	if spec == "" {
		spec = strings.Join(logschema.PoCModules, ",")
	}

	items, err := ParseWeighted(spec)
	if err != nil {
		return ModuleMix{}, fmt.Errorf("모듈 구성: %w", err)
	}

	out := ModuleMix{Mix: make([]gen.ModuleWeight, 0, len(items))}
	api := make([]opsapi.Module, 0, len(items))
	representable := true
	for _, it := range items {
		mod, err := reg.Module(it.Value)
		if err != nil {
			return ModuleMix{}, fmt.Errorf("모듈 구성: %w", err)
		}
		out.Mix = append(out.Mix, gen.ModuleWeight{Module: mod, Weight: it.Weight})
		if !mod.HasNumericID {
			representable = false
			continue
		}
		api = append(api, opsapi.Module{ModuleID: mod.NumericID, Weight: it.Weight})
	}
	if representable {
		out.APIModules = api
	}
	return out, nil
}

// Logf는 사람에게 보여 줄 진행·요약 메시지를 쓴다.
//
// 표준오류 쓰기 실패(터미널이나 파이프가 닫혔다)에 할 수 있는 일이 없고,
// 그 때문에 측정을 멈추는 것은 더 나쁘다. 그래서 오류를 버린다. 데이터가
// 오가는 경로의 쓰기 오류는 반드시 다룬다 (docs/coding-rules.md §2.2).
func Logf(w io.Writer, format string, args ...any) {
	_, _ = fmt.Fprintf(w, format, args...) //nolint:errcheck // 진행 메시지. 쓰기 실패에 대응할 방법이 없다
}

// ValidatePath는 설정으로 받은 파일 경로를 검사하고 절대 경로로 정리한다.
//
// 이 저장소의 도구에서 파일 경로의 출처는 CLI 플래그와 시나리오 파일(운영자가
// 쓴다)뿐이다. **수신한 로그 내용으로 경로를 만드는 곳은 없다**
// (docs/coding-rules.md §3.1 경로 조작). 그래도 빈 경로와 NUL 바이트는
// 거절한다 — NUL이 들어간 경로는 시스템 호출 계층에서 잘려서 의도하지 않은
// 파일을 가리킬 수 있다.
//
// 돌려준 경로를 os.Open·os.Create에 쓸 때 gosec G304를 nolint로 넘기고 이
// 함수를 근거로 적는다.
func ValidatePath(path string) (string, error) {
	if path == "" {
		return "", fmt.Errorf("파일 경로가 비어 있다")
	}
	if strings.ContainsRune(path, 0) {
		return "", fmt.Errorf("파일 경로에 NUL 바이트가 있다")
	}
	abs, err := filepath.Abs(filepath.Clean(path))
	if err != nil {
		return "", fmt.Errorf("파일 경로 %q를 절대 경로로 바꿀 수 없다: %w", path, err)
	}
	return abs, nil
}

// ValidateExistingFile은 읽을 파일 경로를 검사한다.
//
// ValidatePath에 더해 그 경로가 **보통 파일**인지 본다. 디렉터리나 장치 파일을
// 열면 읽기가 막히거나 끝나지 않는다.
func ValidateExistingFile(path string) (string, error) {
	abs, err := ValidatePath(path)
	if err != nil {
		return "", err
	}
	info, err := os.Stat(abs)
	if err != nil {
		return "", fmt.Errorf("파일 %s: %w", abs, err)
	}
	if !info.Mode().IsRegular() {
		return "", fmt.Errorf("파일 %s는 보통 파일이 아니다", abs)
	}
	return abs, nil
}
