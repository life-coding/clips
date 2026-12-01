// writer·reader의 기본 동작 테스트: 왕복, 세그먼트 전환, offset 커밋, 탐색,
// 설정 키, 그리고 "쓰기 경로에서 레코드마다 할당하지 않는다"의 검증.
package journal

import (
	"context"
	"errors"
	"testing"
	"time"

	"github.com/life-coding/clips/journal/go/format"
	"google.golang.org/protobuf/proto"
)

// TestWriteReadRoundTrip은 쓴 레코드가 **값까지 그대로** 돌아오는지 본다.
// 이 왕복이 깨지면 그 아래 모든 테스트는 의미가 없다.
func TestWriteReadRoundTrip(t *testing.T) {
	env := newTestEnv(t)
	w := env.openWriter(t)

	const count = 500
	writeRecords(t, w, count)

	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	for i := 0; i < count; i++ {
		ok, err := r.Next(ctx)
		if err != nil {
			t.Fatalf("Next(%d): %v", i, err)
		}
		if !ok {
			t.Fatalf("Next(%d)가 false다", i)
		}
		if got := r.Offset(); got != uint64(i) {
			t.Fatalf("offset = %d, want %d", got, i)
		}
		got, err := r.Record()
		if err != nil {
			t.Fatalf("Record(%d): %v", i, err)
		}
		want := makeRecord(i)
		if !proto.Equal(got, want) {
			t.Fatalf("레코드 %d 불일치:\n got %v\nwant %v", i, got, want)
		}
		// RecordBytes는 디코딩 없이 같은 레코드를 줘야 한다.
		var decoded Record
		if err := proto.Unmarshal(r.RecordBytes(), &decoded); err != nil {
			t.Fatalf("RecordBytes(%d) 디코딩: %v", i, err)
		}
		if !proto.Equal(&decoded, want) {
			t.Fatalf("RecordBytes %d가 Record()와 다르다", i)
		}
		if got := r.EventTimeUS(); got != want.GetEventTimeUs() {
			t.Errorf("EventTimeUS(%d) = %d, want %d", i, got, want.GetEventTimeUs())
		}
	}
	if r.SkippedRecords() != 0 {
		t.Errorf("건너뛴 레코드 %d건. 손상이 없어야 한다", r.SkippedRecords())
	}
}

// TestSegmentRollAndSeal은 세그먼트가 차면 닫히고 새 세그먼트로 넘어가는지,
// 그리고 reader가 세그먼트 경계를 넘어 끊김 없이 읽는지 본다.
func TestSegmentRollAndSeal(t *testing.T) {
	env := newTestEnv(t)
	w := env.openWriter(t)

	// 세그먼트 하나에 블록 두어 개가 들어가므로 수천 건이면 여러 번 넘어간다.
	const count = 4000
	writeRecords(t, w, count)

	views, err := ListSegments(env.cfg)
	if err != nil {
		t.Fatalf("ListSegments: %v", err)
	}
	if len(views) < 2 {
		t.Fatalf("세그먼트가 %d개다. 전환이 일어나야 한다", len(views))
	}
	// 마지막을 뺀 세그먼트는 모두 sealed이고 offset이 이어져야 한다.
	for i, view := range views[:len(views)-1] {
		if !view.Sealed {
			t.Errorf("세그먼트 %d(base=%d)가 sealed가 아니다", i, view.BaseOffset)
		}
		if next := views[i+1].BaseOffset; view.NextOffset != next {
			t.Errorf("세그먼트 %d의 next_offset=%d인데 다음 base_offset=%d. offset에 구멍이 있다",
				i, view.NextOffset, next)
		}
	}
	if views[0].BaseOffset != 0 {
		t.Errorf("첫 세그먼트 base_offset = %d, want 0", views[0].BaseOffset)
	}

	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	offsets := readRecords(t, r, count)
	for i, offset := range offsets {
		if offset != uint64(i) {
			t.Fatalf("%d번째 레코드의 offset = %d. 세그먼트 경계에서 건너뛰었다", i, offset)
		}
	}
}

