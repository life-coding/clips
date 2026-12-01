package logschema

import (
	"os"
	"path/filepath"
	"testing"
)

// schemaPath는 저장소의 schema/log-schema.json 경로다.
//
// go test의 작업 디렉터리는 패키지 소스 디렉터리이므로 거기서 상위로 올라가면
// 찾을 수 있다. 다른 패키지의 테스트도 같은 방법을 쓴다.
func schemaPath(t *testing.T) string {
	t.Helper()
	path, err := FindPath(".")
	if err != nil {
		t.Fatalf("원천 스키마를 찾지 못했다: %v", err)
	}
	return path
}

// loadRegistry는 원천 스키마를 읽는다.
func loadRegistry(t *testing.T) *Registry {
	t.Helper()
	reg, err := Load(schemaPath(t))
	if err != nil {
		t.Fatalf("원천 스키마를 읽지 못했다: %v", err)
	}
	return reg
}

// TestPoCModulesResolve는 PoC 대상 10개 모듈이 모두 해석되는지 본다.
//
// 타입 표기를 매핑할 수 없거나 포맷을 읽을 수 없으면 여기서 실패해야 한다.
// 조용히 string으로 떨어뜨리면 생성 데이터가 틀린 채로 통과한다 (A1 §1).
func TestPoCModulesResolve(t *testing.T) {
	reg := loadRegistry(t)
	mods, err := reg.PoC()
	if err != nil {
		t.Fatalf("PoC 모듈 해석: %v", err)
	}
	if len(mods) != len(PoCModules) {
		t.Fatalf("모듈 수가 %d다. %d를 기대했다", len(mods), len(PoCModules))
	}
	for i, m := range mods {
		if m.Key != PoCModules[i] {
			t.Errorf("%d번째 모듈이 %s다. %s를 기대했다", i, m.Key, PoCModules[i])
		}
		if len(m.Fields) == 0 {
			t.Errorf("%s: 필드가 없다", m.Key)
		}
		if m.Format.Delimiter == 0 {
			t.Errorf("%s: 구분자를 읽지 못했다 (%q)", m.Key, m.Format.SourceText)
		}
		if m.Format.Kind != FormatCSV && m.Format.Kind != FormatLEEF2 {
			t.Errorf("%s: 포맷이 %q다", m.Key, m.Format.Kind)
		}
	}
}

// TestPoCModuleFormats는 A1의 표(docs/plan/tasks/A1.md §PoC 대상 모듈)와
// 원천에서 읽은 값이 맞는지 대조한다. 원천이 바뀌면 여기서 걸린다.
func TestPoCModuleFormats(t *testing.T) {
	reg := loadRegistry(t)
	want := map[string]struct {
		logID      string
		kind       FormatKind
		delimiter  byte
		syslog     bool
		fieldCount int
	}{
		"traffic_allow":   {"2101", FormatCSV, '`', true, 117},
		"traffic_deny":    {"2102", FormatCSV, '`', true, 108},
		"security_ips":    {"2201", FormatCSV, '`', true, 50},
		"dpxIps":          {"3020", FormatCSV, '`', false, 54},
		"Attack_Start":    {"3170", FormatCSV, '`', false, 14},
		"Attack_End":      {"3171", FormatCSV, '`', false, 14},
		"tgFirewallAllow": {"1020", FormatCSV, '`', false, 71},
		"tgFirewallBlock": {"1021", FormatCSV, '`', false, 71},
		"tgIps":           {"1100", FormatCSV, '`', false, 48},
		"Aips_Event":      {"event", FormatLEEF2, '\t', false, 93},
	}
	for key, w := range want {
		m, err := reg.Module(key)
		if err != nil {
			t.Errorf("%s: %v", key, err)
			continue
		}
		if m.LogID != w.logID {
			t.Errorf("%s: logId가 %q다. %q를 기대했다", key, m.LogID, w.logID)
		}
		if m.Format.Kind != w.kind {
			t.Errorf("%s: 포맷이 %q다. %q를 기대했다", key, m.Format.Kind, w.kind)
		}
		if m.Format.Delimiter != w.delimiter {
			t.Errorf("%s: 구분자가 %q다. %q를 기대했다", key, m.Format.Delimiter, w.delimiter)
		}
		if m.Format.Syslog5424 != w.syslog {
			t.Errorf("%s: RFC 5424 여부가 %v다. %v를 기대했다", key, m.Format.Syslog5424, w.syslog)
		}
		if len(m.Fields) != w.fieldCount {
			t.Errorf("%s: 필드 수가 %d다. %d를 기대했다", key, len(m.Fields), w.fieldCount)
		}
	}
}

