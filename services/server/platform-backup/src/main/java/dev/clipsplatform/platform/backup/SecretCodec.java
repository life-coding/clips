package dev.clipsplatform.platform.backup;

// 장비 키로 잠근 비밀 값을 풀고 잠그는 쪽(operations.md §4.6.3). 구현은 bootstrap이 알람 모듈의 SecretBox로 잇는다 —
// 플랫폼은 키도 상자 형식도 모른다. 알림 채널 비밀 값과 전송 TLS 키가 같은 키(DATA_ALERTING_SECRET_KEY, FW-D9)를 쓴다.

import java.util.Optional;

/** 스레드 안전해야 한다(백업 만들기와 복원이 서로 다른 요청 스레드에서 부른다). */
public interface SecretCodec {

    /**
     * 장비 키로 잠근 값을 푼다.
     *
     * @return 평문. 키가 달라 풀 수 없으면 빈 값 — 그 비밀 값은 백업에 넣지 않고 센다({@code secrets_missing})
     */
    Optional<String> reveal(String sealed);

    /** 지금 장비 키로 잠근다. */
    String seal(String plain);
}
