package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"sort"
	"strconv"
	"strings"
	"syscall"
	"time"
)

// `bench watch`는 측정 대상 프로세스를 바깥에서 지켜본다. bench run의 process 절은 bench
// 자신의 자원이라(B1) 측정 대상의 RSS·CPU·GC·eps는 여기서 모은다.
//
// 세 가지를 같은 간격으로 표본화한다.
//   - target: 프로세스의 /internal/metrics(spec/openapi/ops-metrics.yaml ProcessMetrics).
//     JSON의 숫자 잎을 경로별 계열로 펴서 요약한다 — 형식이 바뀌어도 수집이 깨지지 않게
//     특정 필드에 묶지 않고, 어떤 값을 리포트에 쓸지는 `bench report`가 고른다.
//   - pid: /proc/<pid>의 RSS·CPU. 지표 API에 RSS가 없는 프로세스(server, ClickHouse)용
//   - disk: /proc/diskstats의 장치 하나. 쓰기 MB/s·IOPS
//
// SIGTERM·SIGINT나 -duration이 끝나면 요약을 쓰고 끝난다.

// WatchReport는 `bench watch`의 결과다.
type WatchReport struct {
	Label      string                   `json:"label"`
	StartedAt  time.Time                `json:"started_at"`
	FinishedAt time.Time                `json:"finished_at"`
	Interval   string                   `json:"interval"`
	Targets    map[string]*TargetSeries `json:"targets,omitempty"`
	Procs      map[string]*ProcSeries   `json:"procs,omitempty"`
	Disk       *DiskSeries              `json:"disk,omitempty"`
}

// TargetSeries는 지표 API 하나의 경로별 요약이다.
type TargetSeries struct {
	URL     string                 `json:"url"`
	Samples int                    `json:"samples"`
	Errors  int                    `json:"errors"`
	Series  map[string]*SeriesStat `json:"series"`
}

// SeriesStat은 숫자 계열 하나의 요약이다. null 표본은 세지 않는다.
type SeriesStat struct {
	N      int     `json:"n"`
	First  float64 `json:"first"`
	Last   float64 `json:"last"`
	Min    float64 `json:"min"`
	Max    float64 `json:"max"`
	Mean   float64 `json:"mean"`
	Median float64 `json:"median"`
	values []float64
}

func (s *SeriesStat) add(v float64) {
	if s.N == 0 {
		s.First, s.Min, s.Max = v, v, v
	}
	s.N++
	s.Last = v
	s.Min, s.Max = min(s.Min, v), max(s.Max, v)
	s.values = append(s.values, v)
}

func (s *SeriesStat) finish() {
	if s.N == 0 {
		return
	}
	sum := 0.0
	for _, v := range s.values {
		sum += v
	}
	s.Mean = sum / float64(s.N)
	if m := quantile(s.values, 0.5); m != nil {
		s.Median = *m
	}
	s.values = nil
}

// ProcSeries는 /proc/<pid>에서 본 프로세스 자원이다.
type ProcSeries struct {
	PID        int         `json:"pid"`
	Samples    int         `json:"samples"`
	RSSBytes   *SeriesStat `json:"rss_bytes"`
	CPUPercent *SeriesStat `json:"cpu_percent"` // 코어 하나를 다 쓰면 100
	Exited     bool        `json:"exited"`
}

// DiskSeries는 장치 하나의 입출력이다. 구간 전체 평균과 표본 간격별 최대다.
type DiskSeries struct {
	Device          string      `json:"device"`
	WriteMBps       *SeriesStat `json:"write_mb_per_sec"`
	WriteIOPS       *SeriesStat `json:"write_iops"`
	ReadMBps        *SeriesStat `json:"read_mb_per_sec"`
	ReadIOPS        *SeriesStat `json:"read_iops"`
	WrittenBytes    int64       `json:"written_bytes_total"`
	WriteOpsTotal   int64       `json:"write_ops_total"`
	ReadBytesTotal  int64       `json:"read_bytes_total"`
	ElapsedSeconds  float64     `json:"elapsed_seconds"`
	UnavailableNote string      `json:"note,omitempty"`
}

