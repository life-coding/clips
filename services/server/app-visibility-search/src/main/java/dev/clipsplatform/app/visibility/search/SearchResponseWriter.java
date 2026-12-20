package dev.clipsplatform.app.visibility.search;

// 검색 응답을 흘려 쓴다. 출처: spec/openapi/data-query.yaml의 SearchResponse.

import dev.clipsplatform.data.query.ResultFieldCursor;
import dev.clipsplatform.data.query.ResultRow;
import dev.clipsplatform.data.query.RowSink;
import dev.clipsplatform.data.query.SearchExecution;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.json.JsonWriter;
import java.nio.charset.StandardCharsets;

/**
 * 검색 결과를 받아 바로 JSON으로 쓴다.
 *
 * <p><b>행을 모아 두지 않는다.</b> 엔진이 {@link #accept} 할 때마다 그 행을 출력에 밀어 넣는다
 * (spec/interfaces/query-engine.md §4.1, Q6 대량 내보내기 대비). 그래서 멤버 순서가 명세의 선언
 * 순서와 다르다: {@code rows}를 먼저 쓰고 {@code meta}·{@code page}를 뒤에 쓴다.
 * {@code took_ms}·{@code returned_rows}·{@code next_cursor}는 <b>마지막 행이 지나간 뒤에야
 * 정해지는 값</b>이기 때문이다. JSON 객체의 멤버는 순서가 없으므로 스키마를 어기는 것은 아니다.
 *
 * <p>스레드 안전하지 않다. 요청 하나가 끝까지 혼자 쓴다.
 */
final class SearchResponseWriter implements RowSink {

    private final JsonWriter writer;
    private final Runnable beforeFirstRow;
    private long written;

    /**
     * @param out 응답 본문을 쓸 곳. HTTP 출력이면 행이 그대로 흘러 나간다({@link StreamingResponse})
     * @param beforeFirstRow 첫 행을 쓰기 직전에 한 번 부른다. 응답(상태·헤더)을 확정하는 자리다
     */
    SearchResponseWriter(Appendable out, Runnable beforeFirstRow) {
        this.writer = new JsonWriter(out);
        this.beforeFirstRow = beforeFirstRow;
        writer.beginObject();
        writer.name("rows").beginArray();
    }

    @Override
    public boolean accept(ResultRow row) {
        if (written == 0) {
            beforeFirstRow.run();
        }
        writeRow(row);
        written++;
        // 행 수 상한은 QueryExecutor가 적용한다. 여기서 또 세면 상한이 두 곳에 생긴다.
        return true;
    }

    /**
     * 남은 부분을 쓰고 응답을 닫는다.
     *
     * @param execution 엔진 선택과 실행 정보
     * @param requestId 응답 헤더 {@code X-Request-Id}와 같은 값
     */
    void finish(SearchExecution execution, String requestId) {
        writer.endArray();
        SearchOutcome outcome = execution.outcome();
        writer.name("meta");
        ResponseMeta.of(execution, written, requestId).writeTo(writer);
        writer.name("page").beginObject();
        if (outcome.nextCursor().isPresent()) {
            writer.name("next_cursor").writeString(outcome.nextCursor().get());
        } else {
            writer.name("next_cursor").writeNull();
        }
        writer.name("has_more").writeBool(outcome.nextCursor().isPresent());
        writer.endObject();
        writer.endObject();
    }

    /** 이 응답에 실제로 담긴 행 수. */
    long written() {
        return written;
    }


    private void writeRow(ResultRow row) {
        writer.beginObject();
        writer.name("fields").beginObject();
        ResultFieldCursor cursor = row.fields();
        while (cursor.next()) {
            writer.name(cursor.name());
            ResultValues.write(writer, cursor);
        }
        writer.endObject();
        // 원본을 보관하지 않는 저장소도 있다. 그때는 null이고, 빈 문자열과 구분된다.
        if (row.raw().isPresent()) {
            writer.name("raw").writeString(new String(row.raw().get(), StandardCharsets.UTF_8));
        } else {
            writer.name("raw").writeNull();
        }
        writer.endObject();
    }
}
