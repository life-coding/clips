package dev.clipsplatform.data.ingestconfig;

// 수신 설정 저장소(PostgreSQL)를 쓸 수 없다. API는 503으로 바꾼다.

/** 저장소 실패. 메시지에 접속 정보를 넣지 않는다(docs/coding-rules.md §3.4). */
public final class ConfigStorageException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * @param what 하려던 일
     * @param cause 원인
     */
    public ConfigStorageException(String what, Throwable cause) {
        super(what + " 중 저장소 실패: " + cause.getClass().getSimpleName(), cause);
    }
}
