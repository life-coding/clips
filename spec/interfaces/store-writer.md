# `StoreWriter` v0 — 저장 인터페이스

> 상태: **v0** (작업 F4). 여기서는 **시그니처와 규약만** 정한다.
> 구현: F 흐름(`store-clickhouse`), G 흐름(`store-lucene`). 호출: C 흐름의 Journal 소비자 런너.
> 기준 문서: docs/architecture.md §4.3, §5.3 · spec/journal/streams.md · spec/journal/segment-format.md §9

`StoreWriter`는 **Journal의 `store` 소비자**다. 세그먼트에서 읽은 배치를 받아 저장소에 넣고,
어디까지 지속되었는지 알려주고, 보관 기간이 지난 데이터를 지운다.

```
Journal(received) ──배치──▶ 소비자 런너(C) ──RecordBatch──▶ StoreWriter 구현
                                  │                            ├─ store-clickhouse (F)
                                  │                            └─ store-lucene (G)
                                  └─ WriteResult를 보고 consumers/store.offset을 커밋
```

이 인터페이스가 ClickHouse와 Lucene을 **같은 조건으로** 비교할 수 있게 하는 경계다
(docs/architecture.md §5.3). 저장소 고유 개념(SQL, 세그먼트 병합, 인덱스)이 이 경계를 넘어오면 안 된다.

---

## 1. 누가 무엇을 하는가

가장 자주 어긋나는 지점이므로 먼저 못박는다.

| 일 | 누가 |
|---|---|
| 세그먼트 읽기, 블록 CRC 검사, 레코드 디코딩 | **소비자 런너**(C) |
| `FLAG_SKIP_STORE`가 세워진 레코드 걸러내기 | **소비자 런너**(C) |
| 배치 크기·주기 결정 (1~2초 또는 N행) | **소비자 런너**(C), 설정값 |
| 저장소에 넣기, 재시도, 스키마 대응 | **`StoreWriter` 구현** |
| `consumers/store.offset` 파일 쓰기 | **소비자 런너**(C). 형식은 spec/journal/segment-format.md §9 |
| 커밋해도 되는 offset을 알려주기 | **`StoreWriter` 구현** (`WriteResult.durableNextOffset`) |
| 보관 기간 삭제 | **`StoreWriter` 구현** (`applyRetention`) |
| 세그먼트 삭제 | **Journal**(C). 저장소와 무관하다 (spec/journal/streams.md §3) |

offset 파일을 `StoreWriter`가 직접 쓰지 않는 이유: 그 파일 형식은 Journal의 것이고
(`segment-format.md` §9), 저장소가 둘이면 같은 쓰기 코드를 두 번 만들게 된다.

---

## 2. Java 시그니처

패키지 루트 `dev.clipsplatform`는 **임시값**이다(AGENTS.md §2).

