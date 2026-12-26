package dev.clipsplatform.bootstrap;

// 감사 본체의 ClickHouse 구현 (ADR-0006 §결정 4, docs/spec/access.md §4.4.4, 작업 P4). 표: schema/ddl/clickhouse/audit/audit_event.sql.
//
// 왜 bootstrap인가: platform-audit(④ 플랫폼)은 ClickHouse 연결(data-store-clickhouse, ③ 데이터)을 볼 수 없다(ADR-0001). 둘을 다 아는 곳은
// 조립뿐이다 — AuditStore 인터페이스는 platform-audit에, 구현은 여기.
//
// 형식은 JSONEachRow다. 감사는 하루 수백 건 이하(access.md §4.4.4 "디스크")라 RowBinary의 속도가 필요 없고, Nullable 칸이 많아
// 글자 형식이 틀릴 곳이 적다. 값은 모두 매개변수({name:Type})로 보낸다 — SQL에 이어 붙이지 않는다(coding-rules §3.2).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import dev.clipsplatform.platform.audit.AuditActor;
import dev.clipsplatform.platform.audit.AuditDeliverer;
import dev.clipsplatform.platform.audit.AuditEvent;
import dev.clipsplatform.platform.audit.AuditOutcome;
import dev.clipsplatform.platform.audit.AuditQuery;
import dev.clipsplatform.platform.audit.AuditStorageException;
import dev.clipsplatform.platform.audit.AuditStore;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 감사 본체. 스레드 안전하다({@link ClickHouseConnection}이 스레드 안전하고 나머지는 불변이다).
 *
 * <p><b>고치기·지우기가 없다.</b> 이 클래스가 보내는 문은 {@code INSERT}·{@code SELECT}와, 개발 구성(전용 계정 없음)에서만
 * {@code CREATE TABLE IF NOT EXISTS}·{@code MODIFY TTL}이다. 일반 계정에는 표의 {@code INSERT}·{@code SELECT}만 있어야 한다 —
 * {@link #appendOnlyViolations}가 확인한다.
 *
 * <p>본체는 접지 않는 MergeTree다(FX5). at-least-once 전달로 같은 순번·같은 해시의 행이 둘일 수 있어 조회는 그것만 접는다. 같은 순번·
 * {@code event_id}에 <b>내용이 다른</b> 행은 접지 않고 모두 보인다 — 무결성 검사가 변조로 낸다.
 */
final class ClickHouseAuditStore implements AuditStore {

    /** 표 DDL의 클래스패스 위치(bootstrap build.gradle.kts가 schema/ddl에서 싣는다). */
    static final String DDL_RESOURCE = "/schema/ddl/clickhouse/audit/audit_event_v2.sql";

    /** 표 이름. DDL과 같다. 식별자라 상수로만 쓴다. */
    static final String TABLE = "audit_event_v2";

    /**
     * 일반 계정에 <b>없어야</b> 하는 권한(AC-N9). 하나라도 있으면 기록을 조용히 고치거나 지울 수 있다. {@code ALTER DELETE}는
     * 파티션·파트 지우기도 덮는다. {@code ALTER COLUMN}은 칸 지우기, {@code ALTER TTL}은 보관 기간 줄이기다.
     */
    static final List<String> FORBIDDEN_GRANTS = List.of("ALTER UPDATE", "ALTER DELETE", "ALTER COLUMN", "ALTER TTL",
            "ALTER MOVE PARTITION", "ALTER SETTINGS", "TRUNCATE", "DROP TABLE", "OPTIMIZE");

    /** 일반 계정에 있어야 하는 권한. */
    static final List<String> REQUIRED_GRANTS = List.of("INSERT", "SELECT");

    /**
     * 한 줄(기록 하나)의 상한. 변경 전후 JSON이 들어 있어 설정 하나 크기만큼 크다. 본체 내용이 이보다 크면 누가 끼워 넣은 것이다 —
     * 상한 없이 읽으면 힙이 터진다(coding-rules §3.1 자원 고갈).
     */
    static final int MAX_ROW_BYTES = 4 << 20;

    private static final String COLUMNS = "seq, event_id, occurred_at, tenant_id, site_id, actor_type, actor_id, on_behalf_of,"
            + " source_ip, auth_method, action, resource_type, resource_id, resource_name, outcome, reason, change_before,"
            + " change_after, masked_fields, request_id, job_id, prev_hash, hash";

    /** 시각은 밀리초 정수로 보내고 받는다 — 글자 형식(공백·T·Z) 차이로 틀릴 곳을 없앤다. */
    private static final String SELECT = "SELECT seq, event_id, toUnixTimestamp64Milli(occurred_at) AS occurred_ms,"
            + " tenant_id, site_id, actor_type, actor_id, on_behalf_of, source_ip, auth_method, action, resource_type,"
            + " resource_id, resource_name, outcome, reason, change_before, change_after, masked_fields, request_id, job_id,"
            + " prev_hash, hash FROM " + TABLE;

    /** 64비트 정수를 따옴표 없이(JSON 숫자로) 내게 한다. 순번은 2^53보다 훨씬 작다. */
    private static final Map<String, String> READ_SETTINGS = Map.of("output_format_json_quote_64bit_integers", "0");

    /** 표 정의의 TTL 일수. ClickHouse는 {@code INTERVAL 365 DAY}를 {@code toIntervalDay(365)}로 고쳐 보관한다 — 둘 다 읽는다. */
    private static final Pattern TTL_DAYS = Pattern.compile("toIntervalDay\\((\\d+)\\)|INTERVAL (\\d+) DAY");

    private final ClickHouseConnection connection;
    private final Optional<ClickHouseConnection> admin;
    private final Duration scanTimeout;

    /**
     * @param connection 일반 계정(INSERT·SELECT). 기본 DB가 감사 DB다
     * @param admin 표 만들기·TTL을 할 연결. 개발 구성(저장소 계정)에서만 준다 — 설치된 장비는 root가 한다
     * @param scanTimeout 무결성 검사의 흘리기 한 번 상한
     */
    ClickHouseAuditStore(ClickHouseConnection connection, Optional<ClickHouseConnection> admin, Duration scanTimeout) {
        this.connection = Objects.requireNonNull(connection, "connection");
        this.admin = Objects.requireNonNull(admin, "admin");
        this.scanTimeout = Objects.requireNonNull(scanTimeout, "scanTimeout");
    }

    /** 관리 계정이 있나. */
    boolean hasAdmin() {
        return admin.isPresent();
    }

    /**
     * 표를 만든다(있으면 아무것도 안 한다). 관리 계정으로 한다.
     *
     * @throws IOException 닿지 못했거나 권한이 없다
     * @throws IllegalStateException 관리 계정이 없다
     */
    void ensureTable() throws IOException {
        adminConnection().execute(ddl());
    }

    /** 표를 만드는 문 하나(주석 줄과 끝 세미콜론을 뺀 것). 설치에서는 root가 같은 파일을 보낸다. */
    static String ddl() throws IOException {
        String ddl;
        try (InputStream in = ClickHouseAuditStore.class.getResourceAsStream(DDL_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("감사 표 DDL이 클래스패스에 없다: " + DDL_RESOURCE);
            }
            ddl = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        StringBuilder statement = new StringBuilder();
        for (String line : ddl.split("\n", -1)) {
            // README §2 규칙: '--'로 시작하는 줄을 버린다. 문은 하나이고 세미콜론은 끝에만 있다.
            if (!line.strip().startsWith("--")) {
                statement.append(line).append('\n');
            }
        }
        String sql = statement.toString().strip();
        return sql.endsWith(";") ? sql.substring(0, sql.length() - 1) : sql;
    }

    /** 표가 있나. 일반 계정으로 본다(SELECT 권한이 있으면 보인다). */
    boolean tableExists() throws IOException {
        String found = connection.execute("SELECT count() FROM system.tables WHERE database = currentDatabase()"
                + " AND name = {table:String}", Map.of("table", TABLE), Map.of(), Duration.ofSeconds(10));
        return !"0".equals(found.strip());
    }

    /**
     * 일반 계정이 가진, 없어야 할 권한과 빠진 권한(AC-N9). 빈 목록이면 추가만 가능한 계정이다.
     *
     * <p>{@code CHECK GRANT}는 역할을 거쳐 받은 권한까지 본다 — {@code SHOW GRANTS}를 읽어 따지면 역할 상속을 놓친다.
     *
     * @throws IOException 닿지 못했다
     */
    List<String> appendOnlyViolations() throws IOException {
        List<String> violations = new ArrayList<>();
        String target = quoted(connection.database()) + "." + TABLE;
        for (String grant : FORBIDDEN_GRANTS) {
            if (granted(grant, target)) {
                violations.add("있으면 안 되는 권한: " + grant);
            }
        }
        for (String grant : REQUIRED_GRANTS) {
            if (!granted(grant, target)) {
                violations.add("빠진 권한: " + grant);
            }
        }
        return violations;
    }

    private boolean granted(String grant, String target) throws IOException {
        // 권한 이름은 위 상수 목록에서만 온다. 대상은 검증한 DB 이름(ServerConfig) + 상수 표 이름이다.
        return "1".equals(connection.execute("CHECK GRANT " + grant + " ON " + target).strip());
    }

    /**
     * 지금 표의 보관 일수. 관리 계정으로 읽는다.
     *
     * @return 일수. 표가 없거나 TTL을 읽을 수 없으면 빈 값
     */
    OptionalLong retentionDays() throws IOException {
        String create = adminConnection().execute("SELECT create_table_query FROM system.tables"
                + " WHERE database = currentDatabase() AND name = {table:String}", Map.of("table", TABLE), Map.of(),
                Duration.ofSeconds(10));
        Matcher matcher = TTL_DAYS.matcher(create);
        if (!matcher.find()) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(Long.parseLong(matcher.group(1) != null ? matcher.group(1) : matcher.group(2)));
    }

    /**
     * 보관 일수를 바꾼다(AC-R20). 개발 구성에서만 부른다 — 일반 계정에는 {@code ALTER TTL}이 없다.
     *
     * @param days 183~3650(SecuritySettings가 검사한 값). 숫자라 문에 넣는다 — TTL 식에는 매개변수를 쓸 수 없다
     */
    void applyRetention(int days) throws IOException {
        if (days < 1 || days > 36_500) {
            throw new IllegalArgumentException("보관 일수 범위 밖: " + days);
        }
        adminConnection().execute("ALTER TABLE " + TABLE + " MODIFY TTL toDateTime(occurred_at) + INTERVAL " + days
                + " DAY");
    }

    private ClickHouseConnection adminConnection() {
        return admin.orElseThrow(() -> new IllegalStateException("감사 표·보관 기간은 root가 맞춘다(clips-audit-upkeep)"));
    }

    @Override
    public void write(List<AuditDeliverer.Chained> events) throws IOException {
        if (events.isEmpty()) {
            return;
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream(events.size() * 512);
        for (AuditDeliverer.Chained row : events) {
            body.writeBytes(rowJson(row).getBytes(StandardCharsets.UTF_8));
            body.write('\n');
        }
        byte[] bytes = body.toByteArray();
        // 같은 묶음을 다시 보내면(전달기 재시도) 같은 순번·같은 해시의 행이 하나 더 생긴다. 조회는 (순번, 해시)로 접고 검사는 한 번으로 센다.
        connection.insert("INSERT INTO " + TABLE + " (" + COLUMNS + ") FORMAT JSONEachRow",
                Map.of("date_time_input_format", "best_effort"), bytes, bytes.length);
    }

    @Override
    public AuditQuery.Page search(AuditQuery query) {
        Map<String, String> params = new LinkedHashMap<>();
        StringBuilder sql = new StringBuilder(SELECT).append(" WHERE tenant_id = {tenant:UInt32}")
                .append(" AND occurred_at >= fromUnixTimestamp64Milli({from_ms:Int64}, 'UTC')")
                .append(" AND occurred_at < fromUnixTimestamp64Milli({to_ms:Int64}, 'UTC')");
        params.put("tenant", Long.toString(query.tenantId()));
        params.put("from_ms", Long.toString(query.from().toEpochMilli()));
        params.put("to_ms", Long.toString(query.to().toEpochMilli()));
        query.actorId().ifPresent(actor -> {
            sql.append(" AND actor_id = {actor:String}");
            params.put("actor", actor);
        });
        query.resourceType().ifPresent(type -> {
            sql.append(" AND resource_type = {rtype:String}");
            params.put("rtype", type);
        });
        query.outcome().ifPresent(outcome -> {
            sql.append(" AND outcome = {outcome:String}");
            params.put("outcome", outcome.wire());
        });
        if (!query.actions().isEmpty()) {
            appendActions(sql, params, "a", query.actions());
        }
        query.action().ifPresent(action -> appendActions(sql, params, "b", List.of(action)));
        query.cursor().ifPresent(position -> {
            sql.append(" AND (occurred_at, seq) < (fromUnixTimestamp64Milli({c_ms:Int64}, 'UTC'), {c_seq:UInt64})");
            params.put("c_ms", Long.toString(position.occurredAt().toEpochMilli()));
            params.put("c_seq", Long.toString(position.seq()));
        });
        // 다시 보낸 같은 행(순번·해시가 같다)만 접는다. 내용이 다른 행은 둘 다 보인다 — 어느 쪽이 진짜인지 조회가 고르지 않는다.
        // 한 건 더 읽어 다음 쪽이 있는지 안다.
        sql.append(" ORDER BY occurred_at DESC, seq DESC, hash LIMIT 1 BY seq, hash LIMIT {limit:UInt32} FORMAT JSONEachRow");
        params.put("limit", Integer.toString(query.limit() + 1));

        List<AuditDeliverer.Chained> rows = new ArrayList<>();
        stream(sql.toString(), params, Duration.ofSeconds(30), rows::add);
        Optional<AuditQuery.Position> next = Optional.empty();
        if (rows.size() > query.limit()) {
            rows = new ArrayList<>(rows.subList(0, query.limit()));
            AuditDeliverer.Chained last = rows.get(rows.size() - 1);
            next = Optional.of(new AuditQuery.Position(last.event().occurredAt(), last.seq()));
        }
        return new AuditQuery.Page(rows, next);
    }

    /** {@code (action = … OR startsWith(action, …) …)}. 무늬는 AuditQuery가 검사했다(끝 {@code *}만). */
    private static void appendActions(StringBuilder sql, Map<String, String> params, String prefix,
            List<String> patterns) {
        sql.append(" AND (");
        for (int i = 0; i < patterns.size(); i++) {
            String pattern = patterns.get(i);
            String name = prefix + i;
            if (i > 0) {
                sql.append(" OR ");
            }
            if (pattern.endsWith("*")) {
                sql.append("startsWith(action, {").append(name).append(":String})");
                params.put(name, pattern.substring(0, pattern.length() - 1));
            } else {
                sql.append("action = {").append(name).append(":String}");
                params.put(name, pattern);
            }
        }
        sql.append(')');
    }

    @Override
    public Optional<SeqRange> seqRange(Instant from, Instant to) {
        long[] found = numbers("SELECT count(), min(seq), max(seq) FROM " + TABLE
                + " WHERE occurred_at >= fromUnixTimestamp64Milli({from_ms:Int64}, 'UTC')"
                + " AND occurred_at < fromUnixTimestamp64Milli({to_ms:Int64}, 'UTC')",
                Map.of("from_ms", Long.toString(from.toEpochMilli()), "to_ms", Long.toString(to.toEpochMilli())), 3);
        return found[0] == 0 ? Optional.empty() : Optional.of(new SeqRange(found[1], found[2]));
    }

    @Override
    public OptionalLong lastSeqBefore(Instant before) {
        long[] found = numbers("SELECT count(), max(seq) FROM " + TABLE
                + " WHERE occurred_at < fromUnixTimestamp64Milli({ms:Int64}, 'UTC')",
                Map.of("ms", Long.toString(before.toEpochMilli())), 2);
        return found[0] == 0 ? OptionalLong.empty() : OptionalLong.of(found[1]);
    }

    @Override
    public OptionalLong nextSeq(long afterSeq) {
        long[] found = numbers("SELECT count(), min(seq) FROM " + TABLE + " WHERE seq > {seq:UInt64}",
                Map.of("seq", Long.toString(afterSeq)), 2);
        return found[0] == 0 ? OptionalLong.empty() : OptionalLong.of(found[1]);
    }

    @Override
    public void scan(long fromSeq, long toSeq, Consumer<AuditDeliverer.Chained> sink) {
        // 접지 않는다 — 같은 순번의 다른 내용(끼워 넣기)을 검사가 봐야 한다(AuditStore.scan 주석).
        String sql = SELECT + " WHERE seq >= {from_seq:UInt64} AND seq <= {to_seq:UInt64} ORDER BY seq, hash"
                + " FORMAT JSONEachRow";
        stream(sql, Map.of("from_seq", Long.toString(fromSeq), "to_seq", Long.toString(toSeq)), scanTimeout, sink);
    }

    @Override
    public OptionalLong firstConflictingEvent(long fromSeq, long toSeq) {
        long[] found = numbers("SELECT count(), min(seq) FROM " + TABLE + " WHERE seq >= {from_seq:UInt64}"
                + " AND seq <= {to_seq:UInt64} AND event_id IN (SELECT event_id FROM " + TABLE + " WHERE event_id IN"
                + " (SELECT event_id FROM " + TABLE + " WHERE seq >= {from_seq:UInt64} AND seq <= {to_seq:UInt64})"
                + " GROUP BY event_id HAVING uniqExact(seq, hash) > 1)",
                Map.of("from_seq", Long.toString(fromSeq), "to_seq", Long.toString(toSeq)), 2);
        return found[0] == 0 ? OptionalLong.empty() : OptionalLong.of(found[1]);
    }

    /** 숫자 칸만 있는 한 줄 결과. 모양이 틀리면 본체가 바뀐 것이다. */
    private long[] numbers(String sql, Map<String, String> params, int columns) {
        String line;
        try {
            line = connection.execute(sql + " FORMAT TabSeparated", params, READ_SETTINGS, scanTimeout).strip();
        } catch (IOException e) {
            throw new AuditStorageException("감사 본체 읽기", e);
        }
        String[] cells = line.split("\t", -1);
        if (cells.length != columns) {
            throw new AuditStorageException("감사 본체 집계의 칸 수가 다르다: " + cells.length);
        }
        long[] values = new long[columns];
        try {
            for (int i = 0; i < columns; i++) {
                values[i] = Long.parseLong(cells[i]);
            }
        } catch (NumberFormatException e) {
            throw new AuditStorageException("감사 본체 집계를 읽지 못했다", e);
        }
        return values;
    }

    @Override
    public Optional<AuditDeliverer.Chained> bySeq(long seq) {
        List<AuditDeliverer.Chained> rows = new ArrayList<>(1);
        stream(SELECT + " WHERE seq = {seq:UInt64} LIMIT 1 FORMAT JSONEachRow", Map.of("seq", Long.toString(seq)),
                Duration.ofSeconds(30), rows::add);
        return rows.stream().findFirst();
    }

    @Override
    public Optional<AuditDeliverer.Chained> lastExpiring(int retentionDays, int marginDays) {
        int days = Math.max(0, retentionDays - marginDays);
        List<AuditDeliverer.Chained> rows = new ArrayList<>(1);
        stream(SELECT + " WHERE occurred_at < now64(3, 'UTC') - toIntervalDay({days:UInt32}) ORDER BY seq DESC LIMIT 1"
                + " FORMAT JSONEachRow", Map.of("days", Integer.toString(days)), Duration.ofSeconds(30), rows::add);
        return rows.stream().findFirst();
    }

    /** 결과를 한 줄씩 읽어 기록으로 바꾼다. 다 읽기 전에 멈추면(예외) 스트림을 닫아 서버가 질의를 끊는다. */
    private void stream(String sql, Map<String, String> params, Duration timeout,
            Consumer<AuditDeliverer.Chained> sink) {
        try (InputStream in = connection.stream(sql, params, READ_SETTINGS, "audit-" + java.util.UUID.randomUUID(),
                timeout).body()) {
            ByteArrayOutputStream line = new ByteArrayOutputStream(1024);
            int b;
            while ((b = in.read()) >= 0) {
                if (b != '\n') {
                    if (line.size() >= MAX_ROW_BYTES) {
                        throw new AuditStorageException("감사 본체의 한 줄이 상한(" + MAX_ROW_BYTES + "바이트)을 넘는다");
                    }
                    line.write(b);
                    continue;
                }
                if (line.size() > 0) {
                    sink.accept(parseRow(line.toString(StandardCharsets.UTF_8)));
                    line.reset();
                }
            }
            if (line.size() > 0) {
                sink.accept(parseRow(line.toString(StandardCharsets.UTF_8)));
            }
        } catch (IOException e) {
            throw new AuditStorageException("감사 본체 읽기", e);
        }
    }

    /** 기록 하나 → JSONEachRow 한 줄. 시각은 ISO(밀리초)로 넣는다({@code best_effort}가 읽는다). */
    static String rowJson(AuditDeliverer.Chained row) {
        AuditEvent event = row.event();
        Optional<AuditEvent.AuditChange> change = event.change();
        List<Json> masked = new ArrayList<>();
        change.map(AuditEvent.AuditChange::maskedFields).orElse(List.of()).forEach(name -> masked.add(Json.of(name)));
        return JsonObject.builder()
                .put("seq", row.seq())
                .put("event_id", event.eventId())
                .put("occurred_at", java.time.format.DateTimeFormatter.ISO_INSTANT
                        .format(event.occurredAt().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)))
                .put("tenant_id", event.tenantId())
                .put("site_id", event.siteId().isPresent() ? Json.of(event.siteId().getAsLong()) : Json.ofNull())
                .put("actor_type", event.actor().type().wire())
                .put("actor_id", event.actor().id())
                .put("on_behalf_of", nullable(event.actor().onBehalfOf()))
                .put("source_ip", nullable(event.actor().sourceIp()))
                .put("auth_method", nullable(event.actor().authMethod()))
                .put("action", event.action())
                .put("resource_type", nullable(event.resourceType()))
                .put("resource_id", nullable(event.resourceId()))
                .put("resource_name", nullable(event.resourceName()))
                .put("outcome", event.outcome().wire())
                .put("reason", nullable(event.reason()))
                .put("change_before", nullable(change.flatMap(AuditEvent.AuditChange::beforeJson)))
                .put("change_after", nullable(change.flatMap(AuditEvent.AuditChange::afterJson)))
                .put("masked_fields", JsonArray.of(masked))
                .put("request_id", nullable(event.requestId()))
                .put("job_id", nullable(event.jobId()))
                .put("prev_hash", row.previousHash())
                .put("hash", row.hash())
                .build().toJson();
    }

    private static Json nullable(Optional<String> value) {
        return value.isPresent() ? Json.of(value.get()) : Json.ofNull();
    }

    /** JSONEachRow 한 줄 → 기록. 모양이 틀리면 본체가 바뀐 것이다 — 감사 저장 오류로 올린다. */
    static AuditDeliverer.Chained parseRow(String line) {
        try {
            if (!(Json.parse(line) instanceof JsonObject row)) {
                throw new AuditStorageException("감사 본체 행이 객체가 아니다");
            }
            Optional<String> before = text(row, "change_before");
            Optional<String> after = text(row, "change_after");
            List<String> masked = new ArrayList<>();
            if (row.find("masked_fields").orElse(JsonNull.INSTANCE) instanceof JsonArray items) {
                for (Json item : items.items()) {
                    if (item instanceof JsonString name) {
                        masked.add(name.value());
                    }
                }
            }
            Optional<AuditEvent.AuditChange> change = before.isEmpty() && after.isEmpty() ? Optional.empty()
                    : Optional.of(new AuditEvent.AuditChange(before, after, masked));
            AuditActor actor = new AuditActor(AuditActor.Type.of(required(row, "actor_type")), required(row, "actor_id"),
                    text(row, "on_behalf_of"), text(row, "source_ip"), text(row, "auth_method"));
            OptionalLong site = number(row, "site_id");
            AuditEvent event = new AuditEvent(required(row, "event_id"),
                    Instant.ofEpochMilli(number(row, "occurred_ms").orElseThrow()), actor, required(row, "action"),
                    text(row, "resource_type"), text(row, "resource_id"), text(row, "resource_name"),
                    number(row, "tenant_id").orElseThrow(), site, AuditOutcome.of(required(row, "outcome")),
                    text(row, "reason"), change, text(row, "request_id"), text(row, "job_id"));
            return new AuditDeliverer.Chained(number(row, "seq").orElseThrow(), event, required(row, "hash"),
                    required(row, "prev_hash"));
        } catch (JsonParseException | IllegalArgumentException | java.util.NoSuchElementException e) {
            throw new AuditStorageException("감사 본체 행을 읽지 못했다", e);
        }
    }

    private static Optional<String> text(JsonObject row, String name) {
        return row.find(name).filter(JsonString.class::isInstance).map(value -> ((JsonString) value).value());
    }

    private static String required(JsonObject row, String name) {
        return text(row, name).orElseThrow(() -> new IllegalArgumentException("칸이 없다: " + name));
    }

    private static OptionalLong number(JsonObject row, String name) {
        Optional<Json> value = row.find(name);
        if (value.isPresent() && value.get() instanceof JsonNumber number && number.integral()) {
            return OptionalLong.of(number.longValue());
        }
        return OptionalLong.empty();
    }

    /** 식별자 하나를 백틱으로 감싼다. 이름은 ServerConfig가 영문·숫자·밑줄만 받았다. */
    private static String quoted(String identifier) {
        return '`' + identifier + '`';
    }
}
