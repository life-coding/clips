# journal — 로컬 버스

ingest와 소비자(store, archive, realtime, forward-\*)를 잇는 **로컬 append-only 버스**다.
버퍼링, 소비자별 offset, 재처리, 장애 격리를 제공한다 (docs/architecture.md §4.3).

| 디렉터리 | 내용 |
|---|---|
| [`go/`](go) | writer, reader, 소비자 런너([`go/store`](go/store)) (Go). 생산자(ingest-go)와 Go 소비자가 쓴다 |
| [`java/`](java) | writer, reader, 소비자 런너 (Java). ingest-java와 realtime·store-lucene이 쓴다 (C3·C4) |
| `testdata/` | 언어 호환 테스트 픽스처. Go writer가 쓴 세그먼트다 ([아래](#5-언어-호환-테스트)). Java writer가 쓴 것은 `go/testdata/java-written-v1/` |

두 언어의 writer는 **같은 바이트를 쓰고 같은 규칙으로 동작한다**(복구, group commit, spill·삭제).
한 스트림을 어느 언어의 writer가 쓰든 두 언어의 reader가 읽는다.

디스크 계약은 **`spec/journal`이 기준이다**: 레코드는 [record.proto](../spec/journal/record.proto),
바이트는 [segment-format.md](../spec/journal/segment-format.md), 스트림·소비자 이름과 삭제 조건은
[streams.md](../spec/journal/streams.md).
이 디렉터리는 그 형식을 **바꿀 수 없다.** 형식 변경은 별도 `spec/` PR이다 (AGENTS.md §5.4).

관련 도구: [`tools/journal-cli`](../tools/journal-cli) — `ls`, `dump`, `verify`, `offset`, `stat`.

---

## 1. 디렉터리 구조

```
<root>/<stream>/
  segments/
    00000000000000000000.seg      ← 세그먼트 데이터 (기본 256MiB 사전 할당)
    00000000000000000000.idx      ← 블록 색인 (파생 파일, 재생성 가능)
  head                            ← writer가 공개하는 기록 완료 위치
  writer.lock                     ← writer 잠금 (빈 파일, 아래)
  consumers/
    store.offset
    archive.offset
```

`<stream>`은 `received` 또는 `event`다. 파일 이름은 그 세그먼트의 `base_offset`을
**10진수 20자리로 0 채움**한 값이다. **디렉터리 하나에 writer는 하나뿐이다.**

### writer 잠금

writer는 열 때 `<primary>/<stream>/writer.lock`에 **OS 파일 잠금**을 기다리지 않고 잡고, 닫을 때 푼다.
잠금은 복구(꼬리 잘라내기) **전에** 잡는다 — 다른 writer가 쓰는 중에 복구가 돌면 데이터를 지운다.

| | Go (`writerlock*.go`) | Java (`JournalWriter`) |
|---|---|---|
| Linux·macOS | `fcntl(F_SETLK, F_WRLCK)`, 파일 전체 | `FileChannel.tryLock()` (OpenJDK가 같은 fcntl 호출을 쓴다) |
| Windows | `LockFileEx`, 0 ~ `Long.MAX_VALUE` | `FileChannel.tryLock()` (같은 범위) |
| 이미 잡혀 있으면 | `journal.ErrLocked` | `JournalWriteException`(`LOCKED`) |

같은 잠금이므로 **Go와 Java writer도 서로를 막는다**(`CrossLanguageWriterLockTest`). `flock(2)`을 쓰지
않는 이유는 Linux에서 flock과 fcntl 잠금이 서로를 보지 못하기 때문이다.

fcntl 잠금은 프로세스 단위라 같은 프로세스의 두 번째 writer를 OS가 막아 주지 않는다. 그래서 둘 다
프로세스 안 장부로 먼저 막는다(Go `heldWriterLocks`, Java `OverlappingFileLockException`). 프로세스가
죽으면 OS가 잠금을 풀므로 kill -9 뒤에 남는 잠금은 없다. 잠금 파일은 지우지 않는다.

### 저장 위치 모드

| 모드 | 동작 |
|---|---|
| `performance` (기본) | tmpfs(`/dev/shm`)에 쓰고, 사용률 상한 70%를 넘으면 sealed 세그먼트를 디스크로 옮긴다(spill). 하한 50%에서 멈춘다 |
| `durable` | 항상 디스크에 쓴다. spill이 없다 |

`performance` 모드에서 형식은 **두 위치에서 완전히 같다.** reader는 `base_offset`으로
`<primary>` → `<spill>` 순서로 찾으므로 **소비자는 세그먼트가 지금 어디 있는지 신경 쓰지 않는다**
(segment-format.md §2.1). `head`와 `consumers/`는 항상 `<primary>`에만 둔다.

두 모드의 성능 차이(측정), 장애 때 잃는 범위, 고르는 기준은 [docs/poc/journal-mode-compare.md](../docs/poc/journal-mode-compare.md)(C8)에 있다.
**모드를 바꿀 때:** `head`·`written`·`consumers/` 원본은 `<primary>`에만 있어, 그대로 두면 performance → durable에서
tmpfs의 꼬리를 잃는다(같은 문서 §5, `modeswitch_test.go`). 그래서 writer를 열기 전에 `MigrateMode(cfg)`를 부른다
(ingest-go가 시작 때 부른다, C10). 옛 자리에 head가 있으면 세그먼트·소비자 위치·written·세대를 새 자리에 복사하고, **head를
마지막에 복사한 뒤 옛 head를 지우는 것이 커밋**이다. 커밋 뒤에만 옛 자리의 옮긴 파일을 지운다. 커밋 전에 실패하면 새 자리에
만든 파일만 치우고 옛 모드 설정을 돌려준다 — 옛 자리를 그대로 읽는다. 옛 자리는 `data.journal.previous_root`, 없으면
performance일 때 `spill_root`다(durable → performance에서 새 `spill_root` = 옛 `root`). performance → durable의 옛 spill은 새 `root`이거나
`data.journal.previous_spill_root`다 — 세대 파일로 확인하고, 맞지 않으면 옮기지 않고 `ErrOldSpillUnknown`으로 시작을 멈춘다(옛 spill의 미소비
구간을 조용히 잃지 않게). 경계 상황은 `modemigrate_test.go`가 고정한다.

---

## 2. 설정 키

설치물은 이 키들을 공유 파일 `/etc/clips/journal.json`(`{"settings": {...}}`, `data.journal.*`만) 하나에 두고 ingest·realtime·forwarder가
자기 설정 파일보다 먼저 읽는다(`LoadSharedSettings`·`MergeSharedSettings`, [go/shared.go](go/shared.go), operations.md §4.4). 같은 키가 자기 파일에도
있으면 기동을 거절한다 — 모드를 바꿀 때 값이 갈라지지 않게. 모드 바꾸기는 `clips-ctl journal set-mode`([deploy/install](../deploy/install/README.md)).

**최종 키 목록은 C1이 확정한다**(segment-format.md §7.1). 이것이 그 목록이고,
원천은 [`go/settings.go`](go/settings.go)다. 네임스페이스는 `data.journal.*` (ADR-0008).

| 키 | 기본값 | 내용 |
|---|---|---|
| `data.journal.root` | – | `<stream>/`을 담는 디렉터리. performance 모드에서는 tmpfs |
| `data.journal.spill_root` | – | sealed 세그먼트가 옮겨 가는 디스크 디렉터리. performance 모드에서 필수 |
| `data.journal.mode` | `performance` | `performance` 또는 `durable` |
| `data.journal.previous_root` | – | 모드를 바꾸기 전 `root`. `MigrateMode`만 읽는다. performance → durable에서 옛 tmpfs 자리를 알려 준다 |
| `data.journal.previous_spill_root` | – | performance → durable에서 새 `root`가 옛 `spill_root`가 아닐 때 옛 `spill_root`. 그 세그먼트도 새 `root`로 옮긴다 |
| `data.journal.segment_bytes` | 256MiB | 세그먼트 사전 할당 크기(`file_size_target`) |
| `data.journal.block_bytes` | 256KiB | 목표 블록 크기(`block_bytes_target`). 64KiB~1MiB |
| `data.journal.write_align_bytes` | 8 | 블록 시작 정렬 단위. **RAID stripe 크기의 배수로 맞춘다** |
| `data.journal.compression` | `lz4` | `none` 또는 `lz4`. zstd는 v0 미구현이라 설정이 거절한다 |
| `data.journal.max_record_bytes` | 1MiB | `record_len` 상한. 읽기 쪽의 역직렬화 폭탄 방어선이다 |
| `data.journal.commit_interval` | 200ms | group commit 간격 |
| `data.journal.commit_bytes` | 8MiB | 지속되지 않은 바이트가 이만큼 쌓이면 sync. Go writer는 이것의 2배를 넘으면 append가 sync를 기다린다 |
| `data.journal.poll_interval` | 50ms | reader가 `head`를 다시 읽는 간격 |
| `data.journal.retention_interval` | 1s | writer가 spill·삭제를 돌리는 간격 |
| `data.journal.min_retention` | 아래 표 | 최소 보관 시간(전역 기본값) |
| `data.journal.streams.<stream>.min_retention` | 아래 표 | 스트림별 덮어쓰기. 전역보다 우선한다 |
| `data.journal.primary_max_bytes` | 0(파일시스템 용량) | `root`에서 이 스트림이 쓸 수 있는 바이트 한도 |
| `data.journal.spill_max_bytes` | 0(파일시스템 용량) | `spill_root`에서의 한도. **디스크 보관 4~12시간 목표를 이 값으로 맞춘다** |
| `data.journal.spill_high_ratio` | 0.70 | spill을 시작하는 사용률 |
| `data.journal.spill_low_ratio` | 0.50 | spill을 멈추는 사용률 |
| `data.journal.required_consumers` | 아래 표 | 일반 삭제를 막는 소비자 목록 |
| `data.journal.hold_max_age` | 4h | 보류 소비자(`forward-*`)가 세그먼트를 붙잡는 최대 시간(sealed 기준, streams.md §3.4) |
| `data.journal.streams.<stream>.hold_max_age` | – | 스트림별 덮어쓰기 |
| `data.journal.hold_max_bytes` | 위치 한도의 50% | 보류 바이트 한도. 0이면 performance는 `spill_max_bytes`, durable은 `primary_max_bytes`(0이면 파일시스템 용량)의 50% |
| `data.journal.streams.<stream>.hold_max_bytes` | – | 스트림별 덮어쓰기 |

`write_align_bytes`를 8보다 크게 두면 블록 사이에 0 패딩이 더 들어간다. 현재 어플라이언스는
SATA HDD RAID 5이므로 stripe 크기에 맞추면 작은 쓰기 패널티를 피할 수 있다
(docs/architecture.md §4.3 디스크 고려사항).

### `min_retention` 기본값 (미결정 S3의 결정)

| 스트림 | 기본값 | 왜 |
|---|---|---|
| `received` | **10분** | 유입이 많다. 바닥값은 소비자 재시작을 버티면 충분하다 |
| `event` | **1시간** | 알람·인시던트·감사로그. 양이 적어 길게 잡아도 싸다 |

`min_retention`은 보관 **목표가 아니라 바닥값**이다. 재시작한 소비자가 되돌릴 구간이 남아
있도록 보장하는 것이 전부다. 천장은 바이트 한도가 정한다: tmpfs는 유입량 기준 몇 분만
담으므로 거기 있는 세그먼트는 이 바닥값이 지나기 훨씬 전에 디스크로 spill되고, 디스크
4~12시간 목표는 `spill_max_bytes`가 맞춘다. **강제 삭제는 이 바닥값을 아예 무시한다**
(streams.md §3.2).

### 필수 소비자 기본값

| 스트림 | 필수 소비자 |
|---|---|
| `received` | `store`, `archive`(offset 파일이 생긴 뒤부터, streams.md §3.1 조건 2 — 아카이브가 아직 없어 C9에서 바꿨다) |
| `event` | `store` (archive는 미결정 S1이라 넣지 않는다) |

**필수 소비자가 모두 지나간 세그먼트만 일반 삭제된다.** 멈춘 *선택* 소비자는 세그먼트를
붙잡지 못하고, 따라잡지 못한 구간을 잃는다.

---

## 3. 지표 이름 (미결정 S4의 결정)

원천은 [`go/metrics.go`](go/metrics.go)이고 `spec/openapi/README.md` §3.2의 등록부와 글자까지 같다.

| 지표 | 라벨 |
|---|---|
| `data.journal.head.next_offset` | stream |
| `data.journal.earliest.offset` | stream |
| `data.journal.segments` | stream |
| `data.journal.segments.deleted_total` | stream |
| `data.journal.segments.force_deleted_total` | stream |
| `data.journal.bytes_used` | stream |
| **`data.journal.consumer.lag_records`** | **stream, consumer** |
| **`data.journal.consumer.lag_seconds`** | **stream, consumer** |
| `data.journal.tmpfs.used_bytes`, `…used_ratio` | – |
| `data.journal.spill.active`, `…events_total`, `…bytes_total` | – |
| `data.journal.disk.used_bytes` | – |

소비자 lag을 **레코드 수와 시간 둘 다** 주는 것이 F4 §3-1의 요구다. 소비자 이름은 값 공간이
열려 있으므로(`forward-<대상>`) 지표 **이름**이 아니라 **라벨**로 둔다 — 그래야 지표 이름이
무한히 늘지 않는다.

---

## 4. 사용 예

### Go: 생산자

```go
cfg := journal.Config{
    Root:      "/dev/shm/clips/journal",
    SpillRoot: "/var/lib/clips/journal",
    Stream:    format.StreamReceived,
}
w, err := journal.OpenWriter(cfg)
if err != nil { return err }
// 쓰기 경로이므로 Close 오류를 **반드시** 확인한다. Close가 마지막 commit을 하므로
// 오류를 버리면 append가 성공했다고 믿은 레코드가 사라진다.
defer func() {
    if cerr := w.Close(); cerr != nil && err == nil { err = cerr }
}()

// 이벤트마다가 아니라 **배치마다** 부른다 (AGENTS.md §5.6).
if _, err := w.AppendBatch(batch); err != nil { return err }
```

`Append`가 돌아오면 레코드는 아직 **지속되지 않았다.** `Commit`이 돌거나 group commit 간격이
지나기 전까지 reader에게 보이지 않는다. `Append`에서 fsync하지 않는 것은 의도된 것이다.

Go writer는 group commit의 sync(세그먼트·`.idx`·`head`)를 **writer 잠금 밖에서** 한다. fsync가 가끔
수백 ms~초 단위로 튀는 디스크에서도 `Append`는 그 시간을 기다리지 않는다(I1 D1에서 commit 하나가 3초 걸려
append가 통째로 멈췄다). 대신 지속되지 않은 양이 `commit_bytes`의 2배를 넘으면 `Append`가 sync를 기다린다
(역압) — 전원 장애 때 잃을 수 있는 양의 상한이다. `Commit`의 의미(돌아오면 그 전 append가 모두 지속·공개됨)와
쓰는 순서(블록 → fdatasync → `.idx` → `head`)는 그대로다. Java writer는 아직 잠금 안에서 sync한다(후속 과제).

### Go: 소비자

```go
r, err := journal.OpenReader(cfg, journal.ReaderConfig{Consumer: format.ConsumerStore})
if err != nil { return err }
defer r.Close()

for {
    ok, err := r.Next(ctx)
    if err != nil { return err }
    if !ok { return ctx.Err() }

    rec, err := r.Record()   // 돌려주는 포인터는 **다음 Next에서 재사용된다**
    if err != nil { continue }
    if err := handle(rec); err != nil { return err }

    // 처리한 **뒤** 커밋한다. 최소 1회 전달이다.
    if err := r.Commit(); err != nil { return err }
}
```

### Java: 소비자

```java
ReaderConfig cfg = ReaderConfig.of(
        Path.of("/dev/shm/clips/journal"),
        Path.of("/var/lib/clips/journal"),
        JournalNames.STREAM_RECEIVED,
        JournalNames.CONSUMER_STORE);

try (JournalReader reader = new JournalReader(cfg)) {
    while (reader.next()) {
        JournalRecordView record = reader.record();  // 다음 next()에서 덮어쓰인다
        handle(record);
        reader.commit();
    }
}
```

`JournalRecordView`와 `FieldView`는 **재사용된다.** 값을 보관하려면 복사해야 한다
(`rawBytes()`, `stringValue()`, `ipBytes()`가 복사본을 준다).

### Java: 생산자

```java
WriterConfig cfg = WriterConfig.fromSettings("received", settings);   // data.journal.* (§2와 같은 키)
try (JournalWriter writer = JournalWriter.open(cfg)) {                // 다른 writer가 있으면 LOCKED
    JournalRecordBuilder rec = new JournalRecordBuilder();             // 재사용한다
    rec.reset().eventTimeUs(t).raw(buf, off, len).addString(20, "session-1");
    long offset = writer.append(rec);   // 아직 지속되지 않았다
    writer.commit();                    // 보통은 group commit이 한다
}                                       // close 오류를 반드시 확인한다(마지막 commit)
```

계약은 Go와 같다: `append` 성공 ≠ 지속됨, 공간이 없으면 `NO_SPACE`로 바로 실패한다(재시도로 감싸지
않는다 — ingest가 역압으로 대응한다). 쓰기 경로는 레코드마다 할당하지 않는다(`WriterAllocationTest`).

### 소비자 런너

소비자는 위 루프를 직접 짜는 대신 런너를 쓴다: Go [`go/store`](go/store), Java
`dev.clipsplatform.data.store.ConsumerRunner`(C3). 배치 단위로 읽고, 처리가 성공한 뒤에만 offset을
commit하며, 재시도·건너뛰기 규칙이 두 언어에서 같다 — 두 런너는 같은 시나리오 표
(`go/store/testdata/scenarios.json`)로 테스트한다.

---

## 5. 언어 호환 테스트

Go writer가 쓴 세그먼트를 Java reader가 읽어 **같은 값을 복원하는지** 검증한다 (C1 §5).

### 픽스처 방식: 저장소에 커밋한다

**결정:** Go writer가 쓴 세그먼트를 `journal/testdata/go-written-v1/`에 **커밋한다.**

**왜:** CI의 `java` 잡은 `./gradlew build`만 돌리므로 Go 툴체인이 없고, `go` 잡에는 JDK가
없다 (`.github/workflows/ci.yml`). 테스트가 상대 언어를 실행하려 하면 둘 중 하나는 반드시
돌지 못한다. 픽스처를 커밋하면 양쪽 테스트가 각자의 잡에서 독립적으로 돈다.

**낡지 않게 지키는 방법:** Go 쪽 `TestFixtureIsCurrent`가 지금 writer로 픽스처를 다시 만들어
**바이트 단위로 비교한다.** 형식이나 writer가 바뀌면 거기서 먼저 깨진다.

```bash
# 픽스처 최신성 검사 (go 잡에서 자동으로 돈다)
go test ./journal/go/ -run TestFixtureIsCurrent

# 형식이나 writer를 의도적으로 바꿨을 때 다시 만든다
go test ./journal/go/ -run TestFixtureIsCurrent -update-fixture
# 그 뒤 Java 호환 테스트도 함께 돌린다
./gradlew :journal:java:test
```

### 픽스처가 덮는 것

| 항목 | 내용 |
|---|---|
| 값 타입 | `str`, `i64`(음수 포함), `f64`(음수 포함), `b`, `ip`(IPv4 4바이트·IPv6 16바이트), `ts_us`, `str_list`(빈 문자열 포함), `i64_list`(음수 포함) |
| 문자 인코딩 | UTF-8 한글 문자열 |
| 압축 | 한 세그먼트에 **LZ4 블록과 비압축 블록을 모두** 둔다 (형식이 블록마다 다른 코덱을 허용한다, §4.4) |
| `flags` | 여러 비트 조합 |
| 제어 파일 | `head`, 소비자 offset 파일 |

기대값은 양쪽이 **독립적으로 같은 규칙으로 계산한다**(`fixtureRecord(i)` ↔
`assertNormalRecord(i, …)`). 한쪽이 상대의 출력을 그대로 받아쓰면 비교에 뜻이 없다.

CRC-32C 검증 벡터(segment-format.md §1)는 양쪽에 각각 테스트가 있다
(`format_test.go`, `Crc32cVectorTest`). **세그먼트를 주고받기 전 가장 싼 검사다** — CRC
구현이 다르면 모든 체크섬이 틀리고 "손상"으로만 보여 원인을 찾기 어렵다.

---

## 6. 측정값

`Apple M5 (10코어, arm64, darwin)`, Go 1.27.4, 2026-12-01.
레코드는 FortiGate traffic 로그를 흉내 낸 **417 B/건**(압축 전)이고 필드 9개를 담는다.

```bash
# 디스크
go test ./journal/go/ -run '^$' -bench BenchmarkAppend -benchtime 2s

# tmpfs (Linux)
JOURNAL_BENCH_ROOT=/dev/shm/journal-bench \
  go test ./journal/go/ -run '^$' -bench BenchmarkAppend -benchtime 2s
```

### 단일 writer 처리량

| 위치 | 배치 | 건/s | MB/s (압축 전) | MB/s (저장소에 내려간 양) | 압축률 |
|---|---|---|---|---|---|
| 디스크 (APFS SSD) | 1 | **682,000** | 271 | 54.4 | **4.99배** |
| 디스크 (APFS SSD) | 500 | 677,000 | 269 | 54.0 | 4.99배 |
| RAM 디스크 | 1 | **788,000** | 314 | 62.9 | 4.99배 |
| RAM 디스크 | 500 | 782,000 | 311 | 62.5 | 4.99배 |

### 단일 소비자 읽기 처리량 (protobuf 디코딩 포함)

| 위치 | 건/s | MB/s |
|---|---|---|
| 디스크 (APFS SSD) | **883,000** | 358 |

### 읽는 법

- **압축률 4.99배**는 docs/architecture.md §4.3의 예상 4~6배 안에 들어온다. 보안 장비 로그는
  필드 이름이 반복되므로 LZ4 raw block만으로 이 정도가 나온다.
- 배치 크기가 처리량을 거의 바꾸지 않는다. 병목이 호출 오버헤드가 아니라 **직렬화와 압축**에
  있다는 뜻이다. 그래도 `AppendBatch`를 쓰는 이유는 잠금을 배치당 한 번만 잡기 때문이다
  (경쟁하는 생산자가 여럿일 때 차이가 난다).
- 저장소에 실제로 내려가는 양은 압축 덕에 유입량의 1/5다. 이 값이 디스크 보관 시간을 정한다.

### 이 숫자의 한계

| 항목 | 내용 |
|---|---|
| **tmpfs가 아니다** | 측정 머신(macOS)에는 `/dev/shm`이 없어 **RAM 디스크(HFS+)로 대신했다.** Linux tmpfs는 파일시스템 계층이 더 얇아 더 빠를 것으로 본다. 어플라이언스 숫자는 Linux에서 위 명령으로 다시 재야 한다 |
| **운영 하드웨어가 아니다** | 어플라이언스는 **SATA HDD RAID 5**이고 측정은 APFS SSD다. 순차 쓰기 대역은 HDD RAID 5에서 크게 낮아진다. 압축률과 CPU 쪽 처리량(건/s)은 저장 장치와 무관하므로 그대로 유효하다 |
| **다른 흐름과 같이 돌았다** | 같은 머신에서 다섯 흐름이 병렬로 작업 중이었다. 절대값보다 **비율(압축률)과 자릿수**를 보는 것이 맞다 |
| 짧게 쟀다 | `-benchtime 2s`다. 세그먼트 전환(256MiB)과 보관이 거의 끼어들지 않는 구간이다 |

---

## 7. 명령

```bash
# Go
go build ./journal/go/...
go test -race ./journal/go/...
go vet ./journal/go/...
golangci-lint run ./journal/go/...

# Java
./gradlew :journal:java:test     # SpotBugs는 ./gradlew build에 포함된다
```