```java
package dev.clipsplatform.data.store;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Journal 배치를 저장소에 넣는다.
 *
 * <p>구현은 **스레드 안전이 아니다**. 소비자 이름 하나에 인스턴스 하나, 스레드 하나다
 * (spec/journal/streams.md §2: 같은 이름의 소비자가 둘 이상 동시에 돌 수 없다).
 * 구현 내부에서 병렬로 넣는 것은 자유다.
 */
public interface StoreWriter extends AutoCloseable {

    /** 구현의 이름과 성질. 런너가 커밋 주기와 중복 처리 방식을 정할 때 쓴다. */
    StoreWriterInfo info();

    /**
     * 배치 하나를 저장한다.
     *
     * <p>이 메서드가 {@link WriteStatus#OK}로 돌아오면, {@code durableNextOffset}까지는
     * **프로세스가 죽어도 조회된다**는 뜻이다. 그보다 앞을 돌려주면 런너는 거기까지만 커밋한다
     * (버퍼에 들고 있는 구현은 **아직 지속되지 않은 가장 앞 레코드의 offset**을 돌려주고,
     * 나중에 {@link #flush()}에서 올린다. 버퍼가 이 배치만 들고 있으면 그 값은
     * {@code batch.firstOffset()}이지만, 앞 배치가 아직 버퍼에 있으면 그 배치의 시작이다 — §5).
     */
    WriteResult write(RecordBatch batch) throws StoreWriteException;

    /**
     * 버퍼에 들고 있는 것을 모두 지속시킨다.
     *
     * <p>런너는 배치 주기마다, 그리고 종료할 때 부른다. 돌아온 offset까지 커밋할 수 있다.
     */
    WriteResult flush() throws StoreWriteException;

    /**
     * 보관 기간이 지난 데이터를 지운다.
     *
     * <p>런너가 주기적으로(기본 1분) 부른다. 오래 걸리는 작업은 구현이 쪼개서 하고,
     * 한 번 호출에서 끝내지 않아도 된다({@code more}로 알린다).
     */
    RetentionResult applyRetention(Instant now) throws StoreWriteException;

    /** 남은 것을 지속시키고 자원을 닫는다. */
    @Override
    void close() throws StoreWriteException;
}

/** 저장할 레코드 묶음. 런너가 만들고 구현은 읽기만 한다. */
public interface RecordBatch {

    /** 스트림 이름. {@code "received"} 또는 {@code "event"}. */
    String stream();

    /**
     * 스트림의 세대 ID(spec/journal/segment-format.md §8.1) — 소문자 16진수 32자. 멱등 키의 가운데 부분이다(§4).
     * 런너는 언제나 채운다. 기본 구현(빈 문자열)은 이 메서드를 더하기 전의 구현이 컴파일되게 하려는 것일 뿐이다 —
     * 저장소는 빈 값을 "세대 없음"(§4.7 이행 규칙)으로 다룬다.
     */
    default String generation() {
        return "";
    }

    /** 이 배치 첫 레코드의 Journal offset. */
    long firstOffset();

    /** 이 배치 마지막 레코드의 offset + 1 (배타적). */
    long nextOffset();

    /**
     * 레코드. {@code FLAG_SKIP_STORE}가 걸러진 뒤의 목록이므로
     * {@code records().size()}는 {@code nextOffset() - firstOffset()}보다 작을 수 있다.
     */
    List<StoredRecord> records();

    /** 콘텐츠 버전. 섞여 있으면 레코드마다 보고, 같으면 이 값으로 빠르게 분기한다. */
    int schemaVersionHint();
}

/**
 * 저장할 레코드 하나.
 *
 * <p>Journal 레코드(spec/journal/record.proto)에 **그 레코드의 offset을 붙인 것**이다.
 * offset은 세대(RecordBatch.generation)와 함께 멱등 키이므로 저장소가 함께 보관한다(§4).
 */
public interface StoredRecord {

    /** 멱등 키의 뒷부분. 한 세대(Journal) 안에서 유일하다 — 세대가 다르면 같은 값이 다시 나온다(§4). */
    long offset();

    long eventTimeMicros();
    long recvTimeMicros();
    int tenantId();
    int siteId();
    long deviceId();
    int deviceType();
    int moduleId();
    int schemaVersion();
    int flags();

    /**
     * 펼친 레코드의 묶음 안 순번(spec/journal/expand.md §3.2, record.proto 12). 펼치지 않은 레코드는 0이다. (S8 문서화, F11 구현)
     *
     * <p>런너(C)가 X2(expand.md §4.4)를 이미 걸었으므로 음수가 아니고 64 미만이다 — 위반 값은 0으로 바뀌어 온다.
     * 원문({@link #raw})은 순번 0인 머리에만 있고, 머리의 offset은 {@code offset() - expandIndex()}다(§4 4.9).
     * 묶음의 다른 레코드가 이 배치에 있다고 가정하지 않는다(X1). 묶음 크기(record.proto 13)는 내보내지 않는다 —
     * 원문 찾기에는 순번만 필요하고, 크기는 소비자가 믿지 않는 값이다(F11 결정).
     *
     * <p>기본 구현은 0이다 — 펼치기를 모르는 구현(시험용 등)이 그대로 컴파일되고, 그 레코드는 보통 레코드로 저장된다(X3).
     */
    default int expandIndex() {
        return 0;
    }

    /** 원본 바이트. 저장소가 원본을 보관하지 않으면 읽지 않는다. */
    byte[] raw();

    /** field_id 오름차순 접근. 값이 없는 필드는 들어 있지 않다. */
    FieldCursor fields();
}

/**
 * 필드를 객체를 만들지 않고 훑는다.
 *
 * <p>이벤트마다 객체·문자열을 만들지 않는다는 규칙(AGENTS.md §5.6) 때문에
 * {@code Map<String, Object>}를 쓰지 않는다.
 */
public interface FieldCursor {
    boolean next();
    int fieldId();
    FieldType type();
    CharSequence stringValue();
    long longValue();
    double doubleValue();
    boolean boolValue();
    /** IPv4는 4바이트, IPv6는 16바이트. 네트워크 바이트 순서. */
    byte[] ipValue();
    long timestampMicrosValue();

    // --- 목록 값 (§8 추가 변경. Go `Field.StrList`·`Field.IntList`와 같은 값) ---
    //
    // 목록을 List로 만들어 돌려주지 않고 크기와 인덱스로 읽는다. 이벤트마다 객체를
    // 만들지 않는다는 규칙(AGENTS.md §5.6) 때문이다. 원소 순서는 레코드에 적힌 순서다.
    //
    // 기본 구현은 예외를 던진다. 0이나 빈 목록을 돌려주면 목록을 읽지 못하는 옛 구현이
    // 값을 **조용히 잃는다** — 이 경계가 막으려는 바로 그것이다.

    /**
     * {@link FieldType#STRING_LIST} 값의 원소 수 (Go {@code len(Field.StrList)}).
     *
     * @throws IllegalStateException 현재 필드가 {@code STRING_LIST}가 아니다
     * @throws UnsupportedOperationException 구현이 목록 값을 지원하지 않는다(기본 구현)
     */
    default int stringListSize() {
        throw new UnsupportedOperationException("stringListSize");
    }

    /**
     * {@link FieldType#STRING_LIST} 값의 {@code index}번째 원소 (Go {@code Field.StrList[index]}, UTF-8).
     *
     * <p>돌려준 값은 다음 {@link #next()}까지만 유효하다. 보관하려면 복사한다.
     *
     * @throws IndexOutOfBoundsException {@code index < 0 || index >= stringListSize()}
     * @throws IllegalStateException 현재 필드가 {@code STRING_LIST}가 아니다
     * @throws UnsupportedOperationException 구현이 목록 값을 지원하지 않는다(기본 구현)
     */
    default CharSequence stringListValue(int index) {
        throw new UnsupportedOperationException("stringListValue");
    }

    /**
     * {@link FieldType#INT64_LIST} 값의 원소 수 (Go {@code len(Field.IntList)}).
     *
     * @throws IllegalStateException 현재 필드가 {@code INT64_LIST}가 아니다
     * @throws UnsupportedOperationException 구현이 목록 값을 지원하지 않는다(기본 구현)
     */
    default int int64ListSize() {
        throw new UnsupportedOperationException("int64ListSize");
    }

    /**
     * {@link FieldType#INT64_LIST} 값의 {@code index}번째 원소 (Go {@code Field.IntList[index]}).
     *
     * @throws IndexOutOfBoundsException {@code index < 0 || index >= int64ListSize()}
     * @throws IllegalStateException 현재 필드가 {@code INT64_LIST}가 아니다
     * @throws UnsupportedOperationException 구현이 목록 값을 지원하지 않는다(기본 구현)
     */
    default long int64ListValue(int index) {
        throw new UnsupportedOperationException("int64ListValue");
    }
}

public enum FieldType { STRING, INT64, DOUBLE, BOOL, IP, TIMESTAMP, STRING_LIST, INT64_LIST }

public enum WriteStatus {
    /** 모두 받았다. */
    OK,
    /** 지금은 안 된다. 같은 배치를 그대로 다시 주면 된다 (§5). */
    RETRY,
    /** 일부 레코드는 영구히 저장할 수 없다. {@code rejected}에 담긴다 (§5). */
    PARTIAL
}

public record WriteResult(
        WriteStatus status,
        /** 이 값까지는 지속되어 조회된다. 런너는 여기까지만 커밋한다. */
        long durableNextOffset,
        /** 실제로 저장한 레코드 수. */
        int written,
        /** 영구히 저장할 수 없는 레코드. 비어 있지 않으면 런너가 격리 로그와 메트릭에 남긴다. */
        List<RejectedRecord> rejected,
        /** 다음 재시도까지 기다릴 시간(ms). {@code RETRY}일 때만 의미가 있다. */
        long retryAfterMillis) {
}

public record RejectedRecord(long offset, String reason) {}

public record RetentionResult(
        long deletedRecords,
        long deletedBytes,
        /** 아직 지울 것이 남았으면 true. 런너가 곧 다시 부른다. */
        boolean more) {
}

public record StoreWriterInfo(
        /** 엔진 이름. {@code "clickhouse"}, {@code "lucene"}. QueryEngine의 이름과 같다. */
        String name,
        /**
         * 같은 배치를 두 번 넣어도 결과가 같은가.
         * false면 런너가 커밋 주기를 짧게 해서 중복 구간을 줄인다(§4).
         */
        boolean idempotent,
        /** write()가 돌아오는 즉시 조회되는가. false면 flush() 후에 조회된다. */
        boolean readAfterWrite,
        /** 한 배치에 넣을 수 있는 최대 레코드 수. 런너가 이보다 크게 만들지 않는다. */
        int maxBatchRecords,
        /** 다룰 수 있는 스트림. v0는 {@code "received"}만 필수다. */
        Set<String> supportedStreams) {
}

public class StoreWriteException extends Exception {
    public StoreWriteException(String message, Throwable cause) { super(message, cause); }
}
```

