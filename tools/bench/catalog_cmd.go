// catalog_cmd.go — `bench catalog` 하위 명령: 질의 목록 보기·검사·셸 목록 내보내기·결과 리포트.
//
// 측정 자체는 사람이 어플라이언스에서 돌리는 catalog/run-catalog.sh가 한다(Go 없이 돈다).
// bench는 같은 목록을 읽어 검사하고, 셸용 목록을 만들고, 결과 CSV를 표로 만든다. 안내: docs/poc/query-catalog.md.
package main

import (
	"bytes"
	"errors"
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"github.com/life-coding/clips/tools/internal/cli"
)

// multiFlag는 같은 플래그를 여러 번 받는다(-in a.csv -in b.csv).
type multiFlag []string

func (m *multiFlag) String() string     { return strings.Join(*m, ",") }
func (m *multiFlag) Set(v string) error { *m = append(*m, v); return nil }

func catalogCommand(args []string, stdout, stderr *os.File) error {
	if len(args) == 0 {
		catalogUsage(stderr)
		return errors.New("bench catalog 다음에 list·check·export·report 중 하나가 필요하다")
	}
	fs := flag.NewFlagSet("bench catalog "+args[0], flag.ContinueOnError)
	fs.SetOutput(stderr)
	path := fs.String("catalog", "", "queries.json 경로 (기본: bench에 들어 있는 목록)")
	out := fs.String("out", "", "export: queries.tsv 경로(비면 표준 출력), report: 리포트 .md 경로 (필수)")
	var ins multiFlag
	fs.Var(&ins, "in", "report: run-catalog.sh가 쓴 결과 CSV (여러 번 줄 수 있다)")
	if err := fs.Parse(args[1:]); err != nil {
		return err
	}
	cat, err := loadCatalog(*path)
	if err != nil {
		return err
	}
	switch args[0] {
	case "list":
		for _, v := range cat.Variants() {
			cli.Logf(stdout, "%-10s %-22s %-11s %s\n", v.Scenario.ID, v.Name, v.Scenario.Screen, v.Scenario.Name)
		}
		return nil
	case "check":
		cli.Logf(stderr, "질의 목록 정상: 시나리오 %d개, 변형 %d개\n", len(cat.Scenarios), len(cat.Variants()))
		return nil
	case "export":
		var buf bytes.Buffer
		if err := cat.WriteTSV(&buf); err != nil {
			return err
		}
		if *out == "" {
			_, err := stdout.Write(buf.Bytes())
			return err
		}
		return os.WriteFile(*out, buf.Bytes(), 0o644) //nolint:gosec // G306: 패키지에 넣어 다른 사용자도 읽는 목록이다
	case "report":
		if len(ins) == 0 || *out == "" {
			return errors.New("report: -in <결과.csv>와 -out <리포트.md>가 필요하다")
		}
		var rows []catalogRow
		names := make([]string, 0, len(ins))
		for _, p := range ins {
			r, err := readCatalogCSV(p)
			if err != nil {
				return err
			}
			rows = append(rows, r...)
			names = append(names, filepath.Base(p))
		}
		if len(rows) == 0 {
			return errors.New("report: 결과 줄이 없다")
		}
		var buf bytes.Buffer
		if err := writeCatalogReport(&buf, rows, cat, names); err != nil {
			return err
		}
		return os.WriteFile(*out, buf.Bytes(), 0o600)
	default:
		catalogUsage(stderr)
		return fmt.Errorf("모르는 catalog 하위 명령이다: %q", args[0])
	}
}

func loadCatalog(path string) (*Catalog, error) {
	raw := embeddedCatalog
	if path != "" {
		b, err := os.ReadFile(path) //nolint:gosec // G304: 사람이 명령줄로 준 목록 파일이다
		if err != nil {
			return nil, fmt.Errorf("질의 목록을 읽지 못했다: %w", err)
		}
		raw = b
	}
	return ParseCatalog(raw)
}

func catalogUsage(stderr *os.File) {
	cli.Logf(stderr, `bench catalog — 검색·통계 질의 목록 (docs/poc/query-catalog.md)

  bench catalog list   [-catalog queries.json]                  시나리오·변형 목록
  bench catalog check  [-catalog queries.json]                  목록 검사(ID 중복, 축·자리 참조)
  bench catalog export [-catalog queries.json] [-out queries.tsv]  run-catalog.sh가 읽는 셸 목록
  bench catalog report -in 결과.csv [-in 결과2.csv] -out 리포트.md   결과 CSV → 설명 붙은 표
`)
}
