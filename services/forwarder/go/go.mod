module github.com/life-coding/clips/services/forwarder/go

go 1.27.4

require (
	// Journal reader(journal/go)와 생성 표(schema/gen/go)를 같은 저장소에서 쓴다. 아래 replace로 경로에 잇는다.
	github.com/life-coding/clips/journal/go v0.0.0
	github.com/life-coding/clips/schema/gen/go v0.0.0
	// 레코드 와이어 바이트를 객체 없이 읽는다(protowire). journal/go와 같은 버전이다 — 새 의존성이 아니다.
	google.golang.org/protobuf v1.36.11
)

require github.com/pierrec/lz4/v4 v4.1.22 // indirect

// go.work 없이(GOWORK=off)도 이 모듈 하나로 빌드·테스트되게 한다. 워크스페이스 모드에서는 go.work의 use가
// 같은 디렉터리를 가리키므로 결과가 같다(tools/go.mod와 같은 방식).
replace (
	github.com/life-coding/clips/journal/go => ../../../journal/go
	github.com/life-coding/clips/schema/gen/go => ../../../schema/gen/go
)
