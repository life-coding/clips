package dev.clipsplatform.platform.report;

// 그리기 라이브러리(PDFBox save, fastexcel finish)가 끝에 출력을 닫는다. 출력은 호출자의 것이라 닫지 않고 비우기만 한다.

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/** 닫기를 비우기로 바꾼 출력. 스레드 안전하지 않다. */
final class NonClosingOutputStream extends FilterOutputStream {

    NonClosingOutputStream(OutputStream out) {
        super(out);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        out.write(b, off, len);
    }

    @Override
    public void close() throws IOException {
        flush();
    }
}