---

## 3. Go 시그니처

같은 규약이다. Go 쪽은 `services/ingest/go`에 붙는 저장 경로(언어 스파이크, 흐름 D)가 쓴다.

```go
// Package store는 Journal 배치를 저장소에 넣는 경계를 정의한다.
package store

import (
	"context"
	"time"
)

// StoreWriter는 Journal의 store 소비자다.
//
// 구현은 **동시 호출을 가정하지 않는다.** 소비자 하나에 인스턴스 하나, goroutine 하나다.
type StoreWriter interface {
	// Info는 구현의 이름과 성질을 돌려준다.
	Info() Info

	// Write는 배치 하나를 저장한다. ctx가 끊기면 RETRY로 돌려준다.
	Write(ctx context.Context, batch *RecordBatch) (WriteResult, error)

	// Flush는 버퍼에 들고 있는 것을 모두 지속시킨다.
	Flush(ctx context.Context) (WriteResult, error)

	// ApplyRetention은 보관 기간이 지난 데이터를 지운다.
	ApplyRetention(ctx context.Context, now time.Time) (RetentionResult, error)

	// Close는 남은 것을 지속시키고 자원을 닫는다.
	Close() error
}

// RecordBatch는 저장할 레코드 묶음이다. 런너가 재사용하므로 구현은 **Write가 돌아간 뒤
// 이 구조체와 그 안의 슬라이스를 들고 있지 않는다**(복사해서 보관한다).
type RecordBatch struct {
	Stream string
	// Generation은 스트림의 세대 ID다(segment-format.md §8.1) — 소문자 16진수 32자. 멱등 키의 가운데 부분(§4).
	// 런너가 언제나 채운다. 빈 값은 "세대 없음"(§4.7 이행 규칙)이다.
	Generation        string
	FirstOffset       uint64
	NextOffset        uint64
	Records           []StoredRecord
	SchemaVersionHint uint32
}

// StoredRecord는 Journal 레코드에 그 레코드의 offset을 붙인 것이다.
//
// Fields는 field_id 오름차순이다. 값이 없는 필드는 들어 있지 않다.
// Raw와 Fields의 바이트·문자열은 batch가 재사용하는 버퍼를 가리킬 수 있다.
type StoredRecord struct {
	Offset          uint64
	EventTimeMicros int64
	RecvTimeMicros  int64
	TenantID        uint32
	SiteID          uint32
	DeviceID        uint64
	DeviceType      uint32
	ModuleID        uint32
	SchemaVersion   uint32
	Flags           uint32
	Raw             []byte
	Fields          []Field

	// ExpandIndex·ExpandCount는 펼친 레코드의 묶음 안 순번과 묶음 크기다(record.proto 12·13, spec/journal/expand.md §3.2).
	// 펼치지 않은 레코드는 둘 다 0이다. 디코더가 X2(§4.4)를 이미 걸었으므로 0이 아니면 ExpandIndex < ExpandCount ≤ 64다.
	// 원문(Raw)은 ExpandIndex 0인 머리에만 있고 머리의 offset은 Offset − ExpandIndex다(§4 4.9). (S8 문서화, F11 구현)
	ExpandIndex uint32
	ExpandCount uint32
}

// Field는 field_id 하나와 그 값이다. Type이 어느 칸이 유효한지 정한다.
type Field struct {
	ID        uint32
	Type      FieldType
	Str       []byte // STRING: UTF-8. 문자열로 변환하지 않는다
	Int       int64  // INT64, TIMESTAMP(마이크로초)
	Float     float64
	Bool      bool
	IP        []byte // 4바이트 또는 16바이트
	StrList   [][]byte
	IntList   []int64
}

type FieldType uint8

const (
	FieldString FieldType = iota + 1
	FieldInt64
	FieldDouble
	FieldBool
	FieldIP
	FieldTimestamp
	FieldStringList
	FieldInt64List
)

type WriteStatus uint8

const (
	WriteOK      WriteStatus = iota + 1 // 모두 받았다
	WriteRetry                          // 같은 배치를 그대로 다시 준다
	WritePartial                        // 일부는 영구히 저장할 수 없다
)

type WriteResult struct {
	Status            WriteStatus
	DurableNextOffset uint64 // 이 값까지는 지속되어 조회된다
	Written           int
	Rejected          []RejectedRecord
	RetryAfter        time.Duration
}

type RejectedRecord struct {
	Offset uint64
	Reason string
}

type RetentionResult struct {
	DeletedRecords uint64
	DeletedBytes   uint64
	More           bool
}

type Info struct {
	Name              string
	Idempotent        bool
	ReadAfterWrite    bool
	MaxBatchRecords   int
	SupportedStreams  []string

	// UsesFieldCursor는 구현이 필드를 StoredRecord.Cursor()로만 읽는다는 신고다(§3.1, §8 추가 변경).
	// true면 런너가 Fields를 채우지 않는다(nil). false(기본값)면 지금처럼 Fields를 채운다.
	UsesFieldCursor bool
}
```

