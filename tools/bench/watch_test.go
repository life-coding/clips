package main

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// fakeProc는 가짜 /proc 항목 하나를 만든다. cpuTicks는 utime(USER_HZ=100 기준)이다.
func fakeProc(t *testing.T, root string, pid, ppid int, comm string, rssKB, cpuTicks int) {
	t.Helper()
	d := filepath.Join(root, fmt.Sprint(pid))
	if err := os.MkdirAll(d, 0o755); err != nil {
		t.Fatal(err)
	}
	status := fmt.Sprintf("Name:\t%s\nVmRSS:\t%d kB\n", comm, rssKB)
	// comm에 공백·괄호가 있어도 마지막 ')' 뒤부터 센다.
	stat := fmt.Sprintf("%d (%s) S %d 0 0 0 0 0 0 0 0 0 %d 0 0 0\n", pid, comm, ppid, cpuTicks)
	if err := os.WriteFile(filepath.Join(d, "status"), []byte(status), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(d, "stat"), []byte(stat), 0o644); err != nil {
		t.Fatal(err)
	}
}

// ClickHouse watchdog처럼 받은 pid가 부모이고 일은 자식이 하면, 자손을 합쳐야 서버를 잰다
// (I1 WSL 1차 §3.2: 부모만 재서 118 MiB·CPU 1%가 나왔다).
func TestReadProcTreeSumsDescendants(t *testing.T) {
	root := t.TempDir()
	fakeProc(t, root, 10, 1, "ClickHouseWatch", 100*1024, 100)
	fakeProc(t, root, 11, 10, "click house (x)", 3000*1024, 5000)
	fakeProc(t, root, 12, 11, "thread-ish", 1024, 0)
	fakeProc(t, root, 20, 1, "ingest-go", 500*1024, 700)
	if err := os.MkdirAll(filepath.Join(root, "self"), 0o755); err != nil { // 숫자가 아닌 항목은 건너뛴다
		t.Fatal(err)
	}
	tree := procChildren(root)
	rss, cpu, n, err := readProcTree(root, 10, tree)
	if err != nil {
		t.Fatal(err)
	}
	if n != 3 || rss != 3101*1024*1024 || cpu != 51 {
		t.Errorf("트리 합 = rss %d, cpu %v, n %d", rss, cpu, n)
	}
	if _, _, n, _ := readProcTree(root, 20, tree); n != 1 {
		t.Errorf("자식 없는 프로세스 n = %d", n)
	}
	if _, _, _, err := readProcTree(root, 99, tree); err == nil {
		t.Error("없는 pid는 끝난 것으로 봐야 한다")
	}
}

// -sum은 표본마다 더한다. 구성원 하나가 빠진 표본은 합에 넣지 않는다.
func TestSampleProcsSum(t *testing.T) {
	root := t.TempDir()
	fakeProc(t, root, 10, 1, "store", 1000, 100)
	fakeProc(t, root, 20, 1, "ingest", 500, 100)
	rep := &WatchReport{Procs: map[string]*ProcSeries{
		"store":  {PID: 10, RSSBytes: &SeriesStat{}, CPUPercent: &SeriesStat{}},
		"ingest": {PID: 20, RSSBytes: &SeriesStat{}, CPUPercent: &SeriesStat{}},
	}}
	var err error
	if rep.Sums, err = parseSums([]string{"storecost=store,ingest"}, rep.Procs); err != nil {
		t.Fatal(err)
	}
	if _, err := parseSums([]string{"x=store,nope"}, rep.Procs); err == nil {
		t.Error("-pid에 없는 이름은 거절해야 한다")
	}
	prev := map[string]float64{}
	sampleProcs(rep, root, prev, 1)              // CPU 첫 표본: RSS만
	fakeProc(t, root, 10, 1, "store", 3000, 300) // +2초 → 200%
	fakeProc(t, root, 20, 1, "ingest", 700, 150) // +0.5초 → 50%
	sampleProcs(rep, root, prev, 1)
	if err := os.RemoveAll(filepath.Join(root, "20")); err != nil {
		t.Fatal(err)
	}
	sampleProcs(rep, root, prev, 1) // ingest 끝남 → 합 표본 없음
	ss := rep.Sums["storecost"]
	if ss.Samples != 2 || ss.RSSBytes.N != 2 || ss.RSSBytes.Max != 3700*1024 || ss.CPUPercent.N != 1 {
		t.Fatalf("합 계열 = %+v rss %+v cpu %+v", ss, ss.RSSBytes, ss.CPUPercent)
	}
	if got := ss.CPUPercent.Last; got != 250 {
		t.Errorf("합 CPU = %v", got)
	}
	if !rep.Procs["ingest"].Exited || rep.Procs["store"].MaxProcs != 1 {
		t.Errorf("procs = %+v %+v", rep.Procs["ingest"], rep.Procs["store"])
	}
}

func TestStoreCostCells(t *testing.T) {
	st := func(max, med float64) *SeriesStat { return &SeriesStat{N: 1, Max: max, Median: med} }
	mib := float64(1 << 20)
	w := &WatchReport{
		Procs: map[string]*ProcSeries{
			"store":  {Samples: 1, MaxProcs: 1, RSSBytes: st(3000*mib, 0), CPUPercent: st(0, 120)},
			"ingest": {MaxProcs: 1, RSSBytes: st(500*mib, 0), CPUPercent: st(0, 9)},
		},
		Sums: map[string]*SumSeries{"storecost": {RSSBytes: st(3400*mib, 0), CPUPercent: st(0, 125)}},
	}
	c := storeCostOf(w, "clickhouse")
	if c.rssCell() != "3000 / 500 / 3400" || c.cpuCell() != "120 / 9 / 125" || c.totalCell() != "3400 / 125" {
		t.Errorf("표본별 합 = %q %q %q", c.rssCell(), c.cpuCell(), c.totalCell())
	}
	// 합 계열이 없으면 각자 값의 합(≈).
	w.Sums = nil
	if c := storeCostOf(w, "lucene"); c.rssCell() != "3000 / 500 / ≈3500" || c.totalCell() != "≈3500 / ≈129" {
		t.Errorf("근사 = %q %q", c.rssCell(), c.totalCell())
	}
	// 이전 형식(max_procs 없음)의 ClickHouse store는 watchdog 부모라 버린다. Lucene은 그대로 쓴다.
	w.Procs["store"].MaxProcs = 0
	if c := storeCostOf(w, "clickhouse"); !c.legacy || !strings.HasPrefix(c.rssCell(), "— / 500 / —") {
		t.Errorf("이전 ClickHouse = %+v %q", c, c.rssCell())
	}
	if c := storeCostOf(w, "lucene"); c.legacy || c.rss[0] == nil {
		t.Errorf("이전 Lucene = %+v", c)
	}
}
