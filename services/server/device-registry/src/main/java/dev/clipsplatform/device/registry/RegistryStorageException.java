package dev.clipsplatform.device.registry;

// 대장 저장소(PostgreSQL)를 쓸 수 없다. API는 503으로 바꾼다(device-registry.yaml ServiceUnavailable).

/** 저장소 실패. 원인(SQLException)을 담되 메시지에 접속 정보를 넣지 않는다(docs/coding-rules.md §3.4). */
public final class RegistryStorageException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * @param what 하려던 일(예 "장비 등록")
     * @param cause DB 실패
     */
    public RegistryStorageException(String what, Throwable cause) {
        super(what + " 중 저장소 실패: " + cause.getClass().getSimpleName(), cause);
    }
}
