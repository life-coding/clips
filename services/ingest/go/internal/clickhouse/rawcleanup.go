package clickhouse

// 재처리 뒤 원문 행 지우기 (lead 결정 2026-12-07, 작업 H13).
//
// 로그 유형 없는 장비의 줄은 격리(quarantine)와 함께 원문 레코드로 log_raw에 저장된다 — 로그를 잃지 않으려고(F10·D4).
// 관리자가 로그 유형을 등록해 격리분을 재처리하면 같은 줄이 카테고리 테이블에 또 들어가 검색에 두 번 보인다. 그래서 재처리가
// 성공한 줄의 log_raw 행을 지운다.
//
// 순서 규칙(로그를 잃지 않는다): 재처리한 레코드가 ClickHouse에 **지속된 뒤에만** 지운다. 저장 소비자가 커밋한 위치가 재처리가
// Journal에 쓴 마지막 레코드 다음 위치를 넘으면, 그 앞의 원문 레코드(더 일찍 받았다)와 재처리 레코드가 모두 들어가 있다.
//
// 행 고르기: 격리 줄은 Journal 위치를 갖지 않는다(격리는 파싱 일꾼이 Journal에 쓰기 전에 한다). 그래서 (장비, 수신 시각 µs)로
// 후보 행을 읽고 원문 SHA-256이 같은 행의 Journal 위치(journal_stream, journal_generation, journal_offset)만 지운다 — 위치로 지우므로 다른 행을
// 건드리지 않는다. 같은 장비가 같은 µs에 같은 원문을 두 번 보냈다면 둘 다 지워지는데, 둘 다 격리·재처리된 줄이라 맞다.
//
// 비용: lightweight DELETE(행 표시 + 나중 병합)다. 재처리는 관리자가 가끔 누르는 동작이라 감수한다(lead 결정).
// 롤업(MV)은 지운 행을 빼지 않는다 — 남은 문제(H13 결과).

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"log/slog"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// RawLine은 재처리가 성공한 격리 줄 하나다. Raw는 호출자가 넘긴 뒤 바꾸지 않는다.
type RawLine struct {
	DeviceID uint64
	RecvUS   int64
	Raw      []byte
}

// RawCleanup은 재처리 묶음 하나의 지울 일이다. After는 그 묶음이 Journal에 쓴 마지막 레코드 다음 offset이다.
type RawCleanup struct {
	Stream string
	After  uint64
	Lines  []RawLine
}

// 상한. 기다리는 일이 이보다 많으면 새 일은 버리고 센다(원문 행이 남을 뿐 로그를 잃지 않는다).
const (
	maxPendingCleanups = 4096
	// cleanupChunk는 SELECT·DELETE 한 번에 넣는 수신 시각·위치 수다(질의 길이 상한).
	cleanupChunk = 512
	// cleanupInterval은 커밋 위치를 다시 보는 주기다. 재처리는 사람 속도라 1초면 충분하다.
	cleanupInterval = time.Second
)

// RawCleaner는 재처리 뒤 원문 행을 지운다. Add는 여러 고루틴이 불러도 된다. Run은 고루틴 하나에서 돈다.
type RawCleaner struct {
	w         *Writer
	committed func() uint64 // 저장 소비자가 커밋한 위치(store.RunnerMetrics.CommittedNextOffset)
	log       *slog.Logger

	mu      sync.Mutex
	pending []RawCleanup

	// 지표(로그·시험용).
	Deleted atomic.Uint64 // 지운 원문 행
	Missed  atomic.Uint64 // 찾지 못한 줄(원문 행이 없었다: 저장 비활성 때 받은 줄, 이미 지움, 원문이 다름)
	Dropped atomic.Uint64 // 상한·실패로 버린 줄
}

// NewRawCleaner는 w(같은 ClickHouse 설정)로 지우는 청소기를 만든다. committed는 nil이 아니어야 한다.
func NewRawCleaner(w *Writer, committed func() uint64, log *slog.Logger) *RawCleaner {
	if log == nil {
		log = slog.Default()
	}
	return &RawCleaner{w: w, committed: committed, log: log}
}

// Add는 지울 일을 넣는다. 줄이 없으면 아무것도 하지 않는다.
func (c *RawCleaner) Add(job RawCleanup) {
	if len(job.Lines) == 0 {
		return
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if len(c.pending) >= maxPendingCleanups {
		c.Dropped.Add(uint64(len(job.Lines)))
		return
	}
	c.pending = append(c.pending, job)
}

// Pending은 기다리는 일 수다.
func (c *RawCleaner) Pending() int {
	c.mu.Lock()
	defer c.mu.Unlock()
	return len(c.pending)
}

// Run은 ctx가 끝날 때까지 주기마다 지울 수 있는 일을 처리한다. 끝날 때 남은 일은 버린다(원문 행이 남는다).
func (c *RawCleaner) Run(ctx context.Context) {
	t := time.NewTicker(cleanupInterval)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
			c.RunOnce(ctx)
		}
	}
}

