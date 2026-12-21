package dev.clipsplatform.platform.iam;

/**
 * 계정 저장소(PostgreSQL)에 닿지 못했거나 SQL이 실패했다. 호출자는 503으로 답한다.
 *
 * <p>메시지에는 무엇을 하다 실패했는지만 적는다. SQL 원문·바인딩 값(해시 포함)을 담지 않는다.
 */
public class IamStorageException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public IamStorageException(String what, Throwable cause) {
        super(what + " 실패", cause);
    }
}
