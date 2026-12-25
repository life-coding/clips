package dev.clipsplatform.app.visibility.report;

// 보고서 예약·이력 저장 (visibility.report_schedule·report_run, V1__report.sql). SQL은 값 바인딩만 쓴다(coding-rules §3.2 —
// 문자열 결합으로 SQL을 만들지 않는다). 모든 질의가 tenant_id로 거른다(ADR-0002) — 작업 핸들러만 실행 ID로 읽고, 그 ID는 server가 만든 것이다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.platform.scheduler.Cadence;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;

/** 저장소. 스레드 안전하다(요청마다 연결 하나). */
final class ReportStore {

    /** 실행 상태(reports.yaml RunState). */
    static final String PENDING = "pending";
    static final String RUNNING = "running";
    static final String SUCCEEDED = "succeeded";
    static final String PARTIAL = "partially_succeeded";
    static final String FAILED = "failed";
    static final String SKIPPED = "skipped";

    /** 실행을 만든 것(reports.yaml trigger.kind). */
    static final String MANUAL = "manual";
    static final String SCHEDULE = "schedule";
    static final String TEST = "test";
    static final String RETRY = "retry";

    /** 예약 목록 상한(reports.yaml ReportScheduleListResponse.maxItems). */
    static final int MAX_SCHEDULES = 256;

    private final DataSource dataSource;
    private final SecureRandom random = new SecureRandom();

    ReportStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** server가 만드는 ID: 128비트 난수 16진수(파일 이름에도 쓴다 — 경로 문자가 없다, RP-N5). */
    String newId() {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    // ------------------------------------------------------------------ 값

    record Schedule(String id, long tenantId, String name, String templateId, List<String> disabledItems,
            Cadence cadence, List<String> formats, String channelId, List<String> recipients, boolean enabled,
            String ownerId, Optional<String> ownerName, Optional<String> ownerEmail, Optional<Instant> nextRunAt,
            Optional<String> lastRunId, Instant createdAt, Instant updatedAt) {

        Schedule {
            disabledItems = List.copyOf(disabledItems);
            formats = List.copyOf(formats);
            recipients = List.copyOf(recipients);
        }
    }

    record ItemError(String widgetId, String title, String reason) {
    }

    /**
     * 파일 하나.
     *
     * @param deletedAt 지운 시각(보관 기간·영역 상한). 남아 있으면 빈 값
     */
    record FileRef(String format, long sizeBytes, String sha256, Optional<Instant> deletedAt) {
    }

    /**
     * 받는 사람 한 명의 발송 결과.
     *
     * @param batch 같은 발송 묶음(실행 처음 발송은 {@code initial}, 다시 보내기는 그 작업 ID). 작업이 다시 돌아도 넘긴 묶음은 다시
     *     보내지 않는다(RP-N8). API에는 내지 않는다
     */
    record DeliveryRecord(String batch, String recipient, String result, Optional<String> category, boolean attached,
            int attempts, Instant at) {
    }

    record Run(String id, long tenantId, String templateId, String templateTitle, String templateVersion, Instant from,
            Instant to, Instant compareFrom, Instant compareTo, String timeZone, List<String> disabledItems,
            List<String> formats, String triggerKind, Optional<String> scheduleId, Optional<String> userId,
            Optional<String> retryOf, Optional<String> channelId, List<String> recipients, Optional<String> jobId,
            String state, Optional<String> reason, List<ItemError> itemErrors, int attempts, Optional<Instant> retryAt,
            Instant createdAt, Optional<Instant> startedAt, Optional<Instant> finishedAt, Optional<Long> elapsedMs,
            List<FileRef> files, List<DeliveryRecord> deliveries, Optional<String> slotKey) {

        Run {
            disabledItems = List.copyOf(disabledItems);
            formats = List.copyOf(formats);
            recipients = List.copyOf(recipients);
            itemErrors = List.copyOf(itemErrors);
            files = List.copyOf(files);
            deliveries = List.copyOf(deliveries);
        }

        /** 메일을 보내는 실행인가(채널·받는 사람이 있다). */
        boolean sendsMail() {
            return channelId.isPresent() && !recipients.isEmpty();
        }

        Optional<FileRef> file(String format) {
            return files.stream().filter(file -> file.format().equals(format)).findFirst();
        }
    }

    // ------------------------------------------------------------------ 트랜잭션

    /** 트랜잭션 하나로 한다. 예외면 되돌린다. */
    @FunctionalInterface
    interface Work<T> {
        T run(Connection tx) throws SQLException;
    }

    <T> T inTransaction(String doing, Work<T> work) {
        try (Connection tx = dataSource.getConnection()) {
            tx.setAutoCommit(false);
            try {
                T result = work.run(tx);
                tx.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                tx.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new ReportStorageException(doing, e);
        }
    }

    // ------------------------------------------------------------------ 예약

    void insertSchedule(Connection tx, Schedule schedule) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("INSERT INTO visibility.report_schedule (id, tenant_id, name,"
                + " template_id, disabled_items, cadence, formats, channel_id, recipients, enabled, owner_id, owner_name,"
                + " owner_email, next_run_at, last_run_id, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            int i = bindSchedule(statement, schedule);
            statement.setTimestamp(i++, Timestamp.from(schedule.createdAt()));
            statement.setTimestamp(i, Timestamp.from(schedule.updatedAt()));
            statement.executeUpdate();
        }
    }

    void updateSchedule(Connection tx, Schedule schedule) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("UPDATE visibility.report_schedule SET id = ?, tenant_id = ?,"
                + " name = ?, template_id = ?, disabled_items = ?::jsonb, cadence = ?::jsonb, formats = ?::jsonb,"
                + " channel_id = ?, recipients = ?::jsonb, enabled = ?, owner_id = ?, owner_name = ?, owner_email = ?,"
                + " next_run_at = ?, last_run_id = ?, updated_at = ? WHERE tenant_id = ? AND id = ?")) {
            int i = bindSchedule(statement, schedule);
            statement.setTimestamp(i++, Timestamp.from(schedule.updatedAt()));
            statement.setLong(i++, schedule.tenantId());
            statement.setString(i, schedule.id());
            statement.executeUpdate();
        }
    }

    private static int bindSchedule(PreparedStatement statement, Schedule schedule) throws SQLException {
        int i = 1;
        statement.setString(i++, schedule.id());
        statement.setLong(i++, schedule.tenantId());
        statement.setString(i++, schedule.name());
        statement.setString(i++, schedule.templateId());
        statement.setString(i++, Js.strings(schedule.disabledItems()).toJson());
        statement.setString(i++, cadenceJson(schedule.cadence()).toJson());
        statement.setString(i++, Js.strings(schedule.formats()).toJson());
        statement.setString(i++, schedule.channelId());
        statement.setString(i++, Js.strings(schedule.recipients()).toJson());
        statement.setBoolean(i++, schedule.enabled());
        statement.setString(i++, schedule.ownerId());
        setText(statement, i++, schedule.ownerName());
        setText(statement, i++, schedule.ownerEmail());
        setTime(statement, i++, schedule.nextRunAt());
        setText(statement, i++, schedule.lastRunId());
        return i;
    }

    boolean deleteSchedule(Connection tx, long tenantId, String id) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "DELETE FROM visibility.report_schedule WHERE tenant_id = ? AND id = ?")) {
            statement.setLong(1, tenantId);
            statement.setString(2, id);
            return statement.executeUpdate() == 1;
        }
    }

    Optional<Schedule> findSchedule(Connection tx, long tenantId, String id, boolean forUpdate) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT * FROM visibility.report_schedule"
                + " WHERE tenant_id = ? AND id = ?" + (forUpdate ? " FOR UPDATE" : ""))) {
            statement.setLong(1, tenantId);
            statement.setString(2, id);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(schedule(rows)) : Optional.empty();
            }
        }
    }

    Optional<Schedule> findSchedule(long tenantId, String id) {
        return inTransaction("보고서 예약 조회", tx -> findSchedule(tx, tenantId, id, false));
    }

    List<Schedule> listSchedules(long tenantId) {
        return inTransaction("보고서 예약 목록", tx -> {
            List<Schedule> out = new ArrayList<>();
            try (PreparedStatement statement = tx.prepareStatement("SELECT * FROM visibility.report_schedule"
                    + " WHERE tenant_id = ? ORDER BY name, id LIMIT ?")) {
                statement.setLong(1, tenantId);
                statement.setInt(2, MAX_SCHEDULES);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        out.add(schedule(rows));
                    }
                }
            }
            return out;
        });
    }

    int countSchedules(Connection tx, long tenantId) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT count(*) FROM visibility.report_schedule WHERE tenant_id = ?")) {
            statement.setLong(1, tenantId);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    /**
     * 때가 된 켜진 예약을 잠근다(여러 server가 같은 예약을 동시에 집지 않게 SKIP LOCKED). 트랜잭션 안에서 부른다.
     *
     * @param limit 한 번에 집는 상한(깨우기 하나가 끝없이 돌지 않게)
     */
    List<Schedule> lockDueSchedules(Connection tx, Instant now, int limit) throws SQLException {
        List<Schedule> out = new ArrayList<>();
        try (PreparedStatement statement = tx.prepareStatement("SELECT * FROM visibility.report_schedule"
                + " WHERE enabled AND next_run_at <= ? ORDER BY next_run_at LIMIT ? FOR UPDATE SKIP LOCKED")) {
            statement.setTimestamp(1, Timestamp.from(now));
            statement.setInt(2, limit);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    out.add(schedule(rows));
                }
            }
        }
        return out;
    }

    void advanceSchedule(Connection tx, Schedule schedule, Optional<Instant> nextRunAt, Optional<String> lastRunId)
            throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("UPDATE visibility.report_schedule SET next_run_at = ?,"
                + " last_run_id = COALESCE(?, last_run_id) WHERE tenant_id = ? AND id = ?")) {
            setTime(statement, 1, nextRunAt);
            setText(statement, 2, lastRunId);
            statement.setLong(3, schedule.tenantId());
            statement.setString(4, schedule.id());
            statement.executeUpdate();
        }
    }

    private Schedule schedule(ResultSet row) throws SQLException {
        return new Schedule(row.getString("id"), row.getLong("tenant_id"), row.getString("name"),
                row.getString("template_id"), texts(row.getString("disabled_items")), cadence(row.getString("cadence")),
                texts(row.getString("formats")), row.getString("channel_id"), texts(row.getString("recipients")),
                row.getBoolean("enabled"), row.getString("owner_id"), Optional.ofNullable(row.getString("owner_name")),
                Optional.ofNullable(row.getString("owner_email")), time(row, "next_run_at"),
                Optional.ofNullable(row.getString("last_run_id")), row.getTimestamp("created_at").toInstant(),
                row.getTimestamp("updated_at").toInstant());
    }

    // ------------------------------------------------------------------ 실행

    /**
     * 실행 한 줄을 넣는다.
     *
     * @return 넣었으면 참. 같은 예약·같은 기간 줄이 이미 있으면(멱등 키 — RP-N8) 거짓
     */
    boolean insertRun(Connection tx, Run run) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("INSERT INTO visibility.report_run (id, tenant_id,"
                + " template_id, template_title, template_version, period_from, period_to, compare_from, compare_to,"
                + " time_zone, disabled_items, formats, trigger_kind, schedule_id, user_id, retry_of, channel_id,"
                + " recipients, job_id, state, reason, item_errors, attempts, retry_at, created_at, started_at, finished_at,"
                + " elapsed_ms, files, deliveries, slot_key) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?,"
                + " ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?)"
                + " ON CONFLICT (tenant_id, schedule_id, slot_key) WHERE slot_key IS NOT NULL DO NOTHING")) {
            int i = 1;
            statement.setString(i++, run.id());
            statement.setLong(i++, run.tenantId());
            statement.setString(i++, run.templateId());
            statement.setString(i++, run.templateTitle());
            statement.setString(i++, run.templateVersion());
            statement.setTimestamp(i++, Timestamp.from(run.from()));
            statement.setTimestamp(i++, Timestamp.from(run.to()));
            statement.setTimestamp(i++, Timestamp.from(run.compareFrom()));
            statement.setTimestamp(i++, Timestamp.from(run.compareTo()));
            statement.setString(i++, run.timeZone());
            statement.setString(i++, Js.strings(run.disabledItems()).toJson());
            statement.setString(i++, Js.strings(run.formats()).toJson());
            statement.setString(i++, run.triggerKind());
            setText(statement, i++, run.scheduleId());
            setText(statement, i++, run.userId());
            setText(statement, i++, run.retryOf());
            setText(statement, i++, run.channelId());
            statement.setString(i++, run.recipients().isEmpty() ? null : Js.strings(run.recipients()).toJson());
            setText(statement, i++, run.jobId());
            statement.setString(i++, run.state());
            setText(statement, i++, run.reason());
            statement.setString(i++, itemErrorsJson(run.itemErrors()).toJson());
            statement.setInt(i++, run.attempts());
            setTime(statement, i++, run.retryAt());
            statement.setTimestamp(i++, Timestamp.from(run.createdAt()));
            setTime(statement, i++, run.startedAt());
            setTime(statement, i++, run.finishedAt());
            if (run.elapsedMs().isPresent()) {
                statement.setLong(i++, run.elapsedMs().get());
            } else {
                statement.setNull(i++, Types.BIGINT);
            }
            statement.setString(i++, filesJson(run.files()).toJson());
            statement.setString(i++, deliveriesJson(run.deliveries()).toJson());
            setText(statement, i, run.slotKey());
            return statement.executeUpdate() == 1;
        }
    }

    boolean insertRun(Run run) {
        return inTransaction("보고서 이력 넣기", tx -> insertRun(tx, run));
    }

    Optional<Run> findRun(long tenantId, String id) {
        return inTransaction("보고서 이력 조회", tx -> findRun(tx, tenantId, id, false));
    }

    Optional<Run> findRun(Connection tx, long tenantId, String id, boolean forUpdate) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT * FROM visibility.report_run"
                + " WHERE tenant_id = ? AND id = ?" + (forUpdate ? " FOR UPDATE" : ""))) {
            statement.setLong(1, tenantId);
            statement.setString(2, id);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(run(rows)) : Optional.empty();
            }
        }
    }

    /** 같은 예약·같은 기간 줄(멱등 키로 이미 만든 실행). */
    Optional<Run> findSlot(Connection tx, long tenantId, String scheduleId, String slotKey) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT * FROM visibility.report_run"
                + " WHERE tenant_id = ? AND schedule_id = ? AND slot_key = ?")) {
            statement.setLong(1, tenantId);
            statement.setString(2, scheduleId);
            statement.setString(3, slotKey);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(run(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 이력 목록(최근 것부터). 커서는 마지막 줄의 (만든 시각, ID).
     *
     * @param after 이 줄 뒤부터(커서). 처음이면 빈 값
     */
    List<Run> listRuns(long tenantId, Optional<String> scheduleId, List<String> states, Optional<Cursor> after,
            int limit) {
        return inTransaction("보고서 이력 목록", tx -> {
            StringBuilder sql = new StringBuilder("SELECT * FROM visibility.report_run WHERE tenant_id = ?");
            // 거르는 칸은 고정된 조각만 덧붙이고 값은 모두 바인딩한다(SQL 조립 금지 규칙의 허용 목록 방식).
            if (scheduleId.isPresent()) {
                sql.append(" AND schedule_id = ?");
            }
            if (!states.isEmpty()) {
                sql.append(" AND state = ANY (?)");
            }
            if (after.isPresent()) {
                sql.append(" AND (created_at, id) < (?, ?)");
            }
            sql.append(" ORDER BY created_at DESC, id DESC LIMIT ?");
            try (PreparedStatement statement = tx.prepareStatement(sql.toString())) {
                int i = 1;
                statement.setLong(i++, tenantId);
                if (scheduleId.isPresent()) {
                    statement.setString(i++, scheduleId.get());
                }
                if (!states.isEmpty()) {
                    statement.setArray(i++, tx.createArrayOf("text", states.toArray()));
                }
                if (after.isPresent()) {
                    statement.setTimestamp(i++, Timestamp.from(after.get().createdAt()));
                    statement.setString(i++, after.get().id());
                }
                statement.setInt(i, limit);
                List<Run> out = new ArrayList<>();
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        out.add(run(rows));
                    }
                }
                return out;
            }
        });
    }

    /** 이력 커서(마지막 줄). */
    record Cursor(Instant createdAt, String id) {
    }

    /** 다시 할 때가 된 실패한 예약 실행(RP-R9 5분 뒤 한 번)을 잠근다. */
    List<Run> lockRetryDue(Connection tx, Instant now, int limit) throws SQLException {
        List<Run> out = new ArrayList<>();
        try (PreparedStatement statement = tx.prepareStatement("SELECT * FROM visibility.report_run"
                + " WHERE retry_at IS NOT NULL AND retry_at <= ? AND state = 'failed' ORDER BY retry_at LIMIT ?"
                + " FOR UPDATE SKIP LOCKED")) {
            statement.setTimestamp(1, Timestamp.from(now));
            statement.setInt(2, limit);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    out.add(run(rows));
                }
            }
        }
        return out;
    }

    /** 끝나지 않은(대기·도는 중) 오래된 실행 — 끊긴 실행 후보. 오래된 것부터. */
    List<Run> unfinishedBefore(Instant createdBefore, int limit) {
        return inTransaction("보고서 끊긴 실행 찾기", tx -> {
            List<Run> out = new ArrayList<>();
            try (PreparedStatement statement = tx.prepareStatement("SELECT * FROM visibility.report_run"
                    + " WHERE state IN ('pending', 'running') AND created_at < ? ORDER BY created_at LIMIT ?")) {
                statement.setTimestamp(1, Timestamp.from(createdBefore));
                statement.setInt(2, limit);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        out.add(run(rows));
                    }
                }
            }
            return out;
        });
    }

    /** 다시 할 작업을 걸었다 — 대기로 되돌리고 다시 하기 시각을 지운다. */
    void requeue(Connection tx, Run run, String jobId) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("UPDATE visibility.report_run SET state = 'pending',"
                + " retry_at = NULL, job_id = ?, reason = NULL WHERE tenant_id = ? AND id = ?")) {
            statement.setString(1, jobId);
            statement.setLong(2, run.tenantId());
            statement.setString(3, run.id());
            statement.executeUpdate();
        }
    }

    void setJob(long tenantId, String runId, String jobId) {
        inTransaction("보고서 이력 작업 ID", tx -> {
            try (PreparedStatement statement = tx.prepareStatement(
                    "UPDATE visibility.report_run SET job_id = ? WHERE tenant_id = ? AND id = ?")) {
                statement.setString(1, jobId);
                statement.setLong(2, tenantId);
                statement.setString(3, runId);
                statement.executeUpdate();
            }
            return null;
        });
    }

    /** 시작했다. 시도 수를 하나 올린다. */
    int markRunning(long tenantId, String runId, Instant at) {
        return inTransaction("보고서 이력 시작", tx -> {
            try (PreparedStatement statement = tx.prepareStatement("UPDATE visibility.report_run SET state = 'running',"
                    + " started_at = ?, attempts = attempts + 1, reason = NULL WHERE tenant_id = ? AND id = ?"
                    + " RETURNING attempts")) {
                statement.setTimestamp(1, Timestamp.from(at));
                statement.setLong(2, tenantId);
                statement.setString(3, runId);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        throw new SQLException("보고서 이력 줄이 없다");
                    }
                    return rows.getInt(1);
                }
            }
        });
    }

    /** 생성 결과(상태·이유·항목 실패·파일·다시 하기 시각)를 적는다. */
    void finish(long tenantId, String runId, String state, Optional<String> reason, List<ItemError> itemErrors,
            List<FileRef> files, Instant finishedAt, long elapsedMs, Optional<Instant> retryAt) {
        inTransaction("보고서 이력 끝", tx -> {
            try (PreparedStatement statement = tx.prepareStatement("UPDATE visibility.report_run SET state = ?,"
                    + " reason = ?, item_errors = ?::jsonb, files = ?::jsonb, finished_at = ?, elapsed_ms = ?,"
                    + " retry_at = ? WHERE tenant_id = ? AND id = ?")) {
                statement.setString(1, state);
                setText(statement, 2, reason);
                statement.setString(3, itemErrorsJson(itemErrors).toJson());
                statement.setString(4, filesJson(files).toJson());
                statement.setTimestamp(5, Timestamp.from(finishedAt));
                statement.setLong(6, elapsedMs);
                setTime(statement, 7, retryAt);
                statement.setLong(8, tenantId);
                statement.setString(9, runId);
                statement.executeUpdate();
            }
            return null;
        });
    }

    /** 상태만 바꾼다(발송이 끝내 실패해 일부 성공으로). */
    void setState(long tenantId, String runId, String state, Optional<String> reason) {
        inTransaction("보고서 이력 상태", tx -> {
            try (PreparedStatement statement = tx.prepareStatement("UPDATE visibility.report_run SET state = ?,"
                    + " reason = COALESCE(?, reason) WHERE tenant_id = ? AND id = ?")) {
                statement.setString(1, state);
                setText(statement, 2, reason);
                statement.setLong(3, tenantId);
                statement.setString(4, runId);
                statement.executeUpdate();
            }
            return null;
        });
    }

    /** 발송 결과를 더한다(덮어쓰지 않는다 — 다시 보내기도 같은 줄에 쌓인다, RP-R7). */
    void appendDeliveries(long tenantId, String runId, List<DeliveryRecord> deliveries) {
        inTransaction("보고서 발송 기록", tx -> {
            try (PreparedStatement statement = tx.prepareStatement("UPDATE visibility.report_run SET"
                    + " deliveries = deliveries || ?::jsonb WHERE tenant_id = ? AND id = ?")) {
                statement.setString(1, deliveriesJson(deliveries).toJson());
                statement.setLong(2, tenantId);
                statement.setString(3, runId);
                statement.executeUpdate();
            }
            return null;
        });
    }

    /** 파일이 남은 줄(정리용): 실행 ID·테넌트·파일. 오래된 것부터. */
    List<Run> runsWithFiles() {
        return inTransaction("보고서 파일 목록", tx -> {
            List<Run> out = new ArrayList<>();
            try (PreparedStatement statement = tx.prepareStatement("SELECT * FROM visibility.report_run"
                    + " WHERE jsonb_path_exists(files, '$[*] ? (@.deleted_at == null)') ORDER BY created_at, id")) {
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        out.add(run(rows));
                    }
                }
            }
            return out;
        });
    }

    /** 파일을 지웠다고 적는다(이력 줄은 남긴다 — RP-D7). */
    void markFilesDeleted(long tenantId, String runId, Instant at) {
        inTransaction("보고서 파일 지움 기록", tx -> {
            Optional<Run> run = findRun(tx, tenantId, runId, true);
            if (run.isEmpty()) {
                return null;
            }
            List<FileRef> files = run.get().files().stream().map(file -> file.deletedAt().isPresent() ? file
                    : new FileRef(file.format(), file.sizeBytes(), file.sha256(), Optional.of(at))).toList();
            try (PreparedStatement statement = tx.prepareStatement(
                    "UPDATE visibility.report_run SET files = ?::jsonb WHERE tenant_id = ? AND id = ?")) {
                statement.setString(1, filesJson(files).toJson());
                statement.setLong(2, tenantId);
                statement.setString(3, runId);
                statement.executeUpdate();
            }
            return null;
        });
    }

    /** 이 ID의 실행이 있는가(고아 파일 판단). */
    boolean runExists(String runId) {
        return inTransaction("보고서 이력 있음", tx -> {
            try (PreparedStatement statement = tx.prepareStatement("SELECT 1 FROM visibility.report_run WHERE id = ?")) {
                statement.setString(1, runId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next();
                }
            }
        });
    }

    private Run run(ResultSet row) throws SQLException {
        long elapsed = row.getLong("elapsed_ms");
        Optional<Long> elapsedMs = row.wasNull() ? Optional.empty() : Optional.of(elapsed);
        String recipients = row.getString("recipients");
        return new Run(row.getString("id"), row.getLong("tenant_id"), row.getString("template_id"),
                row.getString("template_title"), row.getString("template_version"),
                row.getTimestamp("period_from").toInstant(), row.getTimestamp("period_to").toInstant(),
                row.getTimestamp("compare_from").toInstant(), row.getTimestamp("compare_to").toInstant(),
                row.getString("time_zone"), texts(row.getString("disabled_items")), texts(row.getString("formats")),
                row.getString("trigger_kind"), Optional.ofNullable(row.getString("schedule_id")),
                Optional.ofNullable(row.getString("user_id")), Optional.ofNullable(row.getString("retry_of")),
                Optional.ofNullable(row.getString("channel_id")), recipients == null ? List.of() : texts(recipients),
                Optional.ofNullable(row.getString("job_id")), row.getString("state"),
                Optional.ofNullable(row.getString("reason")), itemErrors(row.getString("item_errors")),
                row.getInt("attempts"), time(row, "retry_at"), row.getTimestamp("created_at").toInstant(),
                time(row, "started_at"), time(row, "finished_at"), elapsedMs, files(row.getString("files")),
                deliveries(row.getString("deliveries")), Optional.ofNullable(row.getString("slot_key")));
    }

    // ------------------------------------------------------------------ JSON 칸

    static JsonObject cadenceJson(Cadence cadence) {
        JsonObject.Builder out = JsonObject.builder().put("kind", cadence.kind().name().toLowerCase(java.util.Locale.ROOT))
                .put("time", cadence.time().toString());
        cadence.weekday().ifPresent(day -> out.put("weekday", day.getValue()));
        cadence.dayOfMonth().ifPresent(day -> out.put("day", day == Cadence.LAST_DAY ? Json.of("last") : Json.of(day)));
        return out.build();
    }

    /** 저장한 주기(검증을 거친 값만 들어 있다). 틀리면 저장소 손상이다. */
    static Cadence cadence(String json) throws SQLException {
        JsonObject object = (JsonObject) parse(json);
        LocalTime time = LocalTime.parse(Js.text(object, "time").orElseThrow());
        return switch (Js.text(object, "kind").orElseThrow()) {
            case "daily" -> Cadence.daily(time);
            case "weekly" -> Cadence.weekly(DayOfWeek.of(Js.integer(object, "weekday").orElseThrow().intValue()), time);
            case "monthly" -> Cadence.monthly(Js.text(object, "day").filter("last"::equals).isPresent() ? Cadence.LAST_DAY
                    : Js.integer(object, "day").orElseThrow().intValue(), time);
            default -> throw new SQLException("저장한 주기 종류를 모른다");
        };
    }

    private static List<String> texts(String json) throws SQLException {
        List<String> out = new ArrayList<>();
        for (Json item : ((JsonArray) parse(json)).items()) {
            out.add(((dev.clipsplatform.data.query.json.JsonString) item).value());
        }
        return out;
    }

    private static JsonArray itemErrorsJson(List<ItemError> errors) {
        return JsonArray.of(errors.stream().<Json>map(error -> JsonObject.builder().put("widget_id", error.widgetId())
                .put("title", error.title()).put("reason", error.reason()).build()).toList());
    }

    private static List<ItemError> itemErrors(String json) throws SQLException {
        List<ItemError> out = new ArrayList<>();
        for (Json item : ((JsonArray) parse(json)).items()) {
            JsonObject object = (JsonObject) item;
            out.add(new ItemError(Js.text(object, "widget_id").orElse(""), Js.text(object, "title").orElse(""),
                    Js.text(object, "reason").orElse("")));
        }
        return out;
    }

    private static JsonArray filesJson(List<FileRef> files) {
        return JsonArray.of(files.stream().<Json>map(file -> JsonObject.builder().put("format", file.format())
                .put("size_bytes", file.sizeBytes()).put("sha256", file.sha256())
                .put("deleted_at", Js.nullable(file.deletedAt().map(Instant::toString))).build()).toList());
    }

    private static List<FileRef> files(String json) throws SQLException {
        List<FileRef> out = new ArrayList<>();
        for (Json item : ((JsonArray) parse(json)).items()) {
            JsonObject object = (JsonObject) item;
            out.add(new FileRef(Js.text(object, "format").orElse(""), Js.integer(object, "size_bytes").orElse(0L),
                    Js.text(object, "sha256").orElse(""), Js.text(object, "deleted_at").map(Instant::parse)));
        }
        return out;
    }

    private static JsonArray deliveriesJson(List<DeliveryRecord> deliveries) {
        return JsonArray.of(deliveries.stream().<Json>map(delivery -> JsonObject.builder().put("batch", delivery.batch())
                .put("recipient", delivery.recipient()).put("result", delivery.result())
                .put("category", Js.nullable(delivery.category())).put("attached", delivery.attached())
                .put("attempts", delivery.attempts()).put("at", delivery.at().toString()).build()).toList());
    }

    private static List<DeliveryRecord> deliveries(String json) throws SQLException {
        List<DeliveryRecord> out = new ArrayList<>();
        for (Json item : ((JsonArray) parse(json)).items()) {
            JsonObject object = (JsonObject) item;
            out.add(new DeliveryRecord(Js.text(object, "batch").orElse(""), Js.text(object, "recipient").orElse(""),
                    Js.text(object, "result").orElse("failed"), Js.text(object, "category"),
                    Js.bool(object, "attached").orElse(false), Js.integer(object, "attempts").orElse(1L).intValue(),
                    Instant.parse(Js.text(object, "at").orElseThrow())));
        }
        return out;
    }

    private static Json parse(String json) throws SQLException {
        try {
            return Json.parse(json);
        } catch (JsonParseException e) {
            throw new SQLException("저장한 JSON 칸을 읽지 못했다", e);
        }
    }

    private static void setText(PreparedStatement statement, int index, Optional<String> value) throws SQLException {
        if (value.isPresent()) {
            statement.setString(index, value.get());
        } else {
            statement.setNull(index, Types.VARCHAR);
        }
    }

    private static void setTime(PreparedStatement statement, int index, Optional<Instant> value) throws SQLException {
        if (value.isPresent()) {
            statement.setTimestamp(index, Timestamp.from(value.get()));
        } else {
            statement.setNull(index, Types.TIMESTAMP);
        }
    }

    private static Optional<Instant> time(ResultSet row, String column) throws SQLException {
        Timestamp value = row.getTimestamp(column);
        return value == null ? Optional.empty() : Optional.of(value.toInstant());
    }
}