// TestAppendDoesNotAllocate는 "쓰기 경로에서 레코드마다 할당하지 않는다"를 지킨다
// (AGENTS.md §5.6). 회귀를 잡는 것이 목적이다.
//
// 측정 대상은 AppendRaw다. Append는 protobuf 직렬화를 포함하는데 protobuf-go가
// 내부에서 할당할 수 있고, 그것은 이 패키지가 통제하지 못한다. 직렬화된 바이트를
// 받은 뒤의 경로(프레이밍, 압축, 쓰기)가 할당하지 않아야 한다.
func TestAppendDoesNotAllocate(t *testing.T) {
	env := newTestEnv(t)
	// commit·보관 타이머가 끼어들면 측정이 흔들린다. 이미 1시간으로 두었다.
	w := env.openWriter(t)

	recBytes, err := proto.Marshal(makeRecord(1))
	if err != nil {
		t.Fatalf("Marshal: %v", err)
	}

	// 버퍼가 커지는 첫 몇 번의 할당을 지나간다.
	for i := 0; i < 2000; i++ {
		if _, err := w.AppendRaw(recBytes, baseEventTimeUS); err != nil {
			t.Fatalf("예열 AppendRaw: %v", err)
		}
	}

	allocs := testing.AllocsPerRun(2000, func() {
		if _, err := w.AppendRaw(recBytes, baseEventTimeUS); err != nil {
			t.Fatalf("AppendRaw: %v", err)
		}
	})
	// 블록을 내보낼 때(수십 건마다 한 번) 색인 항목 슬라이스가 자랄 수 있다.
	// 레코드 하나당 1회 미만이면 "레코드마다 할당하지 않는다"가 지켜진 것이다.
	if allocs >= 1 {
		t.Errorf("AppendRaw 1건당 할당 %.2f회. 레코드마다 할당하지 않아야 한다", allocs)
	}
}

// TestAtLeastOnceDelivery는 커밋 전에 죽으면 같은 레코드를 다시 받는지 본다
// (segment-format.md §9 전달 보장).
func TestAtLeastOnceDelivery(t *testing.T) {
	env := newTestEnv(t)
	w := env.openWriter(t)
	writeRecords(t, w, 100)

	// 10건을 읽고 커밋한다.
	first, err := OpenReader(env.cfg, ReaderConfig{Consumer: format.ConsumerStore, Start: StartEarliest})
	if err != nil {
		t.Fatalf("OpenReader: %v", err)
	}
	readRecords(t, first, 10)
	if err := first.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	// 커밋하지 않고 5건을 더 읽는다. 이 5건은 다시 받아야 한다.
	readRecords(t, first, 5)
	if err := first.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}

	second := env.openReader(t, format.ConsumerStore, StartEarliest)
	offsets := readRecords(t, second, 1)
	if offsets[0] != 10 {
		t.Errorf("재시작 후 첫 offset = %d, want 10 (커밋한 곳부터 다시 읽는다)", offsets[0])
	}
}

// TestStartPositionDefaults는 소비자 이름에 따른 기본 시작 위치를 본다
// (streams.md §2: store·archive는 earliest, realtime·forward-*는 latest).
func TestStartPositionDefaults(t *testing.T) {
	env := newTestEnv(t)
	w := env.openWriter(t)
	writeRecords(t, w, 50)

	cases := []struct {
		consumer string
		want     uint64
	}{
		{format.ConsumerStore, 0},
		{format.ConsumerArchive, 0},
		{format.ConsumerRealtime, 50},
		{"forward-syslog-a", 50},
	}
	for _, c := range cases {
		t.Run(c.consumer, func(t *testing.T) {
			// Start를 비워 둬 기본값이 쓰이게 한다.
			r := env.openReader(t, c.consumer, "")
			if got := r.nextReadOffset; got != c.want {
				t.Errorf("%s의 시작 offset = %d, want %d", c.consumer, got, c.want)
			}
		})
	}
}

