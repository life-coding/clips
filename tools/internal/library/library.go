// Package library는 도구가 쓰는 템플릿 목록이다: log-schema.json에서 만든 내장 템플릿(읽기 전용)과
// 데이터 디렉터리의 사용자 템플릿, 그리고 사전·장비 유형.
//
// 내장 원천은 바이너리에 넣은 사본(assets)이 먼저고, 없으면 디스크(--schema 또는 상위 디렉터리)다.
// schema/log-schema.json은 바꾸지 않는다 (B3 사용자 결정 4).
package library

import (
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"

	"github.com/life-coding/clips/tools/internal/assets"
	"github.com/life-coding/clips/tools/internal/gen"
	"github.com/life-coding/clips/tools/internal/logschema"
	"github.com/life-coding/clips/tools/internal/scenario"
	"github.com/life-coding/clips/tools/internal/store"
	"github.com/life-coding/clips/tools/internal/tmpl"
)

// 내장 원천.
const (
	SourceEmbedded = "embedded"
	SourceFile     = "file"
)

// Library는 내장 템플릿·사전과 데이터 디렉터리를 묶는다. 내장 쪽은 만든 뒤 읽기 전용이다.
// 사용자 템플릿은 Store가 스레드 안전하게 다룬다.
type Library struct {
	Store    *store.Store
	Dicts    *tmpl.Dictionaries
	Source   string
	builtins map[string]*tmpl.Template
	order    []string
	// counters는 카운터 모듈(B5·B6) 키 → 원천 모듈·module_id다. 원천에 없는 카운터 모듈은 뺀다.
	counters    map[string]counterModule
	counterKeys []string
}

type counterModule struct {
	mod   *logschema.Module
	id    *int64
	label string
}

// CounterInfo는 화면 카탈로그의 카운터 모듈 한 줄이다(spec Catalog.counter_modules).
type CounterInfo struct {
	Key        string `json:"key"`
	Label      string `json:"label,omitempty"`
	DeviceType string `json:"device_type"`
	ModuleID   *int64 `json:"module_id"`
	Attack     bool   `json:"attack"`
}

// Load는 내장 원천을 읽는다. schemaPath가 비어 있으면 바이너리 사본 → 상위 디렉터리 순으로 찾는다.
func Load(schemaPath string, st *store.Store) (*Library, error) {
	var (
		reg    *logschema.Registry
		dictFS fs.FS
		source string
		err    error
	)
	switch {
	case schemaPath == "" && assets.HasSchema():
		raw, rerr := fs.ReadFile(assets.Schema(), "log-schema.json")
		if rerr != nil {
			return nil, fmt.Errorf("내장 log-schema: %w", rerr)
		}
		reg, err = logschema.Parse("embedded:log-schema.json", raw)
		dictFS, source = mustSub(assets.Schema(), "dictionaries"), SourceEmbedded
	default:
		if schemaPath == "" {
			if schemaPath, err = logschema.FindPath("."); err != nil {
				return nil, fmt.Errorf("내장 템플릿 원천을 찾지 못했다(바이너리에 넣지 않은 빌드면 --schema로 log-schema.json을 준다): %w", err)
			}
		}
		reg, err = logschema.Load(schemaPath)
		dictFS, source = os.DirFS(filepath.Join(filepath.Dir(schemaPath), "dictionaries")), SourceFile
	}
	if err != nil {
		return nil, err
	}
	dicts, err := tmpl.LoadDictionaries(dictFS, ".")
	if err != nil {
		return nil, err
	}
	ledger := readLedger(dictFS)
	l := &Library{Store: st, Dicts: dicts, Source: source, builtins: map[string]*tmpl.Template{},
		counters: map[string]counterModule{}}
	for _, key := range gen.CounterModules {
		m, err := reg.Module(key)
		if err != nil {
			continue // 원천에 없는 카운터 모듈(다른 판의 log-schema)은 목록에서 뺀다
		}
		cm := counterModule{mod: m}
		if le, ok := ledger[key]; ok {
			id := le.id
			cm.id, cm.label = &id, le.logName
		}
		l.counters[key] = cm
		l.counterKeys = append(l.counterKeys, key)
	}
	active := map[string]bool{}
	for _, dt := range dicts.DeviceTypes() {
		active[dt.Name] = true
	}
	for _, m := range reg.Modules() {
		if len(m.Fields) == 0 {
			continue // 원천에 필드 정의가 없는 모듈은 템플릿을 만들 수 없다
		}
		if types := m.DeviceTypes(); len(active) > 0 && len(types) > 0 && !active[types[0]] {
			continue // A8에서 폐기한 장비 유형(NGFW_C·TG·옛 IPS)은 내지 않는다
		}
		var id *int64
		le, inLedger := ledger[m.Key]
		if inLedger {
			id = &le.id
		}
		t, err := gen.BuiltinTemplate(m, id)
		if err != nil {
			continue
		}
		if inLedger && le.logName != "" {
			t.Description = le.logName // 원천의 로그 이름(예: "탐지 로그"). 화면 목록에 보인다
		}
		if err := tmpl.Check(t, tmpl.Options{Seed: 1, Dicts: dicts}); err != nil {
			continue // 원천이 이상한 모듈은 목록에서 뺀다(테스트가 전부 컴파일되는지 지킨다)
		}
		l.builtins[t.ID] = t
		l.order = append(l.order, t.ID)
	}
	return l, nil
}

