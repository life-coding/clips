package dev.clipsplatform.app.visibility.ops;

import java.util.Optional;

/**
 * 운영·수신 설정 API를 부른 사람 — 감사·리비전의 주체와 출발지 IP (AC-R15 "누가").
 *
 * <p>바인딩이 세션의 주체와 연결에서 만든다. 요청 본문·헤더에서 받지 않는다(바꿔 칠 수 있다).
 *
 * @param id 계정 내부 ID(감사 actor.id)
 * @param sourceIp 출발지 IP. 모르면 빈 값
 */
public record OpsActor(String id, Optional<String> sourceIp) {

    /** 개발 우회 모드(로그인 없음)의 주체 이름. 감사에 그대로 남아 우회로 한 일임을 드러낸다. */
    public static final String DEVELOPMENT = "development";

    public OpsActor {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("주체 ID가 비었다");
        }
        java.util.Objects.requireNonNull(sourceIp, "sourceIp");
    }

    /** 개발 우회 모드의 주체(출발지 모름). 시험과 로그인 없는 개발 실행만 쓴다. */
    public static OpsActor development() {
        return new OpsActor(DEVELOPMENT, Optional.empty());
    }
}
