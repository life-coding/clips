package dev.clipsplatform.data.schema.suggest;

/**
 * 제안 하나의 확신도 (작업 A7 산출물 1).
 *
 * <p>사람이 검토할 순서를 정하는 값이지 확률이 아니다. 근거가 이름·별칭처럼 직접적이면 높음,
 * 규칙·키워드·example 모양을 거친 추정이면 중간, 뜻을 원천에서 확인하지 못했으면 낮음이다.
 */
public enum Confidence {
    HIGH("high", "높음"),
    MEDIUM("medium", "중간"),
    LOW("low", "낮음");

    private final String wireName;
    private final String label;

    Confidence(String wireName, String label) {
        this.wireName = wireName;
        this.label = label;
    }

    /** 초안 JSON에 쓰는 이름. */
    public String wireName() {
        return wireName;
    }

    /** 보고서(한국어)에 쓰는 이름. */
    public String label() {
        return label;
    }

    /** 한 단계 낮춘다. 타입이 어긋나는 후보처럼 근거가 약해질 때 쓴다. 낮음은 그대로다. */
    public Confidence lower() {
        return this == HIGH ? MEDIUM : LOW;
    }

    /** 규칙 파일의 이름({@code high|medium|low})을 해석한다. */
    public static Confidence ofWireName(String wireName) {
        for (Confidence c : values()) {
            if (c.wireName.equals(wireName)) {
                return c;
            }
        }
        throw new IllegalArgumentException("확신도는 high|medium|low다: '" + wireName + "'");
    }
}
