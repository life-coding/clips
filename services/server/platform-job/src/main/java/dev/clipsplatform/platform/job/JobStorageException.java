package dev.clipsplatform.platform.job;

/**
 * 작업 저장소(platform 스키마)에 닿지 못했거나 SQL이 실패했다.
 *
 * <p>왜 검사 예외가 아닌가: 부르는 쪽이 할 수 있는 일이 없다. DB가 없으면 작업을 만들 수도 꺼낼 수도 없고,
 * 그 상황에서 부분 동작을 흉내 내면 "작업을 만들었다고 했는데 없다"가 된다. 위 계층이 503으로 바꾼다.
 */
public class JobStorageException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public JobStorageException(String what, Throwable cause) {
        super(what + " 실패", cause);
    }

    public JobStorageException(String message) {
        super(message);
    }
}
