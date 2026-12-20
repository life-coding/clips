package dev.clipsplatform.app.visibility.search;

// RFC 9457 오류 본문. 등록부와 상태코드 대응은 spec/openapi/common.yaml §1이 정한다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.ArrayList;
import java.util.List;

/**
 * 오류 하나.
 *
 * <p><b>내부 정보를 담지 않는다.</b> 스택 트레이스, 내부 경로, 스키마 전문은 넣지 않는다
 * (docs/coding-rules.md §3.4, spec/openapi/common.yaml {@code Problem.detail}).
 *
 * @param type 문제 유형 URN
 * @param title 같은 {@code type}이면 같은 문장
 * @param status HTTP 상태코드
 * @param detail 이 요청에 한정된 설명
 * @param requestId 응답 헤더 {@code X-Request-Id}와 같은 값
 * @param errors 위치가 있는 세부 오류
 */
public record Problem(String type, String title, int status, String detail, String requestId,
        List<ProblemItem> errors) {

    public Problem {
        errors = List.copyOf(errors);
    }

    public JsonObject toJson() {
        JsonObject.Builder out = JsonObject.builder()
                .put("type", type)
                .put("title", title)
                .put("status", status)
                .put("detail", detail)
                .put("request_id", requestId);
        if (!errors.isEmpty()) {
            List<Json> items = new ArrayList<>(errors.size());
            for (ProblemItem item : errors) {
                items.add(item.toJson());
            }
            out.put("errors", new JsonArray(items));
        }
        return out.build();
    }
}
