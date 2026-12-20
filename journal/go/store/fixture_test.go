// 런너 시나리오 픽스처: Go writer로 만든 작은 저널. Go와 Java 런너 테스트가 **같은 파일**을 읽는다.
//
// 왜 커밋하는가: journal/go/fixture_test.go와 같은 이유다 — CI의 java 잡에는 Go가 없고 go 잡에는
// JDK가 없다. Java 쪽에는 writer도 없다. 그래서 Go writer가 쓴 저널을 testdata/journal-v1/에 두고,
// 낡지 않았는지는 TestScenarioFixtureIsCurrent가 바이트 단위로 지킨다.
// 다시 만들 때: `go test ./journal/go/store/ -run TestScenarioFixtureIsCurrent -update-fixture`
package store

import (
	"bytes"
	"flag"
	"io"
	"io/fs"
	"log/slog"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"testing"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/journal/go/format"
	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
)

var updateFixture = flag.Bool("update-fixture", false,
	"testdata/journal-v1의 런너 시나리오 픽스처를 지금 writer로 다시 만든다")

const (
	scenarioFixtureDir = "journal-v1"
	// scenarioRecordCount·scenarioSkipStore는 testdata/scenarios.json의 recordCount·
	// skipStoreOffsets와 같아야 한다. TestScenarioTableMatchesFixture가 대조한다.
	scenarioRecordCount = 12
	// 세그먼트를 256KiB로 둔다. 기본 256MiB는 사전 할당 파일이라 git에 넣을 수 없다.
	scenarioSegmentBytes = 256 << 10
	// scenarioClockUS는 고정 시각(2025-12-01T00:00:00Z)이다. 바이트 비교가 되게 한다.
	scenarioClockUS int64 = 1764547200_000_000
)

// scenarioSkipStore는 FLAG_SKIP_STORE를 세운 offset이다. 2·3은 연속(배치 경계 안에서
// 건너뛰기), 11은 마지막 레코드(건너뛴 것만 남는 배치)다.
var scenarioSkipStore = []uint64{2, 3, 11}

// scenarioSchemaV2는 schema_version=2인 offset이다. SchemaVersionHint가 섞인 배치에서 0이 되는지 본다.
const scenarioSchemaV2 = 10

func scenarioFixturePath() string { return filepath.Join("testdata", scenarioFixtureDir) }

// scenarioJournalConfig는 root 아래 픽스처 저널을 여는 설정이다.
func scenarioJournalConfig(root string, now func() time.Time) journal.Config {
	return journal.Config{
		Root:   filepath.Join(root, "primary"),
		Stream: format.StreamReceived,
		// durable 모드: spill 디렉터리가 필요 없고 형식은 두 위치에서 같다(segment-format.md §2.1).
		Mode:              journal.ModeDurable,
		SegmentBytes:      scenarioSegmentBytes,
		BlockBytes:        format.MinBlockBytes,
		MaxRecordBytes:    8 << 10,
		WriteAlignBytes:   format.DefaultWriteAlignBytes,
		Compression:       format.CompressionLZ4,
		CommitInterval:    time.Hour,
		RetentionInterval: time.Hour,
		PollInterval:      5 * time.Millisecond,
		Logger:            quietLogger(),
		Now:               now,
	}
}

func quietLogger() *slog.Logger {
	return slog.New(slog.NewTextHandler(io.Discard, &slog.HandlerOptions{Level: slog.LevelError + 1}))
}

// scenarioRecord는 i번째 픽스처 레코드다. 모든 Field 값 타입을 담고, i%4==1이면 필드를
// **역순으로** 써서 런너의 field_id 정렬을 검증한다.
func scenarioRecord(i int) *journal.Record {
	var flags uint32
	if slices.Contains(scenarioSkipStore, uint64(i)) {
		flags |= uint32(journalv1alpha1.Flag_FLAG_SKIP_STORE)
	}
	schemaVersion := uint32(1)
	if i == scenarioSchemaV2 {
		schemaVersion = 2
	}
	n := strconv.Itoa(i)
	fields := []*journal.Field{
		{FieldId: 10, Value: &journalv1alpha1.Field_I64{I64: int64(i) - 5}},
		{FieldId: 20, Value: &journalv1alpha1.Field_Str{Str: "세션-" + n}},
		{FieldId: 30, Value: &journalv1alpha1.Field_Ip{Ip: []byte{10, 0, 0, byte(i)}}},
		{FieldId: 31, Value: &journalv1alpha1.Field_Ip{Ip: []byte{0x20, 0x01, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, byte(i)}}},
		{FieldId: 40, Value: &journalv1alpha1.Field_B{B: i%2 == 0}},
		{FieldId: 50, Value: &journalv1alpha1.Field_F64{F64: float64(i) * 0.5}},
		{FieldId: 60, Value: &journalv1alpha1.Field_TsUs{TsUs: scenarioClockUS + int64(i)}},
		{FieldId: 80, Value: &journalv1alpha1.Field_StrList{
			StrList: &journalv1alpha1.StringList{Values: []string{"a" + n, ""}},
		}},
		{FieldId: 90, Value: &journalv1alpha1.Field_I64List{
			I64List: &journalv1alpha1.Int64List{Values: []int64{int64(i), -1}},
		}},
	}
	if i%4 == 1 {
		slices.Reverse(fields)
	}
	return &journal.Record{
		EventTimeUs:   scenarioClockUS + int64(i)*1_000_000,
		RecvTimeUs:    scenarioClockUS + int64(i)*1_000_000 + 7,
		TenantId:      0, // 온프레미스 기본값 (ADR-0002)
		SiteId:        uint32(1 + i%3),
		DeviceId:      uint64(500 + i),
		DeviceType:    7,
		ModuleId:      2101,
		SchemaVersion: schemaVersion,
		Flags:         flags,
		Raw:           []byte("scenario raw line " + n),
		Fields:        fields,
	}
}

