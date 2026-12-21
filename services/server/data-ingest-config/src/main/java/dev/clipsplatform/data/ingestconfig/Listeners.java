package dev.clipsplatform.data.ingestconfig;

// 리스너 저장 (docs/spec/ingest-config.md IC-R1·R2, spec/openapi/ops-metrics.yaml /api/v1/ops/listeners).
//
// S5 전에는 server가 ingest의 /internal/listeners로 위임했고 저장하지 않았다. 이제 PostgreSQL이 기준이고 ingest는
// 설정 스냅샷으로만 리스너를 연다(§4.5). 그래서 "열 수 있나"(특권 포트, 바인드 주소, 인증서)는 여기서 보지 않는다 —
// ingest 호스트에서만 알 수 있고, 열지 못하면 적용 보고의 listener_errors로 돌아온다.

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import dev.clipsplatform.device.registry.ConfigChangeLog;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/** 리스너 저장소. 스레드 안전하다(상태는 DB에만 있다). */
public final class Listeners {

    /** spec: 리스너 수 상한 기본값(기존 설정 {@code data.ingest.listeners.max}). */
    public static final int DEFAULT_MAX_LISTENERS = 32;

    /** spec Listener.id. 경로에 들어가므로 이 규칙 밖의 id는 만들지도 찾지도 않는다. */
    public static final Pattern ID = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");

    private static final String COLUMNS = "id, name, protocol, bind, port, tls_profile, recv_buffer_bytes, enabled,"
            + " instance, revision, created_at, updated_at";

    private final DataSource dataSource;
    private final ConfigChangeLog changeLog;
    private final Clock clock;
    private final int maxListeners;

    /**
     * @param maxListeners 저장할 수 있는 리스너 수(모든 ingest 합계). 스냅샷 {@code listeners[]}의 {@code maxItems}가
     *     32라서 합계로 센다 — ingest마다 세면 instance를 생략한 스냅샷이 상한을 넘을 수 있다
     */
    @SuppressFBWarnings(value = "EI_EXPOSE_REP2", justification = "데이터 소스·서비스는 server 전체가 함께 쓰는 공유 객체다(스레드 안전). 복사할 수 있는 값이 아니다")
    public Listeners(DataSource dataSource, ConfigChangeLog changeLog, Clock clock, int maxListeners) {
        if (maxListeners < 1 || maxListeners > DEFAULT_MAX_LISTENERS) {
            throw new IllegalArgumentException("data.ingest.listeners.max는 1~" + DEFAULT_MAX_LISTENERS + "다: "
                    + maxListeners);
        }
        this.dataSource = dataSource;
        this.changeLog = changeLog;
        this.clock = clock;
        this.maxListeners = maxListeners;
    }

    /** 저장된 리스너 전부(id 오름차순)와 읽은 리비전. */
    public Listed list() {
        return Tx.read(dataSource, "리스너 목록", tx -> new Listed(all(tx), changeLog.current(tx)));
    }

    /**
     * 저장된 리스너 전부와 읽은 리비전.
     *
     * @param listeners 리스너
     * @param revision 읽은 리비전
     */
    public record Listed(List<StoredListener> listeners, long revision) {

        public Listed {
            listeners = List.copyOf(listeners);
        }
    }

    /** 리스너 하나. id 규칙에 맞지 않으면 없는 것이다. */
    public Optional<StoredListener> get(String id) {
        if (!ID.matcher(id).matches()) {
            return Optional.empty();
        }
        return Tx.read(dataSource, "리스너 조회", tx -> find(tx, id, false));
    }

    /**
     * 리스너를 저장하고 리비전을 올린다.
     *
     * @throws ConfigRejection 409 같은 범위·프로토콜·바인드·포트, 422 상한·TLS 프로필 없음
     * @throws ConfigStorageException DB 실패
     */
    public StoredListener create(ListenerSpec spec, String actor) throws ConfigRejection {
        checkShape(spec);
        return Tx.write(dataSource, changeLog, "리스너 추가", tx -> {
            List<StoredListener> existing = all(tx);
            if (existing.size() >= maxListeners) {
                throw new ConfigRejection(ConfigRejection.Kind.LISTENER_REJECTED,
                        "리스너 수 상한(" + maxListeners + "개)에 닿았다");
            }
            checkConflict(existing, spec, Optional.empty());
            String id = newId(existing, spec);
            Instant now = now();
            long revision = changeLog.record(tx, actor, "리스너 추가 " + id);
            StoredListener stored = listener(id, spec, revision, now, now);
            insert(tx, stored);
            return new Tx.Committed<>(stored, revision);
        });
    }