type kvFlag []string

func (k *kvFlag) String() string     { return strings.Join(*k, ",") }
func (k *kvFlag) Set(v string) error { *k = append(*k, v); return nil }

func watchCommand(args []string, stderr *os.File) error {
	fs := flag.NewFlagSet("bench watch", flag.ContinueOnError)
	fs.SetOutput(stderr)
	var targets, pids kvFlag
	fs.Var(&targets, "target", "이름=지표 URL (여러 번). 예: ingest=http://127.0.0.1:9101/internal/metrics")
	fs.Var(&pids, "pid", "이름=PID (여러 번). /proc에서 RSS·CPU를 읽는다")
	disk := fs.String("disk", "", "/proc/diskstats의 장치 이름(예: sdb). 비면 건너뛴다")
	interval := fs.Duration("interval", time.Second, "표본 간격")
	duration := fs.Duration("duration", 0, "측정 시간. 0이면 신호를 받을 때까지")
	label := fs.String("label", "", "리포트에 적을 이름")
	out := fs.String("out", "", "결과 JSON 경로 (필수)")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if *out == "" || *interval < 100*time.Millisecond {
		return errors.New("-out과 100ms 이상의 -interval이 필요하다")
	}
	rep := &WatchReport{Label: *label, Interval: interval.String(),
		Targets: map[string]*TargetSeries{}, Procs: map[string]*ProcSeries{}}
	for _, t := range targets {
		name, u, ok := strings.Cut(t, "=")
		if !ok || name == "" {
			return fmt.Errorf("-target 형식은 이름=URL이다: %q", t)
		}
		pu, err := url.Parse(u)
		if err != nil || (pu.Scheme != "http" && pu.Scheme != "https") {
			return fmt.Errorf("-target %s: http(s) URL이 아니다", name)
		}
		rep.Targets[name] = &TargetSeries{URL: u, Series: map[string]*SeriesStat{}}
	}
	for _, p := range pids {
		name, v, ok := strings.Cut(p, "=")
		pid, err := strconv.Atoi(v)
		if !ok || name == "" || err != nil || pid <= 0 {
			return fmt.Errorf("-pid 형식은 이름=양의 정수다: %q", p)
		}
		rep.Procs[name] = &ProcSeries{PID: pid, RSSBytes: &SeriesStat{}, CPUPercent: &SeriesStat{}}
	}
	if *disk != "" {
		if strings.ContainsAny(*disk, "/ \t") {
			return fmt.Errorf("-disk는 장치 이름이다(경로가 아니다): %q", *disk)
		}
		rep.Disk = &DiskSeries{Device: *disk, WriteMBps: &SeriesStat{}, WriteIOPS: &SeriesStat{},
			ReadMBps: &SeriesStat{}, ReadIOPS: &SeriesStat{}}
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	if *duration > 0 {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, *duration)
		defer cancel()
	}
	client := &http.Client{Timeout: *interval * 3}
	rep.StartedAt = time.Now().UTC()
	prevCPU := map[string]float64{}
	var prevDisk *diskCounters
	// 장치가 없으면 nil이다. 디스크 계열은 비고 note에 이유가 남는다(아래 표본 루프).
	firstDisk, diskErr := readDiskstats(*disk)
	if diskErr != nil && rep.Disk != nil {
		rep.Disk.UnavailableNote = diskErr.Error()
	}
	prevDisk = firstDisk
	prevAt := time.Now()
	tick := time.NewTicker(*interval)
	defer tick.Stop()
	for {
		now := time.Now()
		elapsed := now.Sub(prevAt).Seconds()
		for _, ts := range rep.Targets {
			sampleTarget(ctx, client, ts)
		}
		for name, ps := range rep.Procs {
			if ps.Exited {
				continue
			}
			rss, cpuSec, err := readProc(ps.PID)
			if err != nil {
				ps.Exited = true
				continue
			}
			ps.Samples++
			ps.RSSBytes.add(float64(rss))
			if prev, ok := prevCPU[name]; ok && elapsed > 0 {
				ps.CPUPercent.add((cpuSec - prev) / elapsed * 100)
			}
			prevCPU[name] = cpuSec
		}
		if rep.Disk != nil && *disk != "" {
			cur, err := readDiskstats(*disk)
			if err != nil {
				rep.Disk.UnavailableNote = err.Error()
			} else if prevDisk != nil && elapsed > 0 && now != prevAt {
				rep.Disk.WriteMBps.add(float64(cur.writeSectors-prevDisk.writeSectors) * 512 / 1e6 / elapsed)
				rep.Disk.WriteIOPS.add(float64(cur.writeOps-prevDisk.writeOps) / elapsed)
				rep.Disk.ReadMBps.add(float64(cur.readSectors-prevDisk.readSectors) * 512 / 1e6 / elapsed)
				rep.Disk.ReadIOPS.add(float64(cur.readOps-prevDisk.readOps) / elapsed)
			}
			if err == nil {
				prevDisk = cur
			}
		}
		prevAt = now
		select {
		case <-ctx.Done():
			return finishWatch(rep, firstDisk, *disk, *out)
		case <-tick.C:
		}
	}
}