// scenarioGeneration은 고정본의 세대 ID다(00 01 … 0f). 텍스트 표기 000102030405060708090a0b0c0d0e0f.
var scenarioGeneration = [16]byte{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15}

// writeScenarioFixture는 root 아래에 픽스처 저널을 쓴다. 소비자 offset 파일은 만들지 않는다
// — 각 시나리오가 "처음 시작하는 소비자"에서 출발한다.
func writeScenarioFixture(t *testing.T, root string) {
	t.Helper()
	cfg := scenarioJournalConfig(root, func() time.Time { return time.UnixMicro(scenarioClockUS).UTC() })
	// 세대 ID도 고정한다 — 고정본 바이트가 늘 같아야 한다(segment-format.md §8.1). Java 시험이 같은 값을 기대한다.
	cfg.GenerationRand = bytes.NewReader(scenarioGeneration[:])
	w, err := journal.OpenWriter(cfg)
	if err != nil {
		t.Fatalf("OpenWriter: %v", err)
	}
	for i := range scenarioRecordCount {
		if _, err := w.Append(scenarioRecord(i)); err != nil {
			t.Fatalf("Append(%d): %v", i, err)
		}
	}
	if err := w.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	if err := w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
}

// TestScenarioFixtureIsCurrent는 커밋된 픽스처가 지금 writer의 출력과 같은지 본다.
func TestScenarioFixtureIsCurrent(t *testing.T) {
	want := scenarioFixturePath()
	generated := t.TempDir()
	writeScenarioFixture(t, generated)

	if *updateFixture {
		if err := os.RemoveAll(want); err != nil {
			t.Fatalf("기존 픽스처 삭제: %v", err)
		}
		if err := copyTree(generated, want); err != nil {
			t.Fatalf("픽스처 쓰기: %v", err)
		}
		t.Logf("픽스처를 다시 만들었다: %s. Java 테스트도 함께 돌린다", want)
		return
	}
	wantFiles := relFiles(t, want)
	gotFiles := relFiles(t, generated)
	if !slices.Equal(wantFiles, gotFiles) {
		t.Fatalf("파일 목록이 다르다. 픽스처 %v, 지금 %v. -update-fixture로 다시 만든다", wantFiles, gotFiles)
	}
	for _, name := range wantFiles {
		a, err := os.ReadFile(filepath.Join(want, name))
		if err != nil {
			t.Fatal(err)
		}
		b, err := os.ReadFile(filepath.Join(generated, name))
		if err != nil {
			t.Fatal(err)
		}
		if !bytes.Equal(a, b) {
			t.Errorf("%s의 바이트가 다르다. 형식·writer를 의도적으로 바꿨다면 "+
				"`go test ./journal/go/store/ -run TestScenarioFixtureIsCurrent -update-fixture`", name)
		}
	}
}

// copyFixture는 커밋된 픽스처를 임시 디렉터리로 복사한다. 테스트가 offset 파일을 쓰므로
// 원본을 직접 쓰지 않는다.
func copyFixture(t *testing.T) string {
	t.Helper()
	dir := t.TempDir()
	if err := copyTree(scenarioFixturePath(), dir); err != nil {
		t.Fatalf("픽스처 복사: %v", err)
	}
	// writer가 만드는 빈 consumers/는 git에 들어가지 않는다. 운영에서는 writer가 먼저 떠서
	// 만들어 두므로, 픽스처를 복사할 때 그 상태를 재현한다.
	if err := os.MkdirAll(filepath.Join(dir, "primary", format.StreamReceived, "consumers"), 0o750); err != nil {
		t.Fatal(err)
	}
	return dir
}

func relFiles(t *testing.T, root string) []string {
	t.Helper()
	var out []string
	err := filepath.WalkDir(root, func(path string, d fs.DirEntry, err error) error {
		if err != nil || d.IsDir() {
			return err
		}
		rel, err := filepath.Rel(root, path)
		out = append(out, filepath.ToSlash(rel))
		return err
	})
	if err != nil {
		t.Fatalf("%s 훑기: %v", root, err)
	}
	slices.Sort(out)
	return out
}

func copyTree(src, dst string) error {
	return filepath.WalkDir(src, func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		rel, err := filepath.Rel(src, path)
		if err != nil {
			return err
		}
		target := filepath.Join(dst, rel)
		if d.IsDir() {
			return os.MkdirAll(target, 0o750)
		}
		content, err := os.ReadFile(path)
		if err != nil {
			return err
		}
		return os.WriteFile(target, content, 0o640)
	})
}
