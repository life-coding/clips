package scenario

import (
	"bytes"
	"context"
	"strings"
	"testing"
	"time"

	"github.com/life-coding/clips/tools/internal/allow"
	"github.com/life-coding/clips/tools/internal/tmpl"
)

type res struct{ t map[string]*Target }

func (r res) Target(id string) (*Target, bool) { t, ok := r.t[id]; return t, ok }
func (r res) Template(string) (*tmpl.Template, bool) {
	return nil, false
}

const sample = `{
  "format_version": 1, "name": "단계 부하", "seed": 42,
  "targets": [{"target_id": "lab"}, {"name": "u", "protocol": "udp", "host": "127.0.0.1", "port": 5514, "weight": 2}],
  "mix": [{"template": "user:fw", "weight": 1}],
  "rate": {"mode": "steps", "warmup_seconds": 5, "steps": [{"eps": 5000, "duration_seconds": 60}, {"eps": 10000, "duration_seconds": 60, "label": "2배"}]},
  "verify": {"enabled": true, "device_ids": [9001], "query": {"token": "dev-not-a-real-token"}},` + /* gitleaks:allow — 명백한 가짜 값 */ `
  "templates": [{"id": "user:fw", "name": "fw", "format": {"kind": "csv"}, "fields": [
    {"name": "src", "generator": {"kind": "ip", "cardinality": 10}},
    {"name": "n", "generator": {"kind": "sequence"}}]}]
}`

func env() Env {
	al, _ := allow.Parse("")
	return Env{Resolver: res{t: map[string]*Target{"lab": {Name: "lab", Protocol: "tcp", Host: "127.0.0.1", Port: 5515}}}, Allow: al}
}

func TestReadStrict(t *testing.T) {
	if _, err := Read(strings.NewReader(`{"format_version":1,"name":"x","bogus":true}`)); err == nil {
		t.Fatal("모르는 필드를 받았다")
	}
	if _, err := Read(strings.NewReader(`{"format_version":1,"name":"x","targets":[{"target_id":"a","host":"x"}]}`)); err == nil {
		t.Fatal("참조에 정의 칸이 섞였는데 받았다")
	}
	big := `{"name":"` + strings.Repeat("a", MaxFileBytes) + `"}`
	if _, err := Read(strings.NewReader(big)); err == nil || !strings.Contains(err.Error(), "상한") {
		t.Fatalf("1 MiB 초과: %v", err)
	}
}

func TestBuildPlan(t *testing.T) {
	s, err := Read(strings.NewReader(sample))
	if err != nil {
		t.Fatal(err)
	}
	p, v := Build(context.Background(), s, env())
	if !v.OK {
		t.Fatalf("점검: %+v", v.Errors)
	}
	if p.PlannedSeconds != 125 || len(v.Timeline) != 3 || v.Timeline[1].AtSeconds != 5 || v.Timeline[2].AtSeconds != 65 {
		t.Fatalf("타임라인: %d %+v", p.PlannedSeconds, v.Timeline)
	}
	if *v.PlannedEvents != 5000*5+5000*60+10000*60 {
		t.Fatalf("예상 건수: %d", *v.PlannedEvents)
	}
	if len(p.Targets) != 2 || p.Targets[0].Addr.String() != "127.0.0.1" || p.Targets[1].Weight != 2 {
		t.Fatalf("대상: %+v", p.Targets)
	}
	if clean := s.WithoutSecrets(); clean.Verify.Query.Token != nil || s.Verify.Query.Token == nil {
		t.Fatal("WithoutSecrets가 토큰을 빼지 않았거나 원본을 고쳤다")
	}
}

// 같은 시나리오 파일이면 화면(API)과 CLI가 같은 바이트를 만든다: 둘 다 Read → Build → Program이다.
func TestSameFileSameBytes(t *testing.T) {
	gen := func() []byte {
		s, err := Read(strings.NewReader(sample))
		if err != nil {
			t.Fatal(err)
		}
		p, v := Build(context.Background(), s, env())
		if !v.OK {
			t.Fatal(v.Errors)
		}
		var out bytes.Buffer
		w := p.Program.Clone(0)
		now := time.Date(2026, 12, 6, 0, 0, 0, 0, time.UTC)
		for i := 0; i < 500; i++ {
			out.Write(w.Append(nil, uint64(i), now))
			out.WriteByte('\n')
		}
		return out.Bytes()
	}
	if !bytes.Equal(gen(), gen()) {
		t.Fatal("같은 시나리오·seed인데 바이트가 다르다")
	}
}

func TestBuildErrors(t *testing.T) {
	al, _ := allow.Parse("192.0.2.0/24")
	s := &Scenario{FormatVersion: 2, Name: "",
		Targets: []TargetEntry{{Def: &Target{Name: "x", Protocol: "smtp", Host: "127.0.0.1", Port: 0}}, {Def: &Target{Name: "y", Protocol: "tcp", Host: "10.0.0.1", Port: 1}}},
		Mix:     []MixEntry{{Template: "user:none", Weight: 1}},
		Rate:    RatePlan{Mode: RateConstant, EPS: 0, Steps: []Step{{EPS: 1, DurationSeconds: 1}}},
		Verify:  &VerifySpec{Enabled: true, DeviceIDs: []int64{0}},
	}
	_, v := Build(context.Background(), s, Env{Resolver: res{}, Allow: al})
	got := map[string]bool{}
	for _, e := range v.Errors {
		got[e.Path] = true
	}
	for _, want := range []string{"format_version", "name", "rate.eps", "rate", "mix[0].template", "targets[0].protocol", "targets[0].port", "targets[1].host", "verify.device_ids[0]"} {
		if !got[want] {
			t.Errorf("문제 %s가 없다: %+v", want, v.Errors)
		}
	}
	if !v.NotAllowed {
		t.Error("허용 목록 실패 표시가 없다")
	}
}

func TestWarnings(t *testing.T) {
	s, _ := Read(strings.NewReader(sample))
	s.Rate = RatePlan{Mode: RateConstant, EPS: 2_000_000}
	s.Options = &RunOptions{ProbeTrailer: true}
	_, v := Build(context.Background(), s, env())
	joined := strings.Join(v.Warnings, "\n")
	for _, want := range []string{"UDP 워커당", "probe_trailer", "source_ip"} {
		if !strings.Contains(joined, want) {
			t.Errorf("경고 %q가 없다:\n%s", want, joined)
		}
	}
}
