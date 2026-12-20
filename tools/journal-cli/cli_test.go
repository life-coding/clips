// journal-cli의 명령별 종단 테스트.
//
// 실제 저널을 만들고(Go writer) 명령을 run()으로 불러 출력을 검사한다.
// 네트워크와 외부 서비스를 쓰지 않는다 (AGENTS.md §6).
package main

import (
	"bytes"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/journal/go/format"
	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
)

// 테스트 저널은 작게 잡는다. 기본값(256MiB)으로는 세그먼트 전환을 밟을 수 없다.
const (
	testSegmentBytes   = 256 << 10
	testMaxRecordBytes = 8 << 10
	baseEventTimeUS    = int64(1764547200_000_000) // 2025-12-01T00:00:00Z
)

// testJournal은 레코드가 들어 있는 저널을 만들고 공통 플래그를 돌려준다.
func testJournal(t *testing.T, records int) (root, spill string) {
	t.Helper()
	base := t.TempDir()
	root = filepath.Join(base, "primary")
	spill = filepath.Join(base, "spill")

	cfg := journal.Config{
		Root:           root,
		SpillRoot:      spill,
		Stream:         format.StreamReceived,
		Mode:           journal.ModePerformance,
		SegmentBytes:   testSegmentBytes,
		BlockBytes:     format.MinBlockBytes,
		MaxRecordBytes: testMaxRecordBytes,
		Compression:    format.CompressionLZ4,
		// 타이머가 테스트 중에 끼어들지 않게 길게 둔다.
		CommitInterval:    time.Hour,
		RetentionInterval: time.Hour,
	}
	w, err := journal.OpenWriter(cfg)
	if err != nil {
		t.Fatalf("OpenWriter: %v", err)
	}
	for i := 0; i < records; i++ {
		if _, err := w.Append(testRecord(i)); err != nil {
			t.Fatalf("Append(%d): %v", i, err)
		}
	}
	// 쓰기 경로이므로 Close 오류를 확인한다. 마지막 블록이 안 내려갔으면
	// 그 뒤의 검사가 전부 의미 없어진다.
	if err := w.Close(); err != nil {
		t.Fatalf("writer Close: %v", err)
	}
	return root, spill
}

// testRecord는 결정적인 레코드를 만든다. 실제 고객 로그를 쓰지 않는다 (AGENTS.md §8).
func testRecord(i int) *journal.Record {
	return &journal.Record{
		EventTimeUs:   baseEventTimeUS + int64(i)*1_000_000,
		RecvTimeUs:    baseEventTimeUS + int64(i)*1_000_000 + 500,
		TenantId:      0, // 온프레미스 기본값 (ADR-0002)
		SiteId:        1,
		DeviceId:      uint64(1000 + i%3),
		DeviceType:    100,
		ModuleId:      2101,
		SchemaVersion: 1,
		Raw:           []byte("deny tcp 10.0.0.1 -> 10.0.0.2 seq=" + itoa(i)),
		Fields: []*journal.Field{
			{FieldId: 10, Value: &journalv1alpha1.Field_I64{I64: int64(i)}},
			{FieldId: 20, Value: &journalv1alpha1.Field_Str{Str: "session-" + itoa(i)}},
			{FieldId: 30, Value: &journalv1alpha1.Field_Ip{Ip: []byte{10, 0, 0, 1}}},
		},
	}
}

func itoa(i int) string {
	if i == 0 {
		return "0"
	}
	var buf [20]byte
	pos := len(buf)
	for i > 0 {
		pos--
		buf[pos] = byte('0' + i%10)
		i /= 10
	}
	return string(buf[pos:])
}

// runCLI는 명령을 돌리고 stdout을 돌려준다.
func runCLI(t *testing.T, args ...string) (stdout string, err error) {
	t.Helper()
	var out, errOut bytes.Buffer
	err = run(args, &out, &errOut)
	if errOut.Len() > 0 {
		t.Logf("stderr: %s", errOut.String())
	}
	return out.String(), err
}

func commonArgs(root, spill string) []string {
	return []string{"-root", root, "-spill", spill, "-stream", format.StreamReceived}
}

