// 공유 시나리오 표(testdata/scenarios.json)를 Go 런너로 돌린다.
//
// Java 쪽 ScenarioTest가 **같은 표**를 같은 가짜 StoreWriter 규칙으로 돌린다. 두 런너의 동작이
// 갈라지면 둘 중 한쪽 테스트가 깨진다 (docs/plan/tasks/C3.md §3).
package store

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"testing"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/journal/go/format"
)

// --- 표 형식 -------------------------------------------------------------------

type scenarioTable struct {
	Fixture          string          `json:"fixture"`
	Stream           string          `json:"stream"`
	RecordCount      int             `json:"recordCount"`
	SkipStoreOffsets []uint64        `json:"skipStoreOffsets"`
	Defaults         scenarioConfig  `json:"defaults"`
	Scenarios        []scenarioEntry `json:"scenarios"`
}

type scenarioConfig struct {
	MaxBatchRecords           int   `json:"maxBatchRecords"`
	MaxBatchWaitMillis        int64 `json:"maxBatchWaitMillis"`
	FlushIntervalMillis       int64 `json:"flushIntervalMillis"`
	RetryBackoffInitialMillis int64 `json:"retryBackoffInitialMillis"`
	RetryBackoffMaxMillis     int64 `json:"retryBackoffMaxMillis"`
	MaxRetries                int   `json:"maxRetries"`
}

// merged는 c의 0이 아닌 값으로 기본값 d를 덮는다.
func (c scenarioConfig) merged(d scenarioConfig) scenarioConfig {
	pick := func(v, def int64) int64 {
		if v != 0 {
			return v
		}
		return def
	}
	return scenarioConfig{
		MaxBatchRecords:           int(pick(int64(c.MaxBatchRecords), int64(d.MaxBatchRecords))),
		MaxBatchWaitMillis:        pick(c.MaxBatchWaitMillis, d.MaxBatchWaitMillis),
		FlushIntervalMillis:       pick(c.FlushIntervalMillis, d.FlushIntervalMillis),
		RetryBackoffInitialMillis: pick(c.RetryBackoffInitialMillis, d.RetryBackoffInitialMillis),
		RetryBackoffMaxMillis:     pick(c.RetryBackoffMaxMillis, d.RetryBackoffMaxMillis),
		MaxRetries:                int(pick(int64(c.MaxRetries), int64(d.MaxRetries))),
	}
}

type scenarioEntry struct {
	Name        string         `json:"name"`
	Description string         `json:"description"`
	Config      scenarioConfig `json:"config"`
	Runs        []scenarioRun  `json:"runs"`
}

type scenarioRun struct {
	Writer struct {
		Script        []writerAction `json:"script"`
		DefaultAction writerAction   `json:"defaultAction"`
		FlushAction   writerAction   `json:"flushAction"`
	} `json:"writer"`
	Until  string         `json:"until"`
	Expect scenarioExpect `json:"expect"`
}

type scenarioExpect struct {
	Result    string          `json:"result"`
	State     string          `json:"state"`
	Committed uint64          `json:"committed"`
	Writes    []recordedWrite `json:"writes"`
	Retries   uint64          `json:"retries"`
	Rejected  uint64          `json:"rejected"`
	Skipped   uint64          `json:"skipped"`
	Written   uint64          `json:"written"`
}

// recordedWrite는 가짜 writer가 받은 Write 호출 하나다.
type recordedWrite struct {
	First   uint64   `json:"first"`
	Next    uint64   `json:"next"`
	Offsets []uint64 `json:"offsets"`
	Hint    uint32   `json:"hint"`
}

// writerAction은 "ok"처럼 문자열이거나 {"action":"partial","reject":[...]}다.
type writerAction struct {
	Action string   `json:"action"`
	Reject []uint64 `json:"reject"`
}

func (a *writerAction) UnmarshalJSON(b []byte) error {
	var name string
	if err := json.Unmarshal(b, &name); err == nil {
		a.Action = name
		return nil
	}
	type plain writerAction
	return json.Unmarshal(b, (*plain)(a))
}

func loadScenarioTable(t *testing.T) scenarioTable {
	t.Helper()
	content, err := os.ReadFile(filepath.Join("testdata", "scenarios.json"))
	if err != nil {
		t.Fatalf("시나리오 표 읽기: %v", err)
	}
	var table scenarioTable
	if err := json.Unmarshal(content, &table); err != nil {
		t.Fatalf("시나리오 표 해석: %v", err)
	}
	return table
}

