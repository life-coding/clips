// Package assets는 바이너리에 넣는 파일이다: 화면 정적 파일(ui/)과 내장 스키마(schema/).
//
// 모듈(tools/) 밖은 embed 지시어로 볼 수 없다. 그래서 tools/loggen/build.sh가 web 빌드 결과와
// schema/log-schema.json·dictionaries를 여기로 복사한 뒤 go build한다. 저장소에는 README.txt만
// 있어 그냥 `go build ./tools/...`도 된다(그때는 화면 안내 페이지 + 디스크의 스키마를 쓴다).
// 관련 문서: docs/plan/tasks/B3.md §결정 6.
package assets

import (
	"embed"
	"io/fs"
)

//go:embed all:ui
var uiFS embed.FS

//go:embed all:schema
var schemaFS embed.FS

// UI는 화면 정적 파일이다. index.html이 없으면 HasUI가 false다.
func UI() fs.FS {
	sub, err := fs.Sub(uiFS, "ui")
	if err != nil {
		panic(err) // 빌드 때 정해지는 경로다(불변식)
	}
	return sub
}

// HasUI는 화면 빌드 결과가 들어 있는지다.
func HasUI() bool {
	_, err := fs.Stat(UI(), "index.html")
	return err == nil
}

// Schema는 내장 스키마 파일이다(log-schema.json, dictionaries/). 없으면 HasSchema가 false다.
func Schema() fs.FS {
	sub, err := fs.Sub(schemaFS, "schema")
	if err != nil {
		panic(err) // 위와 같다
	}
	return sub
}

// HasSchema는 log-schema.json이 들어 있는지다.
func HasSchema() bool {
	_, err := fs.Stat(Schema(), "log-schema.json")
	return err == nil
}
