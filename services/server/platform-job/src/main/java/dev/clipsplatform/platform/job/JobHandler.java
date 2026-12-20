package dev.clipsplatform.platform.job;

/**
 * 작업 한 종류를 실제로 하는 것.
 *
 * <p><b>platform-job은 작업 종류의 의미를 모른다.</b> 내보내기가 무엇인지, 보고서가 무엇인지 모른다 —
 * 종류별 구현이 등록하고 프레임워크는 꺼내서 부르기만 한다. ADR-0003 §4가 권한 매니페스트에 쓴 것과 같은 발상이다
 * (플랫폼 공통 모듈은 도메인의 뜻을 모르고, 제품이 등록한다).
 *
 * <p>계층 방향도 이것으로 지켜진다 — 내보내기 핸들러는 {@code data-*}나 {@code app-*}에 살고 아래 계층인
 * platform을 본다. 반대로 platform이 위를 보면 ArchUnit이 막는다(ADR-0001).
 *
 * <h2>다시 실행될 수 있다</h2>
 *
 * 서버가 죽었다 살아나면 임대가 만료된 {@code running} 작업은 다시 집어 간다(ADR-0007 §결정 4).
 * 그래서 {@link #run}은 <b>같은 작업에 두 번 불릴 수 있다.</b> 중간 산출물(파일 등)을 덮어쓰거나 지우고
 * 다시 시작할 수 있어야 한다.
 */
public interface JobHandler {

    /**
     * 이 핸들러가 맡는 종류. {@code <도메인>.<동작>} 형식이다.
     *
     * <p>같은 종류를 두 핸들러가 맡으면 등록이 실패한다 — 조용히 하나를 이기게 두면 어느 쪽이 돌았는지 알 수 없다.
     */
    String kind();

    /**
     * 작업을 한다.
     *
     * <p>오래 걸리는 동안 {@link JobContext#reportProgress}로 진행률을 알리고,
     * {@link JobContext#cancelRequested}를 주기적으로 본다. 취소를 보지 않으면 취소가 먹지 않는다.
     *
     * @param context 이 실행의 사정(작업 값, 진행률 보고, 취소 확인)
     * @return 결과. {@link JobOutcome#partial}이면 상태가 {@code partially_succeeded}가 된다
     * @throws Exception 실패. 프레임워크가 잡아 {@code failed}로 적고 재시도 정책을 본다
     */
    JobOutcome run(JobContext context) throws Exception;
}