// --- 가짜 StoreWriter -----------------------------------------------------------

// scriptedWriter는 시나리오가 정한 순서대로 응답하는 StoreWriter다. 규칙은 scenarios.json의
// _doc와 Java ScriptedStoreWriter가 같다.
//
// Write는 런너 goroutine에서, writes()는 테스트 goroutine에서 부르므로 잠근다.
type scriptedWriter struct {
	script        []writerAction
	defaultAction writerAction
	flushAction   writerAction

	// cursorMode면 Info.UsesFieldCursor를 신고하고 필드를 Cursor()로만 읽는다(store-writer.md §3.1).
	cursorMode bool
	// fieldProblems는 Write 안에서 본 필드 접근 규약 위반이다. 비어 있어야 한다.
	fieldProblems []string

	mu       sync.Mutex
	calls    int
	recorded []recordedWrite
	// 버퍼 상태: bufferedFrom부터 bufferedNext 앞까지가 버퍼에만 있다.
	buffering     bool
	bufferedFrom  uint64
	bufferedNext  uint64
	bufferedCount int
	durable       uint64
	closed        bool
}

var errScripted = errors.New("가짜 writer: 각본에 따른 일시 오류")

func (w *scriptedWriter) Info() Info {
	return Info{
		Name:             "scripted",
		Idempotent:       false, // 비멱등: 런너가 지속 위치가 나아갈 때마다 커밋한다
		ReadAfterWrite:   true,
		MaxBatchRecords:  1000,
		SupportedStreams: []string{format.StreamReceived},
		UsesFieldCursor:  w.cursorMode,
	}
}

func (w *scriptedWriter) Write(_ context.Context, batch *RecordBatch) (WriteResult, error) {
	w.mu.Lock()
	defer w.mu.Unlock()
	// 배치는 런너가 재사용하므로 들고 있지 않고 필요한 값만 복사한다(store-writer.md §3).
	offsets := make([]uint64, 0, len(batch.Records))
	for i := range batch.Records {
		offsets = append(offsets, batch.Records[i].Offset)
		w.checkFields(&batch.Records[i])
	}
	w.recorded = append(w.recorded, recordedWrite{
		First: batch.FirstOffset, Next: batch.NextOffset, Offsets: offsets, Hint: batch.SchemaVersionHint,
	})
	action := w.defaultAction
	if w.calls < len(w.script) {
		action = w.script[w.calls]
	}
	w.calls++

	switch action.Action {
	case "ok":
		w.durable = batch.NextOffset
		w.buffering = false
		w.bufferedCount = 0
		return WriteResult{Status: WriteOK, DurableNextOffset: w.durable, Written: len(batch.Records)}, nil
	case "buffer":
		if !w.buffering {
			w.buffering = true
			w.bufferedFrom = batch.FirstOffset
		}
		w.bufferedNext = batch.NextOffset
		w.bufferedCount += len(batch.Records)
		return WriteResult{Status: WriteOK, DurableNextOffset: w.bufferedFrom}, nil
	case "retry":
		return WriteResult{Status: WriteRetry}, nil
	case "error":
		return WriteResult{}, errScripted
	case "partial":
		rejected := make([]RejectedRecord, 0, len(action.Reject))
		for _, off := range action.Reject {
			rejected = append(rejected, RejectedRecord{Offset: off, Reason: "가짜 writer: 각본에 따른 거절"})
		}
		w.durable = batch.NextOffset
		w.buffering = false
		w.bufferedCount = 0
		return WriteResult{
			Status: WritePartial, DurableNextOffset: w.durable,
			Written: len(batch.Records) - len(rejected), Rejected: rejected,
		}, nil
	default:
		return WriteResult{}, fmt.Errorf("모르는 행동 %q", action.Action)
	}
}

func (w *scriptedWriter) Flush(context.Context) (WriteResult, error) {
	w.mu.Lock()
	defer w.mu.Unlock()
	switch w.flushAction.Action {
	case "ok":
		written := 0
		if w.buffering {
			w.durable = w.bufferedNext
			written = w.bufferedCount
			w.buffering = false
			w.bufferedCount = 0
		}
		return WriteResult{Status: WriteOK, DurableNextOffset: w.durable, Written: written}, nil
	case "retry":
		return WriteResult{Status: WriteRetry}, nil
	default:
		return WriteResult{}, fmt.Errorf("모르는 flush 행동 %q", w.flushAction.Action)
	}
}

