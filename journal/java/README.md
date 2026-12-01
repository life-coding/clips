# journal/java

Journal **reader** (Java). Go writer가 쓴 세그먼트를 읽는다. realtime과 store-lucene이 쓴다.
형식은 [`spec/journal`](../../spec/journal)을 따른다. 구현 작업: [C1](../../docs/plan/tasks/C1.md).

디렉터리 구조·설정 키·측정값은 [`journal/README.md`](../README.md)에 있다.
여기에는 **Java 쪽 설계 결정**만 적는다.

## 쓰는 법

```java
ReaderConfig cfg = ReaderConfig.of(
        Path.of("/dev/shm/clips/journal"),   // primary (performance 모드에서는 tmpfs)
        Path.of("/var/lib/clips/journal"),   // spill. durable 모드면 null
        JournalNames.STREAM_RECEIVED,
        JournalNames.CONSUMER_STORE);

try (JournalReader reader = new JournalReader(cfg)) {
    while (reader.next()) {
        JournalRecordView record = reader.record();
        handle(record);
        reader.commit();     // 처리한 **뒤** 커밋한다. 최소 1회 전달이다
    }
}
```

| 클래스 | 역할 |
|---|---|
| `JournalReader` | 소비자 하나의 읽기. offset 커밋, 시간·offset 탐색, lag |
| `JournalRecordView` / `FieldView` | **재사용되는** 레코드·필드 뷰 |
| `SegmentFormat` 외 record 타입들 | segment-format.md의 Java 번역 |
| `StreamLayout` | primary → spill 순서로 세그먼트 찾기 |
| `OffsetStore` | `head`·소비자 offset 읽기·쓰기 (임시 파일 → sync → rename) |
| `ProtoWire` / `JournalRecordDecoder` | `JournalRecord` protobuf 디코더 |
| `BlockCodec` | 블록 압축 해제 (none, LZ4 raw block) |

## 설계 결정

### 1. 레코드마다 객체를 만들지 않는다

C1 §2가 "힙에 레코드를 쌓지 않는다, 이벤트 객체 재사용"을 요구하고
docs/coding-rules.md §4 Java가 "데이터 경로에서는 이벤트마다 객체를 만들지 않는다"고 요구한다.

- 세그먼트는 `MappedByteBuffer`로 맵한다. 힙에 올리지 않고 OS 페이지 캐시를 쓴다.
  tmpfs에 있으면 복사가 아예 없다.
- 블록 버퍼 두 개(압축된 것, 푼 것)를 재사용한다. 가장 큰 블록만큼만 커진다.
- `JournalRecordView`·`FieldView`를 재사용한다. `raw`와 문자열은 블록 버퍼를 **가리키기만**
  하고, `String`은 호출자가 요청할 때 만든다.

**그래서 생기는 계약:** `record()`가 돌려주는 뷰는 **다음 `next()`에서 덮어쓰인다.**
값을 보관하려면 복사한다 (`rawBytes()`, `stringValue()`, `ipBytes()`가 복사본을 준다).
SpotBugs의 `EI_EXPOSE_REP`은 이 공유를 결함으로 보는데, 규칙을 끄지 않고 코드 자리에
`@SuppressFBWarnings`로 이유를 적었다.

### 2. protobuf-java를 쓰지 않고 디코더를 직접 썼다

**이것이 가장 논쟁적인 결정이다.** 근거:

1. proto3 생성 메시지는 **불변**이라 레코드마다 새로 만들어야 하고 재사용할 방법이 없다.
   블록 하나에 수천 건을 읽으므로 그대로 GC 압력이 된다 — 위 1번과 정면으로 어긋난다.
2. 생성 코드를 쓰려면 빌드에 protoc(또는 buf 원격 플러그인)이 필요하다. 지금 저장소는 Go 쪽
   생성물을 커밋해서 "buf·protoc 없이도 빌드된다"를 지키고 있다 (`journal/go/buf.gen.yaml`).
   Java 쪽에 네트워크 의존 생성 단계를 넣으면 그 성질이 깨진다.
3. 읽어야 하는 메시지가 작고 고정적이다(`JournalRecord`, `Field`, `StringList`, `Int64List`).

