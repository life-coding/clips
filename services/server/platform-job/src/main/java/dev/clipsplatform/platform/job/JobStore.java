package dev.clipsplatform.platform.job;

// platform 스키마의 SQL. 값은 모두 바인딩하고 SQL 조각은 이 파일의 상수뿐이다(docs/coding-rules.md §3.2).
// 트랜잭션 경계는 부르는 쪽(JobService, JobExecutor)이 정한다.

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/** SQL 모음. 상태가 없고 스레드 안전하다(연결은 호출자가 준다). */
final class JobStore {

    private static final String COLUMNS = "id, tenant_id, kind, state, params, result, created_by, created_at,"
            + " started_at, finished_at, progress_done, progress_total, progress_unit, attempt, max_attempts,"
            + " lease_until, lease_owner, cancel_requested, error_code, error_message, idempotency_key";

    private JobStore() {
    }

    static void insert(Connection tx, String id, long tenantId, String kind, String paramsJson, String createdBy,
            int maxAttempts, JobProgress.Unit unit, String idempotencyKey) throws SQLException {
        String sql = "INSERT INTO platform.job (id, tenant_id, kind, state, params, created_by, max_attempts,"
                + " progress_unit, idempotency_key) VALUES (?, ?, ?, 'pending', ?::jsonb, ?, ?, ?, ?)";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setString(1, id);
            statement.setLong(2, tenantId);
            statement.setString(3, kind);
            statement.setString(4, paramsJson);
            statement.setString(5, createdBy);
            statement.setInt(6, maxAttempts);
            statement.setString(7, unit.wire());
            if (idempotencyKey == null) {
                statement.setNull(8, Types.VARCHAR);
            } else {
                statement.setString(8, idempotencyKey);
            }
            statement.executeUpdate();
        }
    }

    /** 멱등 키로 이미 있는 작업을 찾는다. 같은 키로 두 번 요청하면 작업이 하나만 생긴다(ADR-0007 §결정 4). */
    static Optional<Job> findByIdempotencyKey(Connection tx, long tenantId, String kind, String key)
            throws SQLException {
        String sql = "SELECT " + COLUMNS + " FROM platform.job"
                + " WHERE tenant_id = ? AND kind = ? AND idempotency_key = ?";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setLong(1, tenantId);
            statement.setString(2, kind);
            statement.setString(3, key);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(read(rows)) : Optional.empty();
            }
        }
    }

    static Optional<Job> find(Connection tx, long tenantId, String id) throws SQLException {
        String sql = "SELECT " + COLUMNS + " FROM platform.job WHERE tenant_id = ? AND id = ?";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setLong(1, tenantId);
            statement.setString(2, id);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(read(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 집어 갈 작업 하나를 잠그고 {@code running}으로 바꾼다 (ADR-0007 §결정 2·3).
     *
     * <p>두 가지를 함께 집는다.
     * <ul>
     *   <li>{@code pending} — 새 작업
     *   <li>임대가 만료된 {@code running} — <b>재시작 복구</b>다. 서버가 죽어 임대를 갱신하지 못한 작업을 다른
     *       실행기가 이어받는다. 이것이 없으면 죽은 서버가 들고 있던 작업이 영원히 도는 상태로 남는다
     * </ul>
     *
     * <p>{@code FOR UPDATE SKIP LOCKED}라서 server가 여러 대여도 같은 행을 둘이 집어 가지 않는다.
     * {@code max_attempts}를 넘긴 것은 집지 않는다 — 계속 깨지는 작업이 큐를 돌며 자원을 먹는 것을 막는다.
     *
     * @param kinds 이 실행기가 맡는 종류. 비면 아무것도 집지 않는다
     * @param owner 임대 주인(실행기 식별자). 누가 들고 있는지 운영자가 봐야 한다
     * @param leaseSeconds 임대 길이
     */
    static Optional<Job> claim(Connection tx, List<String> kinds, String owner, int leaseSeconds)
            throws SQLException {
        if (kinds.isEmpty()) {
            return Optional.empty();
        }
        // SQL 문자열을 상수로 둔다. 자리표시자를 개수만큼 이어 붙이면 값은 바인딩해도 SQL이 가변 문자열이 되어
        // 정적 분석이 주입 위험을 증명하지 못한다(SpotBugs SQL_PREPARED_STATEMENT_GENERATED_FROM_NONCONSTANT_STRING).
        // device-registry가 쓰는 방식과 같다 — 배열 하나를 바인딩한다.
        String select = "SELECT id FROM platform.job"
                + " WHERE kind = ANY(?)"
                + "   AND attempt < max_attempts"
                + "   AND (state = 'pending' OR (state = 'running' AND lease_until < now()))"
                + " ORDER BY created_at"
                + " LIMIT 1 FOR UPDATE SKIP LOCKED";
        String id;
        try (PreparedStatement statement = tx.prepareStatement(select)) {
            statement.setArray(1, tx.createArrayOf("text", kinds.toArray(new String[0])));
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                id = rows.getString(1);
            }
        }

        String update = "UPDATE platform.job SET state = 'running', attempt = attempt + 1,"
                + " started_at = coalesce(started_at, now()),"
                + " lease_until = now() + make_interval(secs => ?), lease_owner = ?"
                + " WHERE id = ? RETURNING " + COLUMNS;
        try (PreparedStatement statement = tx.prepareStatement(update)) {
            statement.setInt(1, leaseSeconds);
            statement.setString(2, owner);
            statement.setString(3, id);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(read(rows)) : Optional.empty();
            }
        }
    }

    /** 임대를 늘린다. 오래 도는 작업이 남에게 뺏기지 않게 핸들러가 도는 동안 주기적으로 부른다. */
    static boolean renewLease(Connection tx, String id, String owner, int leaseSeconds) throws SQLException {
        String sql = "UPDATE platform.job SET lease_until = now() + make_interval(secs => ?)"
                + " WHERE id = ? AND lease_owner = ? AND state = 'running'";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setInt(1, leaseSeconds);
            statement.setString(2, id);
            statement.setString(3, owner);
            return statement.executeUpdate() == 1;
        }
    }

    static void updateProgress(Connection tx, String id, JobProgress progress) throws SQLException {
        String sql = "UPDATE platform.job SET progress_done = ?, progress_total = ?, progress_unit = ?"
                + " WHERE id = ? AND state = 'running'";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setLong(1, progress.done());
            if (progress.total().isPresent()) {
                statement.setLong(2, progress.total().getAsLong());
            } else {
                statement.setNull(2, Types.BIGINT);
            }
            statement.setString(3, progress.unit().wire());
            statement.setString(4, id);
            statement.executeUpdate();
        }
    }

    /**
     * 끝났다고 적는다. 끝난 시각을 함께 넣어야 표 제약({@code job_finished_consistent})을 지킨다.
     *
     * <p><b>임대를 쥔 실행기만 적는다</b>({@code lease_owner}·{@code running} 조건). 임대를 잃은 늦은 실행이 다른 실행기가 이어받아
     * 낸 결과를 덮어쓰지 않게 하기 위해서다.
     *
     * @param owner 임대 주인(이 실행기)
     * @return 적었나. 거짓이면 임대를 잃었다
     */
    static boolean finish(Connection tx, String id, String owner, JobState state, String resultJson, String errorCode,
            String errorMessage) throws SQLException {
        String sql = "UPDATE platform.job SET state = ?, finished_at = now(), lease_until = NULL, lease_owner = NULL,"
                + " result = ?::jsonb, error_code = ?, error_message = ?"
                + " WHERE id = ? AND lease_owner = ? AND state = 'running'";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setString(1, state.wire());
            setNullable(statement, 2, resultJson);
            setNullable(statement, 3, errorCode);
            setNullable(statement, 4, errorMessage);
            statement.setString(5, id);
            statement.setString(6, owner);
            return statement.executeUpdate() == 1;
        }
    }

    /**
     * 다시 큐에 넣는다. 실패했지만 시도가 남았을 때 쓴다.
     *
     * <p>임대를 비우는 것이 핵심이다 — 비우지 않으면 임대가 끝날 때까지 아무도 못 집는다. {@link #finish}처럼 임대를 쥔
     * 실행기만 되돌린다.
     *
     * @return 되돌렸나. 거짓이면 임대를 잃었다
     */
    static boolean requeue(Connection tx, String id, String owner, String errorCode, String errorMessage)
            throws SQLException {
        String sql = "UPDATE platform.job SET state = 'pending', lease_until = NULL, lease_owner = NULL,"
                + " error_code = ?, error_message = ? WHERE id = ? AND lease_owner = ? AND state = 'running'";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            setNullable(statement, 1, errorCode);
            setNullable(statement, 2, errorMessage);
            statement.setString(3, id);
            statement.setString(4, owner);
            return statement.executeUpdate() == 1;
        }
    }

    /**
     * 집었지만 돌리지 못한 작업을 돌려준다(종류별 동시 상한이 그 사이 찼다). 시도를 되돌린다 — 돌지 않았는데 시도를 세면
     * 마지막 시도가 돌기도 전에 시도를 다 쓴 것으로 마감된다({@link #failExhausted}).
     *
     * @return 돌려줬나. 거짓이면 임대를 잃었다
     */
    static boolean release(Connection tx, String id, String owner) throws SQLException {
        String sql = "UPDATE platform.job SET state = 'pending', lease_until = NULL, lease_owner = NULL,"
                + " attempt = greatest(attempt - 1, 0) WHERE id = ? AND lease_owner = ? AND state = 'running'";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setString(1, id);
            statement.setString(2, owner);
            return statement.executeUpdate() == 1;
        }
    }

    /**
     * 시도를 다 쓴 채 멈춘 작업을 실패로 마감한다.
     *
     * <p>{@link #claim}은 시도가 남은 것만 집는다. 그래서 <b>마지막 시도 중에</b> 실행기가 죽거나(임대 만료) 끊겨 큐로 돌아간
     * 작업은 다시 집히지도 끝나지도 않아 영원히 도는 중·기다리는 중으로 남는다 — 같은 종류를 "하나만"으로 막는 곳(감사 무결성
     * 검사)은 계속 409를 낸다. 집기 전에 이것들을 먼저 끝낸다.
     *
     * @return 마감한 작업(감사 "끝남"을 남기려고 돌려준다)
     */
    static List<Job> failExhausted(Connection tx) throws SQLException {
        String sql = "UPDATE platform.job SET state = 'failed', finished_at = now(), lease_until = NULL,"
                + " lease_owner = NULL, error_code = 'platform.job.attempts-exhausted',"
                + " error_message = '시도를 다 썼는데 마지막 실행이 끝나지 못했다(서버 재시작 등)'"
                + " WHERE attempt >= max_attempts"
                + "   AND (state = 'pending' OR (state = 'running' AND lease_until < now()))"
                + " RETURNING " + COLUMNS;
        List<Job> failed = new ArrayList<>();
        try (PreparedStatement statement = tx.prepareStatement(sql); ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                failed.add(read(rows));
            }
        }
        return failed;
    }

    /**
     * 취소를 요청한다.
     *
     * <p>{@code pending}이면 바로 {@code cancelled}가 된다 — 아직 아무도 안 들고 있으니 즉시 끝낼 수 있다.
     * {@code running}이면 깃발만 세운다. 핸들러가 {@link JobContext#cancelRequested}를 보고 멈춰야 한다.
     *
     * @return 요청을 받았나. 이미 끝난 작업이면 거짓
     */
    static boolean requestCancel(Connection tx, long tenantId, String id) throws SQLException {
        String sql = "UPDATE platform.job SET cancel_requested = true,"
                + " state = CASE WHEN state = 'pending' THEN 'cancelled' ELSE state END,"
                + " finished_at = CASE WHEN state = 'pending' THEN now() ELSE finished_at END,"
                + " lease_until = CASE WHEN state = 'pending' THEN NULL ELSE lease_until END"
                + " WHERE tenant_id = ? AND id = ? AND state IN ('pending', 'running')";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setLong(1, tenantId);
            statement.setString(2, id);
            return statement.executeUpdate() == 1;
        }
    }

    static boolean cancelRequested(Connection tx, String id) throws SQLException {
        try (PreparedStatement statement =
                tx.prepareStatement("SELECT cancel_requested FROM platform.job WHERE id = ?")) {
            statement.setString(1, id);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() && rows.getBoolean(1);
            }
        }
    }

    /**
     * 최근 순 목록. 커서는 {@code created_at}과 {@code id}를 함께 본다(같은 시각이 여럿일 수 있다).
     *
     * @param createdBy 만든 주체로 거르기. {@code null}이면 전부
     */
    static List<Job> list(Connection tx, long tenantId, String createdBy, String kind, List<JobState> states,
            int limit) throws SQLException {
        // SQL이 상수다. 거르개를 켜고 끄는 것은 문자열을 잇는 대신 **값으로** 한다 —
        // `? IS NULL OR 칸 = ?` 꼴이면 거르개가 없을 때 조건이 통째로 참이 된다.
        // 조립식보다 읽기는 조금 어렵지만, 가변 SQL이 코드 경로에서 아예 사라진다.
        String sql = "SELECT " + COLUMNS + " FROM platform.job"
                + " WHERE tenant_id = ?"
                + "   AND (?::text IS NULL OR created_by = ?)"
                + "   AND (?::text IS NULL OR kind = ?)"
                + "   AND (cardinality(?::text[]) = 0 OR state = ANY(?))"
                + " ORDER BY created_at DESC, id DESC LIMIT ?";
        String[] wanted = states.stream().map(JobState::wire).toArray(String[]::new);
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setLong(1, tenantId);
            setNullable(statement, 2, createdBy);
            setNullable(statement, 3, createdBy);
            setNullable(statement, 4, kind);
            setNullable(statement, 5, kind);
            java.sql.Array stateArray = tx.createArrayOf("text", wanted);
            statement.setArray(6, stateArray);
            statement.setArray(7, stateArray);
            statement.setInt(8, limit);
            List<Job> jobs = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    jobs.add(read(rows));
                }
            }
            return jobs;
        }
    }

    /**
     * 뜰 때 임대가 만료된 {@code running}을 {@code pending}으로 되돌린다 (ADR-0007 §결정 4).
     *
     * <p>{@link #claim}도 같은 조건을 집지만, 이것을 따로 두는 이유는 <b>화면 때문</b>이다. 복구하지 않으면
     * 죽은 서버가 들고 있던 작업이 집어 갈 때까지 "실행 중"으로 보인다 — 운영자가 도는 줄 안다.
     *
     * @return 되돌린 개수
     */
    static int recoverExpiredLeases(Connection tx) throws SQLException {
        String sql = "UPDATE platform.job SET state = 'pending', lease_until = NULL, lease_owner = NULL"
                + " WHERE state = 'running' AND lease_until < now()";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            return statement.executeUpdate();
        }
    }

    /**
     * 보관 기간이 지난 끝난 작업을 지운다 (ADR-0010 §2 — PostgreSQL에 이력을 쌓지 않는다).
     *
     * @return 지운 개수
     */
    static int deleteFinishedBefore(Connection tx, Instant cutoff) throws SQLException {
        String sql = "DELETE FROM platform.job WHERE finished_at IS NOT NULL AND finished_at < ?";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setObject(1, OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC));
            return statement.executeUpdate();
        }
    }

    private static void setNullable(PreparedStatement statement, int index, String value) throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.VARCHAR);
        } else {
            statement.setString(index, value);
        }
    }

    private static Job read(ResultSet rows) throws SQLException {
        JobState state = JobState.of(rows.getString("state"));
        long done = rows.getLong("progress_done");
        long total = rows.getLong("progress_total");
        boolean totalKnown = !rows.wasNull();
        JobProgress progress = new JobProgress(done,
                totalKnown ? OptionalLong.of(total) : OptionalLong.empty(),
                JobProgress.Unit.of(rows.getString("progress_unit")));

        String errorCode = rows.getString("error_code");
        Optional<Job.JobError> error = errorCode == null
                ? Optional.empty()
                : Optional.of(new Job.JobError(errorCode,
                        Optional.ofNullable(rows.getString("error_message")).orElse("")));

        return new Job(
                rows.getString("id"),
                rows.getLong("tenant_id"),
                rows.getString("kind"),
                state,
                Optional.of(progress),
                rows.getString("created_by"),
                instant(rows, "created_at").orElseThrow(),
                instant(rows, "started_at"),
                instant(rows, "finished_at"),
                rows.getInt("attempt"),
                error,
                Optional.ofNullable(rows.getString("result")),
                rows.getBoolean("cancel_requested"));
    }

    private static Optional<Instant> instant(ResultSet rows, String column) throws SQLException {
        OffsetDateTime value = rows.getObject(column, OffsetDateTime.class);
        return Optional.ofNullable(value).map(OffsetDateTime::toInstant);
    }
}
