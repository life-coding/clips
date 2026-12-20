// 테스트 공용 도우미: 작은 설정, 결정적 시계, 레코드 생성, 경고 수집.
//
// 테스트는 세그먼트를 작게(256KiB) 잡아 세그먼트 전환·seal·보관이 몇십 건만
// 써도 일어나게 한다. 기본값 256MiB로는 그 경로를 테스트에서 밟을 수 없다.
package journal

import (
	"context"
	"log/slog"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"github.com/life-coding/clips/journal/go/format"
	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
)

// 테스트용 크기. MaxRecordBytes를 작게 둬야 최소 세그먼트 크기가 작아진다
// (Config.validate: 세그먼트는 최악 크기 블록 하나를 담아야 한다).
const (
	testSegmentBytes   = 256 << 10
	testBlockBytes     = format.MinBlockBytes // 64KiB. 이보다 작은 값은 설정이 거절한다
	testMaxRecordBytes = 8 << 10
)

// testClock은 테스트가 조종하는 시계다. 보관의 min_retention을 실제로 기다리지
// 않고 검증하기 위한 것이다.
type testClock struct {
	mu  sync.Mutex
	now time.Time
}

func newTestClock() *testClock {
	// 고정된 과거 시각. 결정적 픽스처 생성에도 쓴다.
	return &testClock{now: time.Unix(1764547200, 0).UTC()}
}

func (c *testClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.now
}

func (c *testClock) advance(d time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.now = c.now.Add(d)
}

// warnCollector는 경고를 모은다. "경고를 남긴다"가 명세의 요구인 곳
// (강제 삭제, 꼬리 절단, offset 되돌림)을 테스트가 확인할 수 있게 한다.
type warnCollector struct {
	mu       sync.Mutex
	messages []string
}

func newWarnCollector() *warnCollector {
	return &warnCollector{}
}

func (c *warnCollector) Enabled(_ context.Context, level slog.Level) bool {
	return level >= slog.LevelWarn
}

func (c *warnCollector) Handle(_ context.Context, record slog.Record) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.messages = append(c.messages, record.Message)
	return nil
}

func (c *warnCollector) WithAttrs(_ []slog.Attr) slog.Handler { return c }
func (c *warnCollector) WithGroup(_ string) slog.Handler      { return c }

func (c *warnCollector) warnings() []string {
	c.mu.Lock()
	defer c.mu.Unlock()
	return append([]string(nil), c.messages...)
}

// countContaining은 substr을 담은 경고 수를 센다.
func (c *warnCollector) countContaining(substr string) int {
	count := 0
	for _, msg := range c.warnings() {
		if contains(msg, substr) {
			count++
		}
	}
	return count
}

func contains(s, substr string) bool {
	if substr == "" {
		return true
	}
	for i := 0; i+len(substr) <= len(s); i++ {
		if s[i:i+len(substr)] == substr {
			return true
		}
	}
	return false
}

// testEnv는 테스트 하나의 저널 환경이다.
type testEnv struct {
	cfg   Config
	clock *testClock
	warns *warnCollector
	root  string
	spill string
	// expectCloseError는 writer Close가 **실패해야 정상인** 테스트에서 켠다.
	// 공간을 일부러 고갈시키면 Close의 마지막 commit도 실패하는데, 그것이 바로
	// 요구되는 동작이다(쓰지 못한 블록을 성공으로 보고하면 안 된다,
	// docs/coding-rules.md §4 Go). 켜면 Cleanup이 오류를 요구한다.
	expectCloseError bool
}