**위험:** 손으로 쓴 디코더는 `record.proto`와 어긋날 수 있다.
**대응:** 그것을 막는 것이 [언어 호환 테스트](../README.md#언어-호환-테스트)다. 모든 값 타입을
담은 Go 픽스처를 읽어 값을 대조하므로, 형식이 바뀌면 그 테스트가 먼저 깨진다.
`Int64List`는 packed와 unpacked를 **둘 다** 읽는다(proto3 기본은 packed이지만 양쪽 다 올바른
인코딩이고, 한쪽만 읽으면 다른 구현이 쓴 세그먼트에서 값을 조용히 잃는다).

이 결정을 되돌려야 한다고 판단되면 `ProtoWire`를 지우고 생성 코드로 바꾸면 된다 —
`JournalRecordDecoder`의 호출부는 `JournalRecordView` 하나다.

### 3. reader는 신뢰 경계다

디스크에서 온 바이트는 조작될 수 있다고 가정한다 (docs/coding-rules.md §3.1).
`HostileInputTest`가 아래를 전부 검증한다.

| 위험 | 막는 방법 |
|---|---|
| 역직렬화 폭탄 | 블록 헤더의 길이 필드로 **할당하지 않는다.** 형식 상한과 파일 범위를 먼저 검사한 뒤에만 버퍼를 키운다 |
| 압축 폭탄 | 출력 버퍼 크기가 상한이다. LZ4는 **safe** decompressor를 쓴다 — fast는 출력 길이를 믿고 범위 검사를 줄인다 |
| LZ4 프레임 혼입 | 프레임 magic이 보이면 형식 위반으로 거절한다 (형식은 raw block이다) |
| 무한 루프 | varint를 10바이트에서 끊는다 |
| 경로 조작 | 세그먼트 파일명은 20자리 숫자 + `.seg`만 받는다. 소비자 이름은 문자 규칙으로 `/`와 `.`이 들어갈 수 없게 한다 |
| 자원 고갈 | `.idx` 파일 크기에 상한을 둔다(항목 수를 파일 크기가 정하므로 신뢰 경계다) |
| 모르는 버전 | `format_version`이 모르는 값이면 **읽기를 거부한다.** 하위 호환을 추측하지 않는다 |

검사 **순서**도 중요하다: magic → CRC → version. CRC를 먼저 봐야 "손상된 바이트가 우연히
모르는 버전으로 보이는" 경우를 버전 오류로 오해하지 않는다.

### 4. 손상은 예외가 아니라 일상이다

| 손상 지점 | 동작 |
|---|---|
| 레코드 CRC 불일치 | **그 레코드만** 건너뛰고 블록의 나머지는 계속 읽는다. `skippedRecords()`로 센다 |
| 블록 CRC·프레이밍 손상 | 그 세그먼트를 거기서 끊는다. 뒤에 온전한 블록이 있어도 버린다 (§6 5번) |
| `head` CRC 불일치 | **직전에 읽은 값을 유지하고** 다음 polling에서 다시 읽는다. head 하나 때문에 소비를 멈추지 않는다 |
| `.idx` 손상·부재 | 파생 파일이므로 무시하고 블록을 순차로 따라간다. **재생성하지 않는다** — 그것은 writer의 일이다 |
| 세그먼트 헤더 손상 | 예외로 올린다. 해석 자체가 불가능하다 |

### 5. 쓰기는 소비자 offset뿐이다

writer는 하나뿐이고 그것은 ingest다 (streams.md §1). Java reader가 쓰는 것은
`consumers/<name>.offset` 하나이고, **Go와 같은 형식으로 읽고 쓴다** — 그래서 Go 소비자와
Java 소비자가 같은 스트림에서 번갈아 돌 수 있다.

커밋은 임시 파일 → `force(false)`(= fdatasync) → rename → 디렉터리 fsync다.
rename이 원자적이므로 부분 갱신이 보이지 않는다. **쓰기 경로이므로 close 오류를 삼키지
않는다** — 삼키면 디스크에 안 내려간 것을 성공으로 보고하게 된다.

## 소비자 런너 (`dev.clipsplatform.data.store`)

작업 [C3](../../docs/plan/tasks/C3.md). [`spec/interfaces/store-writer.md`](../../spec/interfaces/store-writer.md)의
경계 타입(`StoreWriter`, `RecordBatch`, `StoredRecord`, `FieldCursor`, `WriteResult` …)을 **문서 그대로**
옮기고, 그 문서 §1이 "소비자 런너(C)의 일"로 정한 것 — 세그먼트 읽기, `FLAG_SKIP_STORE` 거르기,
배치, offset 커밋, 재시도, 보관 호출 — 을 `ConsumerRunner` 하나로 구현했다. ClickHouse(F)·Lucene(G)이
같은 런너를 쓰므로 offset·재시도 규칙이 저장소마다 달라지지 않는다. Go 쪽은 `journal/go/store`
(사용법은 그 패키지의 `doc.go`)이고 두 런너는 **같은 시나리오 표**로 검증한다(아래 "검증").

```java
StoreWriter writer = new LuceneStoreWriter(...);                // 구현 (F·G 흐름)
ReaderConfig readerConfig = ReaderConfig.of(
        Path.of("/dev/shm/clips/journal"), Path.of("/var/lib/clips/journal"),
        JournalNames.STREAM_RECEIVED, JournalNames.CONSUMER_STORE);
ConsumerRunner runner = new ConsumerRunner(readerConfig, writer, ConsumerRunnerConfig.defaults());
// 생성자가 예외를 던지면 writer는 호출자가 닫는다.

Thread thread = new Thread(() -> {
    try {
        runner.run();             // requestStop()까지 돈다. 끝나면 flush → 커밋 → close
    } catch (ConsumerRunnerException e) {
        // e.reason() == RETRY_EXHAUSTED: 저장소가 계속 실패해 멈췄다. offset은 진행하지 않았다
    }
});
thread.start();
...
runner.requestStop();
ConsumerRunnerMetrics m = runner.metrics();   // 어느 스레드에서나. /internal/metrics로 옮기는 것은 호출자
```

### 런너가 하는 일

| 단계 | 규칙 |
|---|---|
| 읽기 | 커밋된 offset부터. 파일이 없으면 earliest(store). 범위를 벗어나면 `OffsetOutOfRangeException` — 건너뛰지 않는다 |
| 거르기 | `FLAG_SKIP_STORE`는 배치에 넣지 않는다. offset은 지나간다. 건너뛴 것만 있는 구간도 **레코드가 빈 배치**로 넘긴다 |
| 배치 | `maxBatchRecords`(구현의 `maxBatchRecords`를 넘지 않음)·`maxBatchBytes`(32MiB)를 채우거나 `maxBatchWait`(1초)가 지나면 |
| 결과 | OK·PARTIAL → `durableNextOffset`까지만 커밋. RETRY·`StoreWriteException` → 커밋 없이 **같은 배치를** 지수 백오프(100ms→30s) 뒤 다시. `maxRetries`(20)를 넘으면 **멈춘다** |
| PARTIAL | 거절 레코드를 offset·`schema_version`·이유와 함께 경고 로그 + `recordsRejected` 지표(W1: v0는 여기까지) |
| flush | write 뒤 `flushInterval`(1초)마다. 버퍼형 구현의 지속 위치가 여기서 올라간다 |
| 커밋 | 비멱등 구현은 지속 위치가 나아갈 때마다, 멱등 구현은 `commitInterval`(5초)마다 (§4.3) |
| 보관 | `retentionInterval`(1분)마다 `applyRetention`. `more`면 곧 다시. 실패해도 멈추지 않는다(경고 + 지표) |
| 종료 | flush 한 번 → 커밋 → `StoreWriter.close` → reader close. 예외는 삼키지 않고 `getSuppressed()`에 붙인다 |
| 계약 위반 | 넘겨받지 않은 offset까지 지속됐다는 결과, 비어 있는 결과·상태, 구현의 `RuntimeException` → `CONTRACT_VIOLATION`으로 바로 멈춘다 |

기본값의 출처와 이유는 `ConsumerRunnerConfig`의 상수 주석에 있다. 설정 키(`data.store.*`)는 F 흐름이 정한다(W3).

### `StoreWriter` 구현자가 할 일

- `durableNextOffset`을 **정직하게** 돌려준다. 그 값 앞은 프로세스가 죽어도 조회돼야 한다. 런너는 그 값까지만
  커밋하고, 그 뒤는 재시작 때 다시 준다(최소 1회).
- 버퍼에 들고 있으면 **아직 지속되지 않은 가장 앞 offset**을 돌려준다(앞 배치가 지속된 상태라면
  `batch.firstOffset()`). `flush()`에서 지속시킨 끝(받은 마지막 `nextOffset`)을 돌려준다.
- 지속 위치를 되돌리지 않는다. 아무것도 받지 않은 상태의 `flush()`는 0을 줘도 된다.
- 일시 장애는 RETRY나 `StoreWriteException`으로 알린다. **영구히** 못 넣는 레코드만 PARTIAL로 알린다 —
  PARTIAL로 알린 레코드는 되돌릴 수 없이 지나간다.
- `(stream, offset)`을 레코드와 함께 저장한다(§4.2). 같은 배치를 두 번 받을 수 있다. 거를 수 없으면
  `idempotent=false`로 신고하고 중복 건수를 지표로 낸다(§4.4).
- 레코드가 빈 배치도 받아 OK를 돌려준다.
- 예외 메시지·거절 이유에 비밀정보를 넣지 않는다. 런너가 로그와 `lastError`에 싣는다.

### 구현자가 하지 말 일

- **`write()`가 돌아간 뒤 `RecordBatch`, `StoredRecord`, `FieldCursor`, `stringValue()`가 준 `CharSequence`,
  `ipValue()`가 준 배열을 들고 있지 않는다.** 런너가 다음 배치에서 재사용한다(레코드마다 객체를 만들지
  않기 위한 것). 보관하려면 복사한다. `raw()`만 복사본이다(시그니처가 `byte[]`라서).
- 한 레코드를 커서 둘로 동시에 훑지 않는다. `fields()`는 같은 커서를 처음으로 되돌려 준다.
- offset 파일을 직접 쓰지 않는다. `FLAG_SKIP_STORE`를 다시 거르거나 배치를 나누거나 재시도 루프를 따로
  돌리지 않는다 — 런너의 일이다.
- 여러 스레드에서 동시에 불린다고 가정하지 않는다. 내부 병렬은 자유다.
- 장비 종류(`deviceType`)로 분기하지 않는다(ADR-0009).

### reader에 더한 것

런너가 쓰려고 `JournalReader`에 `commit(long, long)`(읽은 것보다 **뒤처진 위치**를 커밋),
`headNextOffset()`, `recordLength()`, `copyRecordTo(byte[], int)`(할당 없는 복사)를 더했다. 배치 슬롯마다
레코드를 다시 풀려고 `JournalRecordView` 생성자와 `JournalRecordDecoder`를 공개했다(필드 번호 상수는 그대로
패키지 전용).

### 검증

시나리오 표 [`journal/go/store/testdata/scenarios.json`](../go/store/testdata/scenarios.json)과 그 저널
픽스처(`journal-v1/`, Go writer가 만든 12건)를 Go `TestScenarios`와 Java `ScenarioTest`가 **같이** 읽는다.
정상, 버퍼형, RETRY 후 성공, 상한 초과 시 멈춤, PARTIAL, `FLAG_SKIP_STORE`, 재시작(최소 1회)의 7개다.
기대값은 Write 호출 목록(재시도 포함, 배치의 first/next/offset/hint), 커밋 위치(파일과 지표), 재시도·거절·
건너뜀·저장 건수, 종료 상태다. 픽스처가 낡지 않았는지는 Go `TestScenarioFixtureIsCurrent`가 지킨다.
다시 만들 때는 `go test ./journal/go/store/ -run TestScenarioFixtureIsCurrent -update-fixture`.

## 범위 밖

- **writer**: Go만 구현한다. ingest 언어 결정(D1)이 나면 달라질 수 있다
- **복구**: 잘린 꼬리 잘라내기와 `.idx` 재생성은 writer(Go)가 한다. reader는 `head`와
  marker로 읽을 범위만 정한다
- **zstd**: 형식은 예약하지만 v0는 안 읽는다. Go writer도 안 쓴다(설정이 거절한다)
- **보관·spill**: writer의 일이다. reader는 세그먼트가 사라지면 다른 위치에서 다시 찾는다

## 명령

```bash
./gradlew :journal:java:test
./gradlew :journal:java:build     # SpotBugs 포함
```