func TestLsShowsSegments(t *testing.T) {
	root, spill := testJournal(t, 3000)
	out, err := runCLI(t, append([]string{"ls"}, commonArgs(root, spill)...)...)
	if err != nil {
		t.Fatalf("ls: %v", err)
	}
	if !strings.Contains(out, "BASE_OFFSET") {
		t.Errorf("머리글이 없다:\n%s", out)
	}
	if !strings.Contains(out, "세그먼트") {
		t.Errorf("요약이 없다:\n%s", out)
	}
	// 첫 세그먼트는 base_offset 0이다.
	if !strings.Contains(out, "0 ") {
		t.Errorf("base_offset 0이 없다:\n%s", out)
	}
	t.Logf("ls 출력:\n%s", out)
}

func TestLsOnEmptyStream(t *testing.T) {
	base := t.TempDir()
	root := filepath.Join(base, "primary")
	spill := filepath.Join(base, "spill")
	// 디렉터리만 만들어 둔다. writer를 열지 않았으므로 세그먼트가 없다.
	if err := os.MkdirAll(filepath.Join(root, format.StreamReceived, "segments"), 0o750); err != nil {
		t.Fatal(err)
	}
	out, err := runCLI(t, append([]string{"ls"}, commonArgs(root, spill)...)...)
	if err != nil {
		t.Fatalf("빈 스트림의 ls가 실패했다: %v", err)
	}
	if !strings.Contains(out, "세그먼트가 없다") {
		t.Errorf("빈 스트림을 알리지 않았다:\n%s", out)
	}
}

func TestVerifyReportsHealthy(t *testing.T) {
	root, spill := testJournal(t, 2000)
	out, err := runCLI(t, append([]string{"verify"}, commonArgs(root, spill)...)...)
	if err != nil {
		t.Fatalf("verify: %v", err)
	}
	if !strings.Contains(out, "정상") {
		t.Errorf("정상 보고가 없다:\n%s", out)
	}
}

// TestVerifyFailsOnCorruptTail은 꼬리를 망가뜨리면 verify가 **종료 코드로도**
// 알리는지 본다. 모니터링이 출력을 파싱하지 않아도 되게 하기 위한 것이다.
func TestVerifyFailsOnCorruptTail(t *testing.T) {
	root, spill := testJournal(t, 2000)

	// 마지막 블록 자리의 바이트를 망가뜨린다. BLK1 magic은 남기고 내용만
	// 바꿔서 payload_crc32c 불일치를 만든다.
	segDir := filepath.Join(root, format.StreamReceived, "segments")
	entries, err := os.ReadDir(segDir)
	if err != nil {
		t.Fatal(err)
	}
	var segPath string
	for _, e := range entries {
		if strings.HasSuffix(e.Name(), ".seg") {
			segPath = filepath.Join(segDir, e.Name())
		}
	}
	if segPath == "" {
		t.Fatal("세그먼트 파일이 없다")
	}
	file, err := os.OpenFile(segPath, os.O_RDWR, 0o640)
	if err != nil {
		t.Fatal(err)
	}
	// 첫 블록 payload 한가운데(헤더 64 + 블록 헤더 56 + 조금)를 뒤집는다.
	if _, err = file.WriteAt([]byte{0xff, 0xff, 0xff, 0xff}, 64+56+64); err != nil {
		t.Fatal(err)
	}
	if err = file.Close(); err != nil {
		t.Fatal(err)
	}

	out, err := runCLI(t, append([]string{"verify"}, commonArgs(root, spill)...)...)
	if err == nil {
		t.Errorf("손상을 만들었는데 verify가 성공했다:\n%s", out)
	}
	if !strings.Contains(out, "손상") {
		t.Errorf("손상을 보고하지 않았다:\n%s", out)
	}
	t.Logf("verify 출력:\n%s", out)
}

