package dev.clipsplatform.data.ingestconfig;

// 설정 리비전 (docs/spec/ingest-config.md §4.5 리비전 규칙, IC-D11·D12, spec/openapi/ingest-config.yaml "리비전").
//
// | 규칙 | 구현 |
// | 전역 하나 | data.config_revision_head 한 행. 장비·리스너·장비 유형·로그 유형 쓰기가 모두 이 행을 올린다 |
// | 시작 = 바닥 + 1 | 다음 값 = max(지금, 바닥) + 1. 빈 DB는 0이라 첫 값이 바닥 + 1(지금 4)이다 |
// | 팩이 오르면 건너뜀 | 같은 식이다: 바닥이 지금 이상이면 바닥 + 1. 기동 때 initialize가 한 번 올려 ingest에 새 팩 판을 알린다 |
// | 증가만 | 다음 값은 언제나 지금보다 크다. head 행 잠금이 쓰기를 한 줄로 세운다 |
// | 알림 | 같은 트랜잭션에서 pg_notify — 커밋할 때 나간다(ADR-0010 결정 2) |

import dev.clipsplatform.device.registry.ConfigChangeLog;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import javax.sql.DataSource;

/** 리비전 기록. 상태는 DB와 {@link RevisionSignal}에만 있어 스레드 안전하다. */
public final class ConfigRevisions implements ConfigChangeLog {

    /**
     * NOTIFY 채널 이름. 제품명을 쓰지 않는다(ADR-0008). 알림 본문은 새 리비전 숫자뿐이다(비밀·설정 내용을 싣지 않는다).
     */
    public static final String CHANNEL = "data_ingest_config";

    /** 남기는 리비전 행 수. 화면의 "최근 변경" 정도면 된다 — 본문은 감사 이벤트에 있다. */
    static final int KEEP_ROWS = 1000;

    /** spec ConfigRevision summary 칸 길이(DB varchar(256)). */
    private static final int MAX_SUMMARY = 256;
    private static final int MAX_ACTOR = 128;

    private final int floor;
    private final Clock clock;
    private final RevisionSignal signal;

    /**
     * @param floor 콘텐츠 {@code schema_version}(바닥)
     * @param clock 기록 시각
     * @param signal 커밋 뒤 깨울 대기자 자리
     */
    public ConfigRevisions(int floor, Clock clock, RevisionSignal signal) {
        if (floor < 0) {
            throw new IllegalArgumentException("콘텐츠 schema_version이 음수다: " + floor);
        }
        this.floor = floor;
        this.clock = clock;
        this.signal = signal;
    }

    /** 바닥(콘텐츠 {@code schema_version}). */
    public int floor() {
        return floor;
    }

