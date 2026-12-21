package dev.clipsplatform.data.alerting;

/**
 * 알람 저장소(PostgreSQL)를 쓸 수 없다. API는 503으로 바꾼다 — 없는 것(404)으로 답하지 않는다.
 *
 * <p>메시지에는 무엇을 하다 실패했는지만 담는다. 원인(드라이버 예외)에 접속 정보가 섞일 수 있으므로 로그에는 원인의
 * 종류만 남긴다(docs/coding-rules.md §3.4).
 */
public final class AlertingStorageException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public AlertingStorageException(String what, Throwable cause) {
        super(what + " 실패", cause);
    }
}
