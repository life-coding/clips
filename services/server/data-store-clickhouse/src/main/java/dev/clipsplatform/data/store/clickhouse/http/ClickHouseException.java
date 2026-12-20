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
    /** 질의 글자가 max_query_size를 넘었다(SYNTAX_ERROR와 같은 코드 — 메시지로 가른다). */
    public static final int SYNTAX_ERROR = 62;
    /** 질의 나무가 너무 깊다·크다. */
    public static final int TOO_DEEP_AST = 167;
    public static final int TOO_BIG_AST = 168;
    /** HTTP 층(Poco) 예외. 매개변수·폼 칸이 상한을 넘을 때 등. 질의를 시작하기 전이라 query_log에 남지 않는다(H20). */
    public static final int POCO_EXCEPTION = 1000;
    /**
     * 이 클라이언트가 보내기 전에 막은 요청: URL이 ClickHouse의 상한({@code http_max_uri_size}, 기본 1 MiB)을 넘는다. 보내면 서버가
     * 연결을 끊어 "연결할 수 없다"(503)처럼 보이므로 미리 막는다. ClickHouse 오류 코드와 겹치지 않는 음수(H20).
     */
    public static final int REQUEST_TOO_LARGE = -2;

    /** 서버 오류 본문 끝의 오류 이름. {@code ... (TOO_MANY_PARTS) (version ...)}. */
    private static final java.util.regex.Pattern ERROR_NAME = java.util.regex.Pattern.compile("\\(([A-Z][A-Z0-9_]{2,63})\\)");

    private final int code;
    private final int httpStatus;
    private final String errorName;

    public ClickHouseException(int code, int httpStatus, String message) {
        super(message);
        this.code = code;
        this.httpStatus = httpStatus;
        java.util.regex.Matcher m = ERROR_NAME.matcher(message);
        this.errorName = m.find() ? m.group(1) : "";
    }

    public ClickHouseException(String message, Throwable cause) {
        super(message, cause);
        this.code = UNKNOWN;
        this.httpStatus = 0;
        this.errorName = "";
    }

    /**
     * ClickHouse 오류 이름({@code TOO_MANY_PARTS} 등). 모르면 빈 문자열.
     *
     * <p>로그·지표에는 메시지 본문 대신 이 이름과 {@link #code()}를 쓴다. 서버 메시지에는 넣은 행의 일부가 섞일 수 있다
     * (파싱 오류 등) — 레코드 원문을 로그에 남기지 않는다.
     */
    public String errorName() {
        return errorName;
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
