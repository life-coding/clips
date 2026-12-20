package dev.clipsplatform.data.query;

/** 행 하나씩 받는 쪽. */
@FunctionalInterface
public interface RowSink {

    /**
     * 행 하나를 받는다.
     *
     * @param row 결과 행. 이 호출 중에만 유효하다
     * @return 계속 받겠으면 true. false면 엔진이 읽기를 멈추고 {@code SearchOutcome.truncated = true}로
     *     돌려준다
     */
    boolean accept(ResultRow row);
}