func mustSub(f fs.FS, dir string) fs.FS {
	sub, err := fs.Sub(f, dir)
	if err != nil {
		return f
	}
	return sub
}

type ledgerEntry struct {
	id      int64
	logName string
}

// readLedger는 module-id 대장(모듈 키 → 코드)을 읽는다. 숫자 logId가 없는 모듈(Aips_Event)의
// 코드가 여기 있다. 없으면 빈 맵이다.
func readLedger(f fs.FS) map[string]ledgerEntry {
	out := map[string]ledgerEntry{}
	raw, err := fs.ReadFile(f, "module-id.json")
	if err != nil {
		return out
	}
	var doc struct {
		Modules []struct {
			ModuleID int64  `json:"module_id"`
			Module   string `json:"module"`
			LogName  string `json:"log_name"`
			Retired  bool   `json:"retired"`
		} `json:"modules"`
	}
	if json.Unmarshal(raw, &doc) != nil {
		return out
	}
	for _, m := range doc.Modules {
		if !m.Retired {
			out[m.Module] = ledgerEntry{id: m.ModuleID, logName: m.LogName}
		}
	}
	return out
}

// BuiltinCount는 내장 템플릿 수다.
func (l *Library) BuiltinCount() int { return len(l.order) }

// Builtin은 내장 템플릿이다. 호출자는 고치지 않는다(고치려면 Clone).
func (l *Library) Builtin(id string) (*tmpl.Template, bool) {
	t, ok := l.builtins[id]
	return t, ok
}

// Template은 ID로 템플릿을 찾는다(scenario.Resolver).
func (l *Library) Template(ref string) (*tmpl.Template, bool) {
	if strings.HasPrefix(ref, tmpl.BuiltinPrefix) {
		return l.Builtin(ref)
	}
	t, err := l.UserTemplate(ref)
	return t, err == nil
}

// UserTemplate은 데이터 디렉터리의 사용자 템플릿이다.
func (l *Library) UserTemplate(ref string) (*tmpl.Template, error) {
	id, ok := strings.CutPrefix(ref, tmpl.UserPrefix)
	if !ok {
		return nil, store.ErrNotFound
	}
	var t tmpl.Template
	if err := l.Store.Get(store.KindTemplates, id, &t); err != nil {
		return nil, err
	}
	t.ID = ref
	return &t, nil
}

// PutUserTemplate은 사용자 템플릿을 컴파일해 보고 저장한다.
func (l *Library) PutUserTemplate(t *tmpl.Template, now time.Time) error {
	id, ok := strings.CutPrefix(t.ID, tmpl.UserPrefix)
	if !ok || !store.ValidID(id) {
		return fmt.Errorf("사용자 템플릿 ID는 user:<id>이고 id는 %w", store.ErrBadID)
	}
	if err := tmpl.Check(t, tmpl.Options{Seed: 1, Dicts: l.Dicts}); err != nil {
		return err
	}
	ts := now.UTC().Format(time.RFC3339)
	t.UpdatedAt = &ts
	return l.Store.Put(store.KindTemplates, id, t)
}

