package testsink

import (
	"log/slog"
	"os"
	"path/filepath"
	"sort"
	"testing"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/journal/go/format"
	jv1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
)

// Journal은 시험용 Journal 하나다(durable 모드, t.TempDir 아래). 공유 tmpfs를 쓰지 않는다 — 다른 흐름이 같은 머신에서 일한다.
type Journal struct {
	Root   string
	Writer *journal.StreamWriter
	cfg    journal.Config
}

// NewJournal은 received 스트림 writer를 연다. 세그먼트를 작게(256 KiB) 잡아 세그먼트 전환을 시험할 수 있게 한다.
func NewJournal(t testing.TB) *Journal {
	t.Helper()
	return NewJournalWith(t, nil)
}

// NewJournalWith는 NewJournal과 같되 열기 전에 mut으로 설정을 고친다(보류 한도·필수 소비자·모드 등).
// performance 모드로 바꾸면 SpillRoot를 t.TempDir로 채운다.
func NewJournalWith(t testing.TB, mut func(*journal.Config)) *Journal {
	t.Helper()
	root := t.TempDir()
	cfg := journal.Config{
		Root: root, Stream: format.StreamReceived, Mode: journal.ModeDurable,
		SegmentBytes: 256 << 10, BlockBytes: format.MinBlockBytes, MaxRecordBytes: 8 << 10,
		WriteAlignBytes: format.DefaultWriteAlignBytes, Compression: format.CompressionLZ4,
		CommitInterval: time.Hour, RetentionInterval: time.Hour, PollInterval: 5 * time.Millisecond,
		Logger: slog.New(slog.DiscardHandler),
	}
	if mut != nil {
		mut(&cfg)
	}
	if cfg.Mode == journal.ModePerformance && cfg.SpillRoot == "" {
		cfg.SpillRoot = t.TempDir()
	}
	w, err := journal.OpenWriter(cfg)
	if err != nil {
		t.Fatalf("OpenWriter: %v", err)
	}
	t.Cleanup(func() {
		if err := w.Close(); err != nil {
			t.Errorf("writer Close: %v", err)
		}
	})
	return &Journal{Root: root, Writer: w, cfg: cfg}
}

// Config는 스트림의 reader 설정이다(rule.Options.JournalConfig).
func (j *Journal) Config(stream string) (journal.Config, error) {
	c := j.cfg
	c.Stream = stream
	return c, nil
}

// Append는 레코드를 쓰고 커밋해 reader가 보게 한다. 첫 offset을 돌려준다.
func (j *Journal) Append(t testing.TB, recs ...*jv1.JournalRecord) uint64 {
	t.Helper()
	first, err := j.Writer.AppendBatch(recs)
	if err != nil {
		t.Fatalf("AppendBatch: %v", err)
	}
	if err := j.Writer.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	return first
}

// DropOldestSegments는 가장 오래된 세그먼트 n개를 지운다 — 보류 한도를 넘어 지워진 상황(잃은 구간) 흉내.
// 시험 전용: writer는 sealed 세그먼트를 다시 열지 않으므로 지워도 쓰기에 영향이 없다.
func (j *Journal) DropOldestSegments(t testing.TB, n int) {
	t.Helper()
	dir := filepath.Join(j.Root, format.StreamReceived, "segments")
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	var segs []string
	for _, e := range entries {
		if filepath.Ext(e.Name()) == ".seg" {
			segs = append(segs, e.Name())
		}
	}
	sort.Strings(segs)
	if len(segs) <= n {
		t.Fatalf("세그먼트가 %d개뿐이다", len(segs))
	}
	for _, name := range segs[:n] {
		base := name[:len(name)-len(".seg")]
		for _, ext := range []string{".seg", ".idx"} {
			if err := os.Remove(filepath.Join(dir, base+ext)); err != nil && !os.IsNotExist(err) {
				t.Fatal(err)
			}
		}
	}
}
