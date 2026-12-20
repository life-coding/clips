package dev.clipsplatform.data.journal;

import java.io.IOException;

/**
 * 세그먼트·제어 파일의 바이트가 형식을 어겼다.
 *
 * <p>{@link IOException}을 상속하는 이유: 소비자에게는 "파일을 읽을 수 없다"와 같은 부류다.
 * 읽기 경로 전체가 {@code IOException}으로 묶이므로 호출자가 두 가지를 따로 잡지 않아도 된다.
 *
 * <p><b>이 예외는 reader가 죽어야 하는 상황이 아니다.</b> 손상은 일상이고(§6),
 * {@link JournalReader}는 블록·레코드 단위 손상을 건너뛰며 계속 나아간다. 이 예외가
 * 호출자까지 올라오는 것은 세그먼트 헤더처럼 "해석 자체가 불가능한" 경우다.
 */
public class JournalFormatException extends IOException {

    private static final long serialVersionUID = 1L;

    /** @param message 무엇이 어떻게 형식을 어겼는지. 위치와 값을 포함한다 */
    public JournalFormatException(String message) {
        super(message);
    }

    /**
     * @param message 무엇이 어떻게 형식을 어겼는지
     * @param cause 원인
     */
    public JournalFormatException(String message, Throwable cause) {
        super(message, cause);
    }
}
