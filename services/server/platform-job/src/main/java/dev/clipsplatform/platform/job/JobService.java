package dev.clipsplatform.platform.job;

// 작업을 만들고 보고 취소하는 입구 (ADR-0007). HTTP·JSON을 모른다 — 요청 모양은 위 계층이 이 모듈의 값으로 바꿔 넘긴다.

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * 작업 저장소의 입구.
 *
 * <p>스레드 안전하다. 트랜잭션은 이 클래스가 연다 — 부르는 쪽이 연결을 들고 다니지 않게 하기 위해서다.
 * 예외는 {@link #create}의 감사 기록으로, 작업 생성과 같은 트랜잭션에서 일어난다(ADR-0006 §결정 3).
 */
public final class JobService {

    private final DataSource dataSource;
    private final JobAuditSink audit;
    private final SecureRandom random = new SecureRandom();

    /**
     * @param dataSource platform 스키마가 있는 DB. 마이그레이션은 {@link JobSchema#migrate}로 먼저 한다
     * @param audit 감사 기록 자리. {@code platform-audit}이 없으면 {@link JobAuditSink#none()}
     */
    @SuppressWarnings("PMD.ConstructorArgumentsChecks")
    public JobService(DataSource dataSource, JobAuditSink audit) {
        this.dataSource = java.util.Objects.requireNonNull(dataSource, "dataSource");
        this.audit = java.util.Objects.requireNonNull(audit, "audit");
    }

    /** 작업 하나를 만들 때 주는 값. */
    public record NewJob(
            long tenantId,
            String kind,
            String paramsJson,
            String createdBy,
            JobProgress.Unit progressUnit,
            Optional<String> idempotencyKey,
            int maxAttempts) {

        public NewJob {
            if (kind == null || kind.isBlank()) {
                throw new IllegalArgumentException("작업 종류가 비었다");
            }
            if (paramsJson == null || createdBy == null || progressUnit == null || idempotencyKey == null) {
                throw new IllegalArgumentException("paramsJson·createdBy·progressUnit·idempotencyKey는 null일 수 없다");
            }
            if (maxAttempts < 1) {
                throw new IllegalArgumentException("최대 시도는 1 이상이다: " + maxAttempts);
            }
        }

        /** 재시도 3회, 진행률 단위 건수의 기본값. */
        public static NewJob of(long tenantId, String kind, String paramsJson, String createdBy) {
            return new NewJob(tenantId, kind, paramsJson, createdBy, JobProgress.Unit.ROWS, Optional.empty(), 3);
        }
    }

    /**
     * 작업을 만든다.
     *
     * <p>멱등 키를 주면 <b>같은 키로 두 번 불러도 작업이 하나만 생긴다</b>(ADR-0007 §결정 4). 두 번째 호출은
     * 먼저 만든 작업을 그대로 돌려준다 — 오류가 아니다. 화면이 단추 두 번 눌림을 막는 용도이므로, 두 번째에
     * 오류를 주면 사용자가 실패한 줄 안다.
     */
    public Job create(NewJob request) {
        return create(request, Optional.empty());
    }

    /**
     * 작업을 만든다 — 사람이 요청한 것이면 출발지 IP를 감사에 함께 남긴다.
     *
     * @param sourceIp 요청의 출발지 IP. 시스템이 만들거나 모르면 빈 값
     */
    public Job create(NewJob request, Optional<String> sourceIp) {
        JobActor actor = JobActor.isSystem(request.createdBy()) ? JobActor.system(request.createdBy())
                : JobActor.user(request.createdBy(), sourceIp);
        try (Connection tx = begin()) {
            try {
                if (request.idempotencyKey().isPresent()) {
                    Optional<Job> existing = JobStore.findByIdempotencyKey(tx, request.tenantId(), request.kind(),
                            request.idempotencyKey().get());
                    if (existing.isPresent()) {
                        tx.rollback();
                        return existing.get();
                    }
                }
                String id = newId();
                JobStore.insert(tx, id, request.tenantId(), request.kind(), request.paramsJson(),
                        request.createdBy(), request.maxAttempts(), request.progressUnit(),
                        request.idempotencyKey().orElse(null));
                Job job = JobStore.find(tx, request.tenantId(), id)
                        .orElseThrow(() -> new JobStorageException("방금 만든 작업을 읽지 못했다: " + id));
                // 같은 트랜잭션에서 감사를 남긴다 — 커밋되면 둘 다 남고, 되돌리면 둘 다 없다(ADR-0006 §결정 3).
                audit.recordCreated(tx, job, actor, request.paramsJson());
                tx.commit();
                return job;
            } catch (SQLException | RuntimeException e) {
                tx.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new JobStorageException("작업 생성", e);
        }
    }

    /** 작업 하나. 다른 테넌트의 것은 보이지 않는다(ADR-0003 §결정 5와 같은 뜻 — 범위를 조건으로 건다). */
    public Optional<Job> get(long tenantId, String id) {
        try (Connection tx = begin()) {
            Optional<Job> job = JobStore.find(tx, tenantId, id);
            tx.rollback();
            return job;
        } catch (SQLException e) {
            throw new JobStorageException("작업 조회", e);
        }
    }

    /**
     * 사람이 만든 작업 하나 — <b>만든 사람에게만</b> 보인다(jobs.yaml "권한": 같은 권한이어도 만든 사람이 맞아야 한다).
     *
     * <p>남의 작업과 시스템 작업은 없는 것과 같다 — 있는지조차 알리지 않으려고 같은 빈 값을 준다(호출자는 404로 답한다).
     *
     * @param ownerId 요청한 사람의 계정 내부 ID
     */
    public Optional<Job> getOwned(long tenantId, String id, String ownerId) {
        return get(tenantId, id).filter(job -> ownedBy(job, ownerId));
    }

    private static boolean ownedBy(Job job, String ownerId) {
        return !JobActor.isSystem(job.createdBy()) && job.createdBy().equals(ownerId);
    }

    /**
     * 최근 순 목록 — 테넌트 전체(주인을 보지 않는다). 시스템이 쓰는 자리다(주기 룰 작업이 있나, 감사 검사가 도는 중인가).
     * 사람에게 보여 줄 목록은 {@link #listOwned}다.
     *
     * @param kind 종류로 거르기. 없으면 전부
     * @param states 상태로 거르기. 비면 전부
     * @param limit 최대 개수
     */
    public List<Job> list(long tenantId, Optional<String> kind, List<JobState> states, int limit) {
        return list(tenantId, Optional.empty(), kind, states, limit);
    }

    /**
     * 한 사람이 만든 작업의 최근 순 목록. 화면의 작업 목록은 이것을 쓴다 — 남의 작업·시스템 작업이 보이지 않는다.
     *
     * @param ownerId 요청한 사람의 계정 내부 ID. 시스템 주체 ID면 빈 목록이다
     */
    public List<Job> listOwned(long tenantId, String ownerId, Optional<String> kind, List<JobState> states,
            int limit) {
        if (JobActor.isSystem(ownerId)) {
            return List.of();
        }
        return list(tenantId, Optional.of(ownerId), kind, states, limit);
    }

    private List<Job> list(long tenantId, Optional<String> createdBy, Optional<String> kind, List<JobState> states,
            int limit) {
        if (limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("limit은 1~1000이다: " + limit);
        }
        try (Connection tx = begin()) {
            List<Job> jobs = JobStore.list(tx, tenantId, createdBy.orElse(null), kind.orElse(null), states, limit);
            tx.rollback();
            return jobs;
        } catch (SQLException e) {
            throw new JobStorageException("작업 목록", e);
        }
    }

    /**
     * 취소를 요청한다.
     *
     * <p>{@code pending}이면 바로 끝난다. {@code running}이면 깃발을 세우고 핸들러가 멈출 때까지 기다린다 —
     * 그래서 돌려주는 작업의 상태가 아직 {@code running}일 수 있다.
     *
     * <p>취소는 <b>되돌리기가 아니다.</b> 이미 만든 결과 파일은 지워지지 않고 보관 기간대로 사라진다.
     *
     * <p>주인을 보지 않는다 — 사람의 요청이면 부르는 쪽이 {@link #getOwned}로 먼저 거른다. 여기는 시스템 정리(끊긴 보고서
     * 작업)도 쓴다.
     *
     * @param by 취소한 주체. 감사에 이 주체가 남는다(만든 사람이 아니다)
     * @return 취소를 접수한 작업. 없거나 이미 끝났으면 빈 값
     */
    public Optional<Job> cancel(long tenantId, String id, JobActor by) {
        java.util.Objects.requireNonNull(by, "by");
        try (Connection tx = begin()) {
            try {
                if (!JobStore.requestCancel(tx, tenantId, id)) {
                    tx.rollback();
                    return Optional.empty();
                }
                Job job = JobStore.find(tx, tenantId, id)
                        .orElseThrow(() -> new JobStorageException("취소한 작업을 읽지 못했다: " + id));
                audit.record(tx, JobAuditSink.Event.CANCELLED, job, by);
                tx.commit();
                return Optional.of(job);
            } catch (SQLException | RuntimeException e) {
                tx.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new JobStorageException("작업 취소", e);
        }
    }

    /**
     * 임대가 만료된 {@code running}을 {@code pending}으로 되돌린다. <b>뜰 때 한 번 부른다</b>(ADR-0007 §결정 4).
     * 시도를 다 쓴 작업은 되돌리지 않고 실패로 마감한다.
     *
     * @return 되돌린 개수
     */
    public int recoverAfterRestart() {
        try (Connection tx = begin()) {
            try {
                // 마지막 시도 중에 끊긴 작업은 되살려도 다시 집히지 않는다 — 실패로 마감한다(JobStore.failExhausted).
                for (Job exhausted : JobStore.failExhausted(tx)) {
                    audit.record(tx, JobAuditSink.Event.FINISHED, exhausted, JobActor.ofCreator(exhausted.createdBy()));
                }
                int recovered = JobStore.recoverExpiredLeases(tx);
                tx.commit();
                return recovered;
            } catch (SQLException | RuntimeException e) {
                tx.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new JobStorageException("재시작 복구", e);
        }
    }

    /**
     * 보관 기간이 지난 끝난 작업을 지운다 (ADR-0010 §2 — PostgreSQL에 이력을 쌓지 않는다).
     *
     * <p>작업 기록이 사라져도 <b>무엇을 했는지는 감사 이벤트에 남는다</b>(ADR-0006). 여기는 현재 상태만 둔다.
     *
     * @return 지운 개수
     */
    public int purgeFinished(Duration keep) {
        try (Connection tx = begin()) {
            int deleted = JobStore.deleteFinishedBefore(tx, Instant.now().minus(keep));
            tx.commit();
            return deleted;
        } catch (SQLException e) {
            throw new JobStorageException("끝난 작업 정리", e);
        }
    }

    /** 실행기가 쓰는 저장소 접근. 같은 모듈 안이라 공개하지 않는다. */
    Connection begin() throws SQLException {
        Connection tx = dataSource.getConnection();
        tx.setAutoCommit(false);
        return tx;
    }

    JobAuditSink audit() {
        return audit;
    }

    /**
     * 작업 ID.
     *
     * <p>왜 순번이 아닌가: 작업 ID는 URL에 실리고(`/api/v1/jobs/{jobId}`) 남의 작업 번호를 추측할 수 있으면
     * 남의 결과 파일을 찔러 볼 수 있다. 권한으로도 막지만 추측 자체를 어렵게 둔다(docs/coding-rules.md).
     */
    private String newId() {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