func TestDumpPrintsRecords(t *testing.T) {
	root, spill := testJournal(t, 100)
	args := append([]string{"dump"}, commonArgs(root, spill)...)
	args = append(args, "-limit", "3")
	out, err := runCLI(t, args...)
	if err != nil {
		t.Fatalf("dump: %v", err)
	}
	if !strings.Contains(out, "offset=0") {
		t.Errorf("offset 0이 없다:\n%s", out)
	}
	if !strings.Contains(out, "레코드 3건") {
		t.Errorf("3건으로 제한되지 않았다:\n%s", out)
	}
	// 필드가 타입과 함께 나와야 한다.
	if !strings.Contains(out, "field 20: str") {
		t.Errorf("문자열 필드가 없다:\n%s", out)
	}
	if !strings.Contains(out, "field 30: ip 10.0.0.1") {
		t.Errorf("ip 필드가 주소로 나오지 않았다:\n%s", out)
	}
	// raw는 -raw 없이는 나오지 않는다 (개인정보, 코딩 규칙 §3.5).
	if strings.Contains(out, "raw(") {
		t.Errorf("-raw 없이 raw가 나왔다:\n%s", out)
	}
	t.Logf("dump 출력:\n%s", out)
}

func TestDumpRawIsOptInAndEscaped(t *testing.T) {
	root, spill := testJournal(t, 10)
	args := append([]string{"dump"}, commonArgs(root, spill)...)
	args = append(args, "-limit", "1", "-raw")
	out, err := runCLI(t, args...)
	if err != nil {
		t.Fatalf("dump -raw: %v", err)
	}
	if !strings.Contains(out, "raw(") {
		t.Errorf("-raw를 줬는데 raw가 없다:\n%s", out)
	}
	if !strings.Contains(out, "deny tcp 10.0.0.1") {
		t.Errorf("raw 내용이 없다:\n%s", out)
	}
}

// TestDumpEscapesHostileRaw는 조작된 raw가 출력을 위조하지 못하는지 본다.
// 공격자가 로그 내용을 고를 수 있다는 전제다 (코딩 규칙 §3).
func TestDumpEscapesHostileRaw(t *testing.T) {
	base := t.TempDir()
	root := filepath.Join(base, "primary")
	spill := filepath.Join(base, "spill")
	cfg := journal.Config{
		Root:              root,
		SpillRoot:         spill,
		Stream:            format.StreamReceived,
		SegmentBytes:      testSegmentBytes,
		BlockBytes:        format.MinBlockBytes,
		MaxRecordBytes:    testMaxRecordBytes,
		CommitInterval:    time.Hour,
		RetentionInterval: time.Hour,
	}
	w, err := journal.OpenWriter(cfg)
	if err != nil {
		t.Fatal(err)
	}
	hostile := &journal.Record{
		EventTimeUs: baseEventTimeUS,
		RecvTimeUs:  baseEventTimeUS,
		ModuleId:    2101,
		// 가짜 레코드 한 건을 더 끼워 넣으려는 모양이다.
		Raw: []byte("ok\noffset=9999 event_time=2099-01-01T00:00:00Z\x1b[31m위조\x1b[0m"),
		Fields: []*journal.Field{
			{FieldId: 20, Value: &journalv1alpha1.Field_Str{Str: "a\nb\x1b[2J"}},
		},
	}
	if _, err = w.Append(hostile); err != nil {
		t.Fatal(err)
	}
	if err = w.Close(); err != nil {
		t.Fatal(err)
	}

	args := append([]string{"dump"}, commonArgs(root, spill)...)
	args = append(args, "-raw")
	out, err := runCLI(t, args...)
	if err != nil {
		t.Fatalf("dump: %v", err)
	}
	// 위조는 "가짜 레코드가 **자기 줄로** 보이는 것"이다. 이스케이프된 뒤에는
	// 같은 글자가 raw 값 안에 남아 있어도 한 줄 안에 갇혀 있으므로 안전하다.
	for _, line := range strings.Split(out, "\n") {
		if strings.HasPrefix(strings.TrimSpace(line), "offset=9999") {
			t.Errorf("조작된 raw가 가짜 레코드 줄이 되었다: %q\n전체:\n%s", line, out)
		}
	}
	// 레코드는 한 건만 들어 있다. 줄 수가 늘어나면 위조에 성공한 것이다.
	if !strings.Contains(out, "레코드 1건") {
		t.Errorf("레코드가 1건이 아니다:\n%s", out)
	}
	if strings.ContainsRune(out, 0x1b) {
		t.Errorf("ANSI 이스케이프가 그대로 나갔다:\n%q", out)
	}
	if !strings.Contains(out, `\n`) || !strings.Contains(out, `\x1b`) {
		t.Errorf("이스케이프된 표기가 없다:\n%s", out)
	}
	t.Logf("조작된 레코드의 dump:\n%s", out)
}

