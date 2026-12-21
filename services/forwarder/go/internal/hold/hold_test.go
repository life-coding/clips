package hold

import (
	"testing"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	jv1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"github.com/life-coding/clips/services/forwarder/go/internal/testsink"
)

func record(i int) *jv1.JournalRecord {
	now := time.Now().UnixMicro()
	return &jv1.JournalRecord{EventTimeUs: now, RecvTimeUs: now, DeviceId: 1, DeviceType: 1, Raw: []byte{byte('a' + i)}}
}

// 시간·크기 중 큰 쪽(FW-D1): 크기 한도가 크면 sealed 뒤 경과 ÷ hold_max_age가 값이 된다. 소비자가 지나간 세그먼트는 세지 않는다.
func TestHoldRatio(t *testing.T) {
	j := testsink.NewJournalWith(t, func(c *journal.Config) {
		c.HoldMaxAge = 4 * time.Hour
		c.HoldMaxBytes = 1 << 40 // 크기 쪽은 0에 가깝게
	})
	cfg, err := j.Config("received")
	if err != nil {
		t.Fatal(err)
	}
	for i := range 2 {
		j.Append(t, record(i))
		if err := j.Writer.Rotate(); err != nil {
			t.Fatal(err)
		}
	}
	s := New(j.Config)
	if _, ok := s.HoldRatio("received", "forward-1"); ok {
		t.Fatal("offset 파일이 없는 소비자의 값을 냈다")
	}
	if err := journal.SetConsumerOffset(cfg, "forward-1", 0); err != nil {
		t.Fatal(err)
	}
	if err := journal.SetConsumerOffset(cfg, "forward-2", 2); err != nil {
		t.Fatal(err)
	}
	base := time.Now()
	s.now = func() time.Time { return base.Add(2 * time.Hour) }
	got, ok := s.HoldRatio("received", "forward-1")
	if !ok || got < 0.49 || got > 0.51 {
		t.Fatalf("2시간 / 4시간: got %v ok=%v", got, ok)
	}
	if got, ok := s.HoldRatio("received", "forward-2"); !ok || got != 0 {
		t.Fatalf("다 지나간 소비자: got %v ok=%v", got, ok)
	}
	s.now = func() time.Time { return base.Add(9 * time.Hour) }
	if got, _ := s.HoldRatio("received", "forward-1"); got != 1 {
		t.Fatalf("한도를 넘으면 1에서 자른다: got %v", got)
	}
}

// 크기 쪽: 붙잡은 바이트 ÷ hold_max_bytes. 기본 한도는 보류 세그먼트가 놓이는 위치 바이트 한도의 50%다(streams.md §3.4).
func TestHoldRatioBytes(t *testing.T) {
	j := testsink.NewJournalWith(t, func(c *journal.Config) { c.PrimaryMaxBytes = 4 << 20 })
	cfg, err := j.Config("received")
	if err != nil {
		t.Fatal(err)
	}
	j.Append(t, record(0))
	if err = j.Writer.Rotate(); err != nil {
		t.Fatal(err)
	}
	if err = journal.SetConsumerOffset(cfg, "forward-1", 0); err != nil {
		t.Fatal(err)
	}
	views, err := journal.ListSegments(cfg)
	if err != nil || len(views) == 0 || !views[0].Sealed {
		t.Fatalf("segments=%+v err=%v", views, err)
	}
	stats, _, err := journal.Stat(cfg)
	if err != nil {
		t.Fatal(err)
	}
	if lim := limitBytes(cfg, stats); lim != 2<<20 {
		t.Fatalf("기본 크기 한도: got %d want %d", lim, 2<<20)
	}
	got, ok := New(j.Config).HoldRatio("received", "forward-1")
	floor := float64(views[0].FileBytes) / float64(2<<20)
	if !ok || got < floor || got > 1 {
		t.Fatalf("got %v ok=%v (.seg만으로 %v 이상)", got, ok, floor)
	}
}
