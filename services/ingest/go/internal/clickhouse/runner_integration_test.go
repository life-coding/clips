//go:build integration

// 실제 런너(커서 모드)를 거쳐 비교 키·dev.* 값이 저장되는지 본다. clips_d만 쓴다.
//
//	go test -tags integration -p 1 ./services/ingest/go/...
package clickhouse

import (
	"context"
	"log/slog"
	"path/filepath"
	"testing"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/journal/go/format"
	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"github.com/life-coding/clips/journal/go/store"
)

// TestRunnerCursorModeStoresKeysAndQueryNames는 Journal → store.Runner → Writer 전 구간을 돈다.
//
// 왜 런너를 거치는가: 이 writer는 Info.UsesFieldCursor를 신고하므로 런너는 StoredRecord.Fields를 비워서 준다
// (C6 후속). 손으로 만든 레코드는 Fields가 차 있어 이 길을 시험하지 못한다 — Fields를 읽는 코드가 남아 있으면
// 값이 조용히 빠지는데, 그것을 여기서만 잡을 수 있다.
func TestRunnerCursorModeStoresKeysAndQueryNames(t *testing.T) {
	w := resetTestDatabase(t, repoRoot(t))
	if !w.Info().UsesFieldCursor {
		t.Fatal("writer가 커서 모드를 신고하지 않는다 — 이 테스트의 전제가 깨졌다")
	}
	jcfg := journal.Config{
		Root:              filepath.Join(t.TempDir(), "primary"),
		Stream:            format.StreamReceived,
		Mode:              journal.ModeDurable,
		SegmentBytes:      1 << 20,
		BlockBytes:        format.MinBlockBytes,
		MaxRecordBytes:    64 << 10,
		WriteAlignBytes:   format.DefaultWriteAlignBytes,
		Compression:       format.CompressionLZ4,
		CommitInterval:    time.Hour,
		RetentionInterval: time.Hour,
		PollInterval:      5 * time.Millisecond,
		Logger:            slog.New(slog.DiscardHandler),
	}
	jw, err := journal.OpenWriter(jcfg)
	if err != nil {
		t.Fatal(err)
	}
	str := func(id uint32, v string) *journal.Field {
		return &journal.Field{FieldId: id, Value: &journalv1alpha1.Field_Str{Str: v}}
	}
	records := []*journal.Record{
		{ // NGFW(XTG) traffic_allow
			EventTimeUs: baseTimeUS, RecvTimeUs: baseTimeUS + 1, DeviceType: 1, ModuleId: 2101, SchemaVersion: 1,
			Raw: []byte("raw-0"),
			Fields: []*journal.Field{
				str(9, "Allow"),       // action: ci → 키 "allow"
				str(13, "cn"),         // src_country: cs + upper_ascii → 키 "CN"
				str(22, "Sess-A"),     // session_id: cs → 키 컬럼 없음, 값 그대로
				str(100001, "Kelvin"), // host_id: ci, Kelvin 기호 → "kelvin"
				{FieldId: 100067, Value: &journalv1alpha1.Field_I64{I64: 2}}, // direction → dev.direction (A5)
			},
		},
		{ // IPS(AIPS) event
			EventTimeUs: baseTimeUS + 1, RecvTimeUs: baseTimeUS + 2, DeviceType: 5, ModuleId: 1000004, SchemaVersion: 1,
			Raw: []byte("raw-1"),
			Fields: []*journal.Field{
				str(109001, "WINS"), // vendor: ci → "wins"
				{FieldId: 109091, Value: &journalv1alpha1.Field_StrList{ // mitre_attack: 목록 원소 키
					StrList: &journalv1alpha1.StringList{Values: []string{"T1190", "t1059"}}}},
			},
		},
	}
	for _, r := range records {
		if _, aerr := jw.Append(r); aerr != nil {
			t.Fatal(aerr)
		}
	}
	if cerr := jw.Commit(); cerr != nil {
		t.Fatal(cerr)
	}
	if cerr := jw.Close(); cerr != nil {
		t.Fatal(cerr)
	}

	runner, err := store.NewRunner(jcfg, w, store.RunnerConfig{
		MaxBatchWait: 20 * time.Millisecond, FlushInterval: 10 * time.Millisecond,
		CommitInterval: 10 * time.Millisecond, Logger: slog.New(slog.DiscardHandler),
	})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- runner.Run(ctx) }()
	deadline := time.Now().Add(30 * time.Second)
	for runner.Metrics().CommittedNextOffset < uint64(len(records)) && time.Now().Before(deadline) {
		time.Sleep(20 * time.Millisecond)
	}
	cancel()
	if rerr := <-done; rerr != nil && rerr != context.Canceled {
		t.Fatalf("runner: %v", rerr)
	}
	if m := runner.Metrics(); m.CommittedNextOffset != uint64(len(records)) || m.RecordsRejected != 0 {
		t.Fatalf("런너 지표 %+v", m)
	}

	got := w.query(t, "SELECT action, action__key, src_country, src_country__key, session_id, "+
		"dev_str['host_id'], dev_str_key['host_id'], dev_i64['dev.direction'], mapContains(dev_i64, 'direction') "+
		"FROM log_traffic FORMAT TSVRaw")
	if want := "Allow\tallow\tcn\tCN\tSess-A\tKelvin\tkelvin\t2\t0"; got != want {
		t.Fatalf("log_traffic %q, 기대 %q", got, want)
	}
	got = w.query(t, "SELECT dev_str['vendor'], dev_str_key['vendor'], toString(dev_str_list['mitre_attack']), "+
		"toString(dev_str_list_key['mitre_attack']) FROM log_threat FORMAT TSVRaw")
	if want := "WINS\twins\t['T1190','t1059']\t['t1190','t1059']"; got != want {
		t.Fatalf("log_threat %q, 기대 %q", got, want)
	}
}
