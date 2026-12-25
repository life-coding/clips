package rollupcmd

import (
	"bytes"
	"context"
	"testing"
)

// TestRunRejectsMissingArgs: 인자가 빠지면 ClickHouse에 붙지 않고 종료 코드 2다.
func TestRunRejectsMissingArgs(t *testing.T) {
	for _, args := range [][]string{
		{},
		{"-config", "x.json", "-from", "2026-12-20"},
		{"-config", "x.json", "-from", "20261220", "-to", "2026-12-21"},
		{"-nope"},
	} {
		var out, errOut bytes.Buffer
		if code := Run(context.Background(), args, &out, &errOut); code != 2 {
			t.Errorf("%v: 종료 코드 %d, 기대 2 (%s)", args, code, errOut.String())
		}
	}
}
