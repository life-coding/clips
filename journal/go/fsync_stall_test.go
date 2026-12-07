// fsync 지연이 튈 때 append가 막히지 않는지 본다 (I1 D1: WSL에서 fsync가 가끔 수백 ms~초 단위로
// 튈 때 Go ingest의 journal_append p99가 1~8초까지 튀었다).
//
// 실제 디스크에 기대지 않으려고 syncHook으로 sync에 지연을 넣거나 sync를 막는다.
package journal

import (
	"context"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/life-coding/clips/journal/go/format"
	"google.golang.org/protobuf/proto"
)

// setSyncHook은 테스트 동안 syncHook을 바꾸고 끝나면 되돌린다.
//
// writer를 열기 **전에** 부른다(syncHook은 잠금 없이 읽힌다). Cleanup은 등록의 역순이므로
// writer Close가 먼저 돌고 그 뒤에 훅이 되돌려진다.
func setSyncHook(t *testing.T, h func(path string)) {
	t.Helper()
	prev := syncHook
	syncHook = h
	t.Cleanup(func() { syncHook = prev })
}

// syncGate는 켜져 있는 동안 sync를 막는 훅이다.
type syncGate struct {
	blocking atomic.Bool
	entered  atomic.Int64
	release  chan struct{}
	once     sync.Once
}

// newSyncGate는 훅을 건다. writer를 연 **뒤에** t.Cleanup(g.open)을 등록해야 한다 — 그래야
// 테스트가 중간에 실패해도 writer Close보다 먼저 sync를 풀어, Close가 영원히 기다리지 않는다.
func newSyncGate(t *testing.T) *syncGate {
	t.Helper()
	g := &syncGate{release: make(chan struct{})}
	setSyncHook(t, func(string) {
		if g.blocking.Load() {
			g.entered.Add(1)
			<-g.release
		}
	})
	return g
}

func (g *syncGate) open() {
	g.blocking.Store(false)
	g.once.Do(func() { close(g.release) })
}

// slowSyncEnv는 group commit이 실제로 도는(타이머 20ms) 작은 저널이다.
func slowSyncEnv(t *testing.T) *testEnv {
	t.Helper()
	env := newTestEnv(t)
	env.cfg.SegmentBytes = 64 << 20 // 세그먼트 전환이 끼지 않게 크게 둔다
	env.cfg.CommitInterval = 20 * time.Millisecond
	env.cfg.CommitBytes = 1 << 20
	return env
}

// TestSlowSyncDoesNotStallAppend: sync 하나가 오래(300ms) 걸려도 append 한 번은 그만큼 기다리지 않는다.
//
// 고치기 전에는 commit이 writer 잠금을 잡은 채 sync(세그먼트·색인·head·디렉터리, 네 번)를 기다려
// append 한 번이 sync 지연의 몇 배까지 멈췄다. 지금은 sync를 잠금 밖에서 하므로 append는 블록
// 압축·쓰기만 기다린다.
func TestSlowSyncDoesNotStallAppend(t *testing.T) {
	// sync 한 번을 길게(300ms) 둔다. append가 sync를 기다리면 지연이 이 값에 가깝고, 기다리지 않으면 블록 압축·쓰기(몇 ms)다.
	// 두 경우를 가르는 선을 sync 지연의 90%에 둔다 — -race·부하 걸린 CI의 스케줄 흔들림(관측: 한 번 164ms, C7b)이 섞여도
	// 기다림과 헷갈리지 않게 간격을 넓혔다(전에는 200ms 주입에 선 100ms, 최댓값 한 번만 봤다).
	const syncDelay = 300 * time.Millisecond
	var syncs atomic.Int64
	setSyncHook(t, func(string) {
		syncs.Add(1)
		time.Sleep(syncDelay)
	})
	env := slowSyncEnv(t)
	w := env.openWriter(t)

	recBytes, err := proto.Marshal(makeRecord(1))
	if err != nil {
		t.Fatalf("Marshal: %v", err)
	}
	// 정속 부하: 5ms마다 20건(초당 약 4,000건, 1MB/s 남짓). 지속되지 않은 양의 상한에 닿지 않는
	// 양이다 — 이 테스트는 "sync가 append를 직접 막는가"만 본다. 상한은 TestUnsyncedBytesAreBounded.
	syncsBefore := syncs.Load()
	var maxLat time.Duration
	slow := 0 // sync를 기다린 것으로 볼 만큼 느린 append 수
	deadline := time.Now().Add(2500 * time.Millisecond)
	for time.Now().Before(deadline) {
		for i := 0; i < 20; i++ {
			start := time.Now()
			if _, err := w.AppendRaw(recBytes, baseEventTimeUS); err != nil {
				t.Fatalf("AppendRaw: %v", err)
			}
			lat := time.Since(start)
			maxLat = max(maxLat, lat)
			if lat >= syncDelay*9/10 {
				slow++
			}
		}
		time.Sleep(5 * time.Millisecond)
	}
	n := syncs.Load() - syncsBefore
	if n < 4 {
		t.Fatalf("측정 중 sync가 %d번뿐이다. group commit이 돌지 않아 시험이 의미 없다", n)
	}
	// append가 잠금 안에서 sync를 기다린다면 sync마다(여기서는 4번 이상) 느린 append가 나온다. 스케줄 흔들림 한 번은
	// 기다림이 아니다 — 두 번 이상이면 실패다.
	if slow >= 2 {
		t.Errorf("sync(%v)를 기다린 것으로 보이는 append가 %d번(sync %d번), 최대 지연 %v", syncDelay, slow, n, maxLat)
	}
	t.Logf("sync %v 주입(%d번): append 최대 지연 %v, %v 이상 %d번", syncDelay, n, maxLat, syncDelay*9/10, slow)
}

