//go:build integration

// 공유 ClickHouse(deploy/compose)의 clips_d에 대한 통합 테스트. 다른 흐름의 DB는 건드리지 않는다.
//
//	go test -tags integration -p 1 ./services/ingest/go/...
//
// -p 1: 이 패키지와 app 패키지의 통합 테스트가 같은 clips_d 테이블을 비우고 쓴다. 패키지를 동시에
// 돌리면 서로의 행을 지운다.
//
// 접속은 환경 변수로 바꿀 수 있다: CLIPS_CH_URL(기본 http://127.0.0.1:18123), CLIPS_CH_USER,
// CLIPS_CH_PASSWORD. 기본 비밀번호는 deploy/compose의 개발용 가짜 값이다.
package clickhouse

import (
	"context"
	"encoding/json"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/life-coding/clips/journal/go/store"
)

// TestDatabase는 통합 테스트 DB다. 기본은 D 흐름의 DB이고, 다른 흐름이 이 패키지를 시험할 때는 CLIPS_CH_TEST_DB로 자기 DB를
// 준다(F11은 clips_f) — 다른 흐름의 DB를 지우지 않는다(AGENTS.md §6).
var TestDatabase = envOr("CLIPS_CH_TEST_DB", "clips_d")

func envOr(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

// itConfig는 통합 테스트의 접속 설정이다.
func itConfig() Config {
	return Config{
		URL:      envOr("CLIPS_CH_URL", "http://127.0.0.1:18123"),
		Database: TestDatabase,
		User:     envOr("CLIPS_CH_USER", "clips_dev"),
		Password: envOr("CLIPS_CH_PASSWORD", "dev-not-a-real-password"),
		Timeout:  30 * time.Second,
	}
}

// resetTestDatabase는 clips_d의 테이블을 지우고 지금 DDL로 다시 만든 뒤 원본·롤업 테이블을 비운다.
func resetTestDatabase(t testing.TB, root string) *Writer {
	t.Helper()
	w, err := New(itConfig())
	if err != nil {
		t.Fatal(err)
	}
	ddl, err := os.ReadFile(filepath.Join(root, "schema", "ddl", "clickhouse", "create.sql"))
	if err != nil {
		t.Fatal(err)
	}
	ctx := context.Background()
	// DDL이 바뀌면 IF NOT EXISTS로는 기존 테이블이 따라가지 않는다(schema/ddl/clickhouse/README.md
	// "DDL이 바뀌었을 때"). clips_d 안에서만 drop.sql로 지우고 다시 만든다.
	drop, err := os.ReadFile(filepath.Join(root, "schema", "ddl", "clickhouse", "drop.sql"))
	if err != nil {
		t.Fatal(err)
	}
	if derr := w.EnsureSchema(ctx, string(drop)); derr != nil {
		t.Fatal(derr)
	}
	if derr := w.EnsureSchema(ctx, string(ddl)); derr != nil {
		t.Fatal(derr)
	}
	var lg struct {
		Tables  []struct{ Name string } `json:"tables"`
		Rollups []struct{ Name string } `json:"rollups"`
	}
	raw, err := os.ReadFile(filepath.Join(root, "schema", "ddl", "clickhouse", "columns.json"))
	if err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal(raw, &lg); err != nil {
		t.Fatal(err)
	}
	for _, tb := range append(lg.Tables, lg.Rollups...) {
		if _, err := w.do(ctx, url.Values{}, strings.NewReader("TRUNCATE TABLE `"+tb.Name+"`")); err != nil {
			t.Fatal(err)
		}
	}
	return w
}

// query는 clips_d에 SELECT를 보내 응답 본문을 돌려준다.
func (w *Writer) query(t testing.TB, sql string) string {
	t.Helper()
	q := url.Values{}
	q.Set("query", sql)
	out, err := w.do(context.Background(), q, nil)
	if err != nil {
		t.Fatalf("%s: %v", sql, err)
	}
	return strings.TrimSpace(string(out))
}

// baseTimeUS는 레코드의 event_time이다. 지금 시각을 쓴다 — 보관 기간(TTL 90~180일)보다 오래된
// event_time은 ttl_only_drop_parts가 바로 지워 버려 테스트가 행을 찾지 못한다.
var baseTimeUS = time.Now().Truncate(time.Second).UnixMicro()

func record(offset uint64, module uint32) store.StoredRecord {
	return store.StoredRecord{
		Offset: offset, EventTimeMicros: baseTimeUS + int64(offset), RecvTimeMicros: baseTimeUS + 1_000_000,
		DeviceType: 1, ModuleID: module, SchemaVersion: 1, Raw: []byte("raw-" + strconv.FormatUint(offset, 10)),
		Fields: []store.Field{
			{ID: 9, Type: store.FieldString, Str: []byte("allow")},             // action
			{ID: 11, Type: store.FieldIP, IP: []byte{192, 0, 2, 25}},           // src_ip
			{ID: 12, Type: store.FieldInt64, Int: 55118},                       // src_port
			{ID: 20, Type: store.FieldInt64, Int: 152},                         // bytes
			{ID: 100001, Type: store.FieldString, Str: []byte("336ec3")},       // host_id (장비 고유)
			{ID: 100003, Type: store.FieldInt64, Int: 7},                       // vs_uid
			{ID: 100118, Type: store.FieldString, Str: []byte("not-a-number")}, // raw.host_id
		},
	}
}

func batchOf(first uint64, recs ...store.StoredRecord) *store.RecordBatch {
	return &store.RecordBatch{Stream: "received", FirstOffset: first, NextOffset: recs[len(recs)-1].Offset + 1, Records: recs}
}

func TestWriteIdempotentAndRejectsNoCategory(t *testing.T) {
	w := resetTestDatabase(t, repoRoot(t))
	ctx := context.Background()

	// module_id 0(카테고리 없는 원문)은 F10부터 log_raw로 간다. 거절은 빌드 표에도 사용자 모듈에도 없는 module_id다.
	b := batchOf(0, record(0, 2101), record(1, 999_999 /* 모르는 모듈 */), record(2, 2101))
	res, err := w.Write(ctx, b)
	if err != nil {
		t.Fatal(err)
	}
	if res.Status != store.WritePartial || len(res.Rejected) != 1 || res.Rejected[0].Offset != 1 ||
		res.Rejected[0].Reason != RejectNoCategory || res.DurableNextOffset != 3 {
		t.Fatalf("카테고리 없는 레코드는 PARTIAL + rejected: %+v", res)
	}
	// 같은 배치 재전송(RETRY 뒤): insert_deduplication_token이 거른다.
	if _, werr := w.Write(ctx, b); werr != nil {
		t.Fatal(werr)
	}
	if got := w.query(t, "SELECT count() FROM log_traffic"); got != "2" {
		t.Fatalf("재전송 뒤 행 %s, 기대 2", got)
	}
	if got := w.query(t, "SELECT sum(event_count) FROM rollup_stats_1m"); got != "2" {
		t.Fatalf("롤업 event_count %s, 기대 2 — MV에도 두 번 들어가면 안 된다", got)
	}

	// 재시작: 새 writer가 경계가 다른 배치(이미 들어간 0·2 + 새 3)를 받는다.
	w2, err := New(itConfig())
	if err != nil {
		t.Fatal(err)
	}
	res, err = w2.Write(ctx, batchOf(0, record(0, 2101), record(2, 2101), record(3, 2101)))
	if err != nil || res.Status != store.WriteOK || res.Written != 3 {
		t.Fatalf("재시작 뒤 쓰기: %+v %v", res, err)
	}
	if got := w.query(t, "SELECT count(), uniqExact(journal_offset) FROM log_traffic FORMAT TSV"); got != "3\t3" {
		t.Fatalf("재시작 뒤 행·고유 offset %q, 기대 3·3", got)
	}

	row := w.query(t, "SELECT action, toString(src_ip), src_port, bytes, isNull(user), dev_str['host_id'], dev_i64['vs_uid'], "+
		"dev_raw['host_id'], raw, toUnixTimestamp64Micro(event_time) FROM log_traffic WHERE journal_offset = 0 FORMAT TSV")
	want := "allow\t::ffff:192.0.2.25\t55118\t152\t1\t336ec3\t7\tnot-a-number\traw-0\t" + strconv.FormatInt(baseTimeUS, 10)
	if row != want {
		t.Fatalf("행 값\n got: %q\nwant: %q", row, want)
	}
}

// TestWriteUserModuleRecord: 실행 중 등록한 사용자 모듈(module_id 10억 이상)의 레코드가 그 카테고리 테이블에 들어가고,
// 장비 고유 칸이 질의 이름으로 Map에 들어간다(H12). 판에서 빠진 모듈은 거절한다.
func TestWriteUserModuleRecord(t *testing.T) {
	const id, base = 1_000_000_001, 1_000_001_000
	src := &fakeModules{gen: 1, modules: map[uint32]ModuleShape{
		id: {Key: "user_1000000001", Category: "traffic", Columns: userColumns(base)},
	}}
	if _, err := resetTestDatabase(t, repoRoot(t)).Write(context.Background(), &store.RecordBatch{Stream: "x"}); err != nil {
		t.Fatal(err)
	}
	cfg := itConfig()
	cfg.Modules = src
	w, err := New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	ctx := context.Background()
	rec := func(off uint64) store.StoredRecord {
		return store.StoredRecord{Offset: off, EventTimeMicros: baseTimeUS, RecvTimeMicros: baseTimeUS, DeviceType: 1000,
			ModuleID: id, SchemaVersion: 1, Raw: []byte("user-" + strconv.FormatUint(off, 10)),
			Fields: []store.Field{
				{ID: 11, Type: store.FieldIP, IP: []byte{192, 0, 2, 7}},                   // src_ip(공통 필드로 옮긴 값)
				{ID: base + 1, Type: store.FieldString, Str: []byte("GW-01")},             // syslog.hostname
				{ID: base + 501, Type: store.FieldString, Str: []byte("not-used-as-raw")}, // raw 칸
			}}
	}
	res, err := w.Write(ctx, batchOf(0, rec(0), rec(1)))
	if err != nil || res.Status != store.WriteOK || res.Written != 2 {
		t.Fatalf("사용자 모듈 쓰기: %+v %v", res, err)
	}
	row := w.query(t, "SELECT module_id, toString(src_ip), dev_str['syslog.hostname'], dev_str_key['syslog.hostname'], "+
		"dev_raw['syslog.hostname'] FROM log_traffic WHERE journal_offset = 0 FORMAT TSV")
	if want := "1000000001\t::ffff:192.0.2.7\tGW-01\tgw-01\tnot-used-as-raw"; row != want {
		t.Fatalf("행 값\n got: %q\nwant: %q", row, want)
	}

	// 로그 유형을 되돌려 판에서 빠지면 그 모듈의 남은 레코드는 거절한다(들어갈 칸 표가 없다).
	src.gen = 2
	delete(src.modules, id)
	res, err = w.Write(ctx, batchOf(2, rec(2)))
	if err != nil || res.Status != store.WritePartial || len(res.Rejected) != 1 || res.Rejected[0].Reason != RejectNoCategory {
		t.Fatalf("빠진 모듈은 거절: %+v %v", res, err)
	}
}

// TestGenerationIdempotency는 멱등 키 (stream, generation, offset)를 본다(store-writer.md §4.1·§4.7·§4.8, C7):
//   - 새 세대(Journal을 다시 만들었다)의 레코드는 옛 세대의 같은 offset 행이 있어도 들어간다 — 재시작 위치 조회, 이미 넣은
//     offset 조회, insert_deduplication_token 모두 세대별이다.
//   - 같은 세대의 재전송은 여전히 걸러진다.
//   - 빈 세대 행(이 변경 전 데이터)은 어느 세대의 배치에서도 "이미 넣음"이다(이행 규칙).
func TestGenerationIdempotency(t *testing.T) {
	w := resetTestDatabase(t, repoRoot(t))
	ctx := context.Background()
	write := func(w *Writer, gen string, recs ...store.StoredRecord) {
		t.Helper()
		b := batchOf(recs[0].Offset, recs...)
		b.Generation = gen
		if _, err := w.Write(ctx, b); err != nil {
			t.Fatal(err)
		}
	}
	fresh := func() *Writer { // 재기동: 재시작 위치를 다시 구한다
		t.Helper()
		nw, err := New(itConfig())
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = nw.Close() })
		return nw
	}
	const genA, genB = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
	write(w, genA, record(0, 2101), record(1, 2101), record(2, 2101))
	// 같은 세대 재기동 + 재전송: 걸러진다.
	write(fresh(), genA, record(0, 2101), record(1, 2101), record(2, 2101))
	// 새 Journal(세대 B)이 offset 0부터 다시: 모두 들어간다. 같은 경계·건수라 토큰에 세대가 없으면 ClickHouse가 블록을 버린다.
	write(fresh(), genB, record(0, 2101), record(1, 2101), record(2, 2101))
	if got := w.query(t, "SELECT count(), uniqExact(journal_generation, journal_offset) FROM log_traffic FORMAT TSV"); got != "6\t6" {
		t.Fatalf("세대 A·B 행 %q, 기대 6·6 — 새 세대의 레코드가 빠졌다", got)
	}
	// 이행 규칙: 빈 세대 행(offset 10)은 세대 C 배치의 offset 10을 가로막는다. offset 11은 들어간다.
	write(fresh(), "", record(10, 2101))
	write(fresh(), "cccccccccccccccccccccccccccccccc", record(10, 2101), record(11, 2101))
	if got := w.query(t, "SELECT groupArray(journal_generation) FROM (SELECT journal_generation FROM log_traffic "+
		"WHERE journal_offset >= 10 ORDER BY journal_offset)"); got != "['','cccccccccccccccccccccccccccccccc']" {
		t.Fatalf("이행 규칙: %s", got)
	}
}