// TestNumericIDGap은 제어 API의 제약을 못박는다.
//
// spec/openapi/ops-metrics.yaml의 LoadgenModule.module_id는 integer다.
// Aips_Event의 logId는 "event"이므로 그 API로 지정할 수 없다. 흐름 A가 숫자
// 코드를 부여하면 이 테스트가 실패하고, 그때 제어 API의 제약을 걷어낸다.
func TestNumericIDGap(t *testing.T) {
	reg := loadRegistry(t)
	m, err := reg.Module("Aips_Event")
	if err != nil {
		t.Fatalf("Aips_Event: %v", err)
	}
	if m.HasNumericID {
		t.Fatalf("Aips_Event에 숫자 코드(%d)가 생겼다. loadgen.NewControlServer의 제약과 "+
			"B1 결과 절의 미결정 항목을 함께 걷어낸다", m.NumericID)
	}
	for _, key := range PoCModules {
		if key == "Aips_Event" {
			continue
		}
		other, err := reg.Module(key)
		if err != nil {
			t.Fatalf("%s: %v", key, err)
		}
		if !other.HasNumericID {
			t.Errorf("%s: 숫자 코드가 없다 (logId=%q)", key, other.LogID)
		}
	}
}

// TestModuleByNumericID는 숫자 코드로 모듈을 찾는지 본다. 제어 API가 쓴다.
func TestModuleByNumericID(t *testing.T) {
	reg := loadRegistry(t)
	m, err := reg.ModuleByNumericID(2101)
	if err != nil {
		t.Fatalf("2101: %v", err)
	}
	if m.Key != "traffic_allow" {
		t.Errorf("2101이 %s로 풀렸다", m.Key)
	}
	// PoC 대상이 아닌 코드는 찾지 못해야 한다. 아무 모듈이나 생성하면
	// 측정 조건이 흐려진다.
	if _, err := reg.ModuleByNumericID(9999); err == nil {
		t.Error("PoC 대상이 아닌 코드 9999가 받아들여졌다")
	}
}

func TestParseFormat(t *testing.T) {
	cases := []struct {
		in        string
		kind      FormatKind
		delimiter byte
		syslog    bool
		wantErr   bool
	}{
		{"Syslog (RFC 5424) / CSV / 구분자: `(backtick)", FormatCSV, '`', true, false},
		{"CSV / 구분자: ` (backtick)", FormatCSV, '`', false, false},
		{"LEEF 2.0 / 데이터 형식: key=value / 구분자: Tab", FormatLEEF2, '\t', false, false},
		{"", "", 0, false, true},
		{"JSON / 구분자: 없음", "", 0, false, true},
		{"CSV / 구분자를 적지 않았다", "", 0, false, true},
	}
	for _, c := range cases {
		got, err := parseFormat(c.in)
		if c.wantErr {
			if err == nil {
				t.Errorf("%q: 오류를 기대했는데 %+v가 나왔다", c.in, got)
			}
			continue
		}
		if err != nil {
			t.Errorf("%q: %v", c.in, err)
			continue
		}
		if got.Kind != c.kind || got.Delimiter != c.delimiter || got.Syslog5424 != c.syslog {
			t.Errorf("%q: %q/%q/%v가 나왔다. %q/%q/%v를 기대했다",
				c.in, got.Kind, got.Delimiter, got.Syslog5424, c.kind, c.delimiter, c.syslog)
		}
	}
}

func TestFindPath(t *testing.T) {
	path := schemaPath(t)
	if _, err := os.Stat(path); err != nil {
		t.Fatalf("찾은 경로를 열 수 없다: %v", err)
	}
	if !filepath.IsAbs(path) {
		t.Errorf("절대 경로가 아니다: %s", path)
	}
	// 저장소 밖(임시 디렉터리)에서는 찾지 못해야 한다.
	if _, err := FindPath(t.TempDir()); err == nil {
		t.Error("저장소 밖에서 찾았는데 오류가 없다")
	}
}

func TestDeviceTypes(t *testing.T) {
	reg := loadRegistry(t)
	m, err := reg.Module("traffic_allow")
	if err != nil {
		t.Fatal(err)
	}
	got := m.DeviceTypes()
	want := []string{"XTG", "NGFW C"}
	if len(got) != len(want) {
		t.Fatalf("장비 종류가 %v다. %v를 기대했다", got, want)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Errorf("%d번째가 %q다. %q를 기대했다", i, got[i], want[i])
		}
	}
}
