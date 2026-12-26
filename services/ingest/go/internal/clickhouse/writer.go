package clickhouse

import (
	"bytes"
	"context"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync/atomic"
	"time"

	"github.com/life-coding/clips/journal/go/store"
	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// Name은 StoreWriter 이름이다(store-writer.md Info.Name, D1 산출물 4).
const Name = "clickhouse"

// RejectNoCategory는 들어갈 테이블이 없는 레코드의 거절 이유다. 0이 아닌 module_id가 빌드 표에도, 지금 판의 사용자
// 모듈(Config.Modules)에도 없다 — 레코드를 만든 뒤 그 로그 유형이 빠졌다(되돌림·삭제). module_id 0(카테고리 없는 원문)은
// 거절하지 않고 원문 테이블 log_raw에 넣는다(F10).
// F9와 맞춘 규칙: PARTIAL + rejected (schema/ddl/clickhouse/README.md §4 끝, store-writer.md §5).
const RejectNoCategory = "no_category"

// 설정 키 (ADR-0008: data.store.*). 비밀번호는 설정 파일에 두지 않고 환경 변수 이름을 받는다
// — 설정 파일이 저장소·로그에 섞여 나가도 비밀번호가 따라가지 않게 한다 (docs/coding-rules.md §3.4).
const (
	KeyPrefix      = "data.store.clickhouse."
	KeyURL         = KeyPrefix + "url"          // 예: http://127.0.0.1:18123. 비면 저장하지 않는다
	KeyDatabase    = KeyPrefix + "database"     // 예: clips_d
	KeyUser        = KeyPrefix + "user"         // 예: clips_dev
	KeyPasswordEnv = KeyPrefix + "password_env" // 비밀번호를 담은 환경 변수 이름
	KeyCreateDDL   = KeyPrefix + "create_ddl"   // 기동 시 적용할 create.sql 경로(선택)
	KeyTimeout     = KeyPrefix + "timeout"      // 요청 하나의 상한. 기본 30s
	// KeyDiskMaxUsedRatio는 저장소 볼륨 사용률 상한(0 초과 1 이하)이다. 닿으면 가장 오래된 날의 로그부터 지운다(ST-K5,
	// diskguard.go). 비면 상한 없음 — 기간 기준 삭제(TTL)만 한다.
	KeyDiskMaxUsedRatio = KeyPrefix + "disk_max_used_ratio"
	// KeyDiskWarnUsedRatio는 경고선이다(상한보다 작아야 한다). 기본 DefaultDiskWarnUsedRatio(0.8).
	KeyDiskWarnUsedRatio = KeyPrefix + "disk_warn_used_ratio"
)

// maxBatchRecords는 insert 한 번에 넣는 최대 행 수다. ClickHouse는 큰 블록을 좋아하지만 RowBinary
// 본문이 메모리에 통째로 있으므로(레코드당 약 1~3KiB) 30MiB 안쪽으로 묶는다. 런너 기본값과 같다.
const maxBatchRecords = 10_000

// maxErrorBodyBytes는 오류 응답에서 읽는 상한이다. 오류 메시지를 로그에 싣기 위해서만 읽는다.
const maxErrorBodyBytes = 1024

// Config는 writer 설정이다.
type Config struct {
	URL       string
	Database  string
	User      string
	Password  string // 로그·오류에 싣지 않는다
	CreateDDL string
	Timeout   time.Duration
	// ObserveInsert는 insert 하나의 시간을 받는다(지표 store_insert p99). nil이면 쓰지 않는다.
	ObserveInsert func(time.Duration)
	// DiskMaxUsedRatio·DiskWarnUsedRatio는 디스크 상한과 경고선이다(diskguard.go). DiskMaxUsedRatio가 0이면 상한 없음.
	DiskMaxUsedRatio  float64
	DiskWarnUsedRatio float64
	// ObserveDisk는 ApplyRetention이 잰 디스크 상태를 받는다(지표 io.store_disk_*). nil이면 쓰지 않는다.
	ObserveDisk func(DiskStatus)
	// EarlyDeleted는 디스크 상한이 보관 기간 안의 날을 지운 횟수를 세는 곳이다(diskguard.go EarlyDeletedDays). 감독이 런너를
	// 다시 띄워 writer가 바뀌어도 수가 0으로 돌아가지 않게 부르는 쪽이 하나를 넘긴다. nil이면 writer가 제 것을 만든다.
	EarlyDeleted *atomic.Uint64
	// Logger는 디스크 경고·삭제를 남긴다. nil이면 slog.Default()다.
	Logger *slog.Logger
	// Modules는 빌드 표에 없는 module_id(실행 중 등록한 사용자 로그 유형, module_id 10억 이상)의 모양이다. nil이면 그런
	// 레코드는 RejectNoCategory로 거절한다.
	Modules ModuleSource
}

// ModuleShape는 모듈 하나의 저장 모양이다: 카테고리(들어갈 테이블)와 칸 표(장비 고유 필드의 Map 이름·비교 키).
type ModuleShape struct {
	Key      string
	Category string
	Columns  []schemagen.Column
}

// ModuleSource는 지금 판의 사용자 모듈을 알려 준다. 여러 고루틴이 함께 불러도 안전해야 한다(파싱 쪽이 판을 바꾼다).
//
// writer는 배치마다 Generation을 한 번 묻고, 값이 바뀌었을 때만 만든 모양을 버린다. 그래서 Module은 모듈마다 판마다
// 한 번만 불린다 — 레코드마다 부르지 않는다(데이터 경로 규칙: 이벤트마다 할당하지 않는다).
type ModuleSource interface {
	// Generation은 모듈 표가 바뀔 수 있을 때마다 달라지는 값이다(설정 리비전).
	Generation() uint64
	// Module은 id의 모양이다. 없으면 false.
	Module(id uint32) (ModuleShape, bool)
}

// LoadConfig는 설정 맵에서 Config를 읽는다. URL이 없으면 ok=false(저장 비활성)다.
func LoadConfig(settings map[string]string) (Config, bool, error) {
	for k := range settings {
		if strings.HasPrefix(k, KeyPrefix) {
			switch k {
			case KeyURL, KeyDatabase, KeyUser, KeyPasswordEnv, KeyCreateDDL, KeyTimeout, KeyDiskMaxUsedRatio, KeyDiskWarnUsedRatio:
			default:
				return Config{}, false, fmt.Errorf("모르는 설정 키 %s", k)
			}
		}
	}
	c := Config{URL: settings[KeyURL], Database: settings[KeyDatabase], User: settings[KeyUser],
		CreateDDL: settings[KeyCreateDDL], Timeout: 30 * time.Second}
	if c.URL == "" {
		return c, false, nil
	}
	u, err := url.Parse(c.URL)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.User != nil || u.RawQuery != "" {
		// 자격 증명을 URL에 넣지 않는다 — 헤더로 보낸다(README §2). URL은 로그에 실을 수 있어야 한다.
		return c, false, fmt.Errorf("%s는 자격 증명·쿼리 없는 http(s) URL이어야 한다", KeyURL)
	}
	if c.Database == "" {
		return c, false, fmt.Errorf("%s가 필요하다", KeyDatabase)
	}
	if env := settings[KeyPasswordEnv]; env != "" {
		c.Password = os.Getenv(env)
	}
	if v := settings[KeyTimeout]; v != "" {
		if c.Timeout, err = time.ParseDuration(v); err != nil || c.Timeout <= 0 {
			return c, false, fmt.Errorf("%s=%q: 양의 기간이어야 한다", KeyTimeout, v)
		}
	}
	if err := loadDiskLimits(settings, &c); err != nil {
		return c, false, err
	}
	return c, true, nil
}

// loadDiskLimits는 디스크 상한·경고선을 읽는다. 경고선은 상한을 정했을 때만 뜻이 있다.
func loadDiskLimits(settings map[string]string, c *Config) error {
	ratio := func(key string) (float64, error) {
		v, err := strconv.ParseFloat(settings[key], 64)
		if err != nil || v <= 0 || v > 1 {
			return 0, fmt.Errorf("%s=%q: 0 초과 1 이하의 비율이어야 한다", key, settings[key])
		}
		return v, nil
	}
	if settings[KeyDiskMaxUsedRatio] == "" {
		if settings[KeyDiskWarnUsedRatio] != "" {
			return fmt.Errorf("%s는 %s와 함께 쓴다", KeyDiskWarnUsedRatio, KeyDiskMaxUsedRatio)
		}
		return nil
	}
	var err error
	if c.DiskMaxUsedRatio, err = ratio(KeyDiskMaxUsedRatio); err != nil {
		return err
	}
	c.DiskWarnUsedRatio = min(DefaultDiskWarnUsedRatio, c.DiskMaxUsedRatio)
	if settings[KeyDiskWarnUsedRatio] != "" {
		if c.DiskWarnUsedRatio, err = ratio(KeyDiskWarnUsedRatio); err != nil {
			return err
		}
	}
	if c.DiskWarnUsedRatio > c.DiskMaxUsedRatio {
		return fmt.Errorf("%s(%g)가 %s(%g)보다 크다", KeyDiskWarnUsedRatio, c.DiskWarnUsedRatio, KeyDiskMaxUsedRatio, c.DiskMaxUsedRatio)
	}
	return nil
}

// Writer는 store.StoreWriter의 ClickHouse 구현이다.
//
// 동시 호출을 가정하지 않는다(소비자 하나에 goroutine 하나, store-writer.md §3).
// 받은 배치를 그 자리에서 insert하고 버퍼에 들고 있지 않으므로 Write가 OK를 돌려주면 그 배치는
// 지속되었다 — DurableNextOffset = batch.NextOffset.
type Writer struct {
	cfg     Config
	client  *http.Client
	tables  map[string]*table
	layouts map[uint32]*moduleLayout
	// dynamic은 Config.Modules에서 만든 사용자 모듈 모양이다(nil 값 = 그 판에 없다). dynGen 판의 것이다.
	dynamic map[uint32]*moduleLayout
	dynGen  uint64

	bodies     map[*table][]byte // 테이블별 RowBinary 버퍼(재사용)
	counts     map[*table]int
	firstOff   map[*table]uint64
	lastOff    map[*table]uint64
	mapIdx     [9][]int // Map별 필드 인덱스(재사용). 8 = dev_raw. 값은 fields의 인덱스다
	keyBuf     []byte   // 비교 키 Map 본문·키 컬럼 값(재사용)
	keyScratch []byte   // 키 하나(재사용)
	// fields는 지금 쓰는 레코드의 필드 사본이다(재사용). 런너가 커서 모드라 StoredRecord.Fields가 비어 있으므로
	// Cursor()로 한 번 훑어 담는다(store-writer.md §3.1). 레코드 하나 크기만큼만 잡는다(C6 후속).
	// appendRow·appendKeyMaps는 레코드의 Fields 슬라이스를 읽지 않고 이것만 읽는다.
	fields []store.Field

	durable uint64 // 지금까지 지속시킨 끝(받은 마지막 NextOffset)
	// resumeMax는 기동 시 테이블에 이미 들어 있던 가장 큰 journal_offset이다. 커밋된 offset 뒤로
	// 이미 들어간 레코드를 재시작 뒤에 다시 넣지 않으려고 그 범위에서만 존재 여부를 묻는다(README §5).
	resumeMax  uint64
	resumeSeen bool
	resumeGen  string // resumeMax를 구한 세대
	existing   map[uint64]struct{}

	log *slog.Logger
	// lastDiskWarn은 디스크 경고 로그를 마지막으로 남긴 때다(diskguard.go). 경고선 아래로 내려가면 0으로 돌린다.
	lastDiskWarn time.Time
	// diskProbe는 시험이 끼우는 디스크 측정이다. nil이면 ClickHouse에 묻는다.
	diskProbe diskProbe
	// earlyDeleted는 디스크 상한이 보관 기간 안의 날을 지운 횟수다(diskguard.go EarlyDeletedDays, Config.EarlyDeleted). 지표 스레드가 읽는다.
	earlyDeleted *atomic.Uint64
}

// New는 writer를 만든다. 테이블을 만들지 않는다 — EnsureSchema가 한다.
func New(cfg Config) (*Writer, error) {
	tables, err := buildTables()
	if err != nil {
		return nil, err
	}
	layouts, err := buildLayouts(tables)
	if err != nil {
		return nil, err
	}
	if cfg.EarlyDeleted == nil {
		cfg.EarlyDeleted = new(atomic.Uint64)
	}
	w := &Writer{
		earlyDeleted: cfg.EarlyDeleted,
		cfg:          cfg,
		client:       &http.Client{Timeout: cfg.Timeout},
		tables:       tables,
		layouts:      layouts,
		dynamic:      map[uint32]*moduleLayout{},
		bodies:       map[*table][]byte{},
		counts:       map[*table]int{},
		firstOff:     map[*table]uint64{},
		lastOff:      map[*table]uint64{},
		existing:     map[uint64]struct{}{},
		log:          cfg.Logger,
	}
	if w.log == nil {
		w.log = slog.Default()
	}
	return w, nil
}

// Info는 store-writer.md §3 Info다. 같은 배치의 재전송은 insert_deduplication_token으로 거르고,
// 재시작 뒤 겹침은 resumeMax로 거르므로 멱등이다.
func (w *Writer) Info() store.Info {
	return store.Info{Name: Name, Idempotent: true, ReadAfterWrite: true, MaxBatchRecords: maxBatchRecords,
		SupportedStreams: []string{"received"}, UsesFieldCursor: true}
}

// EnsureSchema는 create.sql을 문 하나씩 적용한다(모두 IF NOT EXISTS라 매번 돌려도 된다).
// 문 나누기 규칙은 README §2: '--'로 시작하는 줄을 버리고 ";\n"으로 가른다.
func (w *Writer) EnsureSchema(ctx context.Context, ddl string) error {
	for _, stmt := range splitStatements(ddl) {
		if strings.TrimSpace(stmt) == "" {
			continue
		}
		if _, err := w.do(ctx, url.Values{}, strings.NewReader(stmt)); err != nil {
			return fmt.Errorf("DDL 적용: %w", err)
		}
	}
	return nil
}

// Write는 배치를 카테고리별 테이블에 하나씩 insert한다.
//
// 테이블 하나가 실패하면 RETRY다. 런너가 같은 배치를 다시 주면 이미 들어간 테이블은 같은
// insert_deduplication_token으로 ClickHouse가 거른다(README §5) — 원본과 롤업에 두 번 들어가지 않는다.
func (w *Writer) Write(ctx context.Context, batch *store.RecordBatch) (store.WriteResult, error) {
	if !w.resumeSeen || w.resumeGen != batch.Generation {
		// 재시작 위치는 세대별이다(store-writer.md §4.7). 세대가 바뀌면(이 프로세스 안에서는 생기지 않지만) 다시 구한다.
		if err := w.loadResume(ctx, batch.Stream, batch.Generation); err != nil {
			return store.WriteResult{Status: store.WriteRetry}, err
		}
	}
	if batch.FirstOffset <= w.resumeMax && len(batch.Records) > 0 {
		if err := w.loadExisting(ctx, batch); err != nil {
			return store.WriteResult{Status: store.WriteRetry}, err
		}
	} else {
		clear(w.existing)
	}

	for t := range w.bodies {
		w.bodies[t], w.counts[t] = w.bodies[t][:0], 0
	}
	w.syncModules()
	var rejected []store.RejectedRecord
	written := 0
	stream := []byte(batch.Stream) // 배치마다 한 번. 줄마다 변환하지 않는다
	gen := []byte(batch.Generation)
	for i := range batch.Records {
		rec := &batch.Records[i]
		if _, dup := w.existing[rec.Offset]; dup {
			written++ // 재시작 전에 이미 들어갔다. 지속된 것으로 센다
			continue
		}
		l, ok := w.layouts[rec.ModuleID]
		if !ok {
			l = w.userLayout(rec.ModuleID)
			ok = l != nil
		}
		if !ok {
			rejected = append(rejected, store.RejectedRecord{Offset: rec.Offset, Reason: RejectNoCategory})
			continue
		}
		t := l.table
		if w.counts[t] == 0 {
			w.firstOff[t] = rec.Offset
		}
		w.lastOff[t] = rec.Offset
		w.counts[t]++
		w.bodies[t] = w.appendRow(w.bodies[t], stream, gen, rec, l)
		written++
	}
	for t, body := range w.bodies {
		if w.counts[t] == 0 {
			continue
		}
		if err := w.insert(ctx, t, batch.Stream, batch.Generation, body, w.counts[t]); err != nil {
			return store.WriteResult{Status: store.WriteRetry}, err
		}
	}
	w.durable = batch.NextOffset
	res := store.WriteResult{Status: store.WriteOK, DurableNextOffset: batch.NextOffset, Written: written, Rejected: rejected}
	if len(rejected) > 0 {
		res.Status = store.WritePartial
	}
	return res, nil
}

// syncModules는 판이 바뀌었으면 만든 사용자 모듈 모양을 버린다. 배치마다 한 번 부른다.
func (w *Writer) syncModules() {
	if w.cfg.Modules == nil {
		return
	}
	if g := w.cfg.Modules.Generation(); g != w.dynGen {
		clear(w.dynamic)
		w.dynGen = g
	}
}

// userLayout은 빌드 표에 없는 모듈의 저장 정보다. 지금 판(dynGen)에서 처음 볼 때 한 번 만든다. 없으면 nil.
//
// 모양은 레코드를 쓸 때의 판에서 온다(레코드를 만든 판이 아니다). field_id는 server 대장이 버전 사이에 유지하므로(H11)
// 같은 칸은 같은 이름으로 들어간다. 새 판에서 빠진 칸의 값은 Map에 넣지 못하고 원문(raw)에만 남는다.
func (w *Writer) userLayout(id uint32) *moduleLayout {
	if w.cfg.Modules == nil {
		return nil
	}
	if l, seen := w.dynamic[id]; seen {
		return l
	}
	var l *moduleLayout
	if shape, ok := w.cfg.Modules.Module(id); ok {
		// 원문 테이블은 카테고리 없는 레코드만 받는다. 사용자 모듈이 그 이름을 가질 수 없지만 입력 판을 믿지 않는다.
		if t, ok := w.tables[shape.Category]; ok && shape.Category != RawCategory {
			built, err := newModuleLayout(t, shape.Key, shape.Columns)
			if err == nil {
				l = built
			}
		}
	}
	w.dynamic[id] = l
	return l
}

// Flush는 들고 있는 것이 없으므로 지금까지의 지속 위치를 돌려준다.
func (w *Writer) Flush(context.Context) (store.WriteResult, error) {
	return store.WriteResult{Status: store.WriteOK, DurableNextOffset: w.durable}, nil
}

// Close는 유휴 연결을 닫는다. 들고 있는 데이터가 없다.
func (w *Writer) Close() error {
	w.client.CloseIdleConnections()
	return nil
}

func (w *Writer) appendRow(b, stream, gen []byte, rec *store.StoredRecord, l *moduleLayout) []byte {
	b = putString(b, stream)
	b = putString(b, gen)
	b = putU64(b, rec.Offset)
	b = putI64(b, rec.EventTimeMicros)
	b = putI64(b, rec.RecvTimeMicros)
	b = putU32(b, rec.TenantID)
	b = putU32(b, rec.SiteID)
	b = putU64(b, rec.DeviceID)
	b = putU32(b, rec.DeviceType)
	b = putU32(b, rec.ModuleID)
	b = putU32(b, rec.SchemaVersion)
	b = putU32(b, rec.Flags)
	// expand_index(UInt8, F11): 원문 찾기의 열쇠 — 머리 행 = journal_offset − expand_index(spec/journal/expand.md §4.2).
	// 런너 디코더가 X2를 걸어 0..63이라 바이트 하나에 들어간다.
	b = append(b, byte(rec.ExpandIndex))

	// 필드는 Cursor()로 읽는다(Info.UsesFieldCursor). 아래는 field_id 오름차순 사본(w.fields)을 쓴다.
	w.fields = w.fields[:0]
	for c := rec.Cursor(); c.Next(); {
		w.fields = append(w.fields, *c.Field())
	}
	fields := w.fields

	// 공통·카테고리 컬럼: 레코드 필드와 컬럼 둘 다 field_id 오름차순이라 한 번 훑으며 맞춘다.
	fi := 0
	for _, col := range l.table.fields {
		for fi < len(fields) && fields[fi].ID < col.fieldID {
			fi++
		}
		var f *store.Field
		if fi < len(fields) && fields[fi].ID == col.fieldID {
			f = &fields[fi]
		}
		b = putNullableField(b, col, f)
	}
	// 비교 키 컬럼: 키가 값과 다를 때만 값, 아니면 NULL(F9 README "비교 키"). 다시 한 번 맞춰 훑는다.
	fi = 0
	for _, col := range l.table.fields {
		if col.key == foldNone {
			continue
		}
		for fi < len(fields) && fields[fi].ID < col.fieldID {
			fi++
		}
		var key []byte
		differs := false
		if fi < len(fields) && fields[fi].ID == col.fieldID && fields[fi].Type == store.FieldString {
			w.keyBuf, differs = appendKey(w.keyBuf[:0], col.key, fields[fi].Str)
			key = w.keyBuf
		}
		if differs {
			b = putString(append(b, 0), key)
		} else {
			b = append(b, 1)
		}
	}

	// 장비 고유 필드를 Map별로 나눈 뒤(개수를 먼저 써야 한다) 쓴다.
	for i := range w.mapIdx {
		w.mapIdx[i] = w.mapIdx[i][:0]
	}
	for i := range fields {
		f := &fields[i]
		dc, ok := l.device(f.ID)
		if !ok {
			continue
		}
		if dc.raw {
			if f.Type == store.FieldString {
				w.mapIdx[8] = append(w.mapIdx[8], i)
			}
			continue
		}
		m := deviceMapIndex(f.Type)
		if m < 0 || (f.Type == store.FieldIP && len(f.IP) != 4 && len(f.IP) != 16) {
			continue // 형식 위반 값. raw 칸에 원문이 남아 있다
		}
		w.mapIdx[m] = append(w.mapIdx[m], i)
	}
	for m := range w.mapIdx {
		if m == 8 {
			// 타입별 Map 8개 뒤, dev_raw 앞에 비교 키 Map 둘(columns.json 컬럼 순서).
			b = w.appendKeyMaps(b, l)
		}
		b = appendUvarint(b, uint64(len(w.mapIdx[m])))
		for _, i := range w.mapIdx[m] {
			f := &fields[i]
			dc, _ := l.device(f.ID)
			b = putString(b, dc.name)
			b = putDeviceValue(b, f)
		}
	}
	return putString(b, rec.Raw)
}

// appendKeyMaps는 dev_str_key·dev_str_list_key를 쓴다. 키가 값과 다른 칸만 담는다. 목록은 원소 하나라도 키가
// 다르면 그 칸의 원소 전체 키 목록을 담는다(F9 TableEncoder와 같다).
func (w *Writer) appendKeyMaps(b []byte, l *moduleLayout) []byte {
	// mapIdx는 w.fields(커서로 읽은 사본)의 인덱스다.
	fields := w.fields
	// dev_str_key
	w.keyBuf = w.keyBuf[:0]
	n := 0
	for _, i := range w.mapIdx[0] {
		f := &fields[i]
		dc, _ := l.device(f.ID)
		var differs bool
		if w.keyScratch, differs = appendKey(w.keyScratch[:0], dc.key, f.Str); differs {
			w.keyBuf = putString(putString(w.keyBuf, dc.name), w.keyScratch)
			n++
		}
	}
	b = appendUvarint(b, uint64(n))
	b = append(b, w.keyBuf...)

	// dev_str_list_key
	w.keyBuf = w.keyBuf[:0]
	n = 0
	for _, i := range w.mapIdx[6] {
		f := &fields[i]
		dc, _ := l.device(f.ID)
		changed := false
		for _, s := range f.StrList {
			if _, d := appendKey(w.keyScratch[:0], dc.key, s); d {
				changed = true
				break
			}
		}
		if !changed {
			continue
		}
		w.keyBuf = putString(w.keyBuf, dc.name)
		w.keyBuf = appendUvarint(w.keyBuf, uint64(len(f.StrList)))
		for _, s := range f.StrList {
			var d bool
			if w.keyScratch, d = appendKey(w.keyScratch[:0], dc.key, s); d {
				w.keyBuf = putString(w.keyBuf, w.keyScratch)
			} else {
				w.keyBuf = putString(w.keyBuf, s)
			}
		}
		n++
	}
	b = appendUvarint(b, uint64(n))
	return append(b, w.keyBuf...)
}

func (w *Writer) insert(ctx context.Context, t *table, stream, gen string, body []byte, n int) error {
	q := url.Values{}
	q.Set("query", "INSERT INTO `"+t.name+"` ("+t.insertColumns+") FORMAT RowBinary")
	// README §5: (stream, 세대, 테이블, 첫 offset, 마지막 offset, 건수)로 결정적인 토큰. 세대를 넣어야 새 Journal의 배치가
	// 옛 Journal의 경계·건수가 같은 배치로 걸러지지 않는다(store-writer.md §4.7, C7).
	q.Set("insert_deduplication_token", fmt.Sprintf("%s:%s:%s:%d:%d:%d", stream, gen, t.name, w.firstOff[t], w.lastOff[t], n))
	q.Set("deduplicate_blocks_in_dependent_materialized_views", "1")
	// 원본 저장이 롤업보다 우선이다(H39 PA-4, lead 결정 2026-12-26). 기본값에서는 MV 하나의 오류(형 변환 실패 등)가 INSERT를
	// 실패시키고, 같은 배치를 되풀이해 보내도 같은 오류가 나 저장 소비자가 멈춘다 — 원본 저장까지 선다(공유 ClickHouse 26.10에서
	// 시험해 확인). 오류를 무시하면 원본과 다른 MV는 들어가고 그 MV의 그 블록만 빠진다. 빠진 것은 RollupWatch가 세어
	// 지표·알람(store.rollup_error)으로 알리고, 롤업 재계산(Recompute)으로 원본에서 다시 만든다.
	q.Set("materialized_views_ignore_errors", "1")
	start := time.Now()
	_, err := w.do(ctx, q, bytes.NewReader(body))
	if w.cfg.ObserveInsert != nil {
		w.cfg.ObserveInsert(time.Since(start))
	}
	if err != nil {
		return fmt.Errorf("%s insert(%d건): %w", t.name, n, err)
	}
	return nil
}

// loadResume은 기동 뒤 처음 한 번, 테이블들에 이미 들어 있는 가장 큰 offset을 읽는다.
//
// 세대별로 본다(store-writer.md §4.7·§4.8): 이 배치 세대의 행과 빈 세대 행(이 변경 전 데이터)만 센다. 지운 Journal(다른
// 세대)의 행은 새 Journal의 offset을 가로막지 않는다(C7).
func (w *Writer) loadResume(ctx context.Context, stream, gen string) error {
	var maxOff uint64
	for _, t := range w.tables {
		q := url.Values{}
		q.Set("query", "SELECT max(journal_offset) FROM `"+t.name+"` WHERE journal_stream = {s:String} "+
			"AND journal_generation IN ({g:String}, '')")
		q.Set("param_s", stream)
		q.Set("param_g", gen)
		out, err := w.do(ctx, q, nil)
		if err != nil {
			return fmt.Errorf("재시작 위치 확인: %w", err)
		}
		v, err := strconv.ParseUint(strings.TrimSpace(string(out)), 10, 64)
		if err != nil {
			return fmt.Errorf("재시작 위치 응답을 읽을 수 없다: %w", err)
		}
		maxOff = max(maxOff, v)
	}
	w.resumeMax, w.resumeSeen, w.resumeGen = maxOff, true, gen
	return nil
}

// loadExisting은 배치 범위에서 이미 들어간 offset을 읽는다(journal_offset minmax 인덱스, README §5).
// resumeMax 이하 범위에서만 부르므로 재시작 직후 몇 배치에서만 일어난다.
func (w *Writer) loadExisting(ctx context.Context, batch *store.RecordBatch) error {
	clear(w.existing)
	for _, t := range w.tables {
		q := url.Values{}
		q.Set("query", "SELECT journal_offset FROM `"+t.name+"` WHERE journal_stream = {s:String} "+
			"AND journal_generation IN ({g:String}, '') "+
			"AND journal_offset >= {lo:UInt64} AND journal_offset < {hi:UInt64}")
		q.Set("param_s", batch.Stream)
		q.Set("param_g", batch.Generation)
		q.Set("param_lo", strconv.FormatUint(batch.FirstOffset, 10))
		q.Set("param_hi", strconv.FormatUint(batch.NextOffset, 10))
		out, err := w.do(ctx, q, nil)
		if err != nil {
			return fmt.Errorf("이미 들어간 offset 확인: %w", err)
		}
		for _, line := range strings.Fields(string(out)) {
			if v, err := strconv.ParseUint(line, 10, 64); err == nil {
				w.existing[v] = struct{}{}
			}
		}
	}
	return nil
}

// do는 요청 하나를 보낸다. 자격 증명은 URL이 아니라 헤더로 보낸다(README §2) — 오류 메시지와
// 로그에 URL이 실려도 비밀번호가 따라가지 않는다.
func (w *Writer) do(ctx context.Context, q url.Values, body io.Reader) ([]byte, error) {
	q.Set("database", w.cfg.Database)
	if body == nil {
		body = http.NoBody
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, w.cfg.URL+"/?"+q.Encode(), body)
	if err != nil {
		return nil, err
	}
	if w.cfg.User != "" {
		req.Header.Set("X-ClickHouse-User", w.cfg.User)
		req.Header.Set("X-ClickHouse-Key", w.cfg.Password)
	}
	resp, err := w.client.Do(req)
	if err != nil {
		// 연결 실패·시간 초과·ctx 취소. 런너가 RETRY로 받아 백오프 뒤 같은 배치를 다시 준다.
		return nil, fmt.Errorf("ClickHouse 요청: %w", err)
	}
	defer func() { _ = resp.Body.Close() }() //nolint:errcheck // 응답 본문을 다 읽었다. 닫기 실패로 잃을 것이 없다
	if resp.StatusCode != http.StatusOK {
		msg, _ := io.ReadAll(io.LimitReader(resp.Body, maxErrorBodyBytes)) //nolint:errcheck // 오류 설명용이다
		return nil, fmt.Errorf("ClickHouse HTTP %d: %s", resp.StatusCode, oneLine(msg))
	}
	return io.ReadAll(io.LimitReader(resp.Body, 64<<20))
}

// oneLine은 오류 응답을 로그에 한 줄로 싣는다(줄바꿈 주입 방지, docs/coding-rules.md §3.2).
func oneLine(b []byte) string {
	s := strings.Map(func(r rune) rune {
		if r < 0x20 {
			return ' '
		}
		return r
	}, string(b))
	return strings.TrimSpace(s)
}
