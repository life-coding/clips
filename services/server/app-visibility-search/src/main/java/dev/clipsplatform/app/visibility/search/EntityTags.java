package dev.clipsplatform.app.visibility.search;

// ETag와 If-None-Match (RFC 9110 §8.8.3, §13.1.2). 사전·프리셋 엔드포인트가 쓴다 (작업 H3).

import java.util.Optional;

/** 버전 태그를 HTTP 엔터티 태그로 바꾸고 조건부 요청을 판정한다. 상태가 없다. */
final class EntityTags {

    /** 응답 헤더 이름. */
    static final String ETAG_HEADER = "ETag";

    /** 요청 헤더 이름 (소문자 — {@link ApiRequest}가 헤더 이름을 소문자로 보관한다). */
    static final String IF_NONE_MATCH_HEADER = "if-none-match";

    /** 출처: spec/openapi/data-query.yaml {@code IfNoneMatch} 파라미터의 {@code maxLength}. */
    static final int MAX_IF_NONE_MATCH_LENGTH = 256;

    private static final String WEAK_PREFIX = "W/";

    private EntityTags() {
    }

    /**
     * 버전 태그를 강한 엔터티 태그로 만든다.
     *
     * @param tag data-query가 만든 버전 태그. RFC 9110 {@code etagc}에 드는 문자만 담는다(따옴표·공백 없음)
     */
    static String quote(String tag) {
        return "\"" + tag + "\"";
    }

    /**
     * {@code If-None-Match}가 현재 태그와 맞는가. 맞으면 {@code 304}를 준다.
     *
     * <p>RFC 9110 §13.1.2를 따라 <b>약한 비교</b>를 쓴다({@code W/} 접두어를 무시한다). {@code *}는 리소스가 있으면
     * 맞는다. 목록({@code "a", "b"})이면 하나라도 맞으면 맞는다.
     *
     * <p>상한({@value #MAX_IF_NONE_MATCH_LENGTH}자)을 넘는 값은 <b>맞지 않는 것으로</b> 본다. 거절(400)하지 않는 이유:
     * 조건부 헤더는 캐시 최적화일 뿐이라 무시해도 응답이 틀리지 않고, 목록 엔드포인트는 명세에 400이 없다.
     *
     * @param request 들어온 요청
     * @param etag {@link #quote}로 만든 현재 태그
     */
    static boolean notModified(ApiRequest request, String etag) {
        Optional<String> header = request.header(IF_NONE_MATCH_HEADER);
        if (header.isEmpty() || header.get().length() > MAX_IF_NONE_MATCH_LENGTH) {
            return false;
        }
        String value = header.get().trim();
        if (value.equals("*")) {
            return true;
        }
        for (String candidate : value.split(",", -1)) {
            String trimmed = candidate.trim();
            if (trimmed.startsWith(WEAK_PREFIX)) {
                trimmed = trimmed.substring(WEAK_PREFIX.length());
            }
            if (trimmed.equals(etag)) {
                return true;
            }
        }
        return false;
    }
}