### 3.1 필드 커서 (§8 추가 변경)

`Fields []Field`는 레코드마다 필드를 모두 풀어 둔다. `Field` 하나가 128바이트라 필드 98개짜리 레코드 1만 건이면
배치 하나에 힙 약 216MiB를 쓰고, 배치 바이트 상한이 그것을 묶지 못한다(C6 측정). Java는 처음부터 커서
(`StoredRecord.fields()`)라 이 문제가 없다. Go에도 같은 접근을 **추가**한다. 기존 시그니처는 바꾸지 않는다.

```go
// FieldCursor는 레코드의 필드를 field_id 오름차순으로 하나씩 준다. 값이 없는 필드는 주지 않는다.
// Java FieldCursor와 같은 값·같은 순서다. 동시 사용을 가정하지 않는다.
type FieldCursor interface {
	// Next는 다음 필드로 간다. 처음 부르면 첫 필드로 간다. 더 없으면 false.
	Next() bool

	// Field는 현재 필드다. Next가 true를 돌려준 뒤에만 부른다.
	//
	// 돌려준 *Field는 이 커서의 다음 Next까지 유효하다. 그 안의 Str·IP·StrList 바이트는 Write가
	// 돌아갈 때까지 유효하다(Raw와 같은 규약). 보관하려면 복사한다.
	Field() *Field
}

// Cursor는 이 레코드의 필드 커서를 돌려준다.
//
// 런너가 커서 모드(Info.UsesFieldCursor)로 만든 레코드면 배치의 원본 바이트에서 필드를 그때 푼다.
// 그 밖의 레코드(Fields를 채운 레코드, 테스트에서 손으로 만든 레코드)면 Fields를 차례로 준다.
// 그래서 Cursor로 읽는 구현은 두 경우 모두에서 같은 값을 본다.
//
// 같은 레코드에서 다시 부르면 처음부터 다시 훑는다. 다른 레코드의 커서와 번갈아 써도 된다.
// 레코드마다 할당하지 않는 것이 구현의 목표다(AGENTS.md §5.6).
func (r *StoredRecord) Cursor() FieldCursor
```

