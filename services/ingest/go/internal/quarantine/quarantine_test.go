package quarantine

import (
	"bytes"
	"context"
	"errors"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/life-coding/clips/services/ingest/go/internal/unmatched"
)

func cand(dev uint64) unmatched.ID {
	k := unmatched.MakeKey(0, dev, "lt", []byte("kind"))
	return k.ID()
}

// write는 묶음 하나를 바로 쓴다(Run 고루틴 없이).
func write(t *testing.T, s *Store, id unmatched.ID, recv time.Time, n int, raw string) {
	t.Helper()
	b := s.Get()
	for i := 0; i < n; i++ {
		if !b.Add(id, recv.UnixMicro()+int64(i), 7, "udp-514", netip.MustParseAddr("192.0.2.1"), []byte(raw)) {
			t.Fatal("담지 못했다")
		}
	}
	s.write(b)
}

func open(t *testing.T, dir string, now *time.Time, maxBytes int64) *Store {
	t.Helper()
	s, err := Open(Config{Dir: dir, MaxBytes: maxBytes, Now: func() time.Time { return *now }})
	if err != nil {
		t.Fatal(err)
	}
	return s
}

// TestRetentionAndCapacity: 7일이 지난 파일과 용량을 넘긴 가장 오래된 파일을 지우고 지운 줄·바이트를 센다(IC-N13).
func TestRetentionAndCapacity(t *testing.T) {
	now := time.Date(2026, 12, 7, 12, 0, 0, 0, time.UTC)
	s := open(t, t.TempDir(), &now, 1<<20)
	a, b := cand(1), cand(2)
	write(t, s, a, now.Add(-8*24*time.Hour), 3, "old")
	write(t, s, a, now.Add(-time.Hour), 2, "new")
	write(t, s, b, now.Add(-2*time.Hour), 1, "other")
	if u := s.Usage(); u.Lines != 6 || u.Files != 3 || u.WrittenLines != 6 {
		t.Fatalf("쓴 뒤 %+v", u)
	}
	s.Sweep()
	u := s.Usage()
	if u.Lines != 3 || u.DeletedLines != 3 || u.DeletedBytes == 0 {
		t.Fatalf("기간 규칙 뒤 %+v", u)
	}
	// 용량: 상한을 넘기면 가장 오래된 파일(b, 2시간 전)부터 지운다.
	big := strings.Repeat("x", 600<<10)
	write(t, s, a, now, 1, big)
	write(t, s, a, now.Add(time.Minute), 1, big)
	u = s.Usage()
	if u.BytesUsed > 1<<20 || s.CandidateSummary(b).Lines != 0 {
		t.Fatalf("용량 규칙 뒤 %+v, b %d줄", u, s.CandidateSummary(b).Lines)
	}

	// 다시 열면 남은 파일로 사용량을 되살린다.
	s2 := open(t, s.cfg.Dir, &now, 1<<20)
	if got, want := s2.Usage(), s.Usage(); got.Lines != want.Lines || got.BytesUsed != want.BytesUsed || got.Files != want.Files {
		t.Fatalf("다시 연 사용량 %+v, 기대 %+v", got, want)
	}
}

// TestPageNewestFirst: 조회는 수신 시각 내림차순이고 건너뛰기·다음 쪽이 맞다.
func TestPageNewestFirst(t *testing.T) {
	now := time.Date(2026, 12, 7, 12, 0, 0, 0, time.UTC)
	s := open(t, t.TempDir(), &now, 0)
	id := cand(1)
	write(t, s, id, now.Add(-2*time.Hour), 3, "a")
	write(t, s, id, now, 2, "b")
	got, more, err := s.Page(id, 0, 4)
	if err != nil || !more || len(got) != 4 {
		t.Fatalf("첫 쪽 %d줄 more=%v err=%v", len(got), more, err)
	}
	for i := 1; i < len(got); i++ {
		if got[i].RecvUS > got[i-1].RecvUS {
			t.Fatalf("내림차순이 아니다: %d > %d", got[i].RecvUS, got[i-1].RecvUS)
		}
	}
	if string(got[0].Raw) != "b" || got[0].Listener != "udp-514" || got[0].Addr.String() != "192.0.2.1" || got[0].DeviceID != 7 {
		t.Fatalf("첫 줄 %+v", got[0])
	}
	rest, more, _ := s.Page(id, 4, 4)
	if len(rest) != 1 || more || string(rest[0].Raw) != "a" {
		t.Fatalf("둘째 쪽 %+v more=%v", rest, more)
	}
	if none, _, _ := s.Page(cand(99), 0, 10); len(none) != 0 {
		t.Fatal("없는 후보에서 줄이 나왔다")
	}
}

