// Package quarantine은 처음 보는 로그 종류의 원본 격리 보관이다(docs/spec/ingest-config.md §4.10, IC-R9·R18·N13·D1).
//
// 등록 장비가 보냈지만 그 장비의 로그 유형에 맞는 모듈이 없는 줄의 원본을 **ingest 로컬 디스크**에 짧게(7일) 둔다.
// Journal·ClickHouse·PostgreSQL에 쓰지 않는다. 관리자가 로그 유형을 등록한 뒤 고르면 지금 활성 표로 다시 읽어 Journal에 쓴다.
//
// 디스크 모양 (구현 세부, ingest-config.md §7 "격리 파일 형식"):
//
//	<root>/<후보 ID 32자 16진수>/<수신 시각의 시(UNIX 시 번호)>-<세대>.q
//
// 파일은 덧붙이기만 한다. 레코드 하나 = u32 길이(LE) | u32 CRC-32C(본문) | 본문. 본문 = i64 수신 시각(µs) | u64 장비 번호 |
// u8 리스너 ID 길이 | 리스너 ID | u8 IP 길이(0·4·16) | IP | 원본. 쓰다 끊긴 꼬리(길이·CRC가 맞지 않음)는 읽을 때 버린다.
// 세대는 재처리가 시작될 때 올라간다 — 그 뒤 새로 온 줄은 새 파일로 가서 재처리 대상과 섞이지 않는다.
//
// 경로 조작 방지(coding-rules.md §3): 디렉터리·파일 이름은 이 패키지가 만든 모양(후보 ID 16진수, 숫자-숫자.q)만 읽고 쓴다.
// 밖에서 온 후보 ID는 unmatched.ParseID로 모양을 확인한 뒤에만 경로에 넣는다.
//
// 비용(§4.10 "쓰기 비용"): 파싱 일꾼은 배치마다 격리할 줄을 메모리 묶음에 모아 쓰기 고루틴에 넘긴다. 넘길 자리가 없으면
// (쓰기가 밀렸다) 그 줄은 버리고 dropped로 센다 — 수신 경로를 막지 않는다.
package quarantine

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"hash/crc32"
	"log/slog"
	"net/netip"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/life-coding/clips/services/ingest/go/internal/unmatched"
)

// 기본값 (ingest-config.yaml "상한").
const (
	DefaultRetention = 7 * 24 * time.Hour
	DefaultMaxBytes  = 1 << 30
	// DefaultMaxCandidates는 격리 후보(디렉터리) 수의 기본 상한이다. 처음 보는 로그 종류 후보 표의 기본 상한
	// (data.ingest.candidates.max)과 같다.
	DefaultMaxCandidates = 1000
	// maxFileBytes는 파일 하나의 상한이다. 넘으면 세대를 올려 새 파일에 쓴다. 조회가 파일 하나를 통째로 읽으므로 작게 둔다.
	maxFileBytes = 16 << 20
	// MaxRawBytes는 원본 한 줄의 상한이다. 수신 상한(syslog 1 MiB 설정 최대, HTTP 줄 16 MiB 설정 최대)보다 작으면 넘는 부분을
	// 자르지 않고 그 줄을 격리하지 않는다(dropped). 기본 수신 상한(64 KiB·256 KiB)보다 크다.
	MaxRawBytes = 1 << 20
	headerBytes = 8
	// queueBatches는 쓰기 고루틴 앞에 둘 수 있는 묶음 수다. 다 쓰고 있으면 일꾼은 기다리지 않고 버린다.
	queueBatches = 64
	// maxPooledBytes보다 커진 묶음 버퍼는 돌려받지 않는다(한 번의 큰 배치가 메모리를 붙잡지 않게).
	maxPooledBytes = 8 << 20
	sweepInterval  = time.Minute
)

var castagnoli = crc32.MakeTable(crc32.Castagnoli)

