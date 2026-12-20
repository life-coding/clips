// StoreWriter 경계 타입. spec/interfaces/store-writer.md §2를 문서 그대로 옮겼다.
package dev.clipsplatform.data.store;

/**
 * 필드를 객체를 만들지 않고 훑는다.
 *
 * <p>이벤트마다 객체·문자열을 만들지 않는다는 규칙(AGENTS.md §5.6) 때문에
 * {@code Map<String, Object>}를 쓰지 않는다.
 *
 * <p>값 접근자는 {@link #type()}이 가리키는 것만 유효하다. 다른 종류로 읽으면
 * {@link IllegalStateException}이다.
 */
public interface FieldCursor {

    /** 다음 필드로 넘어간다. 처음 부르면 첫 필드로 간다. 더 없으면 {@code false}. */
    boolean next();

    /** 현재 필드의 field_id. */
    int fieldId();

    /** 현재 필드 값의 종류. */
    FieldType type();

    /** {@link FieldType#STRING} 값. */
    CharSequence stringValue();

    /** {@link FieldType#INT64} 값. */
    long longValue();

    /** {@link FieldType#DOUBLE} 값. */
    double doubleValue();

    /** {@link FieldType#BOOL} 값. */
    boolean boolValue();

    /** IPv4는 4바이트, IPv6는 16바이트. 네트워크 바이트 순서. */
    byte[] ipValue();

    /** {@link FieldType#TIMESTAMP} 값. epoch 마이크로초(UTC). */
    long timestampMicrosValue();

    // --- 목록 값 (store-writer.md §8 추가 변경. Go `Field.StrList`·`Field.IntList`와 같은 값) ---
    //
    // 목록을 List로 만들어 돌려주지 않고 크기와 인덱스로 읽는다. 이벤트마다 객체를 만들지 않는다는
    // 규칙(AGENTS.md §5.6) 때문이다. 원소 순서는 레코드에 적힌 순서다.
    //
    // 기본 구현은 예외를 던진다. 0이나 빈 목록을 돌려주면 목록을 읽지 못하는 옛 구현이 값을 **조용히
    // 잃는다** — 이 경계가 막으려는 바로 그것이다. 런너의 구현(ViewFieldCursor)은 넷 다 구현한다(C4).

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
