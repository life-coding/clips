package verify

import (
	"path/filepath"
	"runtime"
)

// specRoot는 이 저장소의 spec/ 디렉터리 절대 경로를 돌려준다.
//
// 테스트의 작업 디렉터리에 의존하지 않기 위해 이 소스 파일 위치를 기준으로 찾는다.
// (`go test ./spec/verify/...`는 저장소 루트에서 실행한다.)
func specRoot() string {
	_, thisFile, _, ok := runtime.Caller(0)
	if !ok {
		panic("verify: 소스 파일 위치를 알 수 없다")
	}
	// <repo>/spec/verify/spec.go -> <repo>/spec
	return filepath.Dir(filepath.Dir(thisFile))
}