// Config는 격리 보관 설정이다.
type Config struct {
	Dir       string
	Retention time.Duration
	MaxBytes  int64
	// MaxCandidates는 격리 후보 수의 상한이다(후보 하나 = 디렉터리 하나). 바이트 상한만으로는 작은 줄을 후보마다 하나씩 남겨
	// 디렉터리(inode)와 메모리 표를 끝없이 늘릴 수 있다. 넘는 새 후보의 줄은 쓰지 않고 dropped로 센다 — 이미 있는 후보는
	// 계속 쓴다. 0 이하면 DefaultMaxCandidates. 후보 표 상한(data.ingest.candidates.max)과 같게 둔다.
	MaxCandidates int
	Logger        *slog.Logger
	// Now는 시계다(시험용). nil이면 time.Now.
	Now func() time.Time
}

// Entry는 격리 원본 한 줄이다.
type Entry struct {
	RecvUS   int64
	DeviceID uint64
	Listener string
	Addr     netip.Addr // 없으면 IsValid() == false (HTTP·재처리)
	Raw      []byte
	Size     int // 파일에서 차지한 바이트(머리 포함)
}

type fileInfo struct {
	name   string
	hour   int64
	gen    uint64
	bytes  int64
	lines  int64
	oldest int64
	newest int64
}

type candState struct {
	files []*fileInfo // (hour, gen) 오름차순
	gen   uint64      // 새 줄을 쓸 세대
}

// Usage는 사용량이다(ops-metrics.yaml QuarantineUsage).
type Usage struct {
	BytesUsed, BytesLimit int64
	Retention             time.Duration
	Lines, Files          int64
	Oldest                int64 // µs, 없으면 0
	WrittenLines          uint64
	DeletedLines          uint64
	DeletedBytes          uint64
	Dropped               uint64
	ReprocessedLines      uint64
}

// Store는 격리 보관소다. 스레드 안전.
type Store struct {
	cfg Config
	log *slog.Logger

	mu    sync.Mutex
	cands map[unmatched.ID]*candState
	total int64
	lines int64
	busy  map[unmatched.ID]bool // 재처리 중인 후보

	written, deletedLines, deletedBytes, dropped, reprocessed atomic.Uint64
	// limitLogged는 후보 수 상한으로 버린 것을 마지막으로 로그에 남긴 시각이다(mu 아래). 줄마다 로그를 남기지 않는다.
	limitLogged time.Time

	queue chan *Batch
	free  chan *Batch
	done  chan struct{}

	stateMu sync.Mutex
	states  map[unmatched.ID]*ReprocessState
}

// Open은 디렉터리를 만들거나 열고, 남아 있는 파일을 세어 사용량을 되살린다. 모양이 다른 이름은 건드리지 않는다.
func Open(cfg Config) (*Store, error) {
	if cfg.Retention <= 0 {
		cfg.Retention = DefaultRetention
	}
	if cfg.MaxBytes <= 0 {
		cfg.MaxBytes = DefaultMaxBytes
	}
	if cfg.MaxCandidates <= 0 {
		cfg.MaxCandidates = DefaultMaxCandidates
	}
	if cfg.Logger == nil {
		cfg.Logger = slog.Default()
	}
	if cfg.Now == nil {
		cfg.Now = time.Now
	}
	if err := os.MkdirAll(cfg.Dir, 0o700); err != nil {
		return nil, fmt.Errorf("격리 디렉터리 %s: %w", cfg.Dir, err)
	}
	s := &Store{cfg: cfg, log: cfg.Logger, cands: map[unmatched.ID]*candState{}, busy: map[unmatched.ID]bool{},
		queue: make(chan *Batch, queueBatches), free: make(chan *Batch, queueBatches), done: make(chan struct{}),
		states: map[unmatched.ID]*ReprocessState{}}
	for i := 0; i < queueBatches; i++ {
		s.free <- &Batch{}
	}
	if err := s.load(); err != nil {
		return nil, err
	}
	return s, nil
}

