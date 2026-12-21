// 저장소 디스크 상한(ST-K5, D7 할 일 2): 볼륨 사용률이 경고선을 넘으면 경고하고, 상한에 닿으면 가장 오래된 일 파티션부터
// 지운다. 수신은 멈추지 않는다 — 지우는 쪽이 공간을 만든다. 기간 기준 삭제는 테이블 TTL이 따로 한다(README §3).
//
// 런너가 ApplyRetention을 주기(기본 1분)마다 부른다(store-writer.md §6). 한 번에 파티션 하나(하루치)만 지우고 More로 다시
// 부르게 한다(§6.4 중단 가능).
package clickhouse

import (
	"context"
	"fmt"
	"net/url"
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
	if err := w.dropPartition(ctx, part); err != nil {
		return store.RetentionResult{}, err
	}
	w.log.Warn("저장소 디스크 상한에 닿아 가장 오래된 날의 로그를 지웠다", "partition", part, "rows", rows, "bytes", bytes,
		"used_ratio", st.UsedRatio, "max_ratio", w.cfg.DiskMaxUsedRatio)
	return store.RetentionResult{DeletedRecords: rows, DeletedBytes: bytes, More: true}, nil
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
