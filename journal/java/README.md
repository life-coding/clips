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