`StoredRecord`에는 커서가 원본을 찾기 위한 **내보내지 않는 필드**가 더해진다(§8 "레코드 타입에 필드 추가"). 그 모양은
구현(`journal/go/store`)이 정한다.

| 규칙 | 내용 |
|---|---|
| 3.1.1 | 런너는 `Info.UsesFieldCursor == true`인 구현에만 `Fields`를 비워(nil) 넘긴다. **신고하지 않은 옛 구현은 지금처럼 `Fields`를 받는다** — 옛 구현이 빈 `Fields`를 조용히 받아 값을 잃는 일을 막는 장치다 |
| 3.1.2 | `UsesFieldCursor`를 신고한 구현은 `Fields`를 읽지 않는다. 필드는 `Cursor()`로만 읽는다 |
| 3.1.3 | `Cursor()`가 주는 순서와 값은 `Fields`와 같다: field_id 오름차순, 값 없는 필드 제외, 같은 id는 레코드에 적힌 순서 |
| 3.1.4 | 커서 모드에서 깨진 레코드는 런너가 배치에 넣기 전에 거른다(추가할 때 한 번 풀어 검증). 그래서 `FieldCursor`에는 오류 반환이 없다 |
| 3.1.5 | 배치 크기 상한(§1, 런너 설정)은 런너가 배치가 실제로 잡는 메모리로 센다. `Fields` 모드는 풀어 둔 필드까지 센다 — 옛 구현의 배치가 작아질 수 있다 |

