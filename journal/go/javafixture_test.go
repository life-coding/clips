// 언어 호환 테스트: Java writer가 쓴 세그먼트를 Go가 읽는다 (작업 C4 산출물 3).
//
// fixture_test.go(Go writer → Java reader)의 반대 방향이다. 픽스처를 커밋하는 이유도 같다 —
// CI의 go 잡에는 JDK가 없다. 픽스처는 testdata/java-written-v1/에 있고, Java 쪽
// JavaWrittenFixtureTest.fixtureIsCurrent가 지금 Java writer 출력과 바이트 비교해 낡지 않았는지 지킨다.
// 다시 만들 때는 `./gradlew :journal:java:test --tests '*JavaWrittenFixtureTest*' -PupdateJavaFixture=true`.
//
// Java 픽스처는 Go 픽스처와 **같은 레코드**(fixtureRecord(i) 120건 + incompressibleRecord)를 같은
// 절차로 쓴다. 그래서 여기서는 Go 생성 코드로 만든 기대값과 바로 비교한다:
//   - proto.Equal: 값이 같다
//   - proto.Marshal 바이트와 같다: Java 인코더가 Go와 같은 와이어 바이트를 쓴다(필드 순서, 0 생략, packed)
//   - Verify(= journal-cli verify): 블록·레코드 CRC와 프레이밍이 온전하다
//   - Go writer가 이어 쓸 수 있다: Go 복구가 Java 세그먼트를 받아들인다
package journal

import (
	"bytes"
	"context"
	"io"
	"log/slog"
	"path/filepath"
	"testing"
	"time"

	"github.com/life-coding/clips/journal/go/format"
	"google.golang.org/protobuf/proto"
)

func javaFixtureConfig(root string) Config {
	return Config{
		Root:              filepath.Join(root, "primary"),
		Stream:            format.StreamReceived,
		Mode:              ModeDurable,
		SegmentBytes:      fixtureSegmentBytes,
		BlockBytes:        format.MinBlockBytes,
		MaxRecordBytes:    fixtureMaxRecordBytes,
		WriteAlignBytes:   format.DefaultWriteAlignBytes,
		Compression:       format.CompressionLZ4,
		CommitInterval:    time.Hour,
		RetentionInterval: time.Hour,
		PollInterval:      5 * time.Millisecond,
		Logger: slog.New(slog.NewTextHandler(io.Discard, &slog.HandlerOptions{
			Level: slog.LevelError + 1,
		})),
	}
}

// TestJavaWrittenFixture는 Java writer가 쓴 세그먼트를 Go reader가 같은 레코드 값으로 읽는지 본다.
func TestJavaWrittenFixture(t *testing.T) {
	root := t.TempDir()
	// 커밋된 픽스처는 건드리지 않는다. reader 커밋·writer 이어쓰기가 사본에만 쓰게 한다.
	if err := copyTree(filepath.Join("testdata", "java-written-v1"), root); err != nil {
		t.Fatalf("픽스처 복사: %v (없으면 Java 쪽에서 -PupdateJavaFixture=true로 만든다)", err)
	}
	cfg := javaFixtureConfig(root)

	// 세대 파일(segment-format.md §8.1)을 Java writer가 같은 바이트로 썼다(C7b). 고정값은 Java JavaWrittenFixtureTest.
	if g, gerr := ReadGeneration(cfg); gerr != nil || g.String() != "0f1e2d3c4b5a69788796a5b4c3d2e1f0" {
		t.Fatalf("Java가 쓴 세대 %s %v", g, gerr)
	}

	// journal-cli verify와 같은 검사: 블록 CRC, 레코드 CRC, 프레이밍, record_count.
	report, err := Verify(cfg)
	if err != nil {
		t.Fatalf("Verify: %v", err)
	}
	if !report.OK || len(report.Segments) != 1 {
		t.Fatalf("Java가 쓴 세그먼트를 verify가 통과하지 못했다: %+v", report.Segments)
	}
	if got := report.Segments[0].Records; got != fixtureRecordCount+1 {
		t.Errorf("verify가 센 레코드 = %d, want %d", got, fixtureRecordCount+1)
	}
	if latest, latestErr := LatestOffset(cfg); latestErr != nil || latest != fixtureRecordCount+1 {
		t.Errorf("head next_offset = %d (%v), want %d", latest, latestErr, fixtureRecordCount+1)
	}
	if off, found, offErr := ReadConsumerOffset(cfg, format.ConsumerStore); offErr != nil || !found || off.CommittedNextOffset != 10 {
		t.Errorf("Java가 쓴 store.offset = %+v found=%v err=%v, want 10", off, found, offErr)
	}

	r, err := OpenReader(cfg, ReaderConfig{Consumer: "compat-java", Start: StartEarliest})
	if err != nil {
		t.Fatalf("OpenReader: %v", err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	for i := 0; i <= fixtureRecordCount; i++ {
		var ok bool
		ok, err = r.Next(ctx)
		if err != nil || !ok {
			t.Fatalf("offset %d 읽기: ok=%v err=%v", i, ok, err)
		}
		if r.Offset() != uint64(i) {
			t.Fatalf("offset = %d, want %d", r.Offset(), i)
		}
		want := incompressibleRecord()
		if i < fixtureRecordCount {
			want = fixtureRecord(i)
		}
		var got *Record
		got, err = r.Record()
		if err != nil {
			t.Fatalf("offset %d 디코딩: %v", i, err)
		}
		if !proto.Equal(got, want) {
			t.Fatalf("offset %d 값이 다르다:\n got  %v\n want %v", i, got, want)
		}
		var wantBytes []byte
		wantBytes, err = proto.Marshal(want)
		if err != nil {
			t.Fatalf("Marshal: %v", err)
		}
		if !bytes.Equal(r.RecordBytes(), wantBytes) {
			t.Fatalf("offset %d: Java 인코딩이 Go proto.Marshal과 다르다(%d바이트 vs %d바이트)",
				i, len(r.RecordBytes()), len(wantBytes))
		}
	}
	if r.SkippedRecords() != 0 {
		t.Errorf("건너뛴 레코드 %d건. 온전한 픽스처에서는 0이어야 한다", r.SkippedRecords())
	}
	if err = r.Close(); err != nil {
		t.Fatalf("reader Close: %v", err)
	}

	// Go writer가 Java 세그먼트를 복구해 이어 쓴다(ingest 언어를 바꿔 재시작하는 경우).
	w, err := OpenWriter(cfg)
	if err != nil {
		t.Fatalf("Java 세그먼트 위에서 OpenWriter: %v", err)
	}
	if got := w.NextOffset(); got != fixtureRecordCount+1 {
		t.Errorf("Go writer의 복구 next_offset = %d, want %d", got, fixtureRecordCount+1)
	}
	if _, err = w.Append(fixtureRecord(500)); err != nil {
		t.Fatalf("Append: %v", err)
	}
	if err = w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	if report, err = Verify(cfg); err != nil || !report.OK {
		t.Errorf("Go가 이어 쓴 뒤 verify 실패: %+v %v", report.Segments, err)
	}
}
