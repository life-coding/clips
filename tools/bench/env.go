package main

import (
	"bufio"
	"bytes"
	"context"
	"errors"
	"flag"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"syscall"
	"time"
)

// EnvReport는 측정 환경이다. 리포트가 환경별로 갈리므로 측정 결과와 같은 폴더에 둔다.
// 리눅스의 /proc·/sys에서 읽는다. 다른 OS에서는 대부분 비어 있다(판정에 쓰지 않는 환경).
type EnvReport struct {
	CollectedAt   time.Time `json:"collected_at"`
	Hostname      string    `json:"hostname"`
	OS            string    `json:"os"`
	Kernel        string    `json:"kernel"`
	CPUModel      string    `json:"cpu_model"`
	CPUs          int       `json:"cpus"`
	MemTotalBytes int64     `json:"mem_total_bytes"`
	Virtualized   string    `json:"virtualization"`
	DataDir       string    `json:"data_dir"`
	Mount         string    `json:"mount_point"`
	FSType        string    `json:"fs_type"`
	Device        string    `json:"device"`
	Disk          string    `json:"disk"` // 블록 장치(파티션의 부모)
	DiskModel     string    `json:"disk_model"`
	Rotational    *bool     `json:"rotational"`
	MDStat        string    `json:"mdstat,omitempty"`
	Lsblk         string    `json:"lsblk,omitempty"`
	FreeBytes     int64     `json:"data_dir_free_bytes"`
}

func signalContext() (context.Context, context.CancelFunc) {
	return signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
}

func envCommand(args []string, stderr *os.File) error {
	fs := flag.NewFlagSet("bench env", flag.ContinueOnError)
	fs.SetOutput(stderr)
	dataDir := fs.String("data-dir", ".", "측정 데이터가 놓일 디렉터리(디스크를 찾는 기준)")
	out := fs.String("out", "", "결과 JSON 경로 (필수)")
	printDisk := fs.Bool("print-disk", false, "데이터 디렉터리의 블록 장치 이름만 표준출력에 쓴다(스크립트용)")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if *out == "" && !*printDisk {
		return errors.New("-out이 필요하다")
	}
	r := collectEnv(*dataDir)
	if *printDisk {
		_, err := os.Stdout.WriteString(r.Disk + "\n")
		return err
	}
	return writeJSON(*out, r)
}

func collectEnv(dataDir string) EnvReport {
	r := EnvReport{CollectedAt: time.Now().UTC(), CPUs: runtime.NumCPU()}
	if h, err := os.Hostname(); err == nil {
		r.Hostname = h
	}
	r.Kernel = readTrim("/proc/sys/kernel/osrelease")
	if b, err := os.ReadFile("/etc/os-release"); err == nil {
		for _, l := range strings.Split(string(b), "\n") {
			if v, ok := strings.CutPrefix(l, "PRETTY_NAME="); ok {
				r.OS = strings.Trim(v, `"`)
			}
		}
	}
	if r.OS == "" {
		r.OS = runtime.GOOS
	}
	if b, err := os.ReadFile("/proc/cpuinfo"); err == nil {
		for _, l := range strings.Split(string(b), "\n") {
			if k, v, ok := strings.Cut(l, ":"); ok && strings.TrimSpace(k) == "model name" {
				r.CPUModel = strings.TrimSpace(v)
				break
			}
		}
	}
	if b, err := os.ReadFile("/proc/meminfo"); err == nil {
		sc := bufio.NewScanner(bytes.NewReader(b))
		for sc.Scan() {
			if v, ok := strings.CutPrefix(sc.Text(), "MemTotal:"); ok {
				f := strings.Fields(v)
				if len(f) > 0 {
					if kb, perr := strconv.ParseInt(f[0], 10, 64); perr == nil {
						r.MemTotalBytes = kb * 1024
					}
				}
			}
		}
	}
	r.Virtualized = strings.TrimSpace(readTrim("/sys/class/dmi/id/sys_vendor") + " " +
		readTrim("/sys/class/dmi/id/product_name"))
	abs, err := filepath.Abs(dataDir)
	if err == nil {
		r.DataDir = abs
		r.Mount, r.FSType, r.Device = mountOf(abs)
	}
	if r.Device != "" {
		r.Disk = parentDisk(filepath.Base(r.Device))
		if r.Disk != "" {
			r.DiskModel = readTrim("/sys/block/" + r.Disk + "/device/model")
			if v := readTrim("/sys/block/" + r.Disk + "/queue/rotational"); v != "" {
				b := v == "1"
				r.Rotational = &b
			}
		}
	}
	r.MDStat = readTrim("/proc/mdstat")
	if out, err := exec.Command("lsblk", "-o", "NAME,SIZE,TYPE,ROTA,MODEL,FSTYPE,MOUNTPOINT").Output(); err == nil {
		r.Lsblk = strings.TrimSpace(string(out))
	}
	r.FreeBytes = freeBytes(abs)
	return r
}

func readTrim(p string) string {
	b, err := os.ReadFile(p) //nolint:gosec // G304: /proc·/sys 아래 고정 경로와 장치 이름으로만 부른다
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(b))
}

// mountOf는 /proc/self/mountinfo에서 path를 담은 가장 긴 마운트 지점을 찾는다.
func mountOf(path string) (mount, fstype, source string) {
	b, err := os.ReadFile("/proc/self/mountinfo")
	if err != nil {
		return "", "", ""
	}
	best := -1
	for _, l := range strings.Split(string(b), "\n") {
		pre, post, ok := strings.Cut(l, " - ")
		if !ok {
			continue
		}
		f, g := strings.Fields(pre), strings.Fields(post)
		if len(f) < 5 || len(g) < 2 {
			continue
		}
		mp := f[4]
		if (path == mp || strings.HasPrefix(path, strings.TrimSuffix(mp, "/")+"/") || mp == "/") && len(mp) > best {
			best, mount, fstype, source = len(mp), mp, g[0], g[1]
		}
	}
	// /dev/mapper/x 같은 링크는 실제 장치 이름(dm-0)으로 바꾼다. diskstats가 그 이름을 쓴다.
	if strings.HasPrefix(source, "/dev/") {
		if real, err := filepath.EvalSymlinks(source); err == nil {
			source = real
		}
	}
	return mount, fstype, source
}

// parentDisk는 파티션 이름(sdb1)의 부모 장치(sdb)를 /sys/class/block에서 찾는다.
// 부모가 없으면(그 자체가 디스크·md·dm) 이름을 그대로 돌려준다.
func parentDisk(name string) string {
	if _, err := os.Stat("/sys/class/block/" + name); err != nil {
		return ""
	}
	if _, err := os.Stat("/sys/class/block/" + name + "/partition"); err == nil {
		if real, err := filepath.EvalSymlinks("/sys/class/block/" + name); err == nil {
			return filepath.Base(filepath.Dir(real))
		}
	}
	return name
}