// RunOnce는 지금 지울 수 있는 일(커밋 위치 ≥ After)을 처리한다. 실패한 일은 한 번 더 시도하지 않고 버린다 — 원문 행이 남을
// 뿐이고, 실패가 계속되는 ClickHouse에 같은 DELETE를 쌓지 않는다.
func (c *RawCleaner) RunOnce(ctx context.Context) {
	done := c.committed()
	c.mu.Lock()
	var ready []RawCleanup
	rest := c.pending[:0]
	for _, j := range c.pending {
		if done >= j.After {
			ready = append(ready, j)
		} else {
			rest = append(rest, j)
		}
	}
	c.pending = rest
	c.mu.Unlock()
	for _, j := range ready {
		n, missed, err := c.clean(ctx, j)
		c.Deleted.Add(uint64(n))
		c.Missed.Add(uint64(missed))
		if err != nil {
			c.Dropped.Add(uint64(len(j.Lines) - n - missed))
			c.log.Warn("재처리한 줄의 원문 행을 지우지 못했다(원문이 검색에 남는다)", "lines", len(j.Lines), "err", err)
		}
	}
}

// clean은 일 하나를 처리한다. 지운 줄 수와 찾지 못한 줄 수를 돌려준다.
func (c *RawCleaner) clean(ctx context.Context, j RawCleanup) (deleted, missed int, err error) {
	byDevice := map[uint64][]RawLine{}
	for _, l := range j.Lines {
		byDevice[l.DeviceID] = append(byDevice[l.DeviceID], l)
	}
	for dev, lines := range byDevice {
		for from := 0; from < len(lines); from += cleanupChunk {
			part := lines[from:min(from+cleanupChunk, len(lines))]
			byGen, err := c.find(ctx, j.Stream, dev, part)
			if err != nil {
				return deleted, missed, err
			}
			found := 0
			for gen, offs := range byGen {
				if err := c.delete(ctx, j.Stream, gen, dev, offs); err != nil {
					return deleted, missed, err
				}
				found += len(offs)
			}
			deleted += min(found, len(part))
			missed += max(len(part)-found, 0)
		}
	}
	return deleted, missed, nil
}

// find는 (장비, 수신 시각)으로 원문 행을 읽어 원문 SHA-256이 같은 행의 Journal 위치를 세대별로 돌려준다.
func (c *RawCleaner) find(ctx context.Context, stream string, dev uint64, lines []RawLine) (map[string][]uint64, error) {
	want := map[string]int{} // "<µs>:<sha256 hex>" → 줄 수
	times := make([]string, 0, len(lines))
	for _, l := range lines {
		sum := sha256.Sum256(l.Raw)
		key := strconv.FormatInt(l.RecvUS, 10) + ":" + hex.EncodeToString(sum[:])
		if want[key] == 0 {
			times = append(times, strconv.FormatInt(l.RecvUS, 10))
		}
		want[key]++
	}
	q := url.Values{}
	// 세대는 hex로 받는다 — TSV 이스케이프를 풀지 않아도 되게.
	q.Set("query", "SELECT journal_offset, toUnixTimestamp64Micro(recv_time), lower(hex(SHA256(raw))), "+
		"hex(journal_generation) FROM `"+tableName(RawCategory)+"` WHERE journal_stream = {s:String} "+
		"AND device_id = {d:UInt64} AND toUnixTimestamp64Micro(recv_time) IN {t:Array(Int64)} FORMAT TSV")
	q.Set("param_s", stream)
	q.Set("param_d", strconv.FormatUint(dev, 10))
	q.Set("param_t", "["+strings.Join(times, ",")+"]")
	out, err := c.w.do(ctx, q, nil)
	if err != nil {
		return nil, fmt.Errorf("원문 행 찾기: %w", err)
	}
	offs := map[string][]uint64{}
	for _, row := range bytes.Split(bytes.TrimSpace(out), []byte{'\n'}) {
		cols := bytes.Split(row, []byte{'\t'})
		if len(cols) != 4 {
			continue
		}
		key := string(cols[1]) + ":" + string(cols[2])
		if want[key] == 0 {
			continue
		}
		off, perr := strconv.ParseUint(string(cols[0]), 10, 64)
		gen, gerr := hex.DecodeString(string(cols[3]))
		if perr != nil || gerr != nil {
			continue
		}
		offs[string(gen)] = append(offs[string(gen)], off)
	}
	return offs, nil
}

// delete는 Journal 위치(스트림, 세대, offset)로 원문 행을 지운다(lightweight DELETE). 세대를 넣는 것은 Journal을 다시 만들어
// offset이 0부터 다시 쓰였을 때(C7) 옛 세대의 같은 offset 행을 지우지 않기 위해서다. 장비도 조건에 넣는다(방어).
func (c *RawCleaner) delete(ctx context.Context, stream, gen string, dev uint64, offs []uint64) error {
	list := make([]string, len(offs))
	for i, o := range offs {
		list[i] = strconv.FormatUint(o, 10)
	}
	q := url.Values{}
	q.Set("param_s", stream)
	q.Set("param_g", gen)
	q.Set("param_d", strconv.FormatUint(dev, 10))
	q.Set("param_o", "["+strings.Join(list, ",")+"]")
	stmt := "DELETE FROM `" + tableName(RawCategory) + "` WHERE journal_stream = {s:String} " +
		"AND journal_generation = {g:String} AND device_id = {d:UInt64} AND journal_offset IN {o:Array(UInt64)}"
	if _, err := c.w.do(ctx, q, strings.NewReader(stmt)); err != nil {
		return fmt.Errorf("원문 행 지우기: %w", err)
	}
	return nil
}

func tableName(category string) string { return "log_" + category }
