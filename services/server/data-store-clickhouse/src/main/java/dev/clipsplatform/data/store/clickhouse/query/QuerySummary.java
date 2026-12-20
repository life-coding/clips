package dev.clipsplatform.data.store.clickhouse.query;

import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ClickHouse HTTP 응답 헤더 {@code X-ClickHouse-Summary}(JSON, 값은 따옴표 친 숫자)에서 쓰는 값만 꺼낸다.
 *
 * <p>질의마다 {@code wait_end_of_query=1}을 걸므로 헤더는 질의가 <b>끝난 뒤</b>의 통계다. 그래서
 * {@code elapsed_ns}는 ClickHouse 서버 안에서 잰 실행 시간이고, server ↔ ClickHouse 사이의 네트워크·결과
 * 직렬화가 빠져 있다 — data-query.yaml {@code store_took_ms}의 정의와 같다. 걸지 않으면 헤더가 첫 블록을
 * 보낼 때의 진행 상황이라 이 값을 쓸 수 없다.
 *
 * <p>헤더는 서버가 보내지만 신뢰하지 않는다: 없거나, 키가 없거나, 숫자가 아니거나 long을 넘으면 empty다.
 * JSON 파서를 들이지 않으려고 정규식을 쓴다(데이터 경로가 아니라 질의당 한 번이다).
 */
final class QuerySummary {

    private static final Pattern READ_ROWS = Pattern.compile("\"read_rows\":\"(\\d{1,18})\"");
    private static final Pattern ELAPSED_NS = Pattern.compile("\"elapsed_ns\":\"(\\d{1,18})\"");

    private QuerySummary() {
    }

    /** 훑은 행 수({@code read_rows}). 모르면 empty. */
    static OptionalLong readRows(String summary) {
        return number(READ_ROWS, summary);
    }

    /** ClickHouse 서버 안 실행 시간(ms, {@code elapsed_ns}를 버림). 모르면 empty — 0으로 채우지 않는다. */
    static OptionalLong elapsedMillis(String summary) {
        OptionalLong nanos = number(ELAPSED_NS, summary);
        return nanos.isPresent() ? OptionalLong.of(nanos.getAsLong() / 1_000_000L) : OptionalLong.empty();
    }

    private static OptionalLong number(Pattern pattern, String summary) {
        if (summary == null) {
            return OptionalLong.empty();
        }
        Matcher m = pattern.matcher(summary);
        return m.find() ? OptionalLong.of(Long.parseLong(m.group(1))) : OptionalLong.empty();
    }
}