// TestCommitStillWaitsForSync: 내구성 계약은 그대로다 — Commit은 sync가 끝난 뒤에 돌아오고,
// head(reader가 보는 위치)는 sync가 끝나기 전에는 앞으로 가지 않는다.
func TestCommitStillWaitsForSync(t *testing.T) {
	gate := newSyncGate(t)
	env := newTestEnv(t) // 타이머 1시간: commit은 테스트가 부른다
	w := env.openWriter(t)
	t.Cleanup(gate.open)

	for i := 0; i < 100; i++ {
		if _, err := w.Append(makeRecord(i)); err != nil {
			t.Fatalf("Append: %v", err)
		}
	}
	if err := w.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	if got := w.Metrics().HeadNextOffset; got != 100 {
		t.Fatalf("첫 commit 뒤 head = %d, want 100", got)
	}

	for i := 100; i < 200; i++ {
		if _, err := w.Append(makeRecord(i)); err != nil {
			t.Fatalf("Append: %v", err)
		}
	}
	gate.blocking.Store(true)
	done := make(chan error, 1)
	go func() { done <- w.Commit() }()
	waitUntil(t, "sync 진입", func() bool { return gate.entered.Load() > 0 })

	// sync가 막힌 동안: Commit은 돌아오지 않고, append·지표는 막히지 않고, head는 그대로다.
	select {
	case err := <-done:
		t.Fatalf("sync가 끝나기 전에 Commit이 돌아왔다(err=%v)", err)
	case <-time.After(50 * time.Millisecond):
	}
	appendDone := make(chan error, 1)
	go func() {
		_, err := w.Append(makeRecord(200))
		appendDone <- err
	}()
	select {
	case err := <-appendDone:
		if err != nil {
			t.Fatalf("Append: %v", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("sync가 막힌 동안 append가 막혔다")
	}
	metricsDone := make(chan WriterMetrics, 1)
	go func() { metricsDone <- w.Metrics() }()
	select {
	case m := <-metricsDone:
		if m.HeadNextOffset != 100 {
			t.Fatalf("sync 전에 head가 움직였다: %d, want 100", m.HeadNextOffset)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("sync가 막힌 동안 Metrics가 막혔다")
	}
	head, found, err := w.offsets.readHead()
	if err != nil || !found || head.NextOffset != 100 {
		t.Fatalf("sync 전 head 파일 = %+v found=%v err=%v, want next_offset 100", head, found, err)
	}

	gate.open()
	if err := <-done; err != nil {
		t.Fatalf("Commit: %v", err)
	}
	// Commit을 부르기 전에 append한 200건은 반드시 공개된다. 그 뒤의 1건(offset 200)은 이번
	// commit이 가져갔을 수도, 아닐 수도 있다.
	if got := w.Metrics().HeadNextOffset; got < 200 {
		t.Fatalf("Commit 뒤 head = %d, want >= 200", got)
	}
	if err := w.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	if got := w.Metrics().HeadNextOffset; got != 201 {
		t.Fatalf("두 번째 Commit 뒤 head = %d, want 201", got)
	}

	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	for want := uint64(0); want < 201; want++ {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		ok, err := r.Next(ctx)
		cancel()
		if err != nil || !ok {
			t.Fatalf("offset %d 읽기: ok=%v err=%v", want, ok, err)
		}
		if got := r.Offset(); got != want {
			t.Fatalf("offset %d, want %d", got, want)
		}
	}
}

// TestUnsyncedBytesAreBounded: sync가 아예 멈추면 append도 결국 멈춘다(역압). 지속되지 않은 데이터가
// 끝없이 쌓이지 않고, 전원 장애 때 잃을 수 있는 양에 상한이 있다.
func TestUnsyncedBytesAreBounded(t *testing.T) {
	gate := newSyncGate(t)
	env := slowSyncEnv(t)
	env.cfg.CommitBytes = 256 << 10
	w := env.openWriter(t)
	t.Cleanup(gate.open)

	// 압축되지 않는 바이트여야 디스크에 쓰는 양이 입력과 같아져 상한에 닿는다. 같은 레코드를
	// 되풀이하면 LZ4가 수십 배로 줄여 상한에 닿기 전에 다 들어간다. 이 테스트는 읽지 않으므로
	// protobuf일 필요가 없다(AppendRaw는 바이트를 그대로 싣는다).
	const recLen = 4 << 10
	pool := make([]byte, 1<<20)
	rng := uint64(0x9E3779B97F4A7C15)
	for i := range pool {
		rng ^= rng << 13
		rng ^= rng >> 7
		rng ^= rng << 17
		pool[i] = byte(rng)
	}
	gate.blocking.Store(true)
	var appended atomic.Int64
	finished := make(chan struct{})
	go func() {
		defer close(finished)
		// 상한의 8배를 넣는다. 상한이 없으면 금방 다 들어간다.
		total := int(8 * maxUnsyncedCommits * env.cfg.CommitBytes / recLen)
		for i := 0; i < total; i++ {
			off := (i * 4093) % (len(pool) - recLen)
			if _, err := w.AppendRaw(pool[off:off+recLen], baseEventTimeUS); err != nil {
				t.Errorf("AppendRaw: %v", err)
				return
			}
			appended.Add(1)
		}
	}()

	// 멈출 때까지 기다린다: 100ms 동안 늘지 않으면 막힌 것이다.
	var last int64 = -1
	waitUntil(t, "append가 역압으로 멈춤", func() bool {
		select {
		case <-finished:
			t.Fatalf("sync가 멈췄는데 append %d건이 다 들어갔다. 지속되지 않은 양에 상한이 없다", appended.Load())
		default:
		}
		n := appended.Load()
		stalled := n == last
		last = n
		time.Sleep(100 * time.Millisecond)
		return stalled && n > 0
	})
	// 디스크에 쓰였지만 지속되지 않은 양(압축 후)은 writer가 센다. 상한 + 블록 하나를 넘지 않아야 한다.
	w.mu.Lock()
	pending := w.unsyncedBytes + w.inflightBytes
	w.mu.Unlock()
	limit := maxUnsyncedCommits*env.cfg.CommitBytes + int64(cap(w.frameBuf))
	if pending > limit {
		t.Errorf("sync가 멈춘 동안 지속되지 않은 양 %d바이트 > 상한 %d바이트", pending, limit)
	}
	t.Logf("sync 정지 중 append %d건, 지속되지 않은 양 %d바이트(상한 %d)에서 멈춤", appended.Load(), pending, limit)

	gate.open()
	<-finished
	if err := w.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	if got, want := w.Metrics().HeadNextOffset, w.NextOffset(); got != want {
		t.Fatalf("head = %d, want %d", got, want)
	}
}

// waitUntil은 cond가 참이 될 때까지 최대 5초 기다린다.
func waitUntil(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("%s: 5초 안에 일어나지 않았다", what)
		}
		time.Sleep(time.Millisecond)
	}
}

// TestBatchStaysContiguousUnderBackpressure: AppendBatch가 역압으로 기다리는 동안 다른 고루틴이 Append해도
// 배치의 offset은 끊기지 않는다(firstOffset부터 연속). 기다리는 동안 mu를 놓기 때문에 따로 지켜야 하는 성질이다.
func TestBatchStaysContiguousUnderBackpressure(t *testing.T) {
	gate := newSyncGate(t)
	env := slowSyncEnv(t)
	env.cfg.CommitBytes = 64 << 10
	w := env.openWriter(t)
	t.Cleanup(gate.open)

	// 서로 다른 레코드로 배치를 만든다. Raw에 압축이 잘 안 되는 바이트를 넣어 상한에 닿게 한다.
	batch := make([]*Record, 200)
	for i := range batch {
		rec := makeRecord(i)
		raw := make([]byte, 4<<10)
		x := uint64(i)*0x9E3779B97F4A7C15 + 1
		for j := range raw {
			x ^= x << 13
			x ^= x >> 7
			x ^= x << 17
			raw[j] = byte(x)
		}
		rec.Raw = raw
		batch[i] = rec
	}

	gate.blocking.Store(true)
	type result struct {
		first uint64
		err   error
	}
	batchDone := make(chan result, 1)
	go func() {
		first, err := w.AppendBatch(batch)
		batchDone <- result{first, err}
	}()
	waitUntil(t, "배치가 역압으로 기다림", func() bool {
		w.mu.Lock()
		defer w.mu.Unlock()
		return w.committing && w.nextOffset > 0
	})
	singleDone := make(chan result, 1)
	go func() {
		off, err := w.Append(makeRecord(999))
		singleDone <- result{off, err}
	}()
	time.Sleep(50 * time.Millisecond) // 끼어들 기회를 준다
	gate.open()

	b := <-batchDone
	s := <-singleDone
	if b.err != nil || s.err != nil {
		t.Fatalf("AppendBatch err=%v, Append err=%v", b.err, s.err)
	}
	if s.first >= b.first && s.first < b.first+uint64(len(batch)) {
		t.Fatalf("Append(offset %d)가 배치 [%d, %d) 사이에 끼어들었다", s.first, b.first, b.first+uint64(len(batch)))
	}
	if err := w.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	if got, want := w.Metrics().HeadNextOffset, uint64(len(batch)+1); got != want {
		t.Fatalf("head = %d, want %d", got, want)
	}
}