// TestRawCleanerDeletesReprocessedRaw: 재처리한 줄의 원문 행(log_raw)만 Journal 위치로 지운다(H13). 저장 소비자가 재처리
// 레코드 뒤까지 커밋하기 전에는 지우지 않고, 원문이 다른 행·다른 장비의 행은 남긴다.
func TestRawCleanerDeletesReprocessedRaw(t *testing.T) {
	w := resetTestDatabase(t, repoRoot(t))
	ctx := context.Background()
	raw := func(off uint64, dev uint64, recv int64, body string) store.StoredRecord {
		return store.StoredRecord{Offset: off, EventTimeMicros: recv, RecvTimeMicros: recv, DeviceID: dev, DeviceType: 1000,
			ModuleID: 0, SchemaVersion: 1, Raw: []byte(body)}
	}
	t0 := baseTimeUS
	recs := []store.StoredRecord{
		raw(0, 7, t0, "line\tone"), raw(1, 7, t0+1, "line two"), raw(2, 7, t0+2, "kept: not reprocessed"),
		raw(3, 8, t0, "line\tone"), // 다른 장비, 같은 시각·원문
	}
	if res, err := w.Write(ctx, batchOf(0, recs...)); err != nil || res.Status != store.WriteOK {
		t.Fatalf("원문 쓰기: %+v %v", res, err)
	}
	var committed uint64 = 4
	c := NewRawCleaner(w, func() uint64 { return committed }, nil)
	c.Add(RawCleanup{Stream: "received", After: 10, Lines: []RawLine{
		{DeviceID: 7, RecvUS: t0, Raw: []byte("line\tone")},
		{DeviceID: 7, RecvUS: t0 + 1, Raw: []byte("line two")},
		{DeviceID: 7, RecvUS: t0 + 2, Raw: []byte("different raw")}, // 원문이 다르면 지우지 않는다
	}})
	c.RunOnce(ctx)
	if c.Pending() != 1 || c.Deleted.Load() != 0 {
		t.Fatal("재처리 레코드(After 10)가 커밋되기 전에는 지우지 않는다")
	}
	committed = 10
	c.RunOnce(ctx)
	if c.Pending() != 0 || c.Deleted.Load() != 2 || c.Missed.Load() != 1 {
		t.Fatalf("지움 %d, 못 찾음 %d, 남은 일 %d", c.Deleted.Load(), c.Missed.Load(), c.Pending())
	}
	got := w.query(t, "SELECT groupArray(journal_offset) FROM (SELECT journal_offset FROM log_raw ORDER BY journal_offset)")
	if got != "[2,3]" {
		t.Fatalf("남은 원문 행 %s, 기대 [2,3]", got)
	}
}