// TestSeekByTime은 시간 기준 재처리 위치를 본다 (segment-format.md §5.1).
//
// 블록 색인은 블록 단위이므로 정확한 레코드가 아니라 **그 레코드가 들어 있는
// 블록의 시작**을 준다. 그래서 검증은 "목표 시각 이전으로 충분히 되돌아갔고,
// 목표 레코드를 지나치지 않았다"다.
func TestSeekByTime(t *testing.T) {
	env := newTestEnv(t)
	w := env.openWriter(t)

	const count = 2000
	writeRecords(t, w, count)

	const target = 1500
	targetTime := makeRecord(target).GetEventTimeUs()

	offset, err := ResolveOffsetForTime(env.cfg, targetTime)
	if err != nil {
		t.Fatalf("ResolveOffsetForTime: %v", err)
	}
	if offset > uint64(target) {
		t.Fatalf("시간 탐색이 목표를 지나쳤다: offset=%d > target=%d. 레코드를 놓친다", offset, target)
	}

	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	if err := r.SeekToTime(targetTime); err != nil {
		t.Fatalf("SeekToTime: %v", err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	// 목표 시각 이후의 첫 레코드를 찾는다. 최종 판정은 event_time으로 한다.
	for {
		ok, err := r.Next(ctx)
		if err != nil {
			t.Fatalf("Next: %v", err)
		}
		if !ok {
			t.Fatal("목표 레코드를 찾지 못했다")
		}
		if r.EventTimeUS() >= targetTime {
			if r.Offset() != uint64(target) {
				t.Errorf("목표 시각의 첫 레코드 offset = %d, want %d", r.Offset(), target)
			}
			return
		}
	}
}

// TestSeekToEarliestAndLatest는 offset 되돌리기·건너뛰기를 본다.
func TestSeekToEarliestAndLatest(t *testing.T) {
	env := newTestEnv(t)
	w := env.openWriter(t)
	writeRecords(t, w, 100)

	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	readRecords(t, r, 30)

	if err := r.SeekToEarliest(); err != nil {
		t.Fatalf("SeekToEarliest: %v", err)
	}
	if offsets := readRecords(t, r, 1); offsets[0] != 0 {
		t.Errorf("SeekToEarliest 후 첫 offset = %d, want 0", offsets[0])
	}

	if err := r.SeekToLatest(); err != nil {
		t.Fatalf("SeekToLatest: %v", err)
	}
	if got := r.nextReadOffset; got != 100 {
		t.Errorf("SeekToLatest 후 위치 = %d, want 100", got)
	}
	// latest 뒤에는 읽을 것이 없다. 짧은 기한으로 "기다린다"를 확인한다.
	ctx, cancel := context.WithTimeout(context.Background(), 100*time.Millisecond)
	defer cancel()
	if ok, err := r.Next(ctx); ok || !errors.Is(err, context.DeadlineExceeded) {
		t.Errorf("Next = (%v, %v), want (false, DeadlineExceeded)", ok, err)
	}
}

// TestReaderWaitsForWriter는 reader가 head까지만 읽고 그 뒤를 기다리는지 본다
// (segment-format.md §8).
func TestReaderWaitsForWriter(t *testing.T) {
	env := newTestEnv(t)
	w := env.openWriter(t)
	r := env.openReader(t, format.ConsumerStore, StartEarliest)

	// commit 전에는 아무것도 보이지 않아야 한다.
	if _, err := w.Append(makeRecord(0)); err != nil {
		t.Fatalf("Append: %v", err)
	}
	shortCtx, cancelShort := context.WithTimeout(context.Background(), 100*time.Millisecond)
	defer cancelShort()
	if ok, err := r.Next(shortCtx); ok {
		t.Fatalf("commit 전에 offset %d가 보였다. head까지만 읽어야 한다", r.Offset())
	} else if !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("Next 오류 = %v, want DeadlineExceeded", err)
	}

	// commit하면 보인다.
	if err := w.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	ok, err := r.Next(ctx)
	if err != nil || !ok {
		t.Fatalf("commit 후 Next = (%v, %v)", ok, err)
	}
	if r.Offset() != 0 {
		t.Errorf("offset = %d, want 0", r.Offset())
	}
}

// TestAppendBatch는 배치 append가 offset을 연속으로 부여하는지 본다.
func TestAppendBatch(t *testing.T) {
	env := newTestEnv(t)
	w := env.openWriter(t)

	batch := make([]*Record, 64)
	for i := range batch {
		batch[i] = makeRecord(i)
	}
	first, err := w.AppendBatch(batch)
	if err != nil {
		t.Fatalf("AppendBatch: %v", err)
	}
	if first != 0 {
		t.Errorf("첫 offset = %d, want 0", first)
	}
	if got := w.NextOffset(); got != uint64(len(batch)) {
		t.Errorf("NextOffset = %d, want %d", got, len(batch))
	}
	if err := w.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}

	// 빈 배치는 아무것도 하지 않는다.
	if first, err := w.AppendBatch(nil); err != nil || first != uint64(len(batch)) {
		t.Errorf("빈 AppendBatch = (%d, %v)", first, err)
	}
}

