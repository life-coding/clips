package dev.clipsplatform.platform.report;

// 쓴 바이트를 세다가 상한을 넘으면 멈춘다(RP-N6). 디스크를 끝까지 채우고 나서야 실패를 아는 일을 막는다.

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/** 상한이 있는 출력. 스레드 안전하지 않다(그리기 하나가 혼자 쓴다). 닫으면 감싼 출력도 닫는다. */
final class BoundedOutputStream extends FilterOutputStream {

    private final long limit;
    private long written;

    BoundedOutputStream(OutputStream out, long limit) {
        super(out);
        this.limit = limit;
    }

    @Override
    public void write(int b) throws IOException {
        reserve(1);
        out.write(b);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        reserve(len);
        out.write(b, off, len);
    }

    private void reserve(int len) throws ReportTooLargeException {
        if (written + len > limit) {
            throw new ReportTooLargeException(limit);
        }
        written += len;
    }
}
