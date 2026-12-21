package dev.clipsplatform.platform.iam;

import java.util.List;

/**
 * 계정 관리 요청을 받을 수 없다. 메시지에는 ID·칸 이름만 담고 <b>비밀번호·세션 식별자를 담지 않는다</b>(AC-N7).
 *
 * <p>왜 검사 예외가 아닌가: 호출자(HTTP 바인딩)가 {@link #reason()}을 응답 문제 유형으로 바꾸기만 하면 된다.
 */
public class IamException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 사유 — 계약(common.yaml §1)의 문제 유형과 짝이다. */
    public enum Reason {
        /** 400: 요청 칸이 규칙에 맞지 않는다. */
        INVALID,
        /** 404 common.not-found. */
        NOT_FOUND,
        /** 409 common.conflict — 비활성 계정에 할 수 없는 일. */
        CONFLICT,
        /** 409 platform.iam.login-id-taken. */
        LOGIN_ID_TAKEN,
        /** 409 platform.iam.superadmin-immutable. */
        SUPERADMIN_IMMUTABLE
    }

    private final Reason reason;
    private final transient List<String> details;

    public IamException(Reason reason, String message) {
        this(reason, message, List.of());
    }

    public IamException(Reason reason, String message, List<String> details) {
        super(message);
        this.reason = reason;
        this.details = List.copyOf(details);
    }

    public Reason reason() {
        return reason;
    }

    /** 칸별 세부 사유. */
    public List<String> details() {
        return details;
    }
}
