package dev.clipsplatform.data.query.export;

// 내보내기 작업의 입력. platform-job의 params(JSON)에 담겨 핸들러로 온다.

import java.util.Optional;

/**
 * 내보내기 한 건의 요청.
 *
 * <p><b>페이징 값을 받지 않는다</b>(SS-D14) — 내보내기는 지금 보이는 쪽이 아니라 조건 전체를 대상으로 한다.
 *
 * @param target 무엇을 내보내나
 * @param format 형식
 * @param dsl 필터 DSL. 빈 값이면 조건 없음
 * @param fromMicros 시작 시각(포함)
 * @param toMicros 끝 시각(제외)
 * @param engine 엔진 이름. 빈 값이면 기본 엔진
 * @param includeMetaHeader 파일 머리에 질의 조건을 적을까
 */
public record ExportRequest(
        Target target,
        ExportFormat format,
        Optional<String> dsl,
        long fromMicros,
        long toMicros,
        Optional<String> engine,
        boolean includeMetaHeader) {

    /** 내보내기 대상 (LO-D15 — 같은 경로를 쓰고 대상만 다르다). */
    public enum Target {

        /** 저장된 레코드의 원본. */
        SEARCH("search"),

        /**
         * 격리분(처음 보는 로그, 7일).
         *
         * <p>등록 전 판단 근거라 필요하다 — <b>등록되지 않은 로그는 검색으로 꺼낼 수 없다</b>(LO-D16).
         */
        QUARANTINE("quarantine"),

        /** 미등록·분류 없는 레코드. */
        LOG_RAW("log_raw");

        private final String wire;

        Target(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        public static Target of(String wire) {
            for (Target target : values()) {
                if (target.wire.equals(wire)) {
                    return target;
                }
            }
            throw new IllegalArgumentException("모르는 내보내기 대상: " + wire);
        }
    }

    public ExportRequest {
        if (target == null || format == null || dsl == null || engine == null) {
            throw new IllegalArgumentException("target·format·dsl·engine은 null일 수 없다");
        }
        if (fromMicros >= toMicros) {
            // 반열린 구간 [from, to)다. from == to면 빈 범위라 받을 이유가 없다.
            throw new IllegalArgumentException("시간 범위가 비어 있다: [" + fromMicros + ", " + toMicros + ')');
        }
    }

    /** 파일 머리에 적을 한 줄. 며칠 뒤 파일만 보고도 무엇인지 알 수 있어야 한다(SS-R17). */
    public String describe(String engineUsed, boolean clamped) {
        StringBuilder text = new StringBuilder(160);
        text.append("clips 내보내기 · 대상=").append(target.wire())
                .append(" · 형식=").append(format.wire())
                .append(" · 기간=[").append(java.time.Instant.EPOCH.plusNanos(fromMicros * 1000L))
                .append(", ").append(java.time.Instant.EPOCH.plusNanos(toMicros * 1000L)).append(')')
                .append(" · 엔진=").append(engineUsed)
                .append(" · 조건=").append(dsl.filter(s -> !s.isBlank()).orElse("(없음)"));
        if (clamped) {
            text.append(" · ⚠ 보관 기간 밖이라 범위를 잘랐다");
        }
        return text.toString();
    }
}