func TestDumpOffsetRange(t *testing.T) {
	root, spill := testJournal(t, 200)
	args := append([]string{"dump"}, commonArgs(root, spill)...)
	args = append(args, "-from-offset", "10", "-to-offset", "12", "-limit", "0")
	out, err := runCLI(t, args...)
	if err != nil {
		t.Fatalf("dump: %v", err)
	}
	if !strings.Contains(out, "레코드 3건") {
		t.Errorf("10..12는 3건이어야 한다:\n%s", out)
	}
	if strings.Contains(out, "offset=9\n") || strings.Contains(out, "offset=13 ") {
		t.Errorf("범위를 벗어난 레코드가 나왔다:\n%s", out)
	}
}

func TestDumpTimeRange(t *testing.T) {
	root, spill := testJournal(t, 200)
	// 레코드 i의 event_time은 base + i초다. 20초~22초는 3건이다.
	from := time.UnixMicro(baseEventTimeUS + 20_000_000).UTC().Format(time.RFC3339)
	to := time.UnixMicro(baseEventTimeUS + 22_000_000).UTC().Format(time.RFC3339)
	args := append([]string{"dump"}, commonArgs(root, spill)...)
	args = append(args, "-from-time", from, "-to-time", to, "-limit", "0")
	out, err := runCLI(t, args...)
	if err != nil {
		t.Fatalf("dump: %v", err)
	}
	if !strings.Contains(out, "레코드 3건") {
		t.Errorf("20..22초는 3건이어야 한다:\n%s", out)
	}
}

func TestDumpFieldSelection(t *testing.T) {
	root, spill := testJournal(t, 10)
	args := append([]string{"dump"}, commonArgs(root, spill)...)
	args = append(args, "-limit", "1", "-fields", "20")
	out, err := runCLI(t, args...)
	if err != nil {
		t.Fatalf("dump: %v", err)
	}
	if !strings.Contains(out, "field 20:") {
		t.Errorf("고른 필드가 없다:\n%s", out)
	}
	if strings.Contains(out, "field 10:") || strings.Contains(out, "field 30:") {
		t.Errorf("고르지 않은 필드가 나왔다:\n%s", out)
	}
}

func TestStatShowsMetricNames(t *testing.T) {
	root, spill := testJournal(t, 500)
	out, err := runCLI(t, append([]string{"stat"}, commonArgs(root, spill)...)...)
	if err != nil {
		t.Fatalf("stat: %v", err)
	}
	// 지표 이름이 등록부와 같은 글자로 나와야 한다 (미결정 S4의 결정).
	for _, name := range []string{
		journal.MetricHeadNextOffset,
		journal.MetricEarliestOffset,
		journal.MetricSegments,
		journal.MetricConsumerLagRecords,
		journal.MetricConsumerLagSeconds,
	} {
		if !strings.Contains(out, name) {
			t.Errorf("지표 이름 %s가 없다:\n%s", name, out)
		}
	}
	t.Logf("stat 출력:\n%s", out)
}

func TestOffsetShowAndAdjust(t *testing.T) {
	root, spill := testJournal(t, 500)
	common := commonArgs(root, spill)

	// 소비자 offset을 박는다.
	args := append([]string{"offset"}, common...)
	args = append(args, "-consumer", format.ConsumerStore, "-to-offset", "100")
	out, err := runCLI(t, args...)
	if err != nil {
		t.Fatalf("offset -to-offset: %v", err)
	}
	if !strings.Contains(out, "100") {
		t.Errorf("새 위치를 보고하지 않았다:\n%s", out)
	}

	// 조회에서 그 값이 보여야 한다.
	out, err = runCLI(t, append([]string{"offset"}, common...)...)
	if err != nil {
		t.Fatalf("offset 조회: %v", err)
	}
	if !strings.Contains(out, format.ConsumerStore) || !strings.Contains(out, "100") {
		t.Errorf("조회 결과에 소비자 위치가 없다:\n%s", out)
	}

	// -to-earliest로 되돌린다.
	args = append([]string{"offset"}, common...)
	args = append(args, "-consumer", format.ConsumerStore, "-to-earliest")
	if _, err = runCLI(t, args...); err != nil {
		t.Fatalf("offset -to-earliest: %v", err)
	}
	stored, found, err := journal.ReadConsumerOffset(journal.Config{
		Root: root, SpillRoot: spill, Stream: format.StreamReceived,
	}, format.ConsumerStore)
	if err != nil || !found {
		t.Fatalf("ReadConsumerOffset: err=%v found=%v", err, found)
	}
	if stored.CommittedNextOffset != 0 {
		t.Errorf("-to-earliest 뒤 offset = %d, want 0", stored.CommittedNextOffset)
	}
}

