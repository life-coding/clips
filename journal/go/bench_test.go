// 처리량과 압축률 측정. C1 완료 기준 "단일 writer 처리량(건/s, MB/s)과 압축률을
// 측정해 결과 절에 적는다 (tmpfs, 디스크 각각)".
//
// # 돌리는 방법
//
//	# 디스크
//	go test ./journal/go/ -run '^$' -bench BenchmarkAppend -benchtime 3s
//
//	# tmpfs (Linux)
//	JOURNAL_BENCH_ROOT=/dev/shm/journal-bench \
//	  go test ./journal/go/ -run '^$' -bench BenchmarkAppend -benchtime 3s
//
// JOURNAL_BENCH_ROOT를 주면 그 아래에 쓴다(없으면 b.TempDir()). **다 쓰고 지운다** —
// 공유 tmpfs를 채우면 다른 흐름이 멈춘다 (AGENTS.md §6).
//
// 보고하는 값:
//
//	records/s    초당 레코드 수
//	MB/s         초당 바이트 수(압축 **전** 레코드 바이트 기준). 유입량에 대응한다
//	disk_MB/s    초당 실제로 디스크에 내려간 바이트
//	ratio        압축률(압축 전 / 압축 후). docs/architecture.md §4.3의 예상은 4~6배
package journal

import (
	"fmt"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/life-coding/clips/journal/go/format"
)

// benchRoot는 측정이 쓸 루트 디렉터리를 돌려준다.
//
// 환경 변수로 받는 이유: tmpfs 측정은 /dev/shm 아래에서 해야 하고, 그 경로는 OS마다
// 다르다(macOS에는 /dev/shm이 없다). 테스트가 경로를 정하면 Linux에서만 돌아간다.
func benchRoot(b *testing.B, name string) string {
	b.Helper()
	base := os.Getenv("JOURNAL_BENCH_ROOT")
	if base == "" {
		return b.TempDir()
	}
	dir := filepath.Join(base, name)
	if err := os.MkdirAll(dir, 0o750); err != nil {
		b.Fatalf("측정 디렉터리 %s 생성 실패: %v", dir, err)
	}
	// 공유 tmpfs를 채우지 않는다. 측정이 끝나면 반드시 지운다.
	b.Cleanup(func() {
		if err := os.RemoveAll(dir); err != nil {
			b.Errorf("측정 디렉터리 정리 실패: %v", err)
		}
	})
	return dir
}

// benchConfig는 **운영 기본값에 가까운** 설정이다.
//
// 세그먼트 256MiB, 블록 256KiB, LZ4로 실제 어플라이언스 설정과 같게 둔다. 작게 잡으면
// 세그먼트 전환이 과도하게 끼어들어 처리량이 실제보다 낮게 나온다.
func benchConfig(root string) Config {
	return Config{
		Root:            root,
		Stream:          format.StreamReceived,
		Mode:            ModeDurable,
		SegmentBytes:    format.DefaultSegmentBytes,
		BlockBytes:      format.DefaultBlockBytes,
		WriteAlignBytes: format.DefaultWriteAlignBytes,
		Compression:     format.CompressionLZ4,
		// group commit 간격은 운영 기본값이다 (docs/architecture.md §4.3: 100ms~1s).
		CommitInterval:    DefaultCommitInterval,
		CommitBytes:       DefaultCommitBytes,
		RetentionInterval: time.Hour, // 측정 중 보관이 끼어들지 않게 한다
		Logger:            slog.New(slog.NewTextHandler(io.Discard, &slog.HandlerOptions{Level: slog.LevelError + 1})),
	}
}

// BenchmarkAppend는 단일 writer의 레코드 단위 append 처리량을 잰다.
func BenchmarkAppend(b *testing.B) {
	run := func(b *testing.B, batchSize int) {
		cfg := benchConfig(benchRoot(b, fmt.Sprintf("append-%d", batchSize)))
		w, err := OpenWriter(cfg)
		if err != nil {
			b.Fatalf("OpenWriter: %v", err)
		}

		// 레코드를 미리 만든다. 측정하려는 것은 journal의 쓰기 경로이고,
		// 테스트 레코드 생성 비용이 섞이면 안 된다.
		const distinct = 1024
		records := make([]*Record, distinct)
		for i := range records {
			records[i] = makeRecord(i)
		}
		batch := make([]*Record, batchSize)

		b.ResetTimer()
		start := time.Now()
		for i := 0; i < b.N; i++ {
			if batchSize == 1 {
				if _, err := w.Append(records[i%distinct]); err != nil {
					b.Fatalf("Append: %v", err)
				}
				continue
			}
			for j := range batch {
				batch[j] = records[(i+j)%distinct]
			}
			if _, err := w.AppendBatch(batch); err != nil {
				b.Fatalf("AppendBatch: %v", err)
			}
		}
		// Commit까지 포함해야 "지속된 처리량"이다. 여기까지가 reader에게 보이는 지점이다.
		if err := w.Commit(); err != nil {
			b.Fatalf("Commit: %v", err)
		}
		elapsed := time.Since(start)
		b.StopTimer()

		metrics := w.Metrics()
		// 쓰기 경로이므로 Close 오류를 확인한다.
		if err := w.Close(); err != nil {
			b.Fatalf("Close: %v", err)
		}

		appended := int64(b.N)
		if batchSize > 1 {
			appended = int64(b.N) * int64(batchSize)
		}
		seconds := elapsed.Seconds()
		b.ReportMetric(float64(appended)/seconds, "records/s")
		b.ReportMetric(float64(metrics.AppendedBytesTotal)/seconds/(1<<20), "MB/s")
		b.ReportMetric(float64(metrics.CompressedBytesTotal)/seconds/(1<<20), "disk_MB/s")
		b.ReportMetric(metrics.CompressionRatio(), "ratio")
		b.ReportMetric(float64(metrics.AppendedBytesTotal)/float64(appended), "B/record")
	}

	// batch=1은 최악(레코드마다 호출), batch=500은 ingest가 실제로 쓰는 모양이다
	// (AGENTS.md §5.6: 배치 단위로 처리한다).
	b.Run("batch=1", func(b *testing.B) { run(b, 1) })
	b.Run("batch=500", func(b *testing.B) { run(b, 500) })
}

