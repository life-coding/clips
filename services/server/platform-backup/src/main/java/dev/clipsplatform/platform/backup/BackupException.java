package dev.clipsplatform.platform.backup;

// 백업·복원 실패. 종류가 API 문제 유형(spec/openapi/common.yaml platform.backup.*)에 한 대 일로 대응한다 — 바인딩이 종류로 응답을 고른다.

/** 메시지에 백업 암호·비밀 값·파일 내용을 넣지 않는다(로그에 그대로 나간다). */
public final class BackupException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 실패 종류. */
    public enum Kind {
        /** 백업 암호가 정책(12~128자)에 맞지 않는다. 422 {@code platform.backup.password-policy}. */
        PASSWORD_POLICY,
        /** 백업 파일 모양·상한 위반. 422 {@code platform.backup.invalid-file}. */
        INVALID_FILE,
        /** GCM 인증 태그 불일치 — 암호가 틀렸거나 깨졌다(가르지 않는다). 422 {@code platform.backup.wrong-password-or-corrupt}. */
        WRONG_PASSWORD_OR_CORRUPT,
        /** 판·범위가 맞지 않는다. 409 {@code platform.backup.incompatible}. */
        INCOMPATIBLE,
        /** 다른 복원이 돌고 있다. 409 {@code common.conflict}. */
        BUSY,
        /** 올린 파일이 상한(64 MiB)을 넘는다. 413 {@code common.payload-too-large}. */
        TOO_LARGE,
        /** 그런 백업이 없다. 404. */
        NOT_FOUND,
        /** 저장소(DB·디스크) 실패. 500. */
        STORAGE
    }

    private final Kind kind;

    public BackupException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public BackupException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
