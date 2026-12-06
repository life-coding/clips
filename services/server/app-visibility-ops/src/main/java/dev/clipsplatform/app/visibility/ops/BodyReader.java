package dev.clipsplatform.app.visibility.ops;

// 요청 본문(JSON 객체)을 칸마다 읽고 어긋난 곳을 JSON Pointer로 모은다 (spec/openapi/common.yaml ProblemItem.pointer).
// 수신 설정 API(장비·장비 유형·리스너·테스트 로그)의 400을 한 모양으로 만든다. 입력 값은 오류 문장에 넣지 않는다.

import dev.clipsplatform.app.visibility.search.ProblemItem;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 본문 객체 하나의 읽개. 요청 하나 안에서만 쓰는 가변 객체다(스레드 공유하지 않는다).
 */
final class BodyReader {

    /** spec: 수신 설정 API의 본문 상한 64 KiB(device-registry.yaml "검사 규칙", ops-metrics.yaml createListener). */
    static final int MAX_BODY_BYTES = 64 * 1024;

    private final JsonObject object;
    private final String base;
    private final List<ProblemItem> problems;

    private BodyReader(JsonObject object, String base, List<ProblemItem> problems) {
        this.object = object;
        this.base = base;
        this.problems = problems;
    }

    /**
     * 본문을 읽는다.
     *
     * @param optional 본문이 비어도 되는가(빈 객체로 본다)
     * @return 읽개, 또는 오류 응답(413·400)
     */
    static Parsed parse(String body, boolean optional, String requestId) {
        return parse(body, optional, requestId, MAX_BODY_BYTES);
    }

    /**
     * 상한을 정해 읽는다.
     *
     * @param maxBytes 본문 상한(로그 유형 등록 API는 1 MiB, log-onboarding.yaml "상한")
     */
    static Parsed parse(String body, boolean optional, String requestId, int maxBytes) {
        if (body.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            return new Parsed(Optional.empty(), Optional.of(OpsProblems.problem(OpsProblems.PAYLOAD_TOO_LARGE,
                    "본문 상한은 " + maxBytes + "바이트다", requestId)));
        }
        if (optional && body.isBlank()) {
            return new Parsed(Optional.of(new BodyReader(new JsonObject(java.util.Map.of()), "", new ArrayList<>())),
                    Optional.empty());
        }
        try {
            if (Json.parse(body) instanceof JsonObject root) {
                return new Parsed(Optional.of(new BodyReader(root, "", new ArrayList<>())), Optional.empty());
            }
        } catch (JsonParseException e) {
            // 아래의 400으로 알린다. 파서 메시지에는 입력 조각이 들어 있어 되돌리지 않는다.
            return new Parsed(Optional.empty(), Optional.of(OpsProblems.problem(OpsProblems.BAD_REQUEST,
                    "본문이 JSON이 아니다", requestId)));
        }
        return new Parsed(Optional.empty(), Optional.of(OpsProblems.problem(OpsProblems.BAD_REQUEST,
                "본문이 JSON 객체가 아니다", requestId)));
    }

    /**
     * 읽은 결과.
     *
     * @param reader 읽개
     * @param rejected 읽지 못했을 때의 응답
     */
    record Parsed(Optional<BodyReader> reader, Optional<dev.clipsplatform.app.visibility.search.ApiResponse> rejected) {
    }

    /** 지금까지 모은 어긋남. */
    List<ProblemItem> problems() {
        return problems;
    }

    /** 어긋난 곳이 있으면 400 응답. */
    Optional<dev.clipsplatform.app.visibility.search.ApiResponse> rejection(String requestId) {
        return problems.isEmpty() ? Optional.empty() : Optional.of(OpsProblems.problem(OpsProblems.BAD_REQUEST,
                "요청 본문이 명세와 다르다", requestId, List.copyOf(problems)));
    }

    /** {@code additionalProperties: false}: 모르는 칸을 어긋남으로 센다. */
    BodyReader closed(Set<String> known) {
        for (String name : object.names()) {
            if (!known.contains(name)) {
                problem(name, "명세에 없는 칸이다");
            }
        }
        return this;
    }

