package internaltoken

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

const testToken = "dev-not-a-real-internal-test-token-0123" // gitleaks:allow — 명백한 가짜 값

func env(values map[string]string) func(string) (string, bool) {
	return func(name string) (string, bool) { v, ok := values[name]; return v, ok }
}

func TestFromEnv(t *testing.T) {
	tok, err := FromEnv(env(nil))
	if err != nil || !tok.Development() || tok.Value() != DevelopmentDefault {
		t.Fatalf("없으면 개발 기본값이어야 한다: %v %v", tok, err)
	}
	if _, reqErr := FromEnv(env(map[string]string{EnvRequired: "true"})); reqErr == nil {
		t.Error("필수인데 없으면 거절해야 한다")
	}
	if _, devErr := FromEnv(env(map[string]string{EnvRequired: "true", EnvToken: DevelopmentDefault})); devErr == nil { // gitleaks:allow — 위 가짜 값을 넘긴다
		t.Error("필수인데 개발 기본값이면 거절해야 한다")
	}
	for _, bad := range []string{"short", testToken[:31], testToken + " x", strings.Repeat("a", 257), testToken + "\n"} {
		_, badErr := Of(bad)
		if badErr == nil {
			t.Errorf("%q를 받았다", bad)
		} else if strings.Contains(badErr.Error(), bad) {
			t.Error("오류에 값이 들어갔다")
		}
	}
	tok, err = FromEnv(env(map[string]string{EnvRequired: "true", EnvToken: testToken})) // gitleaks:allow — 위 가짜 값을 넘긴다
	if err != nil || tok.Development() || strings.Contains(tok.String(), testToken) {
		t.Fatalf("설정한 토큰: %v %v", tok, err)
	}
}

func TestRequire(t *testing.T) {
	tok, _ := Of(testToken)
	reached := 0
	h := tok.Require(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { reached++; w.WriteHeader(http.StatusNoContent) }))
	for _, presented := range []string{"", testToken + "x", DevelopmentDefault, strings.ToUpper(testToken)} {
		req := httptest.NewRequest(http.MethodPost, "/internal/x", strings.NewReader("{}"))
		if presented != "" {
			req.Header.Set(Header, presented)
		}
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		if rec.Code != http.StatusUnauthorized || strings.Contains(rec.Body.String(), testToken) {
			t.Errorf("%q: %d %s", presented, rec.Code, rec.Body.String())
		}
	}
	req := httptest.NewRequest(http.MethodPost, "/internal/x", nil)
	tok.Set(req.Header)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusNoContent || reached != 1 {
		t.Errorf("맞는 토큰: %d, 닿은 수 %d", rec.Code, reached)
	}
}
