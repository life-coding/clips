module github.com/life-coding/clips/tools

go 1.27.4

require (
	// journal-cli가 저장소 안의 Journal 모듈을 쓴다. 아래 replace로 같은 저장소의 경로에 잇는다.
	github.com/life-coding/clips/journal/go v0.0.0
	// 테스트 전용(tools/bench catalog_test.go: 질의 목록의 요청 본문을 spec/openapi·spec/ir 스키마로 검사).
	// spec/verify와 같은 버전. jsonschema/v6: Apache-2.0, yaml.v3: MIT·Apache-2.0.
	github.com/santhosh-tekuri/jsonschema/v6 v6.0.3
	gopkg.in/yaml.v3 v3.0.1
)

require (
	github.com/pierrec/lz4/v4 v4.1.22 // indirect
	golang.org/x/text v0.14.0 // indirect
	google.golang.org/protobuf v1.36.11 // indirect
)

// go.work 없이(GOWORK=off)도 tools 모듈 하나로 빌드·테스트되게 한다. 워크스페이스 모드에서는
// go.work의 use가 같은 디렉터리(./journal/go)를 가리키므로 결과가 같다.
replace github.com/life-coding/clips/journal/go => ../journal/go