    /** 칸 하나의 원래 값(null 제외). 모양 검사를 다른 읽개에 넘길 때 쓴다. */
    Optional<Json> raw(String name) {
        return object.find(name).filter(value -> !(value instanceof JsonNull));
    }

    /** 칸이 아예 있는가(null도 있는 것으로 본다). "null로 보냈다"와 "보내지 않았다"를 가를 때 쓴다. */
    boolean present(String name) {
        return object.has(name);
    }

    /** 이 읽개가 가리키는 위치(JSON Pointer). */
    String base() {
        return base;
    }

    boolean has(String name) {
        return object.find(name).filter(value -> !(value instanceof JsonNull)).isPresent();
    }

    /** 글자 칸. 없거나 {@code null}이면 빈 값. */
    Optional<String> text(String name, int minLength, int maxLength, Optional<Pattern> pattern, boolean required) {
        Optional<Json> value = present(name, required);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        if (!(value.get() instanceof JsonString text)) {
            problem(name, "문자열이어야 한다");
            return Optional.empty();
        }
        String raw = text.value();
        if (raw.length() < minLength || raw.length() > maxLength
                || pattern.filter(p -> !p.matcher(raw).matches()).isPresent()) {
            problem(name, minLength + "~" + maxLength + "자" + (pattern.isPresent() ? ", 정해진 글자 규칙" : ""));
            return Optional.empty();
        }
        return Optional.of(raw);
    }

    /** 정수 칸. */
    Optional<Long> integer(String name, long min, long max, boolean required) {
        Optional<Json> value = present(name, required);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        if (!(value.get() instanceof JsonNumber number) || !number.integral() || number.longValue() < min
                || number.longValue() > max) {
            problem(name, min + "~" + max + "의 정수여야 한다");
            return Optional.empty();
        }
        return Optional.of(number.longValue());
    }

    /** 참거짓 칸. */
    Optional<Boolean> bool(String name) {
        Optional<Json> value = present(name, false);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        if (!(value.get() instanceof JsonBool)) {
            problem(name, "true 또는 false여야 한다");
            return Optional.empty();
        }
        return Optional.of("true".equals(value.get().toJson()));
    }

    /** 열거 글자 칸. */
    Optional<String> oneOf(String name, Set<String> allowed, boolean required) {
        Optional<String> value = text(name, 1, 64, Optional.empty(), required);
        if (value.isPresent() && !allowed.contains(value.get())) {
            problem(name, "허용된 값이 아니다");
            return Optional.empty();
        }
        return value;
    }

    /** 글자 배열 칸. 원소 모양(글자 규칙)은 도메인 쪽이 본다 — 여기서는 글자인지와 길이·개수만. */
    List<String> strings(String name, int maxItems, int maxLength) {
        Optional<Json> value = present(name, false);
        if (value.isEmpty()) {
            return List.of();
        }
        if (!(value.get() instanceof JsonArray array) || array.size() > maxItems) {
            problem(name, maxItems + "개 이하의 문자열 배열이어야 한다");
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (int i = 0; i < array.size(); i++) {
            if (!(array.get(i) instanceof JsonString text) || text.value().isEmpty()
                    || text.value().length() > maxLength) {
                problems.add(ProblemItem.ofPointer(base + "/" + name + "/" + i, "1~" + maxLength + "자 문자열이어야 한다"));
                continue;
            }
            out.add(text.value());
        }
        return out;
    }

    /** 객체 칸의 읽개(같은 어긋남 목록에 모은다). 없으면 빈 객체. */
    BodyReader child(String name) {
        Optional<Json> value = present(name, false);
        if (value.isPresent() && !(value.get() instanceof JsonObject)) {
            problem(name, "객체여야 한다");
        }
        JsonObject child = value.filter(JsonObject.class::isInstance).map(JsonObject.class::cast)
                .orElse(new JsonObject(java.util.Map.of()));
        return new BodyReader(child, base + "/" + name, problems);
    }

    private Optional<Json> present(String name, boolean required) {
        Optional<Json> value = object.find(name).filter(v -> !(v instanceof JsonNull));
        if (value.isEmpty() && required) {
            problem(name, "필수 칸이다");
        }
        return value;
    }

    private void problem(String name, String reason) {
        problems.add(ProblemItem.ofPointer(base + "/" + name, reason));
    }
}