// BenchmarkRead는 소비자 하나의 읽기 처리량을 잰다.
//
// 디코딩까지 포함한다. 소비자는 결국 필드를 봐야 하므로 프레임만 넘기는 숫자는
// 실제 처리량을 과장한다.
func BenchmarkRead(b *testing.B) {
	cfg := benchConfig(benchRoot(b, "read"))
	w, err := OpenWriter(cfg)
	if err != nil {
		b.Fatalf("OpenWriter: %v", err)
	}
	// 준비 레코드 수를 작게 둔다. Go는 b.N을 늘리며 이 함수를 **여러 번** 부르고,
	// 준비 비용은 매번 다시 든다(ResetTimer는 시간만 제외하고 비용은 없애지 못한다).
	// 20k면 약 8MiB로 세그먼트 하나에 들어가고, 블록 수십 개를 거치므로 블록 전환·
	// 압축 해제 경로를 충분히 밟는다.
	const prepared = 20_000
	for i := 0; i < prepared; i++ {
		if _, err = w.Append(makeRecord(i)); err != nil {
			b.Fatalf("Append: %v", err)
		}
	}
	if err = w.Commit(); err != nil {
		b.Fatalf("Commit: %v", err)
	}
	metrics := w.Metrics()
	if err = w.Close(); err != nil {
		b.Fatalf("Close: %v", err)
	}

	bytesPerRecord := float64(metrics.AppendedBytesTotal) / float64(prepared)

	ctx := b.Context()
	b.ResetTimer()
	start := time.Now()
	read := 0
	// b.N이 준비 레코드 수보다 많으면 처음부터 다시 읽는다. 소비자 offset을 쓰지
	// 않도록 **매번 earliest에서** 여는 것이 아니라, 같은 reader를 되돌려 쓴다.
	r, err := OpenReader(cfg, ReaderConfig{Consumer: format.ConsumerStore, Start: StartEarliest})
	if err != nil {
		b.Fatalf("OpenReader: %v", err)
	}
	// 소진 판정에 Lag을 쓰지 않는다. Lag은 head 파일을 **매번 다시 읽으므로**
	// 레코드마다 부르면 그 파일 읽기가 측정값을 지배한다(처음에 그렇게 썼다가
	// 읽기 처리량이 10배 낮게 나왔다). 준비한 레코드 수를 알고 있으니 그것을 쓴다.
	//
	// Next를 소진 판정에 쓸 수도 없다: writer가 닫혀 head가 더 움직이지 않으므로
	// 읽을 것이 없으면 Next는 false 대신 ctx가 끝날 때까지 기다린다(reader의 계약).
	for read < b.N {
		for i := 0; i < prepared && read < b.N; i++ {
			ok, err := r.Next(ctx)
			if err != nil {
				b.Fatalf("Next: %v", err)
			}
			if !ok {
				b.Fatalf("%d번째에서 Next가 false를 돌려줬다", i)
			}
			if _, err := r.Record(); err != nil {
				b.Fatalf("Record: %v", err)
			}
			read++
		}
		if read < b.N {
			// 준비한 레코드를 다 읽었다. 처음으로 되돌린다.
			if err := r.SeekToEarliest(); err != nil {
				b.Fatalf("SeekToEarliest: %v", err)
			}
		}
	}
	elapsed := time.Since(start)
	b.StopTimer()
	if err := r.Close(); err != nil {
		b.Fatalf("reader Close: %v", err)
	}

	seconds := elapsed.Seconds()
	b.ReportMetric(float64(read)/seconds, "records/s")
	b.ReportMetric(float64(read)*bytesPerRecord/seconds/(1<<20), "MB/s")
}
