// 저장소 디스크 상한(ST-K5, D7 할 일 2): 볼륨 사용률이 경고선을 넘으면 경고하고, 상한에 닿으면 가장 오래된 일 파티션부터
// 지운다. 수신은 멈추지 않는다 — 지우는 쪽이 공간을 만든다. 기간 기준 삭제는 테이블 TTL이 따로 한다(README §3).
//
// 런너가 ApplyRetention을 주기(기본 1분)마다 부른다(store-writer.md §6). 한 번에 파티션 하나(하루치)만 지우고 More로 다시
// 부르게 한다(§6.4 중단 가능).
//
// 상한이 지우는 날이 어느 표의 보관 기간(표 TTL) 안이면 "보관 기간보다 일찍 지웠다"로 센다(FX11, 지표
// io.store_retention_early_deleted_days_total → 알람 store.retention_early_delete). 고객이 아는 보관 기간과 실제가 달라진 것을
// 조용히 넘기지 않으려는 것이다. 보관 기간은 화면에서 바뀌므로(system.yaml §7) 빌드 표가 아니라 지금 표의 TTL을 읽는다.
package clickhouse

import (
	"context"
	"fmt"
	"net/url"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/life-coding/clips/journal/go/store"
)

// DefaultDiskWarnUsedRatio는 경고선의 기본값이다. mvp-gap/a-datapath.md ST-K5 "상한 전 단계 경고(80%)".
const DefaultDiskWarnUsedRatio = 0.8

// diskWarnRepeat는 경고선 위에 머무는 동안 경고 로그를 다시 남기는 간격이다. 런너가 1분마다 부르므로 매번 남기면 로그가 넘친다.
const diskWarnRepeat = 10 * time.Minute

// partitionIDLen은 일 파티션 ID(toYYYYMMDD) 길이다(schema/ddl/clickhouse/create.sql PARTITION BY).
const partitionIDLen = 8

// DiskStatus는 저장소 디스크 상태 한 번의 측정이다(지표 io.store_disk_*로 나간다).
type DiskStatus struct {
	// UsedBytes는 이 DB의 활성 part가 차지하는 바이트다(io.store_disk_used_bytes).
	UsedBytes uint64
	// TotalBytes·FreeBytes는 저장소 볼륨의 크기와 남은 공간이다(io.store_disk_total_bytes·free_bytes).
	TotalBytes uint64
	FreeBytes  uint64
	// PendingDeleteBytes는 이미 지웠지만(비활성 part) 아직 디스크에서 치우지 않은 바이트다. ClickHouse는 지운 part를
	// 바로 치우지 않는다 — 사용률 계산에서 빼야 하루치를 지운 직후 또 지우지 않는다.
	PendingDeleteBytes uint64
	// UsedRatio는 (전체 − 남은 공간 − 치울 예정) ÷ 전체다. 상한·경고선과 비교하는 값이다.
	UsedRatio float64
	// Warning은 UsedRatio가 경고선 이상이라는 뜻이다(지우기 전 경고).
	Warning bool
}

// diskProbe는 디스크 상태를 잰다. 시험이 볼륨 사용률을 바꿔 끼울 수 있게 함수로 둔다.
type diskProbe func(ctx context.Context) (DiskStatus, error)

// ttlDaysPattern은 표 정의(system.tables.engine_full)에서 보관 일수를 읽는다. ClickHouse는 `INTERVAL n DAY`를
// `toIntervalDay(n)`으로 고쳐 적는다 — 둘 다 받는다.
var ttlDaysPattern = regexp.MustCompile(`toIntervalDay\((\d+)\)|INTERVAL (\d+) DAY`)

// partitionTable은 지울 파티션이 있는 원본 표 하나다: 그 파티션의 행 수와 표의 지금 보관 일수.
type partitionTable struct {
	name string
	rows uint64
	// ttlDays는 표 TTL의 일수다. 0이면 TTL이 없다(무기한 보관) — 그 표의 행을 지우면 언제나 이르다.
	ttlDays int
}

