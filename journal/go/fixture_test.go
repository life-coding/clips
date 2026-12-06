// 언어 호환 픽스처 생성과 최신성 검사.
//
// # 왜 픽스처를 저장소에 두는가 (C1 §5의 "방식을 정하고 README에 적는다")
//
// 언어 호환 테스트는 **Go writer가 쓴 세그먼트를 Java reader가 읽는 것**이다. 그런데 CI의
// java 잡(`./gradlew build`)에는 Go 툴체인이 없고, go 잡에는 JDK가 없다. 테스트가 상대
// 언어를 실행하려 하면 둘 중 하나는 반드시 돌지 못한다.
//
// 그래서 **Go writer가 쓴 세그먼트를 journal/testdata/go-written-v1/에 커밋한다.**
//   - Java 테스트(GoWrittenSegmentCompatibilityTest)는 그 파일을 읽는다. Go가 필요 없다.
//   - 이 파일의 TestFixtureIsCurrent가 **픽스처가 낡지 않았는지** 지킨다. 지금 writer로
//     다시 만들어 바이트 단위로 비교하므로, 형식이나 writer가 바뀌면 여기서 먼저 깨진다.
//   - 다시 만들 때는 `go test ./journal/go/ -run TestFixtureIsCurrent -update-fixture`다.
//
// 픽스처는 **결정적**이어야 한다. 시계를 고정하고 레코드를 i에서 유도한다.
package journal

import (
	"bytes"
	"flag"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/life-coding/clips/journal/go/format"
	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
)

// fixtureGeneration은 고정본의 세대 ID다. 텍스트 표기 f0e1d2c3b4a5968778695a4b3c2d1e0f.
var fixtureGeneration = [16]byte{0xf0, 0xe1, 0xd2, 0xc3, 0xb4, 0xa5, 0x96, 0x87, 0x78, 0x69, 0x5a, 0x4b, 0x3c, 0x2d, 0x1e, 0x0f}

// updateFixture는 픽스처를 다시 쓴다. 형식이나 writer를 의도적으로 바꿨을 때만 쓴다.
var updateFixture = flag.Bool("update-fixture", false,
	"journal/testdata의 언어 호환 픽스처를 지금 writer로 다시 만든다")

// 픽스처 설정. 작게 잡아 저장소에 커밋할 수 있게 한다.
//
// 세그먼트를 256KiB로 두는 이유: 기본값 256MiB는 사전 할당 파일이라 git에 넣을 수 없다.
// 형식은 크기와 무관하므로(헤더의 file_size_target이 값을 들고 있다) 작은 세그먼트로도
// 호환성을 똑같이 검증한다.
const (
	fixtureDirName        = "go-written-v1"
	fixtureRecordCount    = 120
	fixtureSegmentBytes   = 256 << 10
	fixtureMaxRecordBytes = 8 << 10
)

// fixtureClockUS는 픽스처의 고정 시각이다(2025-12-01T00:00:00Z).
const fixtureClockUS int64 = 1764547200_000_000

// fixtureRoot는 커밋된 픽스처 디렉터리다.
func fixtureRoot(t *testing.T) string {
	t.Helper()
	// 이 테스트는 journal/go에서 돈다. 픽스처는 journal/testdata에 있다.
	return filepath.Join("..", "testdata", fixtureDirName)
}

// TestFixtureIsCurrent는 커밋된 픽스처가 지금 writer의 출력과 같은지 본다.
//
// 다르면 둘 중 하나다: (1) 형식이나 writer를 바꿨다 → -update-fixture로 다시 만들고
// Java 테스트도 함께 돌린다. (2) 의도하지 않은 변경이 들어갔다 → 그것이 이 테스트가
// 잡으려는 것이다.
func TestFixtureIsCurrent(t *testing.T) {
	want := fixtureRoot(t)
	generated := t.TempDir()
	writeFixtureInto(t, generated)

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

	if _, err := os.Stat(want); os.IsNotExist(err) {
		t.Fatalf("픽스처가 없다: %s. -update-fixture로 만든다", want)
	}
	compareTrees(t, want, generated)
}