    /**
     * 리스너를 본문 전체로 바꿔 쓴다(중지는 {@code enabled: false}).
     *
     * @throws ConfigRejection 404 없다, 그 밖은 추가와 같다
     * @throws ConfigStorageException DB 실패
     */
    public Change update(String id, ListenerSpec spec, String actor) throws ConfigRejection {
        checkShape(spec);
        return Tx.write(dataSource, changeLog, "리스너 수정", tx -> {
            StoredListener before = (ID.matcher(id).matches() ? find(tx, id, true) : Optional.<StoredListener>empty())
                    .orElseThrow(() -> new ConfigRejection(ConfigRejection.Kind.NOT_FOUND, "그런 리스너가 없다"));
            checkConflict(all(tx), spec, Optional.of(id));
            long revision = changeLog.record(tx, actor, "리스너 수정 " + id);
            StoredListener after = listener(id, spec, revision, before.createdAt(), now());
            update(tx, after);
            return new Tx.Committed<>(new Change(before, after), revision);
        });
    }

    /**
     * 수정 앞뒤.
     *
     * @param before 바꾸기 전
     * @param after 바꾼 뒤
     */
    public record Change(StoredListener before, StoredListener after) {
    }

    /**
     * 리스너를 지운다. 멱등이다.
     *
     * @return 지운 리스너. 없었으면 빈 값(리비전을 올리지 않는다)
     * @throws ConfigStorageException DB 실패
     */
    public Optional<StoredListener> delete(String id, String actor) {
        if (!ID.matcher(id).matches()) {
            return Optional.empty();
        }
        try {
            return Tx.write(dataSource, changeLog, "리스너 삭제", tx -> {
                Optional<StoredListener> before = find(tx, id, true);
                if (before.isEmpty()) {
                    return new Tx.Committed<>(Optional.<StoredListener>empty(), 0);
                }
                long revision = changeLog.record(tx, actor, "리스너 삭제 " + id);
                try (PreparedStatement statement = tx.prepareStatement("DELETE FROM data.listener WHERE id = ?")) {
                    statement.setString(1, id);
                    statement.executeUpdate();
                }
                return new Tx.Committed<>(before, revision);
            });
        } catch (ConfigRejection e) {
            // 삭제는 거절하지 않는다(위 일은 ConfigRejection을 던지지 않는다). 생기면 코드 결함이다.
            throw new IllegalStateException("리스너 삭제가 거절을 만들었다", e);
        }
    }

