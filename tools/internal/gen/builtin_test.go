package gen

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/life-coding/clips/tools/internal/logschema"
	"github.com/life-coding/clips/tools/internal/tmpl"
)

func dicts(t *testing.T) *tmpl.Dictionaries {
	t.Helper()
	path, _ := logschema.FindPath(".")
	d, err := tmpl.LoadDictionaries(os.DirFS(filepath.Join(filepath.Dir(path), "dictionaries")), ".")
	if err != nil {
		t.Fatal(err)
	}
	return d
}

// 모든 모듈이 내장 템플릿으로 바뀌고 컴파일된다.
func TestBuiltinTemplatesCompileForAllModules(t *testing.T) {
	reg := loadRegistry(t)
	opt := tmpl.Options{Seed: 1, Dicts: dicts(t)}
	for _, m := range reg.Modules() {
		if len(m.Fields) == 0 {
			continue // 원천에 필드 정의가 없는 모듈(상태·응답 등)은 템플릿을 만들 수 없다
		}
		bt, err := BuiltinTemplate(m, nil)
		if err != nil {
			t.Errorf("%s: %v", m.Key, err)
			continue
		}
		if err := tmpl.Check(bt, opt); err != nil {
			t.Errorf("%s: %v", m.Key, err)
		}
	}
}

// PoC 모듈의 내장 템플릿 출력이 원본 gen과 같은 필드 수·구분자를 지킨다.
func TestBuiltinTemplateMatchesGenShape(t *testing.T) {
	reg := loadRegistry(t)
	mods, err := reg.PoC()
	if err != nil {
		t.Fatal(err)
	}
	now := time.Date(2026, 12, 6, 9, 30, 0, 0, time.UTC)
	for _, m := range mods {
		bt, err := BuiltinTemplate(m, nil)
		if err != nil {
			t.Fatal(err)
		}
		p, err := tmpl.Compile([]tmpl.MixEntry{{Template: bt, Weight: 1}}, tmpl.Options{Seed: 3})
		if err != nil {
			t.Fatalf("%s: %v", m.Key, err)
		}
		g, err := New([]ModuleWeight{{Module: m, Weight: 1}}, DefaultOptions())
		if err != nil {
			t.Fatal(err)
		}
		got := string(p.Append(nil, 1, now))
		want := string(g.Append(nil, 1, now))
		d := string(m.Format.Delimiter)
		if strings.Count(got, d) != strings.Count(want, d) {
			t.Errorf("%s: 구분자 수 %d, 원본 %d\n got=%s\nwant=%s", m.Key, strings.Count(got, d), strings.Count(want, d), got, want)
		}
		if m.Format.Syslog5424 && !strings.HasPrefix(got, "<134>1 2026-12-06T09:30:00.000000Z ") {
			t.Errorf("%s: RFC 5424 헤더가 원본과 다르다: %.80s", m.Key, got)
		}
		t.Logf("%s: %.200s", m.Key, got)
	}
}

func TestProbeMarkerMatches(t *testing.T) {
	if ProbeMarker != tmpl.ProbeMarker {
		t.Fatalf("gen.ProbeMarker %q != tmpl.ProbeMarker %q (logsink가 한쪽을 못 읽는다)", ProbeMarker, tmpl.ProbeMarker)
	}
}
