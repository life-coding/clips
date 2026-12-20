// Package store는 Journal 배치를 저장소에 넣는 경계(StoreWriter)와, 그것을 부르는
// **소비자 런너**(Runner)다.
//
// 경계 타입은 spec/interfaces/store-writer.md §3을 문서 그대로 옮긴 것이고(store.go), 런너는
// 그 문서 §1이 "소비자 런너(C)의 일"로 정한 것 — 세그먼트 읽기, FLAG_SKIP_STORE 거르기, 배치,
// offset 커밋, 재시도, 보관 호출 — 을 한 번 구현한 것이다. ClickHouse(F)·Lucene(G)·ingest
// 스파이크(D·E)가 같은 런너를 쓰므로 offset·재시도 규칙이 저장소마다 달라지지 않는다.
// Java 쪽은 journal/java의 dev.clipsplatform.data.store.ConsumerRunner이고, 두 런너는
// testdata/scenarios.json의 같은 시나리오 표로 검증한다.
//
// # 쓰는 법
//
//	w := clickhouse.NewStoreWriter(...)          // StoreWriter 구현 (F·G 흐름)
//	r, err := store.NewRunner(journal.Config{
//		Root: "/dev/shm/clips/journal", SpillRoot: "/var/lib/clips/journal",
//		Stream: "received",
//	}, w, store.RunnerConfig{})                  // 0 값은 기본값 (config.go)
//	if err != nil {
//		_ = w.Close()                            // NewRunner가 실패하면 writer는 호출자가 닫는다
//		return err
//	}
//	err = r.Run(ctx)                             // ctx가 끝나면 Flush → 커밋 → Close 후 돌아온다
//	// errors.Is(err, store.ErrRetryExhausted): 저장소가 계속 실패해 멈췄다. 운영자가 개입한다
//
// 지표는 다른 goroutine에서 r.Metrics()로 읽어 /internal/metrics에 옮긴다(이 패키지는 HTTP를 열지 않는다).
//
// # 런너가 하는 일
//
//  1. 커밋된 offset(consumers/<소비자>.offset)부터 읽는다. 파일이 없으면 earliest다.
//  2. FLAG_SKIP_STORE 레코드는 배치에 넣지 않는다. offset은 지나간다.
//  3. MaxBatchRecords(Info.MaxBatchRecords를 넘지 않음)·MaxBatchBytes를 채우거나 MaxBatchWait가
//     지나면 Write를 부른다. 건너뛴 레코드만 있는 구간도 Records가 빈 배치로 넘긴다. MaxBatchBytes는
//     배치가 실제로 잡는 메모리(arena + 레코드 구조체 + Fields 모드의 풀어 둔 필드)와 견준다(§3.1.5).
//  4. 결과에 따라 store-writer.md §5 표대로 한다:
//     OK·PARTIAL → DurableNextOffset까지만 커밋, RETRY·오류 → 커밋하지 않고 **같은 배치를** 지수
//     백오프 뒤 다시 준다, MaxRetries를 넘으면 **멈춘다**(ErrRetryExhausted, offset은 진행하지 않는다).
//     PARTIAL의 거절 레코드는 경고 로그 + RecordsRejected 지표로 남긴다(W1: v0는 여기까지).
//  5. Write 뒤 FlushInterval마다 Flush를 불러 버퍼형 구현의 지속 위치를 끌어올린다.
//  6. RetentionInterval(기본 1분)마다 ApplyRetention을 부른다. More면 곧 다시 부른다.
//  7. 비멱등 구현(Info.Idempotent=false)은 지속 위치가 나아갈 때마다 커밋하고, 멱등 구현은
//     CommitInterval마다 커밋한다(§4.3).
//  8. 끝낼 때 Flush → 커밋 → StoreWriter.Close → reader.Close. 오류는 삼키지 않고 돌려준다.
//
// # StoreWriter 구현자가 할 일
//
//   - DurableNextOffset을 **정직하게** 돌려준다. 그 값 앞은 프로세스가 죽어도 조회돼야 한다.
//     런너는 그 값까지만 커밋하고, 그 뒤는 재시작 때 다시 준다(최소 1회).
//   - 버퍼에 들고 있으면 **아직 지속되지 않은 가장 앞 offset**을 돌려준다. 앞 배치가 지속된 상태라면
//     그것이 batch.FirstOffset이다(§5 표). Flush에서 지속시킨 끝(받은 마지막 NextOffset)을 돌려준다.
//   - 지속 위치를 되돌리지 않는다. 받은 것보다 큰 값(넘겨받지 않은 offset)을 주면 런너는
//     ErrContractViolation으로 멈춘다. 아무것도 받지 않은 상태의 Flush는 0을 줘도 된다.
//   - 일시 장애는 RETRY(또는 오류)로 알린다. 런너가 같은 배치를 그대로 다시 준다. ctx가 끊기면 RETRY다.
//   - 영구히 못 넣는 레코드만 PARTIAL + Rejected로 알린다. 일시 장애를 PARTIAL로 알리면 그 레코드는
//     **되돌릴 수 없이** 지나간다.
//   - (stream, offset)을 레코드와 함께 저장한다(§4.2). 같은 배치를 두 번 받을 수 있다.
//     거를 수 없으면 Info.Idempotent=false로 신고하고 중복 건수를 지표로 낸다(§4.4).
//   - Records가 빈 배치(모두 FLAG_SKIP_STORE)도 받아 OK를 돌려준다.
//   - ApplyRetention은 오래 걸리면 쪼개서 More=true로 돌아간다. 그 사이에 Write가 끼어든다(§6.4).
//   - 오류 메시지에 비밀정보(연결 문자열·비밀번호)를 넣지 않는다. 런너가 로그와 RunnerMetrics.LastError에 그대로 싣는다.
//   - 필드는 StoredRecord.Cursor()로 읽고 Info.UsesFieldCursor=true를 신고한다(store-writer.md §3.1). 그러면
//     런너가 필드를 미리 풀어 두지 않아 배치 메모리가 레코드 바이트 수준으로 줄어든다(필드 98개 레코드 1만 건:
//     216MiB → 24MiB, C6 후속). 신고하면 Fields는 nil이다. 신고하지 않으면 지금처럼 Fields를 받지만,
//     MaxBatchBytes가 풀어 둔 필드까지 세므로 배치가 작아진다(같은 레코드로 약 2,300건).
//   - Cursor()의 *Field는 다음 Next까지 유효하다. Field를 복사해 레코드 하나 동안 들고 있는 것은 된다(목록 값의
//     StrList·IntList도 그 레코드를 다시 Cursor()하기 전까지 그대로다).
//
// # StoreWriter 구현자가 하지 말 일
//
//   - **RecordBatch와 그 안의 슬라이스를 Write가 돌아간 뒤 들고 있지 않는다.** 런너가 다음 배치에서
//     재사용한다. Raw·Field.Str·Field.IP·StrList의 바이트도 배치 버퍼를 가리킨다. 버퍼에 들고 있으려면
//     복사한다(§3). 단 RETRY를 돌려준 경우 런너는 같은 배치를 내용 그대로 다시 준다.
//   - offset 파일(consumers/*.offset)을 직접 쓰지 않는다. 형식이 Journal의 것이다(§1).
//   - FLAG_SKIP_STORE를 다시 거르거나, 배치를 나누거나, 재시도 루프를 따로 돌리지 않는다. 런너의 일이다.
//     (구현 안의 짧은 재시도는 괜찮지만 ctx를 지키고, 길어지면 RETRY로 돌려 런너가 백오프하게 한다.)
//   - 여러 goroutine에서 동시에 불린다고 가정하지 않는다 — 소비자 하나에 goroutine 하나다.
//     구현 내부에서 병렬로 넣는 것은 자유다.
//   - 장비 종류(device_type)로 분기하지 않는다 (ADR-0009).
package store