func (w *scriptedWriter) ApplyRetention(context.Context, time.Time) (RetentionResult, error) {
	return RetentionResult{}, nil
}

func (w *scriptedWriter) Close() error {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.closed = true
	return nil
}

func (w *scriptedWriter) isClosed() bool {
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.closed
}

func (w *scriptedWriter) writes() []recordedWrite {
	w.mu.Lock()
	defer w.mu.Unlock()
	return slices.Clone(w.recorded)
}

// --- 실행기 ----------------------------------------------------------------------

// checkFields는 레코드 필드를 모드에 맞는 길로 읽어, 커서 모드에서 Fields가 비었는지·커서가 field_id
// 오름차순으로 값을 주는지 본다. 값 대조는 TestCursorMatchesFields가 한다.
func (w *scriptedWriter) checkFields(rec *StoredRecord) {
	if w.cursorMode && rec.Fields != nil {
		w.fieldProblems = append(w.fieldProblems, fmt.Sprintf("offset %d: 커서 모드인데 Fields가 채워졌다", rec.Offset))
	}
	n, prev := 0, uint32(0)
	for c := rec.Cursor(); c.Next(); n++ {
		if id := c.Field().ID; id < prev {
			w.fieldProblems = append(w.fieldProblems, fmt.Sprintf("offset %d: field_id 순서가 거꾸로다", rec.Offset))
		} else {
			prev = id
		}
	}
	if n == 0 {
		w.fieldProblems = append(w.fieldProblems, fmt.Sprintf("offset %d: 커서가 필드를 주지 않았다", rec.Offset))
	}
}

// TestScenarios는 시나리오 표를 Fields 모드와 커서 모드(store-writer.md §3.1) 둘 다로 돌린다.
// 커서 모드는 필드를 읽는 길만 다르고 Write 호출·커밋·지표는 같아야 한다.
func TestScenarios(t *testing.T) {
	table := loadScenarioTable(t)
	for _, cursorMode := range []bool{false, true} {
		mode := "fields"
		if cursorMode {
			mode = "cursor"
		}
		t.Run(mode, func(t *testing.T) {
			for _, sc := range table.Scenarios {
				t.Run(sc.Name, func(t *testing.T) {
					root := copyFixture(t)
					cfg := sc.Config.merged(table.Defaults)
					for i, run := range sc.Runs {
						t.Run(fmt.Sprintf("run%d", i+1), func(t *testing.T) {
							runScenario(t, root, cfg, run, cursorMode)
						})
					}
				})
			}
		})
	}
}

// scenarioTimeout은 한 run이 끝나기를 기다리는 최대 시간이다. 시나리오는 수십 ms면 끝난다.
const scenarioTimeout = 10 * time.Second

func runScenario(t *testing.T, root string, cfg scenarioConfig, run scenarioRun, cursorMode bool) {
	jcfg := scenarioJournalConfig(root, time.Now)
	writer := &scriptedWriter{
		script:        run.Writer.Script,
		defaultAction: run.Writer.DefaultAction,
		flushAction:   run.Writer.FlushAction,
		cursorMode:    cursorMode,
	}
	runner, err := NewRunner(jcfg, writer, RunnerConfig{
		MaxBatchRecords:     cfg.MaxBatchRecords,
		MaxBatchWait:        time.Duration(cfg.MaxBatchWaitMillis) * time.Millisecond,
		FlushInterval:       time.Duration(cfg.FlushIntervalMillis) * time.Millisecond,
		RetryBackoffInitial: time.Duration(cfg.RetryBackoffInitialMillis) * time.Millisecond,
		RetryBackoffMax:     time.Duration(cfg.RetryBackoffMaxMillis) * time.Millisecond,
		MaxRetries:          cfg.MaxRetries,
		Logger:              quietLogger(),
	})
	if err != nil {
		t.Fatalf("NewRunner: %v", err)
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- runner.Run(ctx) }()

	var runErr error
	switch run.Until {
	case "committed":
		deadline := time.Now().Add(scenarioTimeout)
		for runner.Metrics().CommittedNextOffset < run.Expect.Committed {
			if time.Now().After(deadline) {
				cancel()
				<-done
				t.Fatalf("커밋 위치가 %d에 닿지 않았다. 지표: %+v", run.Expect.Committed, runner.Metrics())
			}
			time.Sleep(2 * time.Millisecond)
		}
		cancel()
		runErr = <-done
	case "stopped":
		select {
		case runErr = <-done:
		case <-time.After(scenarioTimeout):
			cancel()
			<-done
			t.Fatalf("런너가 멈추지 않았다. 지표: %+v", runner.Metrics())
		}
	default:
		t.Fatalf("모르는 until %q", run.Until)
	}

	checkResult(t, run.Expect.Result, runErr)
	m := runner.Metrics()
	if got := m.State.String(); got != run.Expect.State {
		t.Errorf("상태 %s, 기대 %s", got, run.Expect.State)
	}
	if got := committedOnDisk(t, jcfg); got != run.Expect.Committed {
		t.Errorf("offset 파일의 커밋 위치 %d, 기대 %d", got, run.Expect.Committed)
	}
	if m.CommittedNextOffset != run.Expect.Committed {
		t.Errorf("지표의 커밋 위치 %d, 기대 %d", m.CommittedNextOffset, run.Expect.Committed)
	}
	checkWrites(t, run.Expect.Writes, writer.writes())
	checkCounter(t, "retries", m.Retries, run.Expect.Retries)
	checkCounter(t, "rejected", m.RecordsRejected, run.Expect.Rejected)
	checkCounter(t, "skipped", m.RecordsSkipped, run.Expect.Skipped)
	checkCounter(t, "written", m.RecordsWritten, run.Expect.Written)
	if !writer.isClosed() {
		t.Error("런너가 끝났는데 StoreWriter가 닫히지 않았다")
	}
	writer.mu.Lock()
	problems := slices.Clone(writer.fieldProblems)
	writer.mu.Unlock()
	for _, p := range problems {
		t.Error(p)
	}
}

