package dev.clipsplatform.data.ingest.parse;

/**
 * 한 줄의 처리 결과. 지표와 Journal append에 쓴다.
 *
 * <p><b>의도적으로 가변이다.</b> {@link LineParser#appendRecord}가 줄마다 채우고 호출자가 재사용한다 — 줄마다 결과
 * 객체를 만들지 않는다 (AGENTS.md §5.6). 스레드 안전하지 않다.
 */
public final class Outcome {

    /** 레코드를 쓰지 않았다(빈 줄 — 보존할 내용이 없다). */
    public boolean skipped;
    /**
     * 파서가 거절했다. 레코드는 raw만 담고 FLAG_PARSE_FAILED가 선다(파싱 실패는 버리지 않는다,
     * spec/openapi/ingest.yaml "성공의 뜻").
     */
    public boolean failed;
    /** {@link #failed}·{@link #skipped}일 때 거절 이유({@code Catalog.REJECT_*}). */
    public int reason;
    /** 성공했을 때의 모듈. 실패·건너뜀이면 {@code null}(핫패스라 Optional을 만들지 않는다). */
    public Catalog.ModuleDef module;
    /** 레코드의 flags. */
    public int flags;
    /** 레코드의 event_time_us. Journal writer의 appendRaw에 함께 넘긴다. */
    public long eventTimeUs;
    /** 값에서 지운 제어문자 수. */
    public int sanitized;

    void clear() {
        skipped = false;
        failed = false;
        reason = 0;
        module = null;
        flags = 0;
        eventTimeUs = 0;
        sanitized = 0;
    }
}
