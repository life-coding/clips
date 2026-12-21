package dev.clipsplatform.app.visibility.search;

// RFC 9457 오류 본문. 등록부와 상태코드 대응은 spec/openapi/common.yaml §1이 정한다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
 * @param extensions RFC 9457 확장 멤버(예: {@code logs.export.too-large}의 {@code estimated_bytes}). 위 고정 이름과
 *     겹치면 안 된다. 넣은 순서대로 쓴다
 */
public record Problem(String type, String title, int status, String detail, String requestId,
        List<ProblemItem> errors, Map<String, Json> extensions) {

    /** 고정 멤버 이름. 확장이 덮어쓰면 클라이언트가 오류 유형을 잘못 읽는다. */
    private static final java.util.Set<String> RESERVED =
            java.util.Set.of("type", "title", "status", "detail", "request_id", "errors");

    public Problem {
        errors = List.copyOf(errors);
        for (String name : extensions.keySet()) {
            if (RESERVED.contains(name)) {
                throw new IllegalArgumentException("확장 멤버가 고정 이름과 겹친다: " + name);
            }
        }
        extensions = Collections.unmodifiableMap(new LinkedHashMap<>(extensions));
    }

    /** 확장 멤버가 없는 오류. */
    public Problem(String type, String title, int status, String detail, String requestId,
            List<ProblemItem> errors) {
        this(type, title, status, detail, requestId, errors, Map.of());
    }

    /** 확장 멤버를 더한 사본. */
    public Problem withExtensions(Map<String, Json> more) {
        Map<String, Json> merged = new LinkedHashMap<>(extensions);
        merged.putAll(more);
        return new Problem(type, title, status, detail, requestId, errors, merged);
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
        extensions.forEach(out::put);
        return out.build();
    }
}
