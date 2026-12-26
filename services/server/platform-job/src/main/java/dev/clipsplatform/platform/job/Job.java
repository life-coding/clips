package dev.clipsplatform.platform.job;

import java.time.Instant;
import java.util.Optional;

/**
 * 작업 하나 (ADR-0007 §결정 1).
 *
 * <p>불변이다. 상태가 바뀌면 새 값을 읽는다 — 화면이 들고 있는 값이 조용히 바뀌면 "방금 봤을 때는 도는 중이었는데"가 된다.
 *
 * @param id 작업 ID
 * @param tenantId 테넌트 (ADR-0002, 온프레미스 0)
 * @param kind 작업 종류. {@code <도메인>.<동작>}
 * @param state 상태
 * @param progress 진행률. 아직 없으면 빈 값
 * @param createdBy 만든 주체 ID
 * @param createdAt 만든 시각
 * @param startedAt 실행을 시작한 시각
 * @param finishedAt 끝난 시각
 * @param attempt 몇 번째 실행인가. <b>1보다 크면 앞선 시도가 끊겼다</b>(재시작 복구)
 * @param error 실패 이유
 * @param resultJson 결과(JSON 문자열). 모양은 작업 종류마다 다르다
 * @param cancelRequested 취소를 요청받았나
 */
public record Job(
        String id,
        long tenantId,
        String kind,
        JobState state,
        Optional<JobProgress> progress,
        String createdBy,
        Instant createdAt,
        Optional<Instant> startedAt,
        Optional<Instant> finishedAt,
        int attempt,
        Optional<JobError> error,
        Optional<String> resultJson,
        boolean cancelRequested) {

    /**
     * 실패 이유.
     *
     * @param code 기계가 보는 이유. {@code Problem.code}와 같은 형식이다
     * @param message 사람이 보는 이유. <b>비밀정보를 담지 않는다</b>(AGENTS.md §8)
     */
    public record JobError(String code, String message) {

        public JobError {
            if (code == null || code.isBlank()) {
                throw new IllegalArgumentException("실패 이유에는 code가 있어야 한다");
            }
            if (message == null) {
                throw new IllegalArgumentException("message는 null일 수 없다");
            }
        }
    }

    public Job {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("작업 ID가 비었다");
        }
        if (kind == null || !KIND.matcher(kind).matches()) {
            throw new IllegalArgumentException("작업 종류가 <도메인>.<동작> 형식이 아니다: " + kind);
        }
        if (state == null || createdBy == null || createdAt == null) {
            throw new IllegalArgumentException("state·createdBy·createdAt은 null일 수 없다");
        }
        if (progress == null || startedAt == null || finishedAt == null || error == null || resultJson == null) {
            throw new IllegalArgumentException("Optional 칸은 null이 아니라 빈 값이어야 한다");
        }
        if (state.finished() != finishedAt.isPresent()) {
            // DB의 job_finished_consistent와 같은 규칙이다. 여기서도 막는 이유: 화면이 영원히 도는 작업을 그리지 않게.
            throw new IllegalArgumentException("끝난 상태(" + state.wire() + ")와 끝난 시각이 어긋난다");
        }
    }

    /** 작업 종류 문자열로 맞는가(jobs.yaml {@code JobKind} — 64자 이하, {@code <도메인>.<동작>}). 질의 값 검사에 쓴다. */
    public static boolean isKind(String kind) {
        return kind != null && kind.length() <= 64 && KIND.matcher(kind).matches();
    }

    /** jobs.yaml {@code JobKind}와 같은 무늬. */
    private static final java.util.regex.Pattern KIND =
            java.util.regex.Pattern.compile("^[a-z][a-z0-9]*(\\.[a-z][a-z0-9]*)+$");
}