// EarlyDeletedDays는 이 프로세스가 뜬 뒤 디스크 상한이 보관 기간 안의 날을 지운 횟수(일 파티션 수)다
// (io.store_retention_early_deleted_days_total). 상한을 쓰지 않으면 ok가 거짓이다 — 지표는 null이다.
// 런너 스레드가 쓰고 지표 스레드가 읽는다(원자 값).
func (w *Writer) EarlyDeletedDays() (n uint64, ok bool) {
	if w.cfg.DiskMaxUsedRatio == 0 {
		return 0, false
	}
	return w.earlyDeleted.Load(), true
}

// deletesEarly는 day(UTC 날, 일 파티션)를 지우면 보관 기간 안의 행을 지우는지 본다. 보관 n일 표는 오늘 − n일 날까지 행이
// 남아 있어야 한다(TTL은 event_time + n일이 지난 행을 지운다 — 그 날은 일부가 아직 기간 안이다). 그보다 오래된 날은 기간이 이미
// 지났고 TTL 병합을 기다리던 것이라 이르지 않다.
//
// 돌려주는 것은 이르게 지우는 표 이름이다(정렬). 행이 없는 표는 보지 않는다.
func deletesEarly(day, today time.Time, tables []partitionTable) []string {
	var early []string
	for _, t := range tables {
		if t.rows == 0 {
			continue
		}
		if t.ttlDays == 0 || !day.Before(today.AddDate(0, 0, -t.ttlDays)) {
			early = append(early, t.name)
		}
	}
	slices.Sort(early)
	return early
}