---

## 4. 멱등성과 재처리

Journal의 전달 보장은 **최소 1회**다(spec/journal/segment-format.md §9).
처리 뒤 커밋하므로, 커밋 전에 죽으면 같은 레코드를 다시 받는다. 중복을 거를 책임은 소비자에게 있다.

| 규칙 | 내용 |
|---|---|
| 4.1 | 멱등 키는 **`(stream, generation, record offset)`** 이다(C7). `generation`은 Journal 스트림의 세대 ID다(segment-format.md §8.1) — offset은 한 세대 안에서만 유일하고, Journal을 다시 만들면 0부터 다시 시작한다. **세대가 다르면 offset이 같아도 다른 레코드다.** 레코드 내용으로 해시를 만들지 않는다(같은 내용의 다른 로그가 있다) |
| 4.2 | **저장소는 `(stream, generation, offset)`을 레코드와 함께 보관한다.** 중복 제거와 재처리의 유일한 근거다 |
| 4.3 | 중복을 어떻게 거를지는 저장소가 정하고 `StoreWriterInfo.idempotent`로 신고한다. `true`면 런너가 커밋 주기를 길게 잡아도 되고, `false`면 짧게 잡아 중복 구간을 줄인다 |
| 4.4 | `idempotent: false`인 저장소는 **중복이 생길 수 있다는 사실을 문서에 적고 중복 건수를 메트릭으로 낸다.** 조용히 두지 않는다 |
| 4.5 | 재처리는 `consumers/store.offset`을 되돌려서 한다(`journal-cli`). `StoreWriter`에 "지우고 다시 넣기" API를 두지 않는다 |
| 4.6 | 재처리 구간을 먼저 지우고 싶으면 `applyRetention`이 아니라 저장소의 운영 명령으로 한다. v0 인터페이스 범위 밖이다 |
| 4.7 | **재시작 위치는 세대별로 구한다.** 저장소가 "이미 넣은 가장 큰 offset"·"이 범위에 이미 있는 offset"을 볼 때는 배치의 `generation`과 같은 행만 본다. 저장소 쪽 배치 중복 제거 표지(예: ClickHouse `insert_deduplication_token`)에도 세대를 넣는다. 다른 세대의 행이 offset을 가로막지 않는다 |
| 4.8 | **이행 규칙(lead 결정 2026-12-07):** 이 변경 전에 저장된 행은 세대가 비어 있다. 저장소는 **빈 세대 행을 배치 세대의 행과 같이 "이미 넣음"으로 본다** — 지금 쓰는 Journal(이행 때 새 세대를 받는다)이 재시작 구간을 두 번 넣지 않게 한다. 대가: 이행 뒤 처음 만든 Journal부터 보호된다. 이행 전 Journal을 지우고 새로 만들면 빈 세대 행과 겹친 offset은 여전히 걸러진다(PoC라 운영 데이터가 없어 이 쪽을 골랐다). 빈 세대 행이 모두 보관 기간으로 지워지면 이 규칙은 저절로 할 일이 없어진다 |
| 4.9 | **펼친 레코드(S7, spec/journal/expand.md).** 원문 한 줄에서 나온 레코드 여러 개도 레코드마다 자기 offset을 가지므로 멱등 키는 위와 같다 — 따로 키를 만들지 않는다. 저장소는 `expand_index`(record.proto 12)를 행과 함께 보관해서 원문 줄 `(stream, generation, offset − expand_index)`의 머리 행(원문이 있는 행)을 찾을 수 있게 한다. 펼친 레코드를 받는 테이블에는 반드시, 그 밖의 테이블은 선택이다. 묶음의 레코드가 모두 왔다고 가정하지 않는다(expand.md §4.4) |

