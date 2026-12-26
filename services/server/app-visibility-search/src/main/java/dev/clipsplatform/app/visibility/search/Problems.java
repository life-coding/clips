package dev.clipsplatform.app.visibility.search;

// 문제 유형 URN → HTTP 상태코드·제목. 출처: spec/openapi/common.yaml §1의 등록부.
// 이 대응을 한 곳에 두는 이유: 같은 type이면 같은 상태코드와 같은 문장을 써야 한다.

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryTimeoutException;
import dev.clipsplatform.data.query.dsl.DslError;
import dev.clipsplatform.data.query.dsl.DslParseException;
import dev.clipsplatform.data.query.ir.IrError;
import dev.clipsplatform.data.query.ir.IrException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 문제 유형 등록부. */
final class Problems {

    private static final Map<String, Entry> REGISTRY = registry();

    private Problems() {
    }

    /** 등록되지 않은 유형이 오면 500으로 둔다. 클라이언트는 모르는 type을 status로만 판단한다. */
    static Problem of(String type, String detail, String requestId, List<ProblemItem> errors) {
        Entry entry = REGISTRY.getOrDefault(type, REGISTRY.get(ProblemTypes.INTERNAL_ERROR));
        return new Problem(type, entry.title(), entry.status(), detail, requestId, errors);
    }

    static Problem of(String type, String detail, String requestId) {
        return of(type, detail, requestId, List.of());
    }

    /**
     * 질의 실행 중 생긴 예외를 오류 본문으로 바꾼다.
     *
     * <p>예외 종류별로 위치 정보를 살려 옮긴다. 메시지는 예외의 메시지를 쓰는데, 이 모듈의 예외 메시지는
     * 입력에서 온 값만 담도록 만들어져 있다({@code DslText}, {@code IrReader}의 발췌 처리).
     */
    static Problem of(QueryException exception, String requestId) {
        List<ProblemItem> items = new ArrayList<>();
        if (exception instanceof DslParseException parse) {
            for (DslError error : parse.errors()) {
                items.add(ProblemItem.ofPosition(error.line(), error.column(), error.reason(),
                        error.snippet()));
            }
        } else if (exception instanceof IrException ir) {
            for (IrError error : ir.errors()) {
                items.add(ProblemItem.ofPointer(error.pointer(), error.reason()));
            }
        }
        return of(exception.problemType(), exception.getMessage(), requestId, items);
    }

    /** 시간 초과는 비교 엔드포인트가 따로 표시해야 하므로 판별 수단을 한 곳에 둔다. */
    static boolean isTimeout(QueryException exception) {
        return exception instanceof QueryTimeoutException;
    }

    private static Map<String, Entry> registry() {
        Map<String, Entry> registry = new LinkedHashMap<>();
        registry.put(ProblemTypes.BAD_REQUEST, new Entry(400, "요청 모양이 명세와 다르다"));
        registry.put(ProblemTypes.NOT_FOUND, new Entry(404, "리소스가 없다"));
        registry.put(ProblemTypes.FORBIDDEN, new Entry(403, "권한이 없다"));
        registry.put(ProblemTypes.INTERNAL_ERROR, new Entry(500, "서버 오류"));
        registry.put(ProblemTypes.PAYLOAD_TOO_LARGE, new Entry(413, "요청 본문이 너무 크다"));
        registry.put(ProblemTypes.DSL_PARSE_ERROR, new Entry(400, "검색 DSL을 해석할 수 없다"));
        registry.put(ProblemTypes.TIME_RANGE_REQUIRED, new Entry(400, "시간 범위가 없다"));
        registry.put(ProblemTypes.INVALID_TIME_RANGE, new Entry(400, "시간 범위가 올바르지 않다"));
        registry.put(ProblemTypes.UNKNOWN_FIELD, new Entry(400, "모르는 필드 이름이다"));
        registry.put(ProblemTypes.FIELD_TYPE_MISMATCH, new Entry(400, "연산·리터럴이 필드 타입과 맞지 않는다"));
        registry.put(ProblemTypes.LITERAL_TYPE_MISMATCH, new Entry(400, "리터럴 타입이 섞였다"));
        registry.put(ProblemTypes.UNKNOWN_SORT_KEY, new Entry(400, "정렬 키가 차원·지표 어느 쪽도 아니다"));
        registry.put(ProblemTypes.QUERY_TOO_COMPLEX, new Entry(400, "질의가 너무 복잡하다"));
        registry.put(ProblemTypes.INVALID_CURSOR, new Entry(400, "커서를 쓸 수 없다"));
        registry.put(ProblemTypes.INVALID_PATTERN, new Entry(400, "무늬가 문법에 맞지 않는다"));
        registry.put(ProblemTypes.LIMIT_EXCEEDED, new Entry(422, "실행 상한을 넘었다"));
        registry.put(ProblemTypes.UNSUPPORTED_CAPABILITY, new Entry(422, "엔진이 지원하지 않는 기능이다"));
        registry.put(ProblemTypes.ENGINE_UNAVAILABLE, new Entry(503, "요청한 엔진을 쓸 수 없다"));
        registry.put(ProblemTypes.SERVICE_UNAVAILABLE, new Entry(503, "하위 구성요소를 쓸 수 없다"));
        registry.put(ProblemTypes.SAVED_SEARCH_LIMIT, new Entry(422, "저장된 검색 상한을 넘었다"));
        // 내보내기·작업 (S19 계약). 상태 코드는 data-query.yaml·jobs.yaml이 정한 것이다.
        registry.put("urn:problem:logs.export.too-large", new Entry(422, "내보낼 크기가 상한을 넘는다"));
        registry.put("urn:problem:logs.export.out-of-retention", new Entry(422, "요청 기간이 보관 기간 밖이다"));
        registry.put("urn:problem:logs.export.unsupported-target", new Entry(422, "내보낼 수 없는 대상이다"));
        registry.put("urn:problem:logs.export.not-ready", new Entry(409, "아직 끝나지 않았다"));
        registry.put("urn:problem:logs.export.expired", new Entry(410, "보관 기간이 지나 파일이 없다"));
        registry.put("urn:problem:platform.job.already-finished", new Entry(409, "이미 끝난 작업이다"));
        return Map.copyOf(registry);
    }

    /**
     * 유형 하나의 상태코드와 제목.
     *
     * @param status HTTP 상태코드
     * @param title 사람이 읽는 짧은 요약
     */
    private record Entry(int status, String title) {
    }
}