// newTestEnv는 performance 모드의 작은 저널을 만든다.
//
// tmpfs(/dev/shm)를 쓰지 않는다. 다른 흐름이 같은 머신에서 동시에 일하므로
// 공유 tmpfs를 채우면 안 된다. 테스트는 t.TempDir()에 쓰고, spill·강제 삭제는
// **바이트 한도**(PrimaryMaxBytes)로 결정적으로 유발한다.
func newTestEnv(t *testing.T) *testEnv {
	t.Helper()
	base := t.TempDir()
	env := &testEnv{
		clock: newTestClock(),
		warns: newWarnCollector(),
		root:  filepath.Join(base, "primary"),
		spill: filepath.Join(base, "spill"),
	}
	env.cfg = Config{
		Root:            env.root,
		SpillRoot:       env.spill,
		Stream:          format.StreamReceived,
		Mode:            ModePerformance,
		SegmentBytes:    testSegmentBytes,
		BlockBytes:      testBlockBytes,
		MaxRecordBytes:  testMaxRecordBytes,
		WriteAlignBytes: format.DefaultWriteAlignBytes,
		Compression:     format.CompressionLZ4,
		// 타이머가 테스트 중에 끼어들지 않게 길게 둔다. commit과 보관은
		// 테스트가 직접 부른다.
		CommitInterval:    time.Hour,
		RetentionInterval: time.Hour,
		PollInterval:      5 * time.Millisecond,
		Logger:            slog.New(env.warns),
		Now:               env.clock.Now,
	}
	return env
}

// openWriter는 환경의 writer를 열고 t.Cleanup으로 닫는다.
func (e *testEnv) openWriter(t *testing.T) *StreamWriter {
	t.Helper()
	w, err := OpenWriter(e.cfg)
	if err != nil {
		t.Fatalf("OpenWriter: %v", err)
	}
	t.Cleanup(func() {
		// 이미 닫혔으면 nil이다(Close는 두 번 불러도 안전하다).
		err := w.Close()
		switch {
		case e.expectCloseError && err == nil:
			t.Error("writer Close가 성공했다. 공간이 없으면 마지막 commit이 " +
				"실패하므로 Close도 실패를 보고해야 한다")
		case e.expectCloseError:
			t.Logf("writer Close 실패(의도된 것): %v", err)
		case err != nil:
			t.Errorf("writer Close: %v", err)
		}
	})
	return w
}

// openReader는 소비자 reader를 열고 t.Cleanup으로 닫는다.
func (e *testEnv) openReader(t *testing.T, consumer string, start StartPosition) *StreamReader {
	t.Helper()
	r, err := OpenReader(e.cfg, ReaderConfig{Consumer: consumer, Start: start})
	if err != nil {
		t.Fatalf("OpenReader(%s): %v", consumer, err)
	}
	t.Cleanup(func() {
		if err := r.Close(); err != nil {
			t.Errorf("reader Close: %v", err)
		}
	})
	return r
}

// makeRecord는 결정적인 테스트 레코드를 만든다.
//
// 값은 i에서 유도하므로 읽은 쪽이 offset만으로 기대값을 다시 만들 수 있다.
// 실제 고객 로그를 쓰지 않는다 (AGENTS.md §8).
func makeRecord(i int) *Record {
	return &Record{
		EventTimeUs:   baseEventTimeUS + int64(i)*1_000_000,
		RecvTimeUs:    baseEventTimeUS + int64(i)*1_000_000 + 500,
		TenantId:      0, // 온프레미스 기본값 (ADR-0002)
		SiteId:        uint32(i % 7),
		DeviceId:      uint64(1000 + i%13),
		DeviceType:    uint32(100 + i%3),
		ModuleId:      uint32(2101 + i%5),
		SchemaVersion: 1,
		Flags:         uint32(i%2) * uint32(journalv1alpha1.Flag_FLAG_PARSE_PARTIAL),
		Raw:           []byte(rawLineFor(i)),
		Fields: []*Field{
			{FieldId: 10, Value: &journalv1alpha1.Field_I64{I64: int64(i)}},
			{FieldId: 20, Value: &journalv1alpha1.Field_Str{Str: "session-" + itoa(i)}},
			{FieldId: 30, Value: &journalv1alpha1.Field_Ip{Ip: []byte{10, 0, byte(i >> 8), byte(i)}}},
			{FieldId: 40, Value: &journalv1alpha1.Field_B{B: i%3 == 0}},
			{FieldId: 50, Value: &journalv1alpha1.Field_F64{F64: float64(i) * 1.5}},
			{FieldId: 60, Value: &journalv1alpha1.Field_TsUs{TsUs: baseEventTimeUS + int64(i)}},
			{FieldId: 70, Value: &journalv1alpha1.Field_Str{Str: "KR"}}, // country는 str (spec/journal/README.md §2)
			{FieldId: 80, Value: &journalv1alpha1.Field_StrList{
				StrList: &journalv1alpha1.StringList{Values: []string{"a" + itoa(i), "b"}},
			}},
			{FieldId: 90, Value: &journalv1alpha1.Field_I64List{
				I64List: &journalv1alpha1.Int64List{Values: []int64{int64(i), int64(i) * 2}},
			}},
		},
	}
}