// TestHostileFiles: 깨진 꼬리는 버리고, 이 패키지가 만든 모양이 아닌 디렉터리·파일 이름은 읽지 않는다(경로 조작 방지).
// 상한을 넘는 줄은 격리하지 않는다.
func TestHostileFiles(t *testing.T) {
	now := time.Date(2026, 12, 7, 12, 0, 0, 0, time.UTC)
	dir := t.TempDir()
	s := open(t, dir, &now, 0)
	id := cand(1)
	write(t, s, id, now, 2, "ok")
	files, _ := filepath.Glob(filepath.Join(dir, id.String(), "*.q"))
	if len(files) != 1 {
		t.Fatalf("파일 %v", files)
	}
	f, err := os.OpenFile(files[0], os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		t.Fatal(err)
	}
	_, _ = f.Write([]byte{0xff, 0xff, 0xff, 0x7f, 1, 2, 3}) // 거대한 길이를 적은 깨진 꼬리
	_ = f.Close()
	for _, junk := range []string{"../escape", "NOT-HEX", strings.Repeat("g", 32)} {
		_ = os.MkdirAll(filepath.Join(dir, junk), 0o700)
	}
	_ = os.WriteFile(filepath.Join(dir, id.String(), "../../x.q"), []byte("x"), 0o600)
	_ = os.WriteFile(filepath.Join(dir, id.String(), "evil.q"), []byte("x"), 0o600)
	s2 := open(t, dir, &now, 0)
	if u := s2.Usage(); u.Lines != 2 || u.Files != 1 {
		t.Fatalf("다시 연 사용량 %+v", u)
	}
	got, _, err := s2.Page(id, 0, 10)
	if err != nil || len(got) != 2 {
		t.Fatalf("깨진 꼬리 뒤 조회 %d줄 %v", len(got), err)
	}
	if s2.Get().Add(id, 1, 1, "", netip.Addr{}, bytes.Repeat([]byte("x"), MaxRawBytes+1)) {
		t.Fatal("상한을 넘는 줄을 담았다")
	}
	for _, name := range []string{"1-2.q", "123-0.q"} {
		if _, _, ok := parseFileName(name); !ok {
			t.Errorf("%s를 읽지 못했다", name)
		}
	}
	for _, name := range []string{"../1-2.q", "1-2.q.tmp", "-1-2.q", "1_2.q", "a-1.q", "1-.q"} {
		if _, _, ok := parseFileName(name); ok {
			t.Errorf("%s를 받았다", name)
		}
	}
}

