package dev.clipsplatform.data.journal;

import java.io.IOException;

/**
 * 호출자가 분기해야 하는 writer 오류. Go의 센티넬 오류({@code ErrNoSpace},
 * {@code ErrRecordTooLarge}, {@code ErrClosed})와 같은 의미다 ({@code journal/go/journal.go}).
 *
 * <p>그 밖의 파일 I/O 실패는 맥락을 붙인 일반 {@link IOException}으로 올라온다.
 */
public final class JournalWriteException extends IOException {

    private static final long serialVersionUID = 1L;

    /** 오류 종류. */
    public enum Reason {
        /**
         * primary와 spill이 모두 차서 보관 삭제로도 공간을 못 만들었다. writer는 <b>조용히 버리지 않고
         * 실패한다.</b> 재시도로 감싸지 말고 ingest가 역압으로 대응한다 ({@code streams.md} §3.2).
         */
        NO_SPACE,
        /** 직렬화 결과가 {@code max_record_bytes}를 넘는다. 그 레코드는 offset을 받지 않았다. */
        RECORD_TOO_LARGE,
        /** 직렬화 결과가 0바이트다({@code record_len}은 1 이상, §4.3). */
        EMPTY_RECORD,
        /** 이미 닫힌 writer다. */
        CLOSED,
        /** 다른 writer가 이 스트림을 쓰고 있다(잠금 파일, {@code streams.md} §1). */
        LOCKED
    }

    private final Reason reason;

    JournalWriteException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    JournalWriteException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    /** 오류 종류. */
    public Reason reason() {
        return reason;
    }
}