    /** 스냅샷·씨앗이 자기 트랜잭션에서 읽는다. */
    List<StoredListener> all(Connection tx) throws SQLException {
        List<StoredListener> out = new ArrayList<>();
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT " + COLUMNS + " FROM data.listener ORDER BY id");
                ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                out.add(row(rows));
            }
        }
        return out;
    }

    /**
     * 같은 프로토콜·포트의 리스너가 이미 있나(바인드 주소·범위는 보지 않는다). 기본 리스너(H26 결정 3)가 씨앗을 덮지
     * 않게 쓴다 — 씨앗이 {@code 127.0.0.1:514}를 열었는데 기본 {@code 0.0.0.0:514}를 더하면 유일성 키로는 다르지만
     * 같은 호스트에서 둘 다 열 수 없다.
     */
    boolean hasProtocolPort(Connection tx, String protocol, int port) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT 1 FROM data.listener WHERE protocol = ? AND port = ? LIMIT 1")) {
            statement.setString(1, protocol);
            statement.setInt(2, port);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    /** 씨앗(IC-D10): 잠금·리비전은 호출자가 잡았다. 같은 범위·포트가 이미 있으면 넣지 않는다. */
    boolean insertSeed(Connection tx, String requestedId, ListenerSpec spec, long revision) throws SQLException {
        List<StoredListener> existing = all(tx);
        if (existing.size() >= maxListeners) {
            return false;
        }
        try {
            checkShape(spec);
            checkConflict(existing, spec, Optional.empty());
        } catch (ConfigRejection e) {
            return false;
        }
        String id = ID.matcher(requestedId).matches() && existing.stream().noneMatch(l -> l.id().equals(requestedId))
                ? requestedId : newId(existing, spec);
        Instant now = now();
        insert(tx, listener(id, spec, revision, now, now));
        return true;
    }

    /** spec: {@code tls}에는 {@code tls_profile}이 있어야 한다(422). */
    private static void checkShape(ListenerSpec spec) throws ConfigRejection {
        if ("tls".equals(spec.protocol()) && spec.tlsProfile().filter(p -> !p.isBlank()).isEmpty()) {
            throw new ConfigRejection(ConfigRejection.Kind.LISTENER_REJECTED, "protocol이 tls인데 tls_profile이 없다");
        }
    }

    /**
     * spec: 같은 {@code target_instance} 범위에 같은 {@code protocol}·{@code bind}·{@code port}가 있으면 409.
     * {@code target_instance}가 비어 있는 리스너(모든 ingest)는 모든 범위와 겹친다.
     */
    private static void checkConflict(List<StoredListener> existing, ListenerSpec spec, Optional<String> exceptId)
            throws ConfigRejection {
        for (StoredListener other : existing) {
            if (exceptId.isPresent() && exceptId.get().equals(other.id())) {
                continue;
            }
            boolean scopesOverlap = other.targetInstance().isEmpty() || spec.targetInstance().isEmpty()
                    || other.targetInstance().equals(spec.targetInstance());
            if (scopesOverlap && other.protocol().equals(spec.protocol()) && other.bind().equals(spec.bind())
                    && other.port() == spec.port()) {
                throw new ConfigRejection(ConfigRejection.Kind.LISTENER_PORT_IN_USE,
                        "같은 범위에 같은 protocol·bind·port 리스너가 이미 있다");
            }
        }
    }

    /** spec 권고: {@code <protocol>-<port>}, 겹치면 {@code -2}, {@code -3}…. */
    private static String newId(List<StoredListener> existing, ListenerSpec spec) {
        Set<String> taken = new HashSet<>();
        existing.forEach(listener -> taken.add(listener.id()));
        String base = spec.protocol() + "-" + spec.port();
        if (!taken.contains(base)) {
            return base;
        }
        for (int suffix = 2; ; suffix++) {
            String candidate = base + "-" + suffix;
            if (!taken.contains(candidate)) {
                return candidate;
            }
        }
    }

    private static StoredListener listener(String id, ListenerSpec spec, long revision, Instant createdAt,
            Instant updatedAt) {
        // spec: name을 생략하면 id와 같다.
        String name = spec.name().filter(text -> !text.isBlank()).orElse(id);
        return new StoredListener(id, name, spec.protocol(), spec.bind(), spec.port(), spec.tlsProfile(),
                spec.recvBufferBytes(), spec.enabled(), spec.targetInstance(), revision, createdAt, updatedAt);
    }

    private static Optional<StoredListener> find(Connection tx, String id, boolean forUpdate) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT " + COLUMNS
                + " FROM data.listener WHERE id = ?" + (forUpdate ? " FOR UPDATE" : ""))) {
            statement.setString(1, id);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(row(rows)) : Optional.empty();
            }
        }
    }

    private static void insert(Connection tx, StoredListener listener) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.listener (" + COLUMNS
                + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            statement.setString(1, listener.id());
            bindValues(statement, 2, listener);
            statement.executeUpdate();
        }
    }

    private static void update(Connection tx, StoredListener listener) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("UPDATE data.listener SET name = ?, protocol = ?,"
                + " bind = ?, port = ?, tls_profile = ?, recv_buffer_bytes = ?, enabled = ?, instance = ?,"
                + " revision = ?, created_at = ?, updated_at = ? WHERE id = ?")) {
            bindValues(statement, 1, listener);
            statement.setString(12, listener.id());
            statement.executeUpdate();
        }
    }

    /** id를 뺀 칸을 {@code first}번 자리부터 COLUMNS 순서로 묶는다. */
    private static void bindValues(PreparedStatement statement, int first, StoredListener listener)
            throws SQLException {
        int i = first;
        statement.setString(i++, listener.name());
        statement.setString(i++, listener.protocol());
        statement.setString(i++, listener.bind());
        statement.setInt(i++, listener.port());
        Tx.setText(statement, i++, listener.tlsProfile());
        if (listener.recvBufferBytes().isPresent()) {
            statement.setInt(i++, listener.recvBufferBytes().get());
        } else {
            statement.setNull(i++, Types.INTEGER);
        }
        statement.setBoolean(i++, listener.enabled());
        Tx.setText(statement, i++, listener.targetInstance());
        statement.setLong(i++, listener.revision());
        statement.setObject(i++, OffsetDateTime.ofInstant(listener.createdAt(), ZoneOffset.UTC));
        statement.setObject(i, OffsetDateTime.ofInstant(listener.updatedAt(), ZoneOffset.UTC));
    }

    private static StoredListener row(ResultSet rows) throws SQLException {
        int buffer = rows.getInt(7);
        Optional<Integer> recvBuffer = rows.wasNull() ? Optional.empty() : Optional.of(buffer);
        return new StoredListener(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4),
                rows.getInt(5), Optional.ofNullable(rows.getString(6)), recvBuffer, rows.getBoolean(8),
                Optional.ofNullable(rows.getString(9)), rows.getLong(10),
                rows.getObject(11, OffsetDateTime.class).toInstant(),
                rows.getObject(12, OffsetDateTime.class).toInstant());
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
