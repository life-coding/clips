package dev.clipsplatform.platform.audit;

/**
 * 감사 저장소에 닿지 못했거나 SQL이 실패했다.
 *
 * <p>왜 검사 예외가 아닌가: 감사 쓰기는 <b>변경과 같은 트랜잭션</b>이다(ADR-0006 §결정 3). 감사를 못 쓰면
 * 변경도 되돌려야 한다 — 부르는 쪽이 "감사만 빼고 계속"을 고를 수 있으면 아웃박스의 뜻이 사라진다.
 * 그래서 던지고, 트랜잭션이 통째로 되돌아간다.
 */
public class AuditStorageException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public AuditStorageException(String what, Throwable cause) {
        super(what + " 실패", cause);
    }

    public AuditStorageException(String message) {
        super(message);
    }
}