// writeFixtureInto는 모든 필드 타입과 두 압축 코덱을 담은 저널을 만든다.
func writeFixtureInto(t *testing.T, root string) {
	t.Helper()
	clock := fixtureClockUS
	cfg := Config{
		Root:   filepath.Join(root, "primary"),
		Stream: format.StreamReceived,
		// durable 모드다. 픽스처에 spill 디렉터리를 두지 않아도 되고, 형식은
		// 두 위치에서 완전히 같다 (segment-format.md §2.1).
		Mode:            ModeDurable,
		SegmentBytes:    fixtureSegmentBytes,
		BlockBytes:      format.MinBlockBytes,
		MaxRecordBytes:  fixtureMaxRecordBytes,
		WriteAlignBytes: format.DefaultWriteAlignBytes,
		Compression:     format.CompressionLZ4,
		// 타이머가 끼어들지 않게 길게 둔다. commit은 아래에서 직접 부른다.
		CommitInterval:    time.Hour,
		RetentionInterval: time.Hour,
		// 경고를 버린다. 픽스처 생성은 정상 경로만 밟으므로 볼 경고가 없다.
		Logger: slog.New(slog.NewTextHandler(io.Discard, &slog.HandlerOptions{
			Level: slog.LevelError + 1,
		})),
		// 고정 시계. created_time_us·updated_time_us가 결정적이어야 바이트 비교가 된다.
		Now: func() time.Time { return time.UnixMicro(clock).UTC() },
		// 고정 세대 ID(segment-format.md §8.1). Java reader 시험이 같은 값을 읽는다.
		GenerationRand: bytes.NewReader(fixtureGeneration[:]),
	}
	w, err := OpenWriter(cfg)
	if err != nil {
		t.Fatalf("OpenWriter: %v", err)
	}

	for i := 0; i < fixtureRecordCount; i++ {
		if _, err := w.Append(fixtureRecord(i)); err != nil {
			t.Fatalf("Append(%d): %v", i, err)
		}
	}
	// 여기서 블록을 끊는다. 다음 레코드가 **자기 블록**을 갖게 하기 위한 것이다.
	if err := w.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	// 압축이 **듣지 않는** 블록을 하나 만든다. writer가 비압축으로 내리므로
	// (codec.go) Java reader의 compression=0 경로까지 덮는다. 세그먼트 하나 안에서
	// 블록마다 compression이 다를 수 있다는 형식 규칙도 함께 검증된다
	// (segment-format.md §4.4).
	if _, err := w.Append(incompressibleRecord()); err != nil {
		t.Fatalf("Append(비압축): %v", err)
	}
	if err := w.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	// 쓰기 경로이므로 Close 오류를 확인한다.
	if err := w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}

	// 소비자 offset 파일도 픽스처에 넣는다. Java reader가 같은 형식을 읽는지 본다.
	if err := SetConsumerOffset(cfg, format.ConsumerStore, 10); err != nil {
		t.Fatalf("SetConsumerOffset: %v", err)
	}
}

// fixtureRecord는 i번째 픽스처 레코드다. **모든 Field 값 타입을 한 번씩 쓴다.**
// Java reader가 타입을 하나라도 잘못 읽으면 호환 테스트가 깨진다.
func fixtureRecord(i int) *Record {
	return &Record{
		EventTimeUs:   fixtureClockUS + int64(i)*1_000_000,
		RecvTimeUs:    fixtureClockUS + int64(i)*1_000_000 + 1234,
		TenantId:      0, // 온프레미스 기본값 (ADR-0002)
		SiteId:        uint32(i % 7),
		DeviceId:      uint64(1000 + i%13),
		DeviceType:    uint32(100 + i%3),
		ModuleId:      uint32(2101 + i%5),
		SchemaVersion: 1,
		Flags:         fixtureFlags(i),
		Raw:           []byte(rawLineFor(i)),
		Fields: []*Field{
			{FieldId: 10, Value: &journalv1alpha1.Field_I64{I64: int64(i) - 60}}, // 음수도 담는다
			{FieldId: 20, Value: &journalv1alpha1.Field_Str{Str: "session-" + itoa(i)}},
			{FieldId: 21, Value: &journalv1alpha1.Field_Str{Str: "한글 메시지 " + itoa(i)}}, // UTF-8
			{FieldId: 30, Value: &journalv1alpha1.Field_Ip{Ip: []byte{10, 0, byte(i >> 8), byte(i)}}},
			{FieldId: 31, Value: &journalv1alpha1.Field_Ip{Ip: fixtureIPv6(i)}},
			{FieldId: 40, Value: &journalv1alpha1.Field_B{B: i%3 == 0}},
			{FieldId: 50, Value: &journalv1alpha1.Field_F64{F64: float64(i) * 1.5}},
			{FieldId: 51, Value: &journalv1alpha1.Field_F64{F64: -0.125}},
			{FieldId: 60, Value: &journalv1alpha1.Field_TsUs{TsUs: fixtureClockUS + int64(i)}},
			{FieldId: 70, Value: &journalv1alpha1.Field_Str{Str: "KR"}}, // country는 str
			{FieldId: 80, Value: &journalv1alpha1.Field_StrList{
				StrList: &journalv1alpha1.StringList{Values: []string{"a" + itoa(i), "b", ""}},
			}},
			{FieldId: 90, Value: &journalv1alpha1.Field_I64List{
				I64List: &journalv1alpha1.Int64List{Values: []int64{int64(i), int64(i) * 2, -1}},
			}},
		},
	}
}

// fixtureFlags는 레코드마다 다른 flags 조합을 만든다. Java 쪽이 비트를 그대로 복원하는지 본다.
func fixtureFlags(i int) uint32 {
	var flags uint32
	if i%2 == 0 {
		flags |= uint32(journalv1alpha1.Flag_FLAG_PARSE_PARTIAL)
	}
	if i%5 == 0 {
		flags |= uint32(journalv1alpha1.Flag_FLAG_SKIP_ARCHIVE)
	}
	if i%7 == 0 {
		flags |= uint32(journalv1alpha1.Flag_FLAG_RAW_TRUNCATED)
	}
	return flags
}

