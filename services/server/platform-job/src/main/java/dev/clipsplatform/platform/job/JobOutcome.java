package dev.clipsplatform.platform.job;

import java.util.Optional;

/**
 * 작업 하나의 결과.
 *
 * <p>왜 "다 됐다"와 "일부만 됐다"를 가르나: 내보내기가 상한(1 GiB)에 닿아 끊긴 것은 실패가 아니다(SS-D16).
 * 받을 파일은 있고, 다만 전부는 아니다. 실패로 적으면 사용자가 받을 수 있는 것을 못 받고,
 * 성공으로 적으면 빠진 것이 있는 줄 모른다.
 *
 * @param partial 일부만 됐나
 * @param resultJson 결과(JSON 문자열). 모양은 작업 종류가 정한다. 없으면 빈 값
 */
public record JobOutcome(boolean partial, Optional<String> resultJson) {

    public JobOutcome {
        if (resultJson == null) {
            throw new IllegalArgumentException("resultJson은 null이 아니라 빈 값이어야 한다");
        }
    }

    /** 다 됐다. */
    public static JobOutcome done() {
        return new JobOutcome(false, Optional.empty());
    }

    /** 다 됐고 결과가 있다. */
    public static JobOutcome done(String resultJson) {
        return new JobOutcome(false, Optional.of(resultJson));
    }

    /** 일부만 됐다. 결과에 어디까지 됐는지를 담아야 사용자가 이어받을 수 있다. */
    public static JobOutcome partial(String resultJson) {
        return new JobOutcome(true, Optional.of(resultJson));
    }
}
