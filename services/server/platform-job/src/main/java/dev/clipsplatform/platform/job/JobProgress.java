package dev.clipsplatform.platform.job;

import java.util.Optional;
import java.util.OptionalLong;

/**
 * 진행률.
 *
 * @param done 지금까지 처리한 양
 * @param total 전체. <b>모를 수 있다</b> — 내보내기는 다 뽑아 보기 전에는 바이트 수를 모른다(추정치만 안다).
 *        모르면 빈 값이고, 화면은 그때 퍼센트 대신 처리량만 보인다
 * @param unit 단위. 작업 종류가 정한다
 */
public record JobProgress(long done, OptionalLong total, Unit unit) {

    /** 진행률 단위 (jobs.yaml {@code JobProgressUnit}). */
    public enum Unit {

        /**
         * 바이트. <b>내보내기는 이것을 쓴다</b> — 상한이 바이트(1 GiB)이므로 사용자가 보는 숫자와 상한의 단위가 같아야 한다.
         */
        BYTES("bytes"),

        /** 건수. */
        ROWS("rows"),

        /** 대상 수(장비 10대 중 3대 등). */
        TARGETS("targets");

        private final String wire;

        Unit(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        public static Unit of(String wire) {
            for (Unit unit : values()) {
                if (unit.wire.equals(wire)) {
                    return unit;
                }
            }
            throw new IllegalArgumentException("모르는 진행률 단위: " + wire);
        }
    }

    public JobProgress {
        if (done < 0) {
            throw new IllegalArgumentException("진행률은 음수일 수 없다: " + done);
        }
        if (total == null || unit == null) {
            throw new IllegalArgumentException("total과 unit은 null일 수 없다");
        }
    }

    /** 전체를 모르는 진행률. */
    public static JobProgress of(long done, Unit unit) {
        return new JobProgress(done, OptionalLong.empty(), unit);
    }

    /** 전체를 아는 진행률. */
    public static JobProgress of(long done, long total, Unit unit) {
        return new JobProgress(done, OptionalLong.of(total), unit);
    }

    /**
     * 백분율. 전체를 모르면 빈 값이다.
     *
     * <p>전체를 넘겨도 100을 넘기지 않는다 — 추정이 빗나가 done &gt; total이 될 수 있고, 화면에 120%가 뜨면
     * 사용자가 무엇을 믿어야 할지 모른다.
     */
    public Optional<Integer> percent() {
        if (total.isEmpty() || total.getAsLong() == 0) {
            return Optional.empty();
        }
        return Optional.of((int) Math.min(100, done * 100 / total.getAsLong()));
    }
}
