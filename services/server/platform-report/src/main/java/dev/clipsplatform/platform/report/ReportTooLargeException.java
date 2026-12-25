package dev.clipsplatform.platform.report;

// 결과 파일이 상한(RP-N6 50 MiB)을 넘었다. 반쯤 쓴 파일은 호출자가 지운다(이름을 바꾸기 전 임시 파일이다).

import java.io.IOException;

/** 결과 파일 크기 상한 초과. 그리기 실패와 같이 다룬다 — 사람이 읽는 이유가 메시지다. */
public final class ReportTooLargeException extends IOException {

    private static final long serialVersionUID = 1L;

    public ReportTooLargeException(long limitBytes) {
        super("결과 파일이 상한(" + (limitBytes >> 20) + " MiB)을 넘었다");
    }
}