---

## 5. 실패와 offset 처리

**조용히 건너뛰지 않는다.** 이것이 이 절의 유일한 목적이다.

| 상황 | `WriteResult` | 런너가 할 일 |
|---|---|---|
| 모두 저장했다 | `OK`, `durableNextOffset = batch.nextOffset` | 그 값으로 커밋 |
| 버퍼에만 넣었다 | `OK`, `durableNextOffset` = **아직 지속되지 않은 가장 앞 레코드의 offset** (버퍼가 이 배치만 들고 있으면 `batch.firstOffset`, 앞 배치도 버퍼에 남아 있으면 그 배치의 시작) | 그 값까지만 커밋할 수 있다(그 앞은 이미 지속됨). 버퍼에 든 구간은 커밋하지 않고 다음 `flush()` 결과로 커밋 |
| 저장소가 일시적으로 안 된다 (연결 끊김, 과부하, 디스크 일시 부족) | `RETRY` + `retryAfterMillis` | **커밋하지 않는다.** 기다렸다 같은 배치를 다시 준다. 지수 백오프, 상한은 설정값 |
| 일부 레코드가 영구히 안 된다 (필드 타입 불일치, 크기 초과) | `PARTIAL` + `rejected[]` | 거절된 레코드를 **격리 로그와 메트릭**에 남기고 `durableNextOffset`까지 커밋 |
| 예외를 던졌다 (`StoreWriteException`) | – | `RETRY`와 같이 다룬다. 커밋하지 않는다 |
| 재시도 상한을 넘겼다 | – | **처리를 멈추고 경고·메트릭을 올린다.** offset을 억지로 진행시키지 않는다. 운영자가 개입한다 |

- 재시도 중에도 Journal은 계속 쓰인다. `store`는 **필수 소비자**이므로 세그먼트가 삭제되지 않고 쌓인다. 한도를 넘으면 Journal이 강제 삭제로 넘어가고 유실이 생긴다(spec/journal/streams.md §3.2). 그래서 재시도 상한과 경고가 필요하다.
- `rejected`가 비어 있지 않은 상태가 계속되면 **콘텐츠(스키마) 문제**다. `schema_version`과 함께 기록한다.

---

## 6. 보관 기간

