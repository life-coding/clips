package dev.clipsplatform.data.schema.suggest;

/**
 * 제안 엔진 입력의 상한 (docs/coding-rules.md §3.1, ADR-0011 §9-7: 사용자 콘텐츠는 적대적 입력이다).
 *
 * <p>같은 엔진을 로그 등록 화면(샘플 몇 건)도 부르므로 입력을 신뢰하지 않는다. 상한을 넘으면 잘라 쓰지 않고
 * 거절한다 — 잘린 이름·설명으로 낸 제안은 사람이 원천과 대조할 수 없다.
 */
public final class InputLimits {

    /** 원천 {@code log-schema.json} 파일 크기 상한. 지금 약 1 MB(130개 모듈)라 16배 여유를 둔다. */
    public static final long MAX_SOURCE_BYTES = 16L * 1024 * 1024;

    /** 확정 매핑 파일 하나의 크기 상한. 지금 가장 큰 것이 수십 KB다. */
    public static final long MAX_MAPPING_BYTES = 1024L * 1024;

    /** 한 번에 처리할 모듈 수 상한. 지금 130개. */
    public static final int MAX_MODULES = 2_000;

    /**
     * 모듈 하나의 칸 수 상한. 모듈마다 장비 고유 field_id를 1,000개 블록으로 주므로(schema/README.md §4,
     * ADR-0011 §9-5) 그보다 많은 칸은 저장할 수도 없다. 지금 가장 많은 모듈이 117칸이다.
     */
    public static final int MAX_FIELDS_PER_MODULE = 1_000;

    /** 칸 이름·searchIndex·타입 표기 길이 상한(문자). 지금 가장 긴 이름이 33자다. */
    public static final int MAX_NAME_CHARS = 128;

    /** description·displayName·example(샘플 값) 길이 상한(문자). 지금 가장 긴 description이 218자다. */
    public static final int MAX_TEXT_CHARS = 4_096;

    /** 로그 이름·장비 표기 길이 상한(문자). 지금 가장 긴 로그 이름이 수십 자다. */
    public static final int MAX_MODULE_TEXT_CHARS = 1_024;

    private InputLimits() {
    }

    static String requireName(String value, String what) {
        return requireLength(value, MAX_NAME_CHARS, what);
    }

    static String requireText(String value, String what) {
        return requireLength(value, MAX_TEXT_CHARS, what);
    }

    static String requireLength(String value, int max, String what) {
        if (value == null) {
            throw new IllegalArgumentException(what + "이 null이다. 없으면 빈 문자열을 준다");
        }
        if (value.length() > max) {
            // 값 자체는 오류에 넣지 않는다. 적대적 입력일 수 있고 개인정보가 들어 있을 수 있다(§3.5).
            throw new IllegalArgumentException(what + " 길이 " + value.length() + "자가 상한 " + max + "자를 넘는다");
        }
        return value;
    }
}
