package dev.clipsplatform.platform.audit;

// 감사 검색 조건 (spec/openapi/audit.yaml GET /api/v1/audit-events·AuditEventFilter, 작업 P4).
//
// 값은 API 바인딩(bootstrap AuditApi)이 읽어 여기서 한 번 더 검사한다 — 저장소 구현은 이 객체만 믿고 SQL 매개변수로 넣는다.

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 감사 검색 한 번의 조건. 불변이고 스레드 안전하다.
 *
 * @param tenantId 테넌트. 호출자(세션의 주체)에게서만 온다 — 요청에서 받지 않는다(ADR-0002, coding-rules §3.3)
 * @param from 시작(포함)
 * @param to 끝(제외)
 * @param actorId 주체 ID가 정확히 같은 것만
 * @param resourceType 대상 종류가 정확히 같은 것만
 * @param actions 동작 무늬 중 하나라도 맞는 것. 끝 {@code *}는 접두어. 비면 거르지 않는다
 * @param action 동작 무늬 하나(GET의 {@code action}). {@code actions}와 함께 오면 둘 다 맞아야 한다
 * @param outcome 결과
 * @param cursor 이 위치보다 <b>오래된</b> 것부터. 비면 처음부터
 * @param limit 한 쪽 개수(1~{@link #MAX_LIMIT})
 */
public record AuditQuery(
        long tenantId,
        Instant from,
        Instant to,
        Optional<String> actorId,
        Optional<String> resourceType,
        List<String> actions,
        Optional<String> action,
        Optional<AuditOutcome> outcome,
        Optional<Position> cursor,
        int limit) {

    /** 한 쪽 상한(common.yaml {@code Limit}). */
    public static final int MAX_LIMIT = 1000;

    /** 동작 무늬 개수 상한(audit.yaml {@code actions.maxItems}). 질의 크기를 묶는다. */
    public static final int MAX_ACTIONS = 32;

    /** 칸 길이 상한(audit.yaml). */
    public static final int MAX_ACTOR_ID = 128;
    public static final int MAX_RESOURCE_TYPE = 64;
    public static final int MAX_ACTION = 128;

    /**
     * 동작 무늬: 권한 문자열의 글자(소문자·숫자·{@code _}·{@code -}·{@code :})에 끝 {@code *} 하나만. 가운데 {@code *}나 다른 글자는
     * 받지 않는다 — 저장소가 접두어 비교로만 바꾸므로 그 밖의 뜻을 만들 수 없게 한다.
     */
    private static final Pattern ACTION_PATTERN = Pattern.compile("^[a-z0-9_:-]+[*]?$|^[*]$");

    public AuditQuery {
        if (from == null || to == null || actorId == null || resourceType == null || actions == null || action == null
                || outcome == null || cursor == null) {
            throw new IllegalArgumentException("칸은 null일 수 없다");
        }
        if (tenantId < 0 || tenantId > 4_294_967_295L) {
            throw new IllegalArgumentException("테넌트 범위 밖: " + tenantId);
        }
        if (!from.isBefore(to)) {
            throw new IllegalArgumentException("from은 to보다 앞이어야 한다");
        }
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit은 1~" + MAX_LIMIT + "이다");
        }
        actions = List.copyOf(actions);
        if (actions.size() > MAX_ACTIONS) {
            throw new IllegalArgumentException("actions는 " + MAX_ACTIONS + "개까지다");
        }
        for (String pattern : actions) {
            checkAction(pattern);
        }
        action.ifPresent(AuditQuery::checkAction);
        actorId.ifPresent(value -> checkLength("actor_id", value, MAX_ACTOR_ID));
        resourceType.ifPresent(value -> checkLength("resource_type", value, MAX_RESOURCE_TYPE));
    }

    /** 이 동작이 무늬 하나에 맞나(끝 {@code *}는 접두어). 저장소 구현과 시험이 같은 뜻을 쓴다. */
    public static boolean matches(String pattern, String action) {
        return pattern.endsWith("*") ? action.startsWith(pattern.substring(0, pattern.length() - 1))
                : action.equals(pattern);
    }

    private static void checkAction(String pattern) {
        checkLength("action", pattern, MAX_ACTION);
        if (!ACTION_PATTERN.matcher(pattern).matches()) {
            throw new IllegalArgumentException("동작 무늬는 권한 문자열 꼴에 끝 *만 붙일 수 있다");
        }
    }

    private static void checkLength(String name, String value, int max) {
        if (value.isEmpty() || value.length() > max) {
            throw new IllegalArgumentException(name + "는 1~" + max + "자다");
        }
    }

    /**
     * 목록의 위치(정렬 키). 최근 순이라 {@code (occurredAt, seq)}가 이보다 <b>작은</b> 것이 다음 쪽이다.
     *
     * <p>왜 순번만 쓰지 않나: 정렬은 일어난 시각이 먼저다(화면이 시각 순). 시각이 같은 이벤트끼리는 순번으로 가른다.
     *
     * @param occurredAt 마지막으로 준 이벤트의 시각
     * @param seq 그 순번
     */
    public record Position(Instant occurredAt, long seq) {

        public Position {
            if (occurredAt == null || seq < 0) {
                throw new IllegalArgumentException("위치가 틀렸다");
            }
        }
    }

    /**
     * 검색 결과 한 쪽.
     *
     * @param events 최근 순. 같은 이벤트는 한 번만 있다(at-least-once 전달의 중복을 접었다)
     * @param next 다음 쪽 위치. 더 없으면 빈 값
     */
    public record Page(List<AuditDeliverer.Chained> events, Optional<Position> next) {

        public Page {
            events = List.copyOf(events);
            if (next == null) {
                throw new IllegalArgumentException("next는 null일 수 없다");
            }
        }
    }
}
