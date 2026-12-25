package dev.clipsplatform.data.query.saved;

/**
 * 저장된 검색 저장소(PostgreSQL) 실패. API는 503으로 바꾼다. 메시지에 접속 정보·입력 값을 넣지 않는다(coding-rules §3.4).
 */
public final class SavedSearchStorageException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public SavedSearchStorageException(String what, Throwable cause) {
        super("저장된 검색 저장소 실패: " + what, cause);
    }
}