    /**
     * 기동 때 한 번: 머리 행을 만들고, 리비전이 바닥 이하면(빈 DB, 콘텐츠 팩이 올랐다) 바닥 + 1로 올린다.
     * 그래서 server가 뜬 뒤의 리비전은 언제나 ingest의 씨앗 판(= 바닥)보다 크다 — ingest가 첫 스냅샷을 버리지 않는다.
     *
     * @param seed 같은 트랜잭션에서 넣을 씨앗과 기본 리스너(IC-D10, H26). 부트스트랩 표시가 없을 때 한 번만 부른다
     * @return 지금 리비전
     * @throws ConfigStorageException DB 실패
     */
    public long initialize(DataSource dataSource, String actor, SeedStep seed) {
        long committed;
        try (Connection tx = dataSource.getConnection()) {
            tx.setAutoCommit(false);
            try {
                try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.config_revision_head"
                        + " (singleton, revision, updated_at) VALUES (true, 0, ?) ON CONFLICT DO NOTHING")) {
                    statement.setObject(1, OffsetDateTime.ofInstant(now(), ZoneOffset.UTC));
                    statement.executeUpdate();
                }
                lock(tx);
                long current = current(tx);
                // IC-D10·H26 결정 2: 씨앗과 기본 리스너는 첫 기동에 한 번만 넣는다. 관리자가 리스너를 다 지운 뒤 다시
                // 띄워도 되살아나지 않게 "표가 비었나"가 아니라 부트스트랩 표시(V3 bootstrapped_at)로 본다. 표시는 같은
                // 트랜잭션에서 남긴다 — 씨앗이 들어갔는데 표시만 빠지는 일이 없다.
                // 씨앗 행에 적을 리비전 = 아래 record가 돌려줄 값(같은 잠금 안이라 바뀌지 않는다).
                Optional<String> seeded = Optional.empty();
                if (!bootstrapped(tx)) {
                    seeded = seed.run(tx, Math.max(current, floor) + 1);
                    markBootstrapped(tx);
                }
                if (current <= floor || seeded.isPresent()) {
                    String summary = seeded.map(text -> "첫 기동: " + text)
                            .orElse("콘텐츠 schema_version " + floor + " 바닥 위로 시작");
                    committed = record(tx, actor, summary);
                } else {
                    committed = current;
                }
                tx.commit();
            } catch (SQLException | RuntimeException e) {
                tx.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new ConfigStorageException("설정 리비전 초기화", e);
        }
        signal.raise(committed);
        return committed;
    }

    private static boolean bootstrapped(Connection tx) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT bootstrapped_at IS NOT NULL FROM data.config_revision_head WHERE singleton");
                ResultSet rows = statement.executeQuery()) {
            return rows.next() && rows.getBoolean(1);
        }
    }

    private void markBootstrapped(Connection tx) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "UPDATE data.config_revision_head SET bootstrapped_at = ? WHERE singleton")) {
            statement.setObject(1, OffsetDateTime.ofInstant(now(), ZoneOffset.UTC));
            statement.executeUpdate();
        }
    }

    @Override
    public void lock(Connection tx) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT revision FROM data.config_revision_head WHERE singleton FOR UPDATE");
                ResultSet rows = statement.executeQuery()) {
            if (!rows.next()) {
                // initialize를 건너뛰고 쓰기를 부른 조립 결함이다.
                throw new IllegalStateException("설정 리비전 머리 행이 없다 — ConfigRevisions.initialize를 먼저 부른다");
            }
        }
    }

    @Override
    public long current(Connection tx) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT revision FROM data.config_revision_head WHERE singleton");
                ResultSet rows = statement.executeQuery()) {
            return rows.next() ? rows.getLong(1) : 0;
        }
    }

    /** 그 리비전을 만든 시각. 기록이 지워졌으면 빈 값. */
    Optional<Instant> createdAt(Connection tx, long revision) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT created_at FROM data.config_revision WHERE revision = ?")) {
            statement.setLong(1, revision);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(rows.getObject(1, OffsetDateTime.class).toInstant())
                        : Optional.empty();
            }
        }
    }

    @Override
    public long record(Connection tx, String actor, String summary) throws SQLException {
        long next = Math.max(current(tx), floor) + 1;
        Instant now = now();
        OffsetDateTime at = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        try (PreparedStatement statement = tx.prepareStatement(
                "UPDATE data.config_revision_head SET revision = ?, updated_at = ? WHERE singleton")) {
            statement.setLong(1, next);
            statement.setObject(2, at);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = tx.prepareStatement(
                "INSERT INTO data.config_revision (revision, created_at, actor, summary) VALUES (?, ?, ?, ?)")) {
            statement.setLong(1, next);
            statement.setObject(2, at);
            statement.setString(3, clip(actor, MAX_ACTOR));
            statement.setString(4, clip(summary, MAX_SUMMARY));
            statement.executeUpdate();
        }
        try (PreparedStatement statement = tx.prepareStatement("DELETE FROM data.config_revision WHERE revision <= ?")) {
            statement.setLong(1, next - KEEP_ROWS);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = tx.prepareStatement("SELECT pg_notify(?, ?)")) {
            statement.setString(1, CHANNEL);
            statement.setString(2, Long.toString(next));
            statement.execute();
        }
        return next;
    }

    /**
     * 설정 복원 뒤 한 번(작업 OP2, operations.md OP-R16): 리비전을 "복원한 행들이 적은 리비전"과 "지금" 중 큰 값 + 1로 올리고 알림을 건다.
     * ingest·realtime은 리비전이 올라야 새 스냅샷을 받는다. 다른 장비에서 온 행의 리비전이 이 장비보다 클 수 있어 둘 다 본다 —
     * 리비전은 증가만 한다(§4.5). 바닥(콘텐츠 판)은 기동 때 initialize가 이미 넘겼다.
     *
     * @param tx 복원 트랜잭션(장비·수신 설정 행을 넣은 뒤)
     * @return 새 리비전. 머리 행이 없으면(server가 한 번도 뜨지 않았다) 0 — 다음 기동의 initialize가 맞춘다
     */
    static long recordRestore(Connection tx, Instant now, String actor, String summary) throws SQLException {
        long current;
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT revision FROM data.config_revision_head WHERE singleton FOR UPDATE");
                ResultSet rows = statement.executeQuery()) {
            if (!rows.next()) {
                return 0;
            }
            current = rows.getLong(1);
        }
        long restored;
        try (PreparedStatement statement = tx.prepareStatement("SELECT greatest("
                + "(SELECT coalesce(max(revision), 0) FROM data.listener),"
                + " (SELECT coalesce(max(revision), 0) FROM data.device_type),"
                + " (SELECT coalesce(max(revision), 0) FROM device.device),"
                + " (SELECT coalesce(max(config_revision), 0) FROM data.log_type_activation))");
                ResultSet rows = statement.executeQuery()) {
            restored = rows.next() ? rows.getLong(1) : 0;
        }
        long next = Math.max(current, restored) + 1;
        OffsetDateTime at = OffsetDateTime.ofInstant(now.truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        try (PreparedStatement statement = tx.prepareStatement(
                "UPDATE data.config_revision_head SET revision = ?, updated_at = ? WHERE singleton")) {
            statement.setLong(1, next);
            statement.setObject(2, at);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = tx.prepareStatement(
                "INSERT INTO data.config_revision (revision, created_at, actor, summary) VALUES (?, ?, ?, ?)"
                        + " ON CONFLICT (revision) DO NOTHING")) {
            statement.setLong(1, next);
            statement.setObject(2, at);
            statement.setString(3, clip(actor, MAX_ACTOR));
            statement.setString(4, clip(summary, MAX_SUMMARY));
            statement.executeUpdate();
        }
        try (PreparedStatement statement = tx.prepareStatement("SELECT pg_notify(?, ?)")) {
            statement.setString(1, CHANNEL);
            statement.setString(2, Long.toString(next));
            statement.execute();
        }
        return next;
    }

    @Override
    public void committed(long revision) {
        signal.raise(revision);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static String clip(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max);
    }

    /** 초기화 트랜잭션에서 씨앗·기본 리스너를 넣는 일(IC-D10, H26). */
    @FunctionalInterface
    public interface SeedStep {

        /** 씨앗이 없다. */
        SeedStep NONE = (tx, revision) -> Optional.empty();

        /**
         * 넣을 것이 있으면 넣는다. 잠금은 이미 잡혔다.
         *
         * @param revision 넣은 행에 적을 리비전(이 초기화가 기록할 값)
         * @return 넣었으면 한 줄 요약(예 "리스너 3, 장비 1"), 넣지 않았으면 빈 값
         */
        Optional<String> run(Connection tx, long revision) throws SQLException;
    }
}