// ApplyRetention은 디스크 상한(Config.DiskMaxUsedRatio)을 지킨다. 상한을 설정하지 않았으면 할 일이 없다 — 기간 기준 삭제는
// 테이블 TTL(ttl_only_drop_parts)이 event_time 기준으로 한다(README §3, store-writer.md §6.1).
//
// 사용률이 상한 이상이면 오늘(UTC)보다 오래된 일 파티션 중 가장 오래된 하나를 모든 원본 테이블에서 지우고 More=true를 돌려준다
// — 런너가 바로 다시 불러 다시 잰다. 오늘 파티션은 지우지 않는다: 지금 쓰는 데이터를 지우면 방금 저장한 로그가 사라진다.
// 롤업 테이블은 지우지 않는다(작고, 원본이 지워진 뒤에도 통계를 남긴다).
//
// 오류: 디스크 상태를 읽지 못하거나 DROP이 실패하면 오류다. 런너는 세고 다음 주기에 다시 부른다(offset과 무관).
func (w *Writer) ApplyRetention(ctx context.Context, now time.Time) (store.RetentionResult, error) {
	if w.cfg.DiskMaxUsedRatio == 0 {
		return store.RetentionResult{}, nil
	}
	st, err := w.probe(ctx)
	if err != nil {
		return store.RetentionResult{}, fmt.Errorf("저장소 디스크 사용률 확인: %w", err)
	}
	st.Warning = st.UsedRatio >= w.cfg.DiskWarnUsedRatio
	if w.cfg.ObserveDisk != nil {
		w.cfg.ObserveDisk(st)
	}
	if !st.Warning {
		w.lastDiskWarn = time.Time{}
		return store.RetentionResult{}, nil
	}
	over := st.UsedRatio >= w.cfg.DiskMaxUsedRatio
	if !over && now.Sub(w.lastDiskWarn) >= diskWarnRepeat {
		w.lastDiskWarn = now
		w.log.Warn("저장소 디스크 사용률이 경고선을 넘었다. 상한에 닿으면 가장 오래된 날의 로그부터 지운다",
			"used_ratio", st.UsedRatio, "warn_ratio", w.cfg.DiskWarnUsedRatio, "max_ratio", w.cfg.DiskMaxUsedRatio,
			"free_bytes", st.FreeBytes, "total_bytes", st.TotalBytes)
	}
	if !over {
		return store.RetentionResult{}, nil
	}
	today := now.UTC().Format("20060102")
	part, rows, bytes, found, err := w.oldestPartition(ctx, today)
	if err != nil {
		return store.RetentionResult{}, err
	}
	if !found {
		w.log.Error("저장소 디스크가 상한을 넘었는데 지울 지난 날 파티션이 없다 — 오늘 데이터만 남았다. 디스크를 늘리거나 상한을 조정한다",
			"used_ratio", st.UsedRatio, "max_ratio", w.cfg.DiskMaxUsedRatio)
		return store.RetentionResult{}, nil
	}
	// 지우기 전에 본다 — 지운 뒤에는 그 파티션에 어느 표의 행이 있었는지 알 수 없다.
	early, earlyErr := w.earlyTables(ctx, part, now)
	if err := w.dropPartition(ctx, part); err != nil {
		return store.RetentionResult{}, err
	}
	switch {
	case earlyErr != nil:
		// 보관 기간 안이었는지 모른다. 알람이 조용히 빠지지 않게 이르게 지운 것으로 센다(공간 확보가 먼저라 지우기는 했다).
		w.earlyDeleted.Add(1)
		w.log.Error("저장소 디스크 상한에 닿아 가장 오래된 날의 로그를 지웠다. 보관 기간 안이었는지 확인하지 못해 보관 기간보다 일찍 지운 것으로 센다",
			"partition", part, "rows", rows, "bytes", bytes, "used_ratio", st.UsedRatio, "max_ratio", w.cfg.DiskMaxUsedRatio,
			"err", earlyErr)
	case len(early) > 0:
		w.earlyDeleted.Add(1)
		w.log.Error("저장소 디스크 상한에 닿아 보관 기간이 지나지 않은 날의 로그를 지웠다. 디스크를 늘리거나 보관 기간을 줄인다",
			"partition", part, "rows", rows, "bytes", bytes, "tables", strings.Join(early, ","),
			"used_ratio", st.UsedRatio, "max_ratio", w.cfg.DiskMaxUsedRatio)
	default:
		w.log.Warn("저장소 디스크 상한에 닿아 가장 오래된 날의 로그를 지웠다(보관 기간이 이미 지난 날)", "partition", part,
			"rows", rows, "bytes", bytes, "used_ratio", st.UsedRatio, "max_ratio", w.cfg.DiskMaxUsedRatio)
	}
	return store.RetentionResult{DeletedRecords: rows, DeletedBytes: bytes, More: true}, nil
}

// earlyTables는 파티션 part를 지우면 보관 기간 안의 행을 지우는 원본 표를 찾는다(deletesEarly). 표의 지금 TTL을 읽는다.
func (w *Writer) earlyTables(ctx context.Context, part string, now time.Time) ([]string, error) {
	day, err := time.Parse("20060102", part)
	if err != nil {
		return nil, fmt.Errorf("파티션 날 %q: %w", part, err)
	}
	q := url.Values{}
	q.Set("query", "SELECT p.table, sum(p.rows), any(t.engine_full) FROM system.parts AS p "+
		"INNER JOIN system.tables AS t ON t.database = p.database AND t.name = p.table "+
		"WHERE p.database = currentDatabase() AND p.active AND p.partition_id = {part:String} "+
		"AND p.table IN {tables:Array(String)} GROUP BY p.table FORMAT TSV")
	q.Set("param_part", part)
	q.Set("param_tables", w.tableNamesParam())
	out, err := w.do(ctx, q, nil)
	if err != nil {
		return nil, fmt.Errorf("파티션 표의 보관 기간 읽기: %w", err)
	}
	tables, err := parsePartitionTables(string(out))
	if err != nil {
		return nil, err
	}
	today := now.UTC().Truncate(24 * time.Hour)
	return deletesEarly(day, today, tables), nil
}