func checkResult(t *testing.T, want string, err error) {
	t.Helper()
	switch want {
	case "ok":
		if err != nil {
			t.Errorf("Run 오류 %v, 기대 nil", err)
		}
	case "retryExhausted":
		if !errors.Is(err, ErrRetryExhausted) {
			t.Errorf("Run 오류 %v, 기대 ErrRetryExhausted", err)
		}
	default:
		t.Fatalf("모르는 result %q", want)
	}
}

func checkWrites(t *testing.T, want, got []recordedWrite) {
	t.Helper()
	if len(want) != len(got) {
		t.Errorf("Write 호출 %d번, 기대 %d번\n받은 것: %+v", len(got), len(want), got)
		return
	}
	for i := range want {
		w, g := want[i], got[i]
		if w.First != g.First || w.Next != g.Next || w.Hint != g.Hint || !slices.Equal(w.Offsets, g.Offsets) {
			t.Errorf("Write #%d = %+v, 기대 %+v", i+1, g, w)
		}
	}
}

func checkCounter(t *testing.T, name string, got, want uint64) {
	t.Helper()
	if got != want {
		t.Errorf("%s = %d, 기대 %d", name, got, want)
	}
}

// committedOnDisk는 offset 파일의 committed_next_offset이다. 파일이 없으면 0이다.
func committedOnDisk(t *testing.T, jcfg journal.Config) uint64 {
	t.Helper()
	off, found, err := journal.ReadConsumerOffset(jcfg, format.ConsumerStore)
	if err != nil {
		t.Fatalf("offset 파일 읽기: %v", err)
	}
	if !found {
		return 0
	}
	return off.CommittedNextOffset
}

// TestScenarioTableMatchesFixture는 표의 머리값이 픽스처를 만든 상수와 같은지 본다.
// 표만 고치고 픽스처를 안 고치면(또는 반대) 기대값이 엉뚱한 저널을 가리키게 된다.
func TestScenarioTableMatchesFixture(t *testing.T) {
	table := loadScenarioTable(t)
	if table.Fixture != scenarioFixtureDir || table.Stream != format.StreamReceived ||
		table.RecordCount != scenarioRecordCount || !slices.Equal(table.SkipStoreOffsets, scenarioSkipStore) {
		t.Fatalf("표 머리값(%s, %s, %d, %v)이 픽스처 상수와 다르다",
			table.Fixture, table.Stream, table.RecordCount, table.SkipStoreOffsets)
	}
	head, err := journal.LatestOffset(scenarioJournalConfig(copyFixture(t), time.Now))
	if err != nil {
		t.Fatal(err)
	}
	if head != uint64(scenarioRecordCount) {
		t.Fatalf("픽스처 head %d, 기대 %d", head, scenarioRecordCount)
	}
}