// TestReprocessKeepsUnmatched: 재처리는 시작 때 있던 파일만 다루고, 맞지 않은 줄은 새 세대 파일에 남기고 원래 파일을 지운다.
// 재처리 중 새로 온 줄은 섞이지 않는다. 실패하면 파일을 그대로 두고 failed가 된다.
func TestReprocessKeepsUnmatched(t *testing.T) {
	now := time.Now().UTC()
	s := open(t, t.TempDir(), &now, 0)
	id := cand(1)
	write(t, s, id, now, 5, "line")
	release := make(chan struct{})
	var seen int
	st, err := s.StartReprocess(context.Background(), id, 9, func(_ context.Context, es []Entry) ([]int, error) {
		<-release
		seen += len(es)
		return []int{0, 3}, nil
	})
	if err != nil || st.State != StateRunning || st.LinesTotal != 5 {
		t.Fatalf("시작 %+v %v", st, err)
	}
	if _, err := s.StartReprocess(context.Background(), id, 9, nil); !errors.Is(err, ErrBusy) {
		t.Fatalf("두 번째 시작 %v", err)
	}
	write(t, s, id, now, 1, "late") // 재처리 중 새로 온 줄
	close(release)
	deadline := time.Now().Add(5 * time.Second)
	for s.State(id).State == StateRunning && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	st = s.State(id)
	if st.State != StateDone || st.LinesDone != 3 || st.LinesUnmatched != 2 || seen != 5 || st.Revision != 9 {
		t.Fatalf("끝 %+v, 본 줄 %d", st, seen)
	}
	if sum := s.CandidateSummary(id); sum.Lines != 3 { // 남긴 2 + 늦게 온 1
		t.Fatalf("남은 줄 %d", sum.Lines)
	}
	if u := s.Usage(); u.ReprocessedLines != 3 || u.DeletedLines != 0 {
		t.Fatalf("사용량 %+v — 재처리로 지운 것은 지운 건수가 아니다", u)
	}
	if again, _ := s.StartReprocess(context.Background(), id, 9, nil); again.State != StateDone {
		t.Fatalf("done 뒤 다시 시작 %+v", again)
	}

	// 실패: 파일을 지우지 않는다.
	id2 := cand(2)
	write(t, s, id2, now, 2, "x")
	_, _ = s.StartReprocess(context.Background(), id2, 9, func(context.Context, []Entry) ([]int, error) {
		return nil, errors.New("journal 닫힘")
	})
	for s.State(id2).State == StateRunning {
		time.Sleep(5 * time.Millisecond)
	}
	if st := s.State(id2); st.State != StateFailed || s.CandidateSummary(id2).Lines != 2 {
		t.Fatalf("실패 %+v, 남은 줄 %d", st, s.CandidateSummary(id2).Lines)
	}
}

// TestDropWhenBackedUp: 쓰기가 밀려 묶음이 없으면 Get이 nil이고(기다리지 않는다) 버린 줄을 센다.
func TestDropWhenBackedUp(t *testing.T) {
	now := time.Now()
	s := open(t, t.TempDir(), &now, 0)
	var held []*Batch
	for b := s.Get(); b != nil; b = s.Get() {
		held = append(held, b)
	}
	if len(held) != queueBatches {
		t.Fatalf("묶음 %d", len(held))
	}
	s.Drop(3)
	if s.Usage().Dropped != 3 {
		t.Fatal("버린 줄을 세지 않았다")
	}
}

// TestCandidateLimit: 격리 후보 수에 상한이 있다. 넘는 새 후보의 줄은 디렉터리를 만들지 않고 dropped로 센다. 이미 있는 후보는
// 계속 쓰고, 후보가 지워져 자리가 나면 새 후보를 다시 받는다.
func TestCandidateLimit(t *testing.T) {
	now := time.Date(2026, 12, 7, 12, 0, 0, 0, time.UTC)
	dir := t.TempDir()
	s, err := Open(Config{Dir: dir, MaxBytes: 1 << 30, MaxCandidates: 2, Now: func() time.Time { return now }})
	if err != nil {
		t.Fatal(err)
	}
	write(t, s, cand(1), now.Add(-8*24*time.Hour), 1, "a")
	write(t, s, cand(2), now, 1, "b")
	write(t, s, cand(3), now, 2, "c") // 상한을 넘는 새 후보
	write(t, s, cand(1), now, 1, "a2")
	u := s.Usage()
	if u.Dropped != 2 || u.WrittenLines != 3 || s.CandidateSummary(cand(3)).Lines != 0 || s.CandidateSummary(cand(1)).Lines != 2 {
		t.Fatalf("상한 뒤 %+v", u)
	}
	ents, err := os.ReadDir(dir)
	if err != nil || len(ents) != 2 {
		t.Fatalf("후보 디렉터리 %d개, 기대 2 (%v)", len(ents), err)
	}
	// 후보 1의 옛 파일만 지워져도 후보 1은 남는다. 후보 2를 기간 규칙으로 지우면 자리가 난다.
	now = now.Add(8 * 24 * time.Hour)
	s.Sweep()
	write(t, s, cand(3), now, 1, "c2")
	if got := s.CandidateSummary(cand(3)).Lines; got != 1 {
		t.Fatalf("자리가 난 뒤 새 후보 %d줄, 기대 1", got)
	}
}