// TestOversizedRecordRejected는 max_record_bytes 상한을 본다.
func TestOversizedRecordRejected(t *testing.T) {
	env := newTestEnv(t)
	w := env.openWriter(t)

	big := makeRecord(0)
	big.Raw = make([]byte, testMaxRecordBytes+1)
	if _, err := w.Append(big); !errors.Is(err, ErrRecordTooLarge) {
		t.Errorf("Append(큰 레코드) = %v, want ErrRecordTooLarge", err)
	}
	// 거절된 레코드는 offset을 쓰지 않아야 한다.
	if got := w.NextOffset(); got != 0 {
		t.Errorf("거절 후 NextOffset = %d, want 0", got)
	}
}

// TestRecordLargerThanBlockGetsOwnBlock은 목표 블록보다 큰 레코드가 쪼개지지 않고
// 혼자 블록을 차지하는지 본다 (segment-format.md §4.3).
func TestRecordLargerThanBlockGetsOwnBlock(t *testing.T) {
	env := newTestEnv(t)
	// 블록 목표를 최소로 두고, 레코드를 그보다 크게 만들 수 있도록 상한을 올린다.
	env.cfg.MaxRecordBytes = testBlockBytes * 2
	env.cfg.SegmentBytes = 1 << 20
	w := env.openWriter(t)

	big := makeRecord(0)
	big.Raw = make([]byte, testBlockBytes+1000)
	for i := range big.Raw {
		big.Raw[i] = byte(i) // 압축으로 작아지지 않게 변화를 준다
	}
	if _, err := w.Append(big); err != nil {
		t.Fatalf("Append(큰 레코드): %v", err)
	}
	if _, err := w.Append(makeRecord(1)); err != nil {
		t.Fatalf("Append: %v", err)
	}
	if err := w.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}

	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	ok, err := r.Next(ctx)
	if err != nil || !ok {
		t.Fatalf("Next = (%v, %v)", ok, err)
	}
	got, err := r.Record()
	if err != nil {
		t.Fatalf("Record: %v", err)
	}
	if !proto.Equal(got, big) {
		t.Error("블록보다 큰 레코드가 그대로 돌아오지 않았다")
	}
}

// TestZstdRejectedByConfig는 v0에서 zstd를 쓰지 못하게 막는지 본다.
//
// 형식은 zstd를 예약하지만 Go·Java 양쪽 구현이 없다. 설정에서 막지 않으면
// Java reader가 읽을 수 없는 세그먼트가 만들어진다 — 이 흐름이 막으려는 파손이다.
func TestZstdRejectedByConfig(t *testing.T) {
	env := newTestEnv(t)
	env.cfg.Compression = format.CompressionZstd
	if _, err := OpenWriter(env.cfg); err == nil {
		t.Fatal("zstd 설정이 통과했다. 거절해야 한다")
	}
}

// TestIncompressibleBlockStoredRaw는 압축해도 줄지 않는 블록이 비압축으로
// 저장되고 그래도 읽히는지 본다 (segment-format.md §4.4).
func TestIncompressibleBlockStoredRaw(t *testing.T) {
	env := newTestEnv(t)
	w := env.openWriter(t)

	// 의사 난수 raw는 LZ4로 줄지 않는다. 결정적인 생성기를 쓴다.
	state := uint64(12345)
	for i := 0; i < 400; i++ {
		rec := makeRecord(i)
		rec.Raw = make([]byte, 256)
		for j := range rec.Raw {
			state = state*6364136223846793005 + 1442695040888963407
			rec.Raw[j] = byte(state >> 33)
		}
		if _, err := w.Append(rec); err != nil {
			t.Fatalf("Append(%d): %v", i, err)
		}
	}
	if err := w.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}

	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	offsets := readRecords(t, r, 400)
	if len(offsets) != 400 {
		t.Fatalf("%d건만 읽혔다", len(offsets))
	}
}

// TestWriterRestartContinuesSegment는 재시작이 열린 세그먼트에 이어 쓰는지 본다.
//
// 재시작마다 새 세그먼트를 만들면 사전 할당된 조각 파일만 쌓인다.
func TestWriterRestartContinuesSegment(t *testing.T) {
	env := newTestEnv(t)

	w1, err := OpenWriter(env.cfg)
	if err != nil {
		t.Fatalf("OpenWriter: %v", err)
	}
	writeRecords(t, w1, 50)
	if err := w1.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}

	w2, err := OpenWriter(env.cfg)
	if err != nil {
		t.Fatalf("재시작 OpenWriter: %v", err)
	}
	defer func() {
		if err := w2.Close(); err != nil {
			t.Errorf("Close: %v", err)
		}
	}()

	if got := w2.NextOffset(); got != 50 {
		t.Errorf("재시작 후 NextOffset = %d, want 50", got)
	}
	writeRecords(t, w2, 50)

	primary, _ := env.segmentFiles(t)
	if primary != 1 {
		t.Errorf("세그먼트가 %d개다. 재시작은 기존 세그먼트에 이어 써야 한다", primary)
	}

	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	offsets := readRecords(t, r, 100)
	for i, offset := range offsets {
		if offset != uint64(i) {
			t.Fatalf("%d번째 offset = %d. 재시작 경계에서 구멍이 생겼다", i, offset)
		}
	}
}

