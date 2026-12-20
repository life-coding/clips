package dev.clipsplatform.platform.job;

/** 실행 중인 작업 하나의 사정. 핸들러가 이것으로 진행률을 알리고 취소를 확인한다. */
public interface JobContext {

    /** 작업 ID. 로그·감사에 적을 때 쓴다. */
    String jobId();

    /** 테넌트 (ADR-0002). */
    long tenantId();

    /** 작업을 만들 때 준 입력(JSON 문자열). 해석은 핸들러가 한다. */
    String paramsJson();

    /** 만든 주체 ID. 감사에 적는다. */
    String createdBy();

    /**
     * 몇 번째 실행인가. 1보다 크면 <b>앞선 시도가 끊겼다</b> — 중간 산출물이 남아 있을 수 있으니
     * 핸들러가 지우고 다시 시작해야 한다.
     */
    int attempt();

    /**
     * 진행률을 알린다. 자주 불러도 된다 — 구현이 너무 잦은 쓰기를 묶는다.
     *
     * @param progress 지금까지의 양
     */
    void reportProgress(JobProgress progress);

    /**
     * 취소를 요청받았나.
     *
     * <p><b>핸들러가 이것을 보지 않으면 취소가 먹지 않는다.</b> 오래 도는 고리 안에서 주기적으로 본다.
     * 참이면 하던 것을 멈추고 중간 산출물을 정리한 뒤 돌아온다(예외를 던지지 않아도 된다 —
     * 프레임워크가 취소 요청을 보고 {@code cancelled}로 적는다).
     */
    boolean cancelRequested();
}
