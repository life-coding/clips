package dev.clipsplatform.data.store.clickhouse.http;

import java.io.IOException;

/**
 * ClickHouse가 오류로 답했다.
 *
 * <p>메시지는 서버가 준 오류 본문의 앞부분이다. 자격 증명은 요청 헤더에만 있으므로 여기에 실리지 않는다.
 */
public final class ClickHouseException extends IOException {

    private static final long serialVersionUID = 1L;

    /** 오류 코드를 알 수 없을 때(연결 실패, 본문에 코드가 없음). */
    public static final int UNKNOWN = -1;
    /** {@code TOO_MANY_ROWS}: {@code max_rows_to_read}를 넘었다. */
    public static final int TOO_MANY_ROWS = 158;
    /** {@code TIMEOUT_EXCEEDED}: {@code max_execution_time}을 넘었다. */
    public static final int TIMEOUT_EXCEEDED = 159;
    /** {@code MEMORY_LIMIT_EXCEEDED}. */
    public static final int MEMORY_LIMIT_EXCEEDED = 241;
    /** {@code QUERY_WAS_CANCELLED}. */
    public static final int QUERY_WAS_CANCELLED = 394;

    private final int code;
    private final int httpStatus;

    public ClickHouseException(int code, int httpStatus, String message) {
        super(message);
        this.code = code;
        this.httpStatus = httpStatus;
    }

    public ClickHouseException(String message, Throwable cause) {
        super(message, cause);
        this.code = UNKNOWN;
        this.httpStatus = 0;
    }

    /** ClickHouse 오류 코드({@code Code: N.}). 모르면 {@link #UNKNOWN}. */
    public int code() {
        return code;
    }

    /** HTTP 상태. 연결 자체가 실패했으면 0. */
    public int httpStatus() {
        return httpStatus;
    }
}
