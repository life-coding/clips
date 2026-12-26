package config

import (
	"os"
	"strings"
	"testing"
)

func TestExampleParses(t *testing.T) {
	body, err := os.ReadFile("../../forwarder.example.json")
	if err != nil {
		t.Fatal(err)
	}
	c, err := Parse(body)
	if err != nil {
		t.Fatal(err)
	}
	if c.ServerURL != "http://127.0.0.1:8081" || c.MetricsAddr != DefaultMetricsAddr || c.Wait.Seconds() != 30 {
		t.Fatalf("%+v", c)
	}
	if _, err := c.JournalConfig("received"); err != nil {
		t.Fatal(err)
	}
}

func TestRejects(t *testing.T) {
	for _, body := range []string{
		`{"settings":{"data.journal.root":"/x","data.forwarding.metrics_addr":"0.0.0.0:9401"}}`, // 내부 API는 루프백만
		`{"settings":{"data.journal.root":"/x","data.forwarding.typo":"1"}}`,
		`{"settings":{"data.journal.root":"/x","data.forwarding.server_url":"ftp://a"}}`,
		`{"settings":{"data.journal.root":"/x","data.forwarding.config.wait":"5m"}}`,
		`{"settings":{"data.journal.root":"/x","data.journal.mode":"durable","data.forwarding.config.wait":"0s"}}`, // 바쁜 고리가 된다
		`{"settings":{"data.journal.root":"/x","data.journal.mode":"durable","data.forwarding.config.wait":"500ms"}}`,
		`{"settings":{},"rules":[]}`,
	} {
		if _, err := Parse([]byte(body)); err == nil {
			t.Errorf("받아들였다: %s", body)
		}
	}
	c, err := Parse([]byte(`{"settings":{"data.journal.root":"/var/lib/j","data.journal.mode":"durable"}}`))
	if err != nil || !strings.HasSuffix(c.ConfigDir, "forwarder-config") {
		t.Fatalf("%v %+v", err, c)
	}
}
