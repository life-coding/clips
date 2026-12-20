package safepath

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestValidateRejectsBadInput(t *testing.T) {
	for _, tc := range []struct {
		name string
		path string
	}{
		{"빈 경로", ""},
		{"NUL 바이트", "out\x00.log"},
		{"NUL이 끝에 있는 경로", "/tmp/out.log\x00"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if _, err := Validate(tc.path); err == nil {
				t.Errorf("%q를 받아들였다", tc.path)
			}
		})
	}
}

func TestValidateReturnsAbsolutePath(t *testing.T) {
	abs, err := Validate("out.log")
	if err != nil {
		t.Fatal(err)
	}
	if !filepath.IsAbs(abs) {
		t.Errorf("%q가 절대 경로가 아니다", abs)
	}
	// Clean이 적용되어야 한다. 그래야 nolint 근거가 성립한다.
	if strings.Contains(abs, "..") {
		t.Errorf("%q에 ..가 남아 있다", abs)
	}
	cleaned, err := Validate("/tmp/a/../b/./c.log")
	if err != nil {
		t.Fatal(err)
	}
	if filepath.Base(filepath.Dir(cleaned)) != "b" {
		t.Errorf("%q로 정리됐다. /tmp/b/c.log를 기대했다", cleaned)
	}
}

func TestValidateExistingFile(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "report.json")
	if err := os.WriteFile(path, []byte("{}"), 0o600); err != nil {
		t.Fatal(err)
	}

	abs, err := ValidateExistingFile(path)
	if err != nil {
		t.Fatalf("보통 파일을 거절했다: %v", err)
	}
	if abs != path {
		t.Errorf("%q를 돌려줬다. %q를 기대했다", abs, path)
	}

	// 디렉터리를 열면 읽기가 막힌다. 그래서 거절해야 한다.
	if _, err := ValidateExistingFile(dir); err == nil {
		t.Errorf("디렉터리를 받아들였다")
	}
	if _, err := ValidateExistingFile(filepath.Join(dir, "없는파일")); err == nil {
		t.Errorf("없는 파일을 받아들였다")
	}
}