func (s *Store) load() error {
	dirs, err := os.ReadDir(s.cfg.Dir)
	if err != nil {
		return fmt.Errorf("격리 디렉터리 읽기: %w", err)
	}
	for _, d := range dirs {
		id, ok := unmatched.ParseID(d.Name())
		if !ok || !d.IsDir() {
			continue
		}
		files, err := os.ReadDir(filepath.Join(s.cfg.Dir, d.Name()))
		if err != nil {
			return fmt.Errorf("격리 디렉터리 읽기: %w", err)
		}
		cs := &candState{}
		for _, f := range files {
			hour, gen, ok := parseFileName(f.Name())
			if !ok || !f.Type().IsRegular() {
				continue
			}
			fi := &fileInfo{name: f.Name(), hour: hour, gen: gen}
			if err := scanFile(filepath.Join(s.cfg.Dir, d.Name(), f.Name()), func(e *Entry) bool {
				fi.lines++
				fi.bytes += int64(e.Size)
				if fi.oldest == 0 || e.RecvUS < fi.oldest {
					fi.oldest = e.RecvUS
				}
				if e.RecvUS > fi.newest {
					fi.newest = e.RecvUS
				}
				return true
			}, false); err != nil {
				return err
			}
			cs.files = append(cs.files, fi)
			cs.gen = max(cs.gen, gen+1)
			s.total += fi.bytes
			s.lines += fi.lines
		}
		sortFiles(cs.files)
		s.cands[id] = cs
	}
	return nil
}

func sortFiles(fs []*fileInfo) {
	sort.Slice(fs, func(i, j int) bool {
		if fs[i].hour != fs[j].hour {
			return fs[i].hour < fs[j].hour
		}
		return fs[i].gen < fs[j].gen
	})
}

func fileName(hour int64, gen uint64) string {
	return strconv.FormatInt(hour, 10) + "-" + strconv.FormatUint(gen, 10) + ".q"
}

// parseFileName은 "<시>-<세대>.q"만 받는다(숫자만, 앞 0 없음은 따지지 않는다).
func parseFileName(name string) (hour int64, gen uint64, ok bool) {
	base, found := strings.CutSuffix(name, ".q")
	if !found {
		return 0, 0, false
	}
	h, g, found := strings.Cut(base, "-")
	if !found || len(h) == 0 || len(h) > 19 || len(g) == 0 || len(g) > 19 {
		return 0, 0, false
	}
	for _, part := range []string{h, g} {
		for i := 0; i < len(part); i++ {
			if part[i] < '0' || part[i] > '9' {
				return 0, 0, false
			}
		}
	}
	hv, err1 := strconv.ParseInt(h, 10, 64)
	gv, err2 := strconv.ParseUint(g, 10, 64)
	if err1 != nil || err2 != nil {
		return 0, 0, false
	}
	return hv, gv, true
}

// scanFile은 파일의 레코드를 앞에서부터 읽어 fn에 준다. fn이 false를 돌려주면 멈춘다. 깨진 꼬리에서 멈춘다(오류 아님).
// withRaw가 false면 Entry.Raw를 채우지 않는다(사용량 계산). 파일이 없으면 오류 없이 돌아온다(그사이 지워졌다).
func scanFile(path string, fn func(*Entry) bool, withRaw bool) error {
	data, err := os.ReadFile(path) // #nosec G304 -- 이 패키지가 만든 이름(후보 ID·숫자)만 이어 붙인 경로다
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		return fmt.Errorf("격리 파일 읽기: %w", err)
	}
	for p := 0; p+headerBytes <= len(data); {
		n := int(binary.LittleEndian.Uint32(data[p:]))
		sum := binary.LittleEndian.Uint32(data[p+4:])
		if n < 18 || n > MaxRawBytes+256+18 || p+headerBytes+n > len(data) {
			return nil
		}
		body := data[p+headerBytes : p+headerBytes+n]
		if crc32.Checksum(body, castagnoli) != sum {
			return nil
		}
		e, ok := decode(body)
		if !ok {
			return nil
		}
		e.Size = headerBytes + n
		if !withRaw {
			e.Raw = nil
		}
		if !fn(&e) {
			return nil
		}
		p += headerBytes + n
	}
	return nil
}