// baseEventTimeUS는 테스트 레코드의 기준 시각이다(2025-12-01T00:00:00Z).
const baseEventTimeUS int64 = 1764547200_000_000

// rawLineFor는 원본 로그 한 줄을 흉내 낸다. 압축이 되도록 반복되는 모양을 쓴다
// (실제 보안 장비 로그도 필드 이름이 반복되어 4~6배 압축된다).
func rawLineFor(i int) string {
	return "date=2025-12-01 time=00:00:00 devname=\"test-fw-01\" devid=\"FG100ETEST\" " +
		"logid=\"0000000013\" type=\"traffic\" subtype=\"forward\" level=\"notice\" " +
		"srcip=10.0.0." + itoa(i%256) + " dstip=192.168.1." + itoa(i%128) + " " +
		"srcport=" + itoa(10000+i%5000) + " dstport=443 proto=6 action=\"accept\" " +
		"policyid=1 sessionid=" + itoa(i) + " sentbyte=" + itoa(1000+i) + " rcvdbyte=" + itoa(2000+i)
}

// itoa는 strconv.Itoa의 짧은 이름이다. 테스트 레코드 생성에서 반복해 쓴다.
func itoa(i int) string {
	if i == 0 {
		return "0"
	}
	negative := i < 0
	if negative {
		i = -i
	}
	var buf [20]byte
	pos := len(buf)
	for i > 0 {
		pos--
		buf[pos] = byte('0' + i%10)
		i /= 10
	}
	if negative {
		pos--
		buf[pos] = '-'
	}
	return string(buf[pos:])
}

// writeRecords는 n건을 쓰고 commit한다. 돌려주는 값은 첫 offset이다.
func writeRecords(t *testing.T, w *StreamWriter, n int) uint64 {
	t.Helper()
	first := w.NextOffset()
	for i := 0; i < n; i++ {
		if _, err := w.Append(makeRecord(i)); err != nil {
			t.Fatalf("Append(%d): %v", i, err)
		}
	}
	if err := w.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	return first
}

// readRecords는 n건을 읽어 offset을 돌려준다. 기한을 두어 테스트가 매달리지 않게 한다.
func readRecords(t *testing.T, r *StreamReader, n int) []uint64 {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	offsets := make([]uint64, 0, n)
	for len(offsets) < n {
		ok, err := r.Next(ctx)
		if err != nil {
			t.Fatalf("Next(%d번째): %v", len(offsets), err)
		}
		if !ok {
			t.Fatalf("Next가 %d번째에서 false를 돌려줬다(기한 초과)", len(offsets))
		}
		offsets = append(offsets, r.Offset())
	}
	return offsets
}

// segmentFiles는 두 위치의 .seg 파일 수를 센다.
func (e *testEnv) segmentFiles(t *testing.T) (primary, spill int) {
	t.Helper()
	count := func(dir string) int {
		entries, err := os.ReadDir(dir)
		if err != nil {
			if os.IsNotExist(err) {
				return 0
			}
			t.Fatalf("ReadDir(%s): %v", dir, err)
		}
		n := 0
		for _, entry := range entries {
			if _, err := format.ParseSegmentName(entry.Name()); err == nil {
				n++
			}
		}
		return n
	}
	lay := newLayout(e.cfg)
	return count(lay.segmentsDir(locationPrimary)), count(lay.segmentsDir(locationSpill))
}
