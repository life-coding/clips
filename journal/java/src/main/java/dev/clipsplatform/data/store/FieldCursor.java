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
}