// DeleteUserTemplate은 사용자 템플릿을 지운다.
func (l *Library) DeleteUserTemplate(ref string) error {
	id, ok := strings.CutPrefix(ref, tmpl.UserPrefix)
	if !ok {
		return store.ErrNotFound
	}
	return l.Store.Delete(store.KindTemplates, id)
}

// Summary는 템플릿 목록 항목이다 (spec TemplateSummary).
type Summary struct {
	ID         string  `json:"id"`
	Name       string  `json:"name"`
	Source     string  `json:"source"`
	BasedOn    *string `json:"based_on"`
	DeviceType *string `json:"device_type"`
	ModuleID   *int64  `json:"module_id"`
	Format     string  `json:"format"`
	Header     string  `json:"header"`
	FieldCount int     `json:"field_count"`
	UpdatedAt  *string `json:"updated_at"`
}

func summarize(t *tmpl.Template) Summary {
	return Summary{
		ID: t.ID, Name: t.Name, Source: t.Source(), BasedOn: t.BasedOn, DeviceType: t.DeviceType,
		ModuleID: t.ModuleID, Format: t.Format.Kind, Header: t.HeaderKind(), FieldCount: len(t.Fields), UpdatedAt: t.UpdatedAt,
	}
}

// List는 내장 + 사용자 템플릿 요약이다. 사용자 템플릿이 먼저(최근 수정 순), 내장은 장비 유형·이름 순.
func (l *Library) List() ([]Summary, error) {
	var out []Summary
	entries, err := l.Store.List(store.KindTemplates)
	if err != nil {
		return nil, err
	}
	for _, e := range entries {
		t, err := l.UserTemplate(tmpl.UserPrefix + e.ID)
		if err != nil {
			continue // 깨진 파일은 목록에서 뺀다(열면 오류가 보인다)
		}
		out = append(out, summarize(t))
	}
	builtins := make([]Summary, 0, len(l.order))
	for _, id := range l.order {
		builtins = append(builtins, summarize(l.builtins[id]))
	}
	sort.SliceStable(builtins, func(i, j int) bool {
		a, b := deref(builtins[i].DeviceType), deref(builtins[j].DeviceType)
		if a != b {
			return a < b
		}
		return builtins[i].Name < builtins[j].Name
	})
	return append(out, builtins...), nil
}

func deref(p *string) string {
	if p == nil {
		return ""
	}
	return *p
}

// Target은 저장한 대상을 찾는다(scenario.Resolver).
func (l *Library) Target(id string) (*scenario.Target, bool) {
	var t scenario.Target
	if err := l.Store.Get(store.KindTargets, id, &t); err != nil {
		return nil, false
	}
	t.ID = id
	return &t, true
}

// IsNotFound는 err가 "없다"인지 본다.
func IsNotFound(err error) bool { return errors.Is(err, store.ErrNotFound) }

// CounterModule은 카운터 모듈 키의 원천 모듈과 module_id다(scenario.CounterCatalog).
func (l *Library) CounterModule(key string) (*logschema.Module, *int64, bool) {
	cm, ok := l.counters[key]
	return cm.mod, cm.id, ok
}

// CounterKeys는 쓸 수 있는 카운터 모듈 키다(gen.CounterModules 순서).
func (l *Library) CounterKeys() []string { return l.counterKeys }

// CounterInfos는 카운터 모듈 목록이다(화면 카탈로그).
func (l *Library) CounterInfos() []CounterInfo {
	out := make([]CounterInfo, 0, len(l.counterKeys))
	for _, k := range l.counterKeys {
		cm := l.counters[k]
		dt := ""
		if types := cm.mod.DeviceTypes(); len(types) > 0 {
			dt = types[0]
		}
		out = append(out, CounterInfo{Key: k, Label: cm.label, DeviceType: dt, ModuleID: cm.id, Attack: gen.IsCounterAttackModule(k)})
	}
	return out
}