| 규칙 | 내용 |
|---|---|
| 6.1 | 보관 기간의 기준 시각은 레코드의 `event_time`이다. `recv_time`이 아니다 |
| 6.2 | 기간 설정은 카테고리별로 다를 수 있다. status·메트릭성 로그는 7~30일(docs/architecture.md §5.1) |
| 6.3 | 구체적인 기간 값과 설정 키는 F 흐름이 정한다. 이 인터페이스는 **`applyRetention`을 언제 부르는지**만 정한다 |
| 6.4 | `applyRetention`은 **중단 가능**해야 한다. 오래 걸리면 `more: true`로 돌아가고 런너가 다시 부른다. 그 사이에 `write`가 끼어들 수 있다 |
| 6.5 | 삭제가 진행 중인지 메트릭으로 낸다(`io.retention_delete_active`, spec/openapi/ops-metrics.yaml). PoC §13.2의 "보관 삭제 영향" 측정에 필요하다 |

---

## 7. 지표

구현은 `GET /internal/metrics`로 다음을 노출한다(spec/openapi/ops-metrics.yaml의 `ProcessMetrics`).

| 지표 | 자리 |
|---|---|
| insert EPS·MB/s, 배치 크기 | `stages[]` 중 `stage: store_insert` |
| store 소비자 lag | `consumers[]` 중 `consumer: store` |
| 저장소 디스크 사용량, 병합 상태 | `io.store_disk_used_bytes`, `io.store_merges_running` |
| 이벤트당 바이트 | `io.bytes_per_event` |
| 수신 → 검색 가능 지연 | `latency.recv_to_searchable_p50_ms` / `_p95_ms` |
| 거절·중복 건수 | `stages[].errors_total`, `stages[].dropped_total` |

---

## 8. 버전과 변경 규칙

- 버전: **v0**.
- 같은 메이저 버전에서 **허용**: 새 메서드 추가(기본 구현을 함께 제공), 레코드·결과 타입에 필드 추가, `WriteStatus`·`FieldType` 값 추가, `StoreWriterInfo`에 성질 추가.
- 같은 메이저 버전에서 **금지**: 메서드 시그니처·반환 의미 변경, §1의 책임 분담 변경, §4·§5의 규칙을 느슨하게 하는 변경.
- 바꿔야 하면 구현을 멈추고 `spec/` 단독 PR로 먼저 제안한다(AGENTS.md §5.4).
- 추가 변경 기록:
  - Java `FieldCursor` 목록 접근자(기본 구현은 예외) — S 흐름, C3 R3.
  - Go 필드 커서(§3.1): `FieldCursor` 타입, `StoredRecord.Cursor()`(기본 동작은 `Fields`를 훑는다), `Info.UsesFieldCursor`
    (기본값 false = 지금 동작), `StoredRecord`의 내보내지 않는 필드 — C6 후속. 기존 필드·메서드의 의미는 바뀌지 않는다.
  - **C7 (2026-12-07):** `RecordBatch.generation`(Java 기본 구현 = 빈 문자열, Go `Generation` 필드), 멱등 키 `(stream, generation, offset)`(§4.1·4.2),
    세대별 재시작 위치(§4.7), 이행 규칙(§4.8). 규칙을 **좁히는** 변경이다(더 많은 레코드를 서로 다르게 본다) — 빠지던 레코드가 저장된다.
  - **S8 (2026-12-09):** 펼친 레코드의 묶음 순번 — Java `StoredRecord.expandIndex()`(기본 구현 0), Go `StoredRecord.ExpandIndex`·`ExpandCount`.
    F11이 §4 4.9("`expand_index`를 보관한다")를 구현하며 이미 더한 것을 문서에 옮겼다(새 메서드 + 기본 구현이라 허용 범위). 뜻은 바뀌지 않는다.

## 9. 미결정

| # | 항목 | 결정 시점 |
|---|---|---|
| W1 | 거절 레코드(`rejected`)를 어디에 격리할지. 파일인지 `event` 스트림인지 | F·G 착수 후. v0는 "경고 로그 + 메트릭"까지만 요구한다 |
| W2 | `(stream, generation, offset)`을 저장소에 **어떤 컬럼·필드로** 둘지 | F(ClickHouse DDL), G(Lucene 필드) 각자. 세대 칸은 C7 구현 |
| W3 | 재시도 상한과 백오프의 구체값, 설정 키 | F 흐름 (`data.store.*`) |
| W4 | `event` 스트림의 저장 경로(clips_event 테이블) | 단계 2 |
| W5 | 재처리 시 기존 구간을 지우는 운영 명령 | 단계 2 |