func decode(b []byte) (Entry, bool) {
	var e Entry
	if len(b) < 18 {
		return e, false
	}
	e.RecvUS = int64(binary.LittleEndian.Uint64(b))
	e.DeviceID = binary.LittleEndian.Uint64(b[8:])
	p := 16
	ln := int(b[p])
	p++
	if p+ln+1 > len(b) {
		return e, false
	}
	e.Listener = string(b[p : p+ln])
	p += ln
	ipLen := int(b[p])
	p++
	switch ipLen {
	case 0:
	case 4, 16:
		if p+ipLen > len(b) {
			return e, false
		}
		e.Addr, _ = netip.AddrFromSlice(b[p : p+ipLen])
		p += ipLen
	default:
		return e, false
	}
	e.Raw = b[p:]
	return e, true
}

// appendRecord는 레코드 하나를 dst 뒤에 붙인다.
func appendRecord(dst []byte, recvUS int64, device uint64, listener string, addr netip.Addr, raw []byte) []byte {
	if len(listener) > 255 {
		listener = listener[:255]
	}
	start := len(dst)
	dst = append(dst, 0, 0, 0, 0, 0, 0, 0, 0)
	dst = binary.LittleEndian.AppendUint64(dst, uint64(recvUS))
	dst = binary.LittleEndian.AppendUint64(dst, device)
	dst = append(dst, byte(len(listener)))
	dst = append(dst, listener...)
	switch {
	case addr.Is4():
		a := addr.As4()
		dst = append(dst, 4)
		dst = append(dst, a[:]...)
	case addr.Is6():
		a := addr.As16()
		dst = append(dst, 16)
		dst = append(dst, a[:]...)
	default:
		dst = append(dst, 0)
	}
	dst = append(dst, raw...)
	body := dst[start+headerBytes:]
	binary.LittleEndian.PutUint32(dst[start:], uint32(len(body)))
	binary.LittleEndian.PutUint32(dst[start+4:], crc32.Checksum(body, castagnoli))
	return dst
}

// Batch는 파싱 일꾼 하나가 배치 하나 동안 모은 격리 줄이다. 한 번에 한 고루틴만 만진다.
type Batch struct {
	buf  []byte
	recs []batchRec
}

type batchRec struct {
	id         unmatched.ID
	recvUS     int64
	start, end int
}

// Add는 줄 하나를 묶음에 담는다. 줄이 상한보다 길면 담지 않고 false다(호출자가 dropped로 센다). raw는 복사한다.
func (b *Batch) Add(id unmatched.ID, recvUS int64, device uint64, listener string, addr netip.Addr, raw []byte) bool {
	if len(raw) > MaxRawBytes {
		return false
	}
	start := len(b.buf)
	b.buf = appendRecord(b.buf, recvUS, device, listener, addr, raw)
	b.recs = append(b.recs, batchRec{id: id, recvUS: recvUS, start: start, end: len(b.buf)})
	return true
}

// Len은 담은 줄 수다.
func (b *Batch) Len() int { return len(b.recs) }

func (b *Batch) reset() { b.buf, b.recs = b.buf[:0], b.recs[:0] }

// Get은 빈 묶음을 꺼낸다. 쓰기가 밀려 남은 묶음이 없으면 nil이다 — 호출자는 그 배치의 격리 줄을 버리고 Drop으로 센다.
// 기다리지 않는다(수신 경로를 막지 않는다).
func (s *Store) Get() *Batch {
	select {
	case b := <-s.free:
		b.reset()
		return b
	default:
		return nil
	}
}

// Submit은 묶음을 쓰기 고루틴에 넘긴다. 빈 묶음은 바로 돌려받는다. 기다리지 않는다 — 큐 자리는 묶음 수와 같아 늘 있다.
func (s *Store) Submit(b *Batch) {
	if b.Len() == 0 {
		s.put(b)
		return
	}
	select {
	case s.queue <- b:
	default:
		s.dropped.Add(uint64(b.Len()))
		s.put(b)
	}
}

// Drop은 격리하지 못하고 버린 줄을 센다(QuarantineUsage.dropped_total).
func (s *Store) Drop(n int) { s.dropped.Add(uint64(n)) }

