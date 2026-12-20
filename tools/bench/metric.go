package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"
)

// `bench metric`은 JSON 하나(지표 URL 또는 파일)에서 숫자 하나를 뽑아 표준출력에 쓴다.
// run-bench.sh가 jq 없이(어플라이언스에 없을 수 있다) 값을 읽기 위한 것이다.
// 경로 표기는 `bench watch`의 계열 이름과 같다(flatten). 값이 없으면 "null"을 쓴다.
func metricCommand(args []string, stdout, stderr *os.File) error {
	fs := flag.NewFlagSet("bench metric", flag.ContinueOnError)
	fs.SetOutput(stderr)
	u := fs.String("url", "", "지표 URL")
	file := fs.String("file", "", "JSON 파일 (여러 개면 쉼표로. 값을 더한다)")
	suffix := fs.String("suffix", "", "경로가 이것으로 끝나는 값들을 모은다")
	agg := fs.String("agg", "sum", "모으는 방법: sum | max")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if (*u == "") == (*file == "") || *suffix == "" || (*agg != "sum" && *agg != "max") {
		return errors.New("-url 또는 -file 하나, -suffix, -agg sum|max가 필요하다")
	}
	var docs [][]byte
	if *u != "" {
		pu, err := url.Parse(*u)
		if err != nil || (pu.Scheme != "http" && pu.Scheme != "https") {
			return fmt.Errorf("-url이 http(s) URL이 아니다: %q", *u)
		}
		req, err := http.NewRequest(http.MethodGet, pu.String(), nil)
		if err != nil {
			return err
		}
		c := &http.Client{Timeout: 5 * time.Second}
		resp, err := c.Do(req)
		if err != nil {
			return err
		}
		defer func() { _ = resp.Body.Close() }() //nolint:errcheck // 읽기 경로의 Close. 본문은 아래에서 다 읽는다
		b, err := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
		if err != nil || resp.StatusCode != http.StatusOK {
			return fmt.Errorf("지표를 읽지 못했다: HTTP %d %v", resp.StatusCode, err)
		}
		docs = append(docs, b)
	} else {
		for _, f := range strings.Split(*file, ",") {
			b, err := os.ReadFile(f) //nolint:gosec // G304: 명령줄로 받은 결과 파일이다(쓰지 않고 읽기만 한다)
			if err != nil {
				return err
			}
			docs = append(docs, b)
		}
	}
	var acc float64
	found := false
	for _, b := range docs {
		dec := json.NewDecoder(bytes.NewReader(b))
		dec.UseNumber()
		var v any
		if err := dec.Decode(&v); err != nil {
			return fmt.Errorf("JSON이 아니다: %w", err)
		}
		flatten("", v, func(path string, x float64) {
			if !strings.HasSuffix(path, *suffix) {
				return
			}
			switch {
			case !found:
				acc = x
			case *agg == "sum":
				acc += x
			case x > acc:
				acc = x
			}
			found = true
		})
	}
	if !found {
		_, err := fmt.Fprintln(stdout, "null")
		return err
	}
	_, err := fmt.Fprintln(stdout, strconv.FormatFloat(acc, 'f', -1, 64))
	return err
}