func TestOffsetToTime(t *testing.T) {
	root, spill := testJournal(t, 2000)
	at := time.UnixMicro(baseEventTimeUS + 500_000_000).UTC().Format(time.RFC3339)
	args := append([]string{"offset"}, commonArgs(root, spill)...)
	args = append(args, "-consumer", format.ConsumerArchive, "-to-time", at)
	out, err := runCLI(t, args...)
	if err != nil {
		t.Fatalf("offset -to-time: %v", err)
	}
	t.Logf("offset -to-time 출력:\n%s", out)

	stored, found, err := journal.ReadConsumerOffset(journal.Config{
		Root: root, SpillRoot: spill, Stream: format.StreamReceived,
	}, format.ConsumerArchive)
	if err != nil || !found {
		t.Fatalf("ReadConsumerOffset: err=%v found=%v", err, found)
	}
	// 블록 단위 탐색이므로 요청 시각(500번 레코드)보다 **이르거나 같아야** 한다.
	// 넉넉한 쪽으로 틀리는 것이 맞다 (segment-format.md §5.1).
	if stored.CommittedNextOffset > 500 {
		t.Errorf("offset = %d. 500보다 뒤면 레코드를 놓친다", stored.CommittedNextOffset)
	}
}

// --- 사용법 오류 -------------------------------------------------------------

func TestUsageErrors(t *testing.T) {
	root, spill := testJournal(t, 10)
	cases := []struct {
		name string
		args []string
	}{
		{"명령 없음", nil},
		{"모르는 명령", []string{"frobnicate"}},
		{"root 없음", []string{"ls"}},
		{"performance 모드에 spill 없음", []string{"ls", "-root", root}},
		{"남은 인자", append(append([]string{"ls"}, commonArgs(root, spill)...), "extra")},
		{"offset 조정이 둘", append(append([]string{"offset"}, commonArgs(root, spill)...),
			"-consumer", "store", "-to-earliest", "-to-latest")},
		{"offset 조정에 consumer 없음", append(append([]string{"offset"}, commonArgs(root, spill)...),
			"-to-earliest")},
		{"잘못된 시각", append(append([]string{"dump"}, commonArgs(root, spill)...),
			"-from-time", "어제")},
		{"from이 to보다 큼", append(append([]string{"dump"}, commonArgs(root, spill)...),
			"-from-offset", "10", "-to-offset", "5")},
		{"field_id 0", append(append([]string{"dump"}, commonArgs(root, spill)...),
			"-fields", "0")},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var out, errOut bytes.Buffer
			err := run(tc.args, &out, &errOut)
			if err == nil {
				t.Fatalf("사용법 오류인데 성공했다. stdout:\n%s", out.String())
			}
			var ue *usageError
			if !asUsageError(err, &ue) {
				t.Errorf("오류가 usageError가 아니다: %v", err)
			}
		})
	}
}

// asUsageError는 errors.As의 얇은 감싸기다. 테스트에서 의도를 드러내기 위해 둔다.
func asUsageError(err error, target **usageError) bool {
	for err != nil {
		if ue, ok := err.(*usageError); ok {
			*target = ue
			return true
		}
		type unwrapper interface{ Unwrap() error }
		u, ok := err.(unwrapper)
		if !ok {
			return false
		}
		err = u.Unwrap()
	}
	return false
}

func TestHelpSucceeds(t *testing.T) {
	out, err := runCLI(t, "help")
	if err != nil {
		t.Fatalf("help: %v", err)
	}
	for _, command := range []string{"ls", "dump", "verify", "offset", "stat"} {
		if !strings.Contains(out, command) {
			t.Errorf("사용법에 %s가 없다:\n%s", command, out)
		}
	}
}
