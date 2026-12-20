//go:build integration

package app

import (
	"io"
	"net/http"
	"net/url"
	"os"
	"strings"
	"testing"
)

// chDatabase는 D 흐름의 통합 테스트 DB다 (AGENTS.md §6). 다른 흐름의 DB는 건드리지 않는다.
const chDatabase = "clips_d"

// chClient는 통합 테스트가 ClickHouse에 직접 묻는 최소 HTTP 클라이언트다.
type chClient struct{ url, user, password string }

func newCHClient(t *testing.T) *chClient {
	get := func(k, def string) string {
		if v := os.Getenv(k); v != "" {
			return v
		}
		return def
	}
	// 기본값은 deploy/compose의 개발용 가짜 자격 증명이다.
	return &chClient{
		url:      get("CLIPS_CH_URL", "http://127.0.0.1:18123"),
		user:     get("CLIPS_CH_USER", "clips_dev"),
		password: get("CLIPS_CH_PASSWORD", "dev-not-a-real-password"),
	}
}

func (c *chClient) query(t *testing.T, sql string) string {
	t.Helper()
	req, err := http.NewRequest(http.MethodPost, c.url+"/?database="+url.QueryEscape(chDatabase), strings.NewReader(sql))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("X-ClickHouse-User", c.user)
	req.Header.Set("X-ClickHouse-Key", c.password)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("ClickHouse에 연결하지 못했다(deploy/compose가 떠 있는가): %v", err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	if resp.StatusCode != http.StatusOK {
		// 테이블이 아직 없으면(첫 실행) TRUNCATE가 실패한다. reset이 그 경우를 견딘다.
		t.Logf("%s: HTTP %d %s", sql, resp.StatusCode, b)
		return ""
	}
	return strings.TrimSpace(string(b))
}

// reset은 clips_d의 원본·롤업 테이블을 비운다. 테이블은 app이 create_ddl로 만든다.
func (c *chClient) reset(t *testing.T) {
	t.Helper()
	for _, tb := range strings.Fields(c.query(t, "SELECT name FROM system.tables WHERE database = currentDatabase() AND engine NOT LIKE 'Materialized%'")) {
		c.query(t, "TRUNCATE TABLE `"+tb+"`")
	}
}
