package dev.clipsplatform.app.visibility.ops;

// 질의 인자 읽기와 쪽 정보 (spec/openapi/common.yaml Cursor·Limit·PageInfo). 틀린 인자는 이름만 모아 400 하나로 알린다.

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.app.visibility.search.ProblemItem;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

/** 질의 인자 도우미. 상태가 없다. */
final class Parameters {

    /** spec common.yaml Limit. */
    static final int DEFAULT_LIMIT = 100;
    static final int MAX_LIMIT = 1000;

    /** spec common.yaml Cursor.maxLength. */
    private static final int MAX_CURSOR = 4096;

    /** 쪽 커서 앞머리. 다른 엔드포인트의 커서를 잘못 넘긴 것을 가린다. */
    private static final String OFFSET_PREFIX = "o:";

    private Parameters() {
    }

    static Optional<Boolean> bool(ApiRequest request, String name, List<String> problems) {
        Optional<String> value = request.queryParameter(name);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        if (!"true".equals(value.get()) && !"false".equals(value.get())) {
            problems.add(name);
            return Optional.empty();
        }
        return Optional.of(Boolean.parseBoolean(value.get()));
    }

    static Optional<Long> integer(ApiRequest request, String name, long min, long max, List<String> problems) {
        Optional<String> value = request.queryParameter(name);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        try {
            long number = Long.parseLong(value.get());
            if (number >= min && number <= max) {
                return Optional.of(number);
            }
        } catch (NumberFormatException e) {
            // 아래에서 이 인자를 틀렸다고 알린다.
        }
        problems.add(name);
        return Optional.empty();
    }

    /**
     * 여러 번 줄 수 있는 정수 인자(OpenAPI {@code explode: true}). 없으면 빈 집합.
     * 개수는 {@code maxCount}까지만 받는다 — 질의 문자열로 큰 목록을 밀어 넣지 못하게(입력은 적대적이다).
     * 범위 밖·숫자가 아님·개수 초과면 이름을 {@code problems}에 넣고 빈 집합을 돌려준다.
     */
    static Set<Long> integers(ApiRequest request, String name, long min, long max, int maxCount,
            List<String> problems) {
        List<String> values = request.queryParameters().getOrDefault(name, List.of());
        if (values.size() > maxCount) {
            problems.add(name);
            return Set.of();
        }
        Set<Long> out = new LinkedHashSet<>();
        for (String value : values) {
            try {
                long number = Long.parseLong(value);
                if (number >= min && number <= max) {
                    out.add(number);
                    continue;
                }
            } catch (NumberFormatException e) {
                // 아래에서 이 인자를 틀렸다고 알린다.
            }
            problems.add(name);
            return Set.of();
        }
        return out;
    }

    static Optional<String> text(ApiRequest request, String name, int min, int max, List<String> problems) {
        Optional<String> value = request.queryParameter(name);
        if (value.isPresent() && (value.get().length() < min || value.get().length() > max)) {
            problems.add(name);
            return Optional.empty();
        }
        return value;
    }

    /**
     * RFC 3339 시각(common.yaml Timestamp). 없거나 읽을 수 없으면 문제에 넣는다 — 꼭 있어야 하는 인자에 쓴다.
     * 길이를 먼저 본다(긴 입력을 해석기에 넘기지 않는다).
     */
    static Optional<java.time.Instant> requiredTime(ApiRequest request, String name, List<String> problems) {
        Optional<String> value = request.queryParameter(name);
        if (value.isEmpty() || value.get().length() > 40) {
            problems.add(name);
            return Optional.empty();
        }
        try {
            return Optional.of(java.time.OffsetDateTime.parse(value.get()).toInstant());
        } catch (java.time.format.DateTimeParseException e) {
            // 잘못된 시각은 인자 오류다 — 400으로 알린다.
            problems.add(name);
            return Optional.empty();
        }
    }

    static int limit(ApiRequest request, List<String> problems) {
        return integer(request, "limit", 1, MAX_LIMIT, problems).orElse((long) DEFAULT_LIMIT).intValue();
    }

    /** 위치 커서(서버가 합친 목록의 몇 번째부터). 이 서버가 만든 것이 아니면 인자 오류다. */
    static Optional<Integer> offsetCursor(ApiRequest request, List<String> problems) {
        Optional<String> cursor = request.queryParameter("cursor");
        if (cursor.isEmpty()) {
            return Optional.empty();
        }
        try {
            if (cursor.get().length() <= MAX_CURSOR) {
                String raw = new String(Base64.getUrlDecoder().decode(cursor.get()), StandardCharsets.UTF_8);
                if (raw.startsWith(OFFSET_PREFIX)) {
                    int offset = Integer.parseInt(raw.substring(OFFSET_PREFIX.length()));
                    if (offset >= 0) {
                        return Optional.of(offset);
                    }
                }
            }
        } catch (IllegalArgumentException e) {
            // base64·숫자가 깨졌다. 클라이언트가 만든 값이다 — 아래에서 400으로 알린다.
        }
        problems.add("cursor");
        return Optional.empty();
    }

    static String encodeOffset(int offset) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((OFFSET_PREFIX + offset).getBytes(StandardCharsets.UTF_8));
    }

    /** spec PageInfo. */
    static JsonObject page(Optional<String> next) {
        return JsonObject.builder()
                .put("next_cursor", next.map(Json::of).orElse(Json.ofNull()))
                .put("has_more", next.isPresent())
                .build();
    }

    /** 틀린 인자 이름들의 400. 값은 되돌리지 않는다. */
    static ApiResponse badRequest(List<String> names, String requestId) {
        List<ProblemItem> items = new ArrayList<>();
        for (String name : names) {
            items.add(new ProblemItem("질의 인자 값이 명세와 다르다", Optional.empty(), Optional.of(name),
                    OptionalInt.empty(), OptionalInt.empty(), Optional.empty()));
        }
        return OpsProblems.problem(OpsProblems.BAD_REQUEST, "질의 인자가 명세와 다르다", requestId, items);
    }
}
