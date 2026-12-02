//go:build linux

// 프로세스 자원과 UDP drop을 /proc에서 읽는다. 리눅스(CI·어플라이언스)에서만 값이 있고,
// 다른 OS에서는 null이다(proc_other.go).
package metrics

import (
	"bufio"
	"bytes"
	"fmt"
	"os"
	"strconv"
	"strings"
)

// clockTicksPerSecond는 /proc/self/stat의 utime·stime 단위(USER_HZ)다. 리눅스 x86·arm에서
// 사용자 공간에 고정 100으로 노출된다(sysconf(_SC_CLK_TCK)). cgo 없이 읽을 방법이 없어 상수로 둔다.
const clockTicksPerSecond = 100

type procStats struct {
	rss, vsz, fds, threads *uint64
	cpuSeconds             *float64
}

func readProc() procStats {
	var p procStats
	if b, err := os.ReadFile("/proc/self/statm"); err == nil {
		f := strings.Fields(string(b))
		if len(f) >= 2 {
			page := uint64(os.Getpagesize())
			if v, err := strconv.ParseUint(f[0], 10, 64); err == nil {
				p.vsz = u64p(v * page)
			}
			if v, err := strconv.ParseUint(f[1], 10, 64); err == nil {
				p.rss = u64p(v * page)
			}
		}
	}
	if entries, err := os.ReadDir("/proc/self/fd"); err == nil {
		p.fds = u64p(uint64(len(entries)))
	}
	if b, err := os.ReadFile("/proc/self/stat"); err == nil {
		// comm 칸(괄호 안)에 공백이 있을 수 있어 마지막 ')' 뒤부터 센다.
		if i := bytes.LastIndexByte(b, ')'); i > 0 {
			f := strings.Fields(string(b[i+1:]))
			// ')' 뒤 칸 번호: 0=state ... 11=utime 12=stime ... 17=num_threads
			if len(f) > 17 {
				ut, err1 := strconv.ParseUint(f[11], 10, 64)
				st, err2 := strconv.ParseUint(f[12], 10, 64)
				if err1 == nil && err2 == nil {
					p.cpuSeconds = f64p(float64(ut+st) / clockTicksPerSecond)
				}
				if th, err := strconv.ParseUint(f[17], 10, 64); err == nil {
					p.threads = u64p(th)
				}
			}
		}
	}
	return p
}

// UDPKernelDrops는 로컬 포트 port에 묶인 UDP 소켓들의 커널 drop 누적 수를 돌려준다.
// /proc/net/udp(6)의 마지막 칸이 소켓별 drops다. SO_REUSEPORT로 소켓이 여럿이면 더한다.
func UDPKernelDrops(port int) (uint64, bool) {
	var total uint64
	found := false
	want := fmt.Sprintf(":%04X", port)
	for _, path := range []string{"/proc/net/udp", "/proc/net/udp6"} {
		f, err := os.Open(path) // #nosec G304 -- 위 목록의 고정 경로다
		if err != nil {
			continue
		}
		sc := bufio.NewScanner(f)
		sc.Scan() // 머리 줄
		for sc.Scan() {
			fields := strings.Fields(sc.Text())
			if len(fields) < 13 || !strings.HasSuffix(fields[1], want) {
				continue
			}
			if d, err := strconv.ParseUint(fields[len(fields)-1], 10, 64); err == nil {
				total += d
				found = true
			}
		}
		// 읽기 전용 파일이다. 닫기 실패로 잃을 데이터가 없다.
		_ = f.Close() //nolint:errcheck // 위 주석
	}
	return total, found
}