// parsePartitionTables는 earlyTables 질의의 TSV(표 이름, 행 수, 표 정의)를 읽는다. 표 정의에 TTL이 없으면 ttlDays 0(무기한)이다.
func parsePartitionTables(out string) ([]partitionTable, error) {
	var tables []partitionTable
	for line := range strings.SplitSeq(strings.TrimRight(out, "\n"), "\n") {
		if line == "" {
			continue
		}
		cells := strings.SplitN(line, "\t", 3)
		if len(cells) != 3 {
			return nil, fmt.Errorf("파티션 표 응답을 읽을 수 없다(칸 %d개)", len(cells))
		}
		rows, err := strconv.ParseUint(cells[1], 10, 64)
		if err != nil {
			return nil, fmt.Errorf("파티션 표 행 수: %w", err)
		}
		t := partitionTable{name: cells[0], rows: rows}
		if m := ttlDaysPattern.FindStringSubmatch(cells[2]); m != nil {
			n := m[1]
			if n == "" {
				n = m[2]
			}
			if t.ttlDays, err = strconv.Atoi(n); err != nil || t.ttlDays <= 0 {
				return nil, fmt.Errorf("%s 보관 일수 %q를 읽을 수 없다", t.name, n)
			}
		}
		tables = append(tables, t)
	}
	return tables, nil
}

// probe는 디스크 상태를 잰다. 시험이 diskProbe를 끼웠으면 그것을 쓴다.
func (w *Writer) probe(ctx context.Context) (DiskStatus, error) {
	if w.diskProbe != nil {
		return w.diskProbe(ctx)
	}
	return w.measureDisk(ctx)
}

// measureDisk는 ClickHouse에 저장소 디스크 상태를 묻는다.
//
// 볼륨은 'default' 디스크다. 저장 정책으로 여러 디스크에 나눠 두는 구성은 v0에서 다루지 않는다(제품 DDL이 저장 정책을 쓰지 않는다).
func (w *Writer) measureDisk(ctx context.Context) (DiskStatus, error) {
	q := url.Values{}
	q.Set("query", "SELECT "+
		"(SELECT sum(bytes_on_disk) FROM system.parts WHERE database = currentDatabase() AND active), "+
		"(SELECT sum(bytes_on_disk) FROM system.parts WHERE database = currentDatabase() AND NOT active), "+
		"free_space, total_space FROM system.disks WHERE name = 'default' FORMAT TSV")
	out, err := w.do(ctx, q, nil)
	if err != nil {
		return DiskStatus{}, err
	}
	f := strings.Fields(string(out))
	if len(f) != 4 {
		return DiskStatus{}, fmt.Errorf("디스크 상태 응답을 읽을 수 없다(칸 %d개)", len(f))
	}
	var v [4]uint64
	for i := range v {
		if v[i], err = strconv.ParseUint(f[i], 10, 64); err != nil {
			return DiskStatus{}, fmt.Errorf("디스크 상태 응답을 읽을 수 없다: %w", err)
		}
	}
	return diskStatusOf(v[0], v[1], v[2], v[3]), nil
}

// diskStatusOf는 측정값에서 사용률을 계산한다. 전체가 0이면(모르는 볼륨) 사용률 0으로 본다 — 지우지 않는 쪽이 안전하다.
func diskStatusOf(used, pending, free, total uint64) DiskStatus {
	st := DiskStatus{UsedBytes: used, PendingDeleteBytes: pending, FreeBytes: free, TotalBytes: total}
	if total == 0 || free >= total {
		return st
	}
	occupied := total - free
	occupied -= min(occupied, pending)
	st.UsedRatio = float64(occupied) / float64(total)
	return st
}

