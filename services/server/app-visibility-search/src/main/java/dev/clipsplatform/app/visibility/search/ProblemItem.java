package dev.clipsplatform.app.visibility.search;

import dev.clipsplatform.data.query.json.JsonObject;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * 위치가 있는 세부 오류. spec/openapi/common.yaml의 {@code ProblemItem}과 1:1이다.
 *
 * @param reason 사람이 읽는 이유
 * @param pointer 요청 본문 안의 위치 (RFC 6901 JSON Pointer)
 * @param field 문제가 된 필드 이름
 * @param line DSL 문자열의 줄 번호 (1부터)
 * @param column DSL 문자열의 열 번호 (1부터)
 * @param snippet 문제가 된 부분의 짧은 발췌
 */
public record ProblemItem(String reason, Optional<String> pointer, Optional<String> field,
        OptionalInt line, OptionalInt column, Optional<String> snippet) {

    /** IR 검증 오류: 위치는 JSON Pointer다. */
    public static ProblemItem ofPointer(String pointer, String reason) {
        return new ProblemItem(reason, Optional.of(pointer), Optional.empty(), OptionalInt.empty(),
                OptionalInt.empty(), Optional.empty());
    }

    /** DSL 파싱 오류: 위치는 줄·열 번호다. 화면이 입력창의 그 자리를 가리킬 수 있다. */
    public static ProblemItem ofPosition(int line, int column, String reason, String snippet) {
        return new ProblemItem(reason, Optional.empty(), Optional.empty(), OptionalInt.of(line),
                OptionalInt.of(column), Optional.of(snippet));
    }

    JsonObject toJson() {
        JsonObject.Builder out = JsonObject.builder().put("reason", reason);
        pointer.ifPresent(value -> out.put("pointer", value));
        field.ifPresent(value -> out.put("field", value));
        if (line.isPresent()) {
            out.put("line", line.getAsInt());
        }
        if (column.isPresent()) {
            out.put("column", column.getAsInt());
        }
        snippet.ifPresent(value -> out.put("snippet", value));
        return out.build();
    }
}
