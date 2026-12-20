// 런너 지표. /internal/metrics로 내보내는 것은 런너를 띄운 프로세스의 몫이므로
// (spec/openapi/ops-metrics.yaml, store-writer.md §7) 여기서는 **값을 읽는 API만** 둔다.
package store

// RunnerState는 런너의 상태다.
type RunnerState uint8

// RunnerState 값.
const (
	// StateIdle은 Run을 부르기 전이다.
	StateIdle RunnerState = iota
	// StateRunning은 읽고 쓰는 중이다.
	StateRunning
	// StateRetrying은 RETRY나 오류를 받고 같은 호출을 다시 주려고 기다리는 중이다.
	StateRetrying
	// StateStopped는 재시도 상한·계약 위반·Journal 오류로 **멈췄다**는 뜻이다. offset은
	// 진행하지 않았다. 운영자가 원인을 고치고 다시 띄운다 (store-writer.md §5).
	StateStopped
	// StateClosed는 요청을 받아 정상 종료했다.
	StateClosed
)

// String은 지표·로그에 쓰는 이름이다.
func (s RunnerState) String() string {
	switch s {
	case StateIdle:
		return "idle"
	case StateRunning:
		return "running"
	case StateRetrying:
		return "retrying"
	case StateStopped:
		return "stopped"
	case StateClosed:
		return "closed"
	default:
		return "unknown"
	}
}

// RunnerMetrics는 한 시점의 지표 사본이다. 카운터는 Run 이후 누적이다.
//
// ops-metrics.yaml의 자리:
//   - stages[stage=store_insert]: WriteEPS, LastBatchRecords, RecordsWritten,
//     RecordsRejected(errors_total), RecordsSkipped
//   - consumers[consumer=store]: CommittedNextOffset, HeadNextOffset, LagRecords, LagSeconds
//   - io.retention_delete_active: RetentionActive
type RunnerMetrics struct {
	Stream   string
	Consumer string
	State    RunnerState
	// LastError는 마지막 실패의 메시지다. 없으면 빈 문자열이다. StoreWriter 구현의 오류 문자열이
	// 그대로 들어가므로 **구현은 오류에 비밀정보(연결 문자열 등)를 넣지 않는다**
	// (docs/coding-rules.md §3.4).
	LastError string

	// RecordsRead는 reader에서 받은 레코드 수(건너뛴 것 포함)다.
	RecordsRead uint64
	// RecordsSkipped는 FLAG_SKIP_STORE로 거른 레코드 수다.
	RecordsSkipped uint64
	// RecordsWritten은 Write·Flush 결과 Written의 합이다.
	RecordsWritten uint64
	// RecordsRejected는 PARTIAL의 rejected 합이다. 0이 아닌 상태가 계속되면 콘텐츠(스키마) 문제다.
	RecordsRejected uint64
	// DecodeErrors는 CRC는 통과했는데 protobuf로 풀 수 없어 건너뛴 레코드 수다.
	// 0이 아니면 writer 쪽 결함이다. 건너뛴 레코드는 경고 로그에 offset이 남는다.
	DecodeErrors uint64
	// ExpandMalformed는 펼치기 칸(expand_index·expand_count)이 형식 위반이라 0으로 보고 저장한 레코드 수다
	// (spec/journal/expand.md §4.4 X2). 레코드는 저장했다. 0이 아니면 writer(ingest) 결함이나 손상이다.
	ExpandMalformed uint64

	// Batches는 Write가 OK·PARTIAL로 받은 배치 수다(재시도는 세지 않는다).
	Batches uint64
	// LastBatchRecords는 마지막으로 받은 배치의 레코드 수다.
	LastBatchRecords int
	// WriteEPS는 최근 1초 이상 구간의 Written/초다.
	WriteEPS float64

	// Retries는 같은 Write·Flush를 다시 준 횟수다.
	Retries uint64
	// Flushes는 Flush 호출 수(종료 때 포함)다.
	Flushes uint64

	// RetentionRuns·RetentionErrors는 ApplyRetention 호출 수와 그중 실패 수다.
	RetentionRuns   uint64
	RetentionErrors uint64
	// RetentionDeletedRecords·Bytes는 ApplyRetention 결과의 합이다.
	RetentionDeletedRecords uint64
	RetentionDeletedBytes   uint64
	// RetentionActive는 마지막 ApplyRetention이 More=true였는지다 (store-writer.md §6.5).
	RetentionActive bool

	// CommittedNextOffset은 consumers/<name>.offset에 커밋한 위치다.
	CommittedNextOffset uint64
	// HeadNextOffset은 마지막으로 본 head의 next_offset이다.
	HeadNextOffset uint64
	// LagRecords는 HeadNextOffset - CommittedNextOffset이다.
	LagRecords uint64
	// LagSeconds는 마지막으로 커밋한 레코드의 event_time과 지금의 차이다. 모르면 0이다.
	LagSeconds float64
	// ReadStalled는 head가 읽은 위치보다 앞인데 readStallAfter 넘게 한 건도 읽지 못했다는 뜻이다.
	// reader가 조용히 멈춘 것(세그먼트 경계 등)을 드러낸다. 다시 읽기 시작하면 false로 돌아온다.
	ReadStalled bool
}