func finishWatch(rep *WatchReport, first *diskCounters, disk, out string) error {
	rep.FinishedAt = time.Now().UTC()
	for _, ts := range rep.Targets {
		for _, s := range ts.Series {
			s.finish()
		}
	}
	for _, ps := range rep.Procs {
		ps.RSSBytes.finish()
		ps.CPUPercent.finish()
	}
	if rep.Disk != nil {
		for _, s := range []*SeriesStat{rep.Disk.WriteMBps, rep.Disk.WriteIOPS, rep.Disk.ReadMBps, rep.Disk.ReadIOPS} {
			s.finish()
		}
		if last, err := readDiskstats(disk); err == nil && first != nil {
			rep.Disk.WrittenBytes = int64(last.writeSectors-first.writeSectors) * 512
			rep.Disk.WriteOpsTotal = int64(last.writeOps - first.writeOps)
			rep.Disk.ReadBytesTotal = int64(last.readSectors-first.readSectors) * 512
		}
		rep.Disk.ElapsedSeconds = rep.FinishedAt.Sub(rep.StartedAt).Seconds()
	}
	return writeJSON(out, rep)
}

// sampleTarget은 지표 하나를 읽어 숫자 잎을 계열에 더한다. 응답 상한 4 MiB — 지표 API가
// 고장 나 끝없이 보내도 bench가 버틴다.
func sampleTarget(ctx context.Context, c *http.Client, ts *TargetSeries) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, ts.URL, nil)
	if err != nil {
		ts.Errors++
		return
	}
	resp, err := c.Do(req)
	if err != nil {
		ts.Errors++
		return
	}
	defer func() { _ = resp.Body.Close() }() //nolint:errcheck // 읽기 경로의 Close. 본문은 이미 다 읽었다
	b, err := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	if err != nil || resp.StatusCode != http.StatusOK {
		ts.Errors++
		return
	}
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.UseNumber()
	var v any
	if err := dec.Decode(&v); err != nil {
		ts.Errors++
		return
	}
	ts.Samples++
	flatten("", v, func(path string, x float64) {
		s := ts.Series[path]
		if s == nil {
			s = &SeriesStat{}
			ts.Series[path] = s
		}
		s.add(x)
	})
}