// TestLoadConfigSettingsKeys는 data.journal.* 설정 키 로더를 본다 (ADR-0008).
func TestLoadConfigSettingsKeys(t *testing.T) {
	settings := map[string]string{
		KeyRoot:                                "/dev/shm/journal",
		KeySpillRoot:                           "/var/lib/journal",
		KeyMode:                                "performance",
		KeySegmentBytes:                        "256MiB",
		KeyBlockBytes:                          "256KiB",
		KeyWriteAlignBytes:                     "4096",
		KeyCompression:                         "lz4",
		KeyMaxRecordBytes:                      "1MiB",
		KeyCommitInterval:                      "300ms",
		KeyCommitBytes:                         "16MiB",
		KeyPollInterval:                        "50ms",
		KeyRetentionInterval:                   "2s",
		KeyMinRetention:                        "5m",
		MinRetentionKeyFor(format.StreamEvent): "2h",
		KeyPrimaryMaxBytes:                     "2GiB",
		KeySpillMaxBytes:                       "100GB",
		KeySpillHighRatio:                      "0.7",
		KeySpillLowRatio:                       "0.5",
		KeyRequiredConsumers:                   "store, archive",
		// 다른 도메인의 키는 조용히 무시해야 한다.
		"data.store.batch_rows": "10000",
	}

	cfg, err := LoadConfig(format.StreamReceived, settings)
	if err != nil {
		t.Fatalf("LoadConfig: %v", err)
	}
	if cfg.SegmentBytes != 256<<20 {
		t.Errorf("SegmentBytes = %d", cfg.SegmentBytes)
	}
	if cfg.BlockBytes != 256<<10 {
		t.Errorf("BlockBytes = %d", cfg.BlockBytes)
	}
	if cfg.WriteAlignBytes != 4096 {
		t.Errorf("WriteAlignBytes = %d", cfg.WriteAlignBytes)
	}
	if cfg.SpillMaxBytes != 100_000_000_000 {
		t.Errorf("SpillMaxBytes = %d (GB는 10진수여야 한다)", cfg.SpillMaxBytes)
	}
	if cfg.MinRetention != 5*time.Minute {
		t.Errorf("received의 MinRetention = %v, want 5m (전역 키)", cfg.MinRetention)
	}
	if len(cfg.RequiredConsumers) != 2 {
		t.Errorf("RequiredConsumers = %v", cfg.RequiredConsumers)
	}

	// 스트림별 키가 전역보다 우선한다 (미결정 S3).
	eventCfg, err := LoadConfig(format.StreamEvent, settings)
	if err != nil {
		t.Fatalf("LoadConfig(event): %v", err)
	}
	if eventCfg.MinRetention != 2*time.Hour {
		t.Errorf("event의 MinRetention = %v, want 2h (스트림별 키가 우선)", eventCfg.MinRetention)
	}
}

// TestLoadConfigRejectsTypos는 data.journal.* 앞머리의 모르는 키를 거절하는지 본다.
// 오타난 키가 조용히 무시되면 운영자는 값을 바꿨다고 믿는데 동작은 그대로다.
func TestLoadConfigRejectsTypos(t *testing.T) {
	settings := map[string]string{
		KeyRoot:                     "/tmp/journal",
		KeySpillRoot:                "/tmp/spill",
		"data.journal.segment_size": "256MiB", // 올바른 이름은 segment_bytes
	}
	if _, err := LoadConfig(format.StreamReceived, settings); err == nil {
		t.Fatal("오타난 설정 키가 통과했다")
	}
}

// TestMinRetentionDefaults는 미결정 S3의 결정값을 고정한다.
// 값을 바꾸려면 이 테스트와 journal/README.md를 함께 고쳐야 한다.
func TestMinRetentionDefaults(t *testing.T) {
	if got := MinRetentionFor(format.StreamReceived); got != 10*time.Minute {
		t.Errorf("received의 min_retention 기본값 = %v, want 10m", got)
	}
	if got := MinRetentionFor(format.StreamEvent); got != time.Hour {
		t.Errorf("event의 min_retention 기본값 = %v, want 1h", got)
	}
}