func (s *Store) put(b *Batch) {
	if cap(b.buf) > maxPooledBytes {
		b = &Batch{}
	}
	select {
	case s.free <- b:
	default:
	}
}

// Run은 쓰기 고루틴이다. ctx가 끝나면 큐에 남은 묶음을 다 쓰고 돌아온다. 부르는 쪽(app)이 ctx로 멈춘다.
// 1분마다 기간·용량 규칙을 적용한다.
func (s *Store) Run(ctx context.Context) {
	defer close(s.done)
	t := time.NewTicker(sweepInterval)
	defer t.Stop()
	s.Sweep()
	for {
		select {
		case b := <-s.queue:
			s.write(b)
		case <-t.C:
			s.Sweep()
		case <-ctx.Done():
			for {
				select {
				case b := <-s.queue:
					s.write(b)
				default:
					return
				}
			}
		}
	}
}

// Done은 Run이 끝나면 닫힌다.
func (s *Store) Done() <-chan struct{} { return s.done }

type groupKey struct {
	id   unmatched.ID
	hour int64
}

// write는 묶음을 (후보, 시)마다 한 번의 덧붙이기로 쓴다.
func (s *Store) write(b *Batch) {
	defer s.put(b)
	groups := map[groupKey][]int{}
	var order []groupKey
	for i := range b.recs {
		k := groupKey{id: b.recs[i].id, hour: hourOf(b.recs[i].recvUS)}
		if _, ok := groups[k]; !ok {
			order = append(order, k)
		}
		groups[k] = append(groups[k], i)
	}
	var chunk []byte
	for _, k := range order {
		chunk = chunk[:0]
		var lines, oldest, newest int64
		for _, i := range groups[k] {
			r := b.recs[i]
			chunk = append(chunk, b.buf[r.start:r.end]...)
			lines++
			if oldest == 0 || r.recvUS < oldest {
				oldest = r.recvUS
			}
			newest = max(newest, r.recvUS)
		}
		if err := s.appendChunk(k, chunk, lines, oldest, newest, -1); err != nil {
			s.dropped.Add(uint64(lines))
			if errors.Is(err, errTooManyCandidates) {
				s.logCandidateLimit()
				continue
			}
			s.log.Error("격리 쓰기 실패. 그 줄을 버렸다", "candidate", k.id.String(), "lines", lines, "err", err)
			continue
		}
		s.written.Add(uint64(lines))
	}
	s.enforceBytes()
}

func hourOf(us int64) int64 {
	h := us / 3_600_000_000
	if us < 0 && us%3_600_000_000 != 0 {
		h--
	}
	return h
}

// errTooManyCandidates는 후보 수 상한에 닿아 새 후보를 만들지 않았다는 뜻이다.
var errTooManyCandidates = errors.New("격리 후보 수 상한")

// logCandidateLimit은 후보 수 상한으로 버렸다는 경고를 정리 주기에 한 번만 남긴다.
func (s *Store) logCandidateLimit() {
	s.mu.Lock()
	now := s.cfg.Now()
	due := now.Sub(s.limitLogged) >= sweepInterval
	if due {
		s.limitLogged = now
	}
	n := len(s.cands)
	s.mu.Unlock()
	if due {
		s.log.Warn("격리 후보 수가 상한에 닿아 새 후보의 줄을 격리하지 않고 버렸다(dropped로 센다)", "candidates", n,
			"max", s.cfg.MaxCandidates)
	}
}