// TestWriteExpandIndex: 펼친 카운터 레코드(F11, spec/journal/expand.md §6)의 expand_index가 log_metrics에 들어가고,
// journal_offset − expand_index로 머리(원문)를 찾으며, counter 롤업이 레코드를 한 번씩만 더한다.
func TestWriteExpandIndex(t *testing.T) {
	w := resetTestDatabase(t, repoRoot(t))
	ctx := context.Background()
	const bridgePort = 3014
	var recs []store.StoredRecord
	for line := uint64(0); line < 2; line++ {
		for k := uint32(0); k < 3; k++ {
			offset := line*3 + uint64(k)
			rec := store.StoredRecord{
				Offset: offset, EventTimeMicros: baseTimeUS, RecvTimeMicros: baseTimeUS, DeviceID: 9, DeviceType: 3,
				ModuleID: bridgePort, SchemaVersion: 1, ExpandIndex: k, ExpandCount: 3,
				Fields: []store.Field{
					{ID: 8, Type: store.FieldString, Str: []byte("metrics")},              // category
					{ID: 17, Type: store.FieldInt64, Int: 6},                              // proto
					{ID: 20, Type: store.FieldInt64, Int: int64(100*line + 10*uint64(k))}, // bytes
					{ID: 7005, Type: store.FieldString, Str: []byte("zone-a")},            // stat_zone
					{ID: 7009, Type: store.FieldBool, Bool: false},                        // summary
				},
			}
			if k == 0 {
				rec.Raw = []byte("line-" + strconv.FormatUint(line, 10)) // 원문은 머리에만(expand.md §3.1)
			}
			recs = append(recs, rec)
		}
	}
	res, err := w.Write(ctx, batchOf(0, recs...))
	if err != nil || res.Status != store.WriteOK || res.Written != len(recs) {
		t.Fatalf("쓰기: %+v %v", res, err)
	}
	if got := w.query(t, "SELECT groupArray(expand_index) FROM (SELECT expand_index FROM log_metrics ORDER BY journal_offset)"); got != "[0,1,2,0,1,2]" {
		t.Fatalf("expand_index %s", got)
	}
	got := w.query(t, "SELECT groupArray(h.raw) FROM (SELECT * FROM log_metrics ORDER BY journal_offset) AS r "+
		"JOIN log_metrics AS h ON h.journal_generation = r.journal_generation AND h.journal_offset = r.journal_offset - r.expand_index")
	if got != "['line-0','line-0','line-0','line-1','line-1','line-1']" {
		t.Fatalf("머리 원문 %s", got)
	}
	if got := w.query(t, "SELECT sum(event_count), sum(sum_bytes) FROM rollup_counter_1m FORMAT TSV"); got != "6\t360" {
		t.Fatalf("counter 롤업 %q, 기대 6·360", got)
	}
	if got := w.query(t, "SELECT count() FROM rollup_stats_1m"); got != "0" {
		t.Fatalf("이벤트 롤업에 카운터 레코드 %s건", got)
	}
}