// oldestPartition은 원본 테이블들에서 today보다 오래된 가장 오래된 일 파티션과 그 행·바이트 합을 찾는다.
func (w *Writer) oldestPartition(ctx context.Context, today string) (part string, rows, bytes uint64, found bool, err error) {
	q := url.Values{}
	q.Set("query", "SELECT partition_id, sum(rows), sum(bytes_on_disk) FROM system.parts "+
		"WHERE database = currentDatabase() AND active AND table IN {tables:Array(String)} "+
		"AND length(partition_id) = {idlen:UInt8} AND partition_id < {today:String} "+
		"GROUP BY partition_id ORDER BY partition_id LIMIT 1 FORMAT TSV")
	q.Set("param_tables", w.tableNamesParam())
	q.Set("param_idlen", strconv.Itoa(partitionIDLen))
	q.Set("param_today", today)
	out, err := w.do(ctx, q, nil)
	if err != nil {
		return "", 0, 0, false, fmt.Errorf("가장 오래된 파티션 찾기: %w", err)
	}
	f := strings.Fields(string(out))
	if len(f) == 0 {
		return "", 0, 0, false, nil
	}
	if len(f) != 3 || !isPartitionID(f[0]) {
		return "", 0, 0, false, fmt.Errorf("파티션 응답을 읽을 수 없다(칸 %d개)", len(f))
	}
	if rows, err = strconv.ParseUint(f[1], 10, 64); err != nil {
		return "", 0, 0, false, fmt.Errorf("파티션 행 수: %w", err)
	}
	if bytes, err = strconv.ParseUint(f[2], 10, 64); err != nil {
		return "", 0, 0, false, fmt.Errorf("파티션 바이트: %w", err)
	}
	return f[0], rows, bytes, true, nil
}

// dropPartition은 모든 원본 테이블에서 파티션 하나를 지운다. 그 파티션이 없는 테이블에서는 아무 일도 하지 않는다(ClickHouse 동작).
//
// ALTER는 파라미터를 받지 않아 문을 조립한다. 테이블 이름은 빌드 표(허용 목록)에서, 파티션 ID는 숫자 8자리로 검증한 것만 쓴다
// (docs/coding-rules.md §3.2). max_partition_size_to_drop=0: 서버 기본(50 GB)보다 큰 하루치도 지운다 — 상한을 지키는 것이 목적이다.
func (w *Writer) dropPartition(ctx context.Context, part string) error {
	if !isPartitionID(part) {
		return fmt.Errorf("파티션 ID %q가 일 파티션 형식이 아니다", part)
	}
	for _, name := range w.tableNames() {
		q := url.Values{}
		q.Set("max_partition_size_to_drop", "0")
		if _, err := w.do(ctx, q, strings.NewReader("ALTER TABLE `"+name+"` DROP PARTITION ID '"+part+"'")); err != nil {
			return fmt.Errorf("%s 파티션 %s 지우기: %w", name, part, err)
		}
	}
	return nil
}

// isPartitionID는 일 파티션 ID(숫자 8자리)인지 본다.
func isPartitionID(s string) bool {
	if len(s) != partitionIDLen {
		return false
	}
	for i := range len(s) {
		if s[i] < '0' || s[i] > '9' {
			return false
		}
	}
	return true
}

// tableNames는 원본 테이블 이름이다(정렬, 빌드 표에서 온다).
func (w *Writer) tableNames() []string {
	names := make([]string, 0, len(w.tables))
	for _, t := range w.tables {
		names = append(names, t.name)
	}
	slices.Sort(names)
	return names
}

// tableNamesParam은 tableNames를 ClickHouse Array(String) 파라미터 문법으로 쓴다. 이름은 허용 목록이라 따옴표가 없다.
func (w *Writer) tableNamesParam() string {
	names := w.tableNames()
	for i, n := range names {
		names[i] = "'" + n + "'"
	}
	return "[" + strings.Join(names, ",") + "]"
}