// appendChunk는 (후보, 시) 파일에 덧붙인다. forcedGen >= 0이면 그 세대 파일에 쓴다(재처리의 되돌려 쓰기 — 쓰기 고루틴과
// 다른 파일을 쓰게 한다). 아니면 후보의 지금 세대이고, 파일이 상한을 넘으면 세대를 올린다.
func (s *Store) appendChunk(k groupKey, chunk []byte, lines, oldest, newest int64, forcedGen int64) error {
	s.mu.Lock()
	cs := s.cands[k.id]
	if cs == nil {
		if len(s.cands) >= s.cfg.MaxCandidates {
			s.mu.Unlock()
			return errTooManyCandidates
		}
		cs = &candState{}
		s.cands[k.id] = cs
	}
	gen := cs.gen
	if forcedGen >= 0 {
		gen = uint64(forcedGen)
	}
	var fi *fileInfo
	for _, f := range cs.files {
		if f.hour == k.hour && f.gen == gen {
			fi = f
		}
	}
	if fi != nil && forcedGen < 0 && fi.bytes+int64(len(chunk)) > maxFileBytes {
		cs.gen++
		gen = cs.gen
		fi = nil
	}
	if fi == nil {
		fi = &fileInfo{name: fileName(k.hour, gen), hour: k.hour, gen: gen}
		cs.files = append(cs.files, fi)
		sortFiles(cs.files)
	}
	dir := filepath.Join(s.cfg.Dir, k.id.String())
	path := filepath.Join(dir, fi.name)
	s.mu.Unlock()

	// 파일 쓰기는 잠금 밖에서 한다(조회·지표가 디스크 쓰기를 기다리지 않게). 같은 파일에 쓰는 고루틴은 Run 하나뿐이다
	// (재처리의 되돌려 쓰기는 다른 세대의 파일에 쓴다).
	err := appendFile(dir, path, chunk)

	s.mu.Lock()
	defer s.mu.Unlock()
	if err != nil {
		if fi.lines == 0 {
			removeFile(cs, fi)
		}
		return err
	}
	fi.bytes += int64(len(chunk))
	fi.lines += lines
	if fi.oldest == 0 || oldest < fi.oldest {
		fi.oldest = oldest
	}
	fi.newest = max(fi.newest, newest)
	s.total += int64(len(chunk))
	s.lines += lines
	return nil
}

func appendFile(dir, path string, chunk []byte) error {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	f, err := os.OpenFile(path, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o600) // #nosec G304 -- 위 패키지 주석
	if err != nil {
		return err
	}
	_, werr := f.Write(chunk)
	return errors.Join(werr, f.Close())
}

func removeFile(cs *candState, fi *fileInfo) {
	for i, f := range cs.files {
		if f == fi {
			cs.files = append(cs.files[:i:i], cs.files[i+1:]...)
			return
		}
	}
}

// Sweep은 기간 규칙(가장 새 줄이 보관 기간보다 오래된 파일 삭제)과 용량 규칙을 적용한다.
func (s *Store) Sweep() {
	cutoff := s.cfg.Now().Add(-s.cfg.Retention).UnixMicro()
	s.mu.Lock()
	var victims []victim
	for id, cs := range s.cands {
		if s.busy[id] {
			continue
		}
		for _, f := range cs.files {
			if f.newest < cutoff {
				victims = append(victims, victim{id, f})
			}
		}
	}
	s.mu.Unlock()
	s.deleteFiles(victims, true)
	s.enforceBytes()
}

type victim struct {
	id unmatched.ID
	f  *fileInfo
}

// enforceBytes는 용량 상한을 넘으면 가장 오래된 파일부터 지운다(재처리 중인 후보 것은 건너뛴다).
func (s *Store) enforceBytes() {
	for {
		s.mu.Lock()
		if s.total <= s.cfg.MaxBytes {
			s.mu.Unlock()
			return
		}
		var oldest *victim
		for id, cs := range s.cands {
			if s.busy[id] || len(cs.files) == 0 {
				continue
			}
			f := cs.files[0]
			if oldest == nil || f.hour < oldest.f.hour || (f.hour == oldest.f.hour && f.newest < oldest.f.newest) {
				oldest = &victim{id, f}
			}
		}
		s.mu.Unlock()
		if oldest == nil {
			return
		}
		s.deleteFiles([]victim{*oldest}, true)
	}
}