// TestRequiredConsumersDefaults는 필수 소비자 기본값을 고정한다 (streams.md §2).
func TestRequiredConsumersDefaults(t *testing.T) {
	received := RequiredConsumersFor(format.StreamReceived)
	if len(received) != 2 || received[0] != format.ConsumerStore || received[1] != format.ConsumerArchive {
		t.Errorf("received의 필수 소비자 = %v, want [store archive]", received)
	}
	// event에서 archive가 필수인지는 미결정 S1이다. 아직 필수로 두지 않는다.
	event := RequiredConsumersFor(format.StreamEvent)
	if len(event) != 1 || event[0] != format.ConsumerStore {
		t.Errorf("event의 필수 소비자 = %v, want [store] (archive는 미결정 S1)", event)
	}
}

// TestDurableMode는 spill 없이 디스크만 쓰는 모드를 본다.
func TestDurableMode(t *testing.T) {
	env := newTestEnv(t)
	env.cfg.Mode = ModeDurable
	env.cfg.SpillRoot = "" // durable 모드에서는 필요 없다

	w := env.openWriter(t)
	writeRecords(t, w, 200)

	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	if offsets := readRecords(t, r, 200); len(offsets) != 200 {
		t.Fatalf("%d건만 읽혔다", len(offsets))
	}
	if _, spill := env.segmentFiles(t); spill != 0 {
		t.Errorf("durable 모드에서 spill 세그먼트 %d개가 생겼다", spill)
	}
}

// TestInvalidConfigRejected는 잘못된 설정이 파일을 만들기 전에 걸러지는지 본다.
func TestInvalidConfigRejected(t *testing.T) {
	base := newTestEnv(t)
	cases := []struct {
		name   string
		mutate func(*Config)
	}{
		{"root 없음", func(c *Config) { c.Root = "" }},
		{"스트림 이름 규칙 위반", func(c *Config) { c.Stream = "Received" }},
		{"performance 모드에 spill_root 없음", func(c *Config) { c.SpillRoot = "" }},
		{"root와 spill_root가 같다", func(c *Config) { c.SpillRoot = c.Root }},
		{"블록이 너무 작다", func(c *Config) { c.BlockBytes = 1024 }},
		{"블록이 너무 크다", func(c *Config) { c.BlockBytes = 4 << 20 }},
		{"정렬이 2의 거듭제곱이 아니다", func(c *Config) { c.WriteAlignBytes = 24 }},
		{"세그먼트가 블록보다 작다", func(c *Config) { c.SegmentBytes = 1024 }},
		{"spill 하한이 상한보다 크다", func(c *Config) { c.SpillLowRatio = 0.9 }},
		{"소비자 이름 규칙 위반", func(c *Config) { c.RequiredConsumers = []string{"Store"} }},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			cfg := base.cfg
			c.mutate(&cfg)
			if _, err := cfg.prepared(); err == nil {
				t.Errorf("%s가 통과했다", c.name)
			}
		})
	}
}

// TestPeekEventTimeUS는 디코딩 없이 event_time_us를 읽는 최적화가 맞는지 본다.
func TestPeekEventTimeUS(t *testing.T) {
	for _, i := range []int{0, 1, 999} {
		rec := makeRecord(i)
		encoded, err := proto.Marshal(rec)
		if err != nil {
			t.Fatalf("Marshal: %v", err)
		}
		if got := peekEventTimeUS(encoded); got != rec.GetEventTimeUs() {
			t.Errorf("peekEventTimeUS = %d, want %d", got, rec.GetEventTimeUs())
		}
	}
	// event_time_us가 0이면 proto3는 필드를 생략한다. 0이 나와야 한다.
	zero, err := proto.Marshal(&Record{RecvTimeUs: 123})
	if err != nil {
		t.Fatalf("Marshal: %v", err)
	}
	if got := peekEventTimeUS(zero); got != 0 {
		t.Errorf("peekEventTimeUS(생략된 필드) = %d, want 0", got)
	}
	// 깨진 바이트에도 죽지 않고 0을 돌려줘야 한다.
	if got := peekEventTimeUS([]byte{0xFF, 0xFF, 0xFF}); got != 0 {
		t.Errorf("peekEventTimeUS(깨진 바이트) = %d, want 0", got)
	}
}