// fixtureIPv6는 결정적인 IPv6 주소 16바이트를 만든다.
func fixtureIPv6(i int) []byte {
	ip := make([]byte, 16)
	ip[0] = 0x20
	ip[1] = 0x01
	ip[14] = byte(i >> 8)
	ip[15] = byte(i)
	return ip
}

// incompressibleRecord는 LZ4가 줄이지 못하는 raw를 담는다.
//
// writer는 줄지 않으면 비압축으로 저장하므로(segment-format.md §4.4가 블록마다 다른
// compression을 허용한다) 이 레코드가 든 블록은 compression=0이 된다.
// 결정적이어야 하므로 난수를 쓰지 않고 선형 합동 수열로 만든다.
func incompressibleRecord() *Record {
	raw := make([]byte, 4096)
	state := uint32(12345)
	for i := range raw {
		state = state*1664525 + 1013904223
		raw[i] = byte(state >> 24)
	}
	return &Record{
		EventTimeUs:   fixtureClockUS + 999_000_000,
		RecvTimeUs:    fixtureClockUS + 999_000_000,
		ModuleId:      9999,
		SchemaVersion: 1,
		Raw:           raw,
		Fields: []*Field{
			{FieldId: 10, Value: &journalv1alpha1.Field_I64{I64: 42}},
		},
	}
}

// compareTrees는 두 디렉터리의 파일 목록과 내용을 바이트 단위로 비교한다.
func compareTrees(t *testing.T, wantRoot, gotRoot string) {
	t.Helper()
	wantFiles := listRelFiles(t, wantRoot)
	gotFiles := listRelFiles(t, gotRoot)

	for name := range wantFiles {
		if _, ok := gotFiles[name]; !ok {
			t.Errorf("픽스처에 %s가 있는데 지금 writer는 만들지 않았다", name)
		}
	}
	for name := range gotFiles {
		if _, ok := wantFiles[name]; !ok {
			t.Errorf("지금 writer가 %s를 만들었는데 픽스처에 없다", name)
		}
	}
	for name := range wantFiles {
		if _, ok := gotFiles[name]; !ok {
			continue
		}
		wantBytes, err := os.ReadFile(filepath.Join(wantRoot, name))
		if err != nil {
			t.Fatalf("%s 읽기: %v", name, err)
		}
		gotBytes, err := os.ReadFile(filepath.Join(gotRoot, name))
		if err != nil {
			t.Fatalf("%s 읽기: %v", name, err)
		}
		if !bytes.Equal(wantBytes, gotBytes) {
			t.Errorf("%s의 바이트가 다르다(픽스처 %d바이트, 지금 %d바이트). "+
				"형식이나 writer를 의도적으로 바꿨다면 "+
				"`go test ./journal/go/ -run TestFixtureIsCurrent -update-fixture`로 "+
				"다시 만들고 Java 호환 테스트도 돌린다",
				name, len(wantBytes), len(gotBytes))
			reportFirstDiff(t, name, wantBytes, gotBytes)
		}
	}
}

// reportFirstDiff는 처음 다른 바이트 위치를 알려준다. 어디가 바뀌었는지 찾는 시간을 줄인다.
func reportFirstDiff(t *testing.T, name string, want, got []byte) {
	t.Helper()
	limit := len(want)
	if len(got) < limit {
		limit = len(got)
	}
	for i := 0; i < limit; i++ {
		if want[i] != got[i] {
			t.Errorf("  %s: 처음 다른 위치 %d: 픽스처 0x%02x, 지금 0x%02x", name, i, want[i], got[i])
			return
		}
	}
	t.Errorf("  %s: 앞 %d바이트는 같고 길이만 다르다", name, limit)
}

func listRelFiles(t *testing.T, root string) map[string]bool {
	t.Helper()
	files := make(map[string]bool)
	err := filepath.Walk(root, func(path string, info os.FileInfo, err error) error {
		if err != nil {
			return err
		}
		if info.IsDir() {
			return nil
		}
		rel, err := filepath.Rel(root, path)
		if err != nil {
			return err
		}
		files[rel] = true
		return nil
	})
	if err != nil {
		t.Fatalf("%s 훑기: %v", root, err)
	}
	return files
}

func copyTree(srcRoot, dstRoot string) error {
	return filepath.Walk(srcRoot, func(path string, info os.FileInfo, err error) error {
		if err != nil {
			return err
		}
		rel, err := filepath.Rel(srcRoot, path)
		if err != nil {
			return err
		}
		target := filepath.Join(dstRoot, rel)
		if info.IsDir() {
			return os.MkdirAll(target, 0o750)
		}
		data, err := os.ReadFile(path)
		if err != nil {
			return err
		}
		if err := os.MkdirAll(filepath.Dir(target), 0o750); err != nil {
			return err
		}
		return os.WriteFile(target, data, 0o640)
	})
}
