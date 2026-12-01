// StoreWriter 경계 타입. spec/interfaces/store-writer.md §2를 문서 그대로 옮겼다.
package dev.clipsplatform.data.store;

/**
 * 저장소에 넣지 못했다. 런너는 {@link WriteStatus#RETRY}와 같이 다룬다 — 커밋하지 않고 같은 배치를
 * 다시 준다 (store-writer.md §5).
 *
 * <p>메시지와 원인은 런너가 경고 로그와 지표({@code lastError})에 남긴다. 연결 문자열·비밀번호를
 * 넣지 않는다 (docs/coding-rules.md §3.4).
 */
public class StoreWriteException extends Exception {

    // 예외는 Serializable이다. 루트 빌드의 -Xlint:all -Werror가 serialVersionUID 누락을 오류로 올린다.
    private static final long serialVersionUID = 1L;

    /**
     * 예외를 만든다.
     *
     * @param message 무엇을 하다 실패했는가
     * @param cause 원인. 없으면 {@code null}
     */
    public StoreWriteException(String message, Throwable cause) {
        super(message, cause);
    }
}
