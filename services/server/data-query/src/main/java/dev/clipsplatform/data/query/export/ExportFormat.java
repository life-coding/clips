package dev.clipsplatform.data.query.export;

/**
 * 내보내기 형식 (SS-D13 — <b>기본은 원본 그대로</b>).
 *
 * <p>정규화된 칸이 아니라 받은 줄 그대로가 기본인 이유: 사용자가 원본을 요구한 목적이 "우리 시스템이 뭘로
 * 해석했는지"가 아니라 "장비가 실제로 뭘 보냈는지"를 보는 것이기 때문이다. 정규화는 선택이다.
 */
public enum ExportFormat {

    /** 받은 줄 그대로. 줄 단위 텍스트. */
    RAW("raw", "log"),

    /** 원본 + 메타(시각·장비)를 줄마다 JSON으로. */
    RAW_NDJSON("raw_ndjson", "ndjson");

    private final String wire;
    private final String extension;

    ExportFormat(String wire, String extension) {
        this.wire = wire;
        this.extension = extension;
    }

    public String wire() {
        return wire;
    }

    /** 파일 확장자. */
    public String extension() {
        return extension;
    }

    /**
     * 계약 문자열을 형식으로 바꾼다.
     *
     * @throws IllegalArgumentException 모르는 값. 기본값으로 삼키지 않는다 — 사용자가 CSV를 달라고 했는데
     *         원본을 주면 쓸 수 없는 파일을 받는다
     */
    public static ExportFormat of(String wire) {
        for (ExportFormat format : values()) {
            if (format.wire.equals(wire)) {
                return format;
            }
        }
        throw new IllegalArgumentException("모르는 내보내기 형식: " + wire);
    }
}