// flatten은 숫자 잎을 "a.b[id].c" 경로로 넘긴다. 배열 원소에 id·name·stage·instance가
// 있으면 그 값을 첨자로 써서 순서가 바뀌어도 같은 계열로 묶는다.
func flatten(prefix string, v any, emit func(string, float64)) {
	switch x := v.(type) {
	case json.Number:
		if f, err := x.Float64(); err == nil {
			emit(prefix, f)
		}
	case bool:
		if x {
			emit(prefix, 1)
		} else {
			emit(prefix, 0)
		}
	case map[string]any:
		keys := make([]string, 0, len(x))
		for k := range x {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		for _, k := range keys {
			p := k
			if prefix != "" {
				p = prefix + "." + k
			}
			flatten(p, x[k], emit)
		}
	case []any:
		for i, e := range x {
			key := strconv.Itoa(i)
			if m, ok := e.(map[string]any); ok {
				for _, k := range []string{"id", "name", "stage", "consumer", "instance"} {
					if s, ok := m[k].(string); ok && s != "" && len(s) <= 64 {
						key = s
						break
					}
				}
			}
			flatten(prefix+"["+key+"]", e, emit)
		}
	}
}

// readProc은 /proc/<pid>/status의 VmRSS와 /proc/<pid>/stat의 utime+stime(초)을 읽는다.
func readProc(pid int) (rss int64, cpuSec float64, err error) {
	st, err := os.ReadFile(fmt.Sprintf("/proc/%d/status", pid)) //nolint:gosec // G304: pid는 양의 정수로 검증했다
	if err != nil {
		return 0, 0, err
	}
	sc := bufio.NewScanner(bytes.NewReader(st))
	for sc.Scan() {
		if v, ok := strings.CutPrefix(sc.Text(), "VmRSS:"); ok {
			f := strings.Fields(v)
			if len(f) >= 1 {
				if kb, perr := strconv.ParseInt(f[0], 10, 64); perr == nil {
					rss = kb * 1024
				}
			}
		}
	}
	stat, err := os.ReadFile(fmt.Sprintf("/proc/%d/stat", pid)) //nolint:gosec // G304: pid는 양의 정수로 검증했다
	if err != nil {
		return 0, 0, err
	}
	// comm(2번째 칸)에 공백·괄호가 들어갈 수 있어 마지막 ')' 뒤부터 센다.
	i := bytes.LastIndexByte(stat, ')')
	if i < 0 {
		return 0, 0, errors.New("/proc stat 형식이 다르다")
	}
	f := strings.Fields(string(stat[i+1:]))
	// ')' 뒤 0번이 state(3번째 칸). utime=14번째, stime=15번째 칸 → 11, 12.
	if len(f) < 13 {
		return 0, 0, errors.New("/proc stat 칸이 모자란다")
	}
	ut, err := strconv.ParseFloat(f[11], 64)
	if err != nil {
		return 0, 0, err
	}
	stt, err := strconv.ParseFloat(f[12], 64)
	if err != nil {
		return 0, 0, err
	}
	// USER_HZ는 리눅스에서 사실상 100이다(sysconf 없이 읽을 방법이 없어 고정한다).
	return rss, (ut + stt) / 100, nil
}

type diskCounters struct {
	readOps, readSectors, writeOps, writeSectors uint64
}

// readDiskstats는 /proc/diskstats에서 장치 하나의 누적 값을 읽는다.
func readDiskstats(dev string) (*diskCounters, error) {
	if dev == "" {
		return nil, errors.New("장치가 없다")
	}
	b, err := os.ReadFile("/proc/diskstats")
	if err != nil {
		return nil, fmt.Errorf("/proc/diskstats를 읽지 못했다(리눅스 전용): %w", err)
	}
	sc := bufio.NewScanner(bytes.NewReader(b))
	for sc.Scan() {
		f := strings.Fields(sc.Text())
		if len(f) < 10 || f[2] != dev {
			continue
		}
		var v [10]uint64
		for _, i := range []int{3, 5, 7, 9} {
			n, perr := strconv.ParseUint(f[i], 10, 64)
			if perr != nil {
				return nil, fmt.Errorf("/proc/diskstats 칸을 읽지 못했다: %w", perr)
			}
			v[i] = n
		}
		return &diskCounters{readOps: v[3], readSectors: v[5], writeOps: v[7], writeSectors: v[9]}, nil
	}
	return nil, fmt.Errorf("/proc/diskstats에 %s가 없다", dev)
}