// deleteFiles는 파일을 지우고 사용량에서 뺀다. counted면 지운 건수로 센다(재처리로 지운 것은 세지 않는다).
func (s *Store) deleteFiles(vs []victim, counted bool) {
	for _, v := range vs {
		path := filepath.Join(s.cfg.Dir, v.id.String(), v.f.name)
		if err := os.Remove(path); err != nil && !errors.Is(err, os.ErrNotExist) {
			s.log.Error("격리 파일을 지우지 못했다", "candidate", v.id.String(), "file", v.f.name, "err", err)
			continue
		}
		s.mu.Lock()
		if cs := s.cands[v.id]; cs != nil {
			removeFile(cs, v.f)
			if len(cs.files) == 0 && !s.busy[v.id] {
				delete(s.cands, v.id)
				_ = os.Remove(filepath.Join(s.cfg.Dir, v.id.String())) //nolint:errcheck // 빈 디렉터리 정리. 실패해도 다음 쓰기가 다시 쓴다
			}
		}
		s.total -= v.f.bytes
		s.lines -= v.f.lines
		s.mu.Unlock()
		if counted {
			s.deletedLines.Add(uint64(v.f.lines))
			s.deletedBytes.Add(uint64(v.f.bytes))
		}
	}
}

// Usage는 지금 사용량이다.
func (s *Store) Usage() Usage {
	s.mu.Lock()
	u := Usage{BytesUsed: s.total, BytesLimit: s.cfg.MaxBytes, Retention: s.cfg.Retention, Lines: s.lines}
	for _, cs := range s.cands {
		u.Files += int64(len(cs.files))
		for _, f := range cs.files {
			if u.Oldest == 0 || (f.oldest != 0 && f.oldest < u.Oldest) {
				u.Oldest = f.oldest
			}
		}
	}
	s.mu.Unlock()
	u.WrittenLines, u.DeletedLines, u.DeletedBytes = s.written.Load(), s.deletedLines.Load(), s.deletedBytes.Load()
	u.Dropped, u.ReprocessedLines = s.dropped.Load(), s.reprocessed.Load()
	return u
}

// Summary는 후보 하나의 요약이다(ingest-config.yaml QuarantineSummary).
type Summary struct {
	Lines, Bytes   int64
	Oldest, Newest int64 // µs, 없으면 0
	Retention      time.Duration
}

// CandidateSummary는 후보 하나의 남은 줄 수·바이트다.
func (s *Store) CandidateSummary(id unmatched.ID) Summary {
	s.mu.Lock()
	defer s.mu.Unlock()
	sum := Summary{Retention: s.cfg.Retention}
	if cs := s.cands[id]; cs != nil {
		for _, f := range cs.files {
			sum.Lines += f.lines
			sum.Bytes += f.bytes
			if sum.Oldest == 0 || (f.oldest != 0 && f.oldest < sum.Oldest) {
				sum.Oldest = f.oldest
			}
			sum.Newest = max(sum.Newest, f.newest)
		}
	}
	return sum
}

// Page는 후보 하나의 원본을 수신 시각 내림차순으로 skip개 건너뛰고 limit개 돌려준다. 더 있으면 more가 true다.
//
// 파일 단위로 시(hour) 역순으로 읽고 파일 안에서 거꾸로 센다. 같은 시 안의 순서는 파일에 쓴 순서의 역이다.
func (s *Store) Page(id unmatched.ID, skip, limit int) (entries []Entry, more bool, err error) {
	s.mu.Lock()
	var files []*fileInfo
	if cs := s.cands[id]; cs != nil {
		files = append(files, cs.files...)
	}
	s.mu.Unlock()
	sort.Slice(files, func(i, j int) bool {
		if files[i].hour != files[j].hour {
			return files[i].hour > files[j].hour
		}
		return files[i].gen > files[j].gen
	})
	dir := filepath.Join(s.cfg.Dir, id.String())
	for _, f := range files {
		if int64(skip) >= f.lines {
			skip -= int(f.lines)
			continue
		}
		var all []Entry
		if err := scanFile(filepath.Join(dir, f.name), func(e *Entry) bool {
			all = append(all, *e)
			return true
		}, true); err != nil {
			return nil, false, err
		}
		for i := len(all) - 1 - skip; i >= 0; i-- {
			if len(entries) == limit {
				return entries, true, nil
			}
			entries = append(entries, all[i])
		}
		skip = 0
	}
	return entries, false, nil
}
