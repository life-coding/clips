package dev.clipsplatform.app.visibility.report;

// 보고서 저장소(PostgreSQL·파일 영역)를 쓸 수 없다. API는 503, 작업은 실패로 적고 다시 한다.

/** 저장소 실패. 메시지에 SQL·비밀·외부 입력을 넣지 않는다 — 무엇을 하던 중이었는지만. */
public final class ReportStorageException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ReportStorageException(String doing, Throwable cause) {
        super(doing + " 실패", cause);
    }
}
