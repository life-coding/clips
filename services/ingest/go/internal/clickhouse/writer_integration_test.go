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

// TestDatabase는 D 흐름의 통합 테스트 DB다 (AGENTS.md §6).
const TestDatabase = "clips_d"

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

	b := batchOf(0, record(0, 2101), record(1, 0 /* 파싱 실패 */), record(2, 2101))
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

// TestWriteStoresEqualityKeysAndQueryNames는 F9 후속 2의 DDL을 따르는지 본다: ci 문자열·country의 비교 키를
// 값과 다를 때만 저장하고, 장비 칸 Map 키는 질의 이름(겹치는 칸은 dev.<이름>, A5)이다.
func TestWriteStoresEqualityKeysAndQueryNames(t *testing.T) {
	w := resetTestDatabase(t, repoRoot(t))
	ctx := context.Background()
	rec := record(0, 2101)
	rec.Fields = []store.Field{
		{ID: 9, Type: store.FieldString, Str: []byte("Allow")},       // action: ci, 키 "allow"
		{ID: 13, Type: store.FieldString, Str: []byte("cn")},         // src_country: cs + upper_ascii, 키 "CN"
		{ID: 18, Type: store.FieldString, Str: []byte("user1")},      // user: ci, 이미 소문자라 키 없음
		{ID: 22, Type: store.FieldString, Str: []byte("Sess-A")},     // session_id: cs, 키 컬럼 없음
		{ID: 100001, Type: store.FieldString, Str: []byte("Kelvin")}, // host_id: ci, Kelvin 기호 → "kelvin"
		{ID: 100067, Type: store.FieldInt64, Int: 2},                 // direction → dev.direction (A5)
	}
	if _, err := w.Write(ctx, batchOf(0, rec)); err != nil {
		t.Fatal(err)
	}
	got := w.query(t, "SELECT action__key, src_country__key, isNull(user__key), "+
		"dev_str_key['host_id'], dev_i64['dev.direction'], mapContains(dev_i64, 'direction') FROM log_traffic FORMAT TSVRaw")
	if want := "allow\tCN\t1\tkelvin\t2\t0"; got != want {
		t.Fatalf("저장된 키·Map 키 %q, 기대 %q", got, want)
	}
	if got := w.query(t, "SELECT count() FROM system.columns WHERE database = currentDatabase() "+
		"AND table = 'log_traffic' AND name = 'session_id__key'"); got != "0" {
		t.Fatalf("cs 식별자에는 키 컬럼이 없어야 한다: %s", got)
	}
}
