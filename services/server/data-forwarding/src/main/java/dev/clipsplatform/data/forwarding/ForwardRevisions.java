package dev.clipsplatform.data.forwarding;

// 전송 설정 리비전 (FW-D7, forwarding.yaml info "전송 리비전").
//
// | 규칙 | 구현 |
// | 전송 전용 | data.forward_revision_head 한 행. 수신 설정 리비전과 따로 간다 — 전송 규칙을 바꿀 때 수신 해석 번호(레코드 schema_version)가 오를 이유가 없다 |
// | 증가만 | 다음 값 = 지금 + 1. head 행 잠금(FOR UPDATE)이 쓰기를 한 줄로 세운다 |
// | 무엇이 올리나 | 규칙 쓰기 트랜잭션 하나, 이름 표(장비·장비 유형)가 바뀐 것을 본 NamesSync 한 번 |
// | 알림 | 같은 트랜잭션에서 pg_notify — 커밋할 때 나간다(ADR-0010 결정 2). 본문은 리비전 숫자뿐이다 |

import dev.clipsplatform.data.ingestconfig.RevisionSignal;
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
final class ForwardRevisions {

    /** NOTIFY 채널. 제품명을 쓰지 않는다(ADR-0008). */
    static final String CHANNEL = "data_forwarding";

    /** 지금 리비전 질의(RevisionWatcher가 알림을 놓쳤을 때 직접 읽는다). */
    static final String HEAD_QUERY = "SELECT revision FROM data.forward_revision_head WHERE singleton";

    private final Clock clock;
    private final RevisionSignal signal;

    ForwardRevisions(Clock clock, RevisionSignal signal) {
        this.clock = clock;
        this.signal = signal;
    }

    /**
     * 기동 때 한 번: 머리 행을 만든다(빈 DB는 0 — "아직 없음").
     *
     * @return 지금 리비전
     */
    long initialize(DataSource dataSource) {
        long revision = Store.write(dataSource, "전송 리비전 초기화", tx -> {
            try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.forward_revision_head "
                    + "(singleton, revision, updated_at) VALUES (true, 0, ?) ON CONFLICT DO NOTHING")) {
                statement.setObject(1, at(now()));
                statement.executeUpdate();
            }
            return current(tx);
        });
        signal.raise(revision);
        return revision;
    }

    /** 쓰기 트랜잭션의 첫 문장: 머리 행을 잠근다. 규칙 쓰기·이름 표 반영이 한 줄로 선다. */
    void lock(Connection tx) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(HEAD_QUERY + " FOR UPDATE");
                ResultSet rows = statement.executeQuery()) {
            if (!rows.next()) {
                // initialize를 건너뛴 조립 결함이다.
                throw new IllegalStateException("전송 리비전 머리 행이 없다 — ForwardRevisions.initialize를 먼저 부른다");
            }
        }
    }

    long current(Connection tx) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(HEAD_QUERY);
                ResultSet rows = statement.executeQuery()) {
            return rows.next() ? rows.getLong(1) : 0;
        }
    }

    /** 이 리비전을 만든 시각(스냅샷 created_at). */
    Instant updatedAt(Connection tx) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT updated_at FROM data.forward_revision_head WHERE singleton");
                ResultSet rows = statement.executeQuery()) {
            return rows.next() ? rows.getObject(1, OffsetDateTime.class).toInstant() : now();
        }
    }

    /** 마지막으로 반영한 이름 표 digest. */
    Optional<String> namesDigest(Connection tx) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT names_digest FROM data.forward_revision_head WHERE singleton");
                ResultSet rows = statement.executeQuery()) {
            return rows.next() ? Optional.ofNullable(rows.getString(1)) : Optional.empty();
        }
    }

    /**
     * 리비전을 1 올리고 알림을 건다. 잠금({@link #lock})을 잡은 트랜잭션에서만 부른다.
     *
     * @param namesDigest 이 리비전의 이름 표 digest를 함께 적는다(이름 표 반영일 때). 비면 그대로 둔다
     * @return 새 리비전(커밋 뒤 {@link #committed}로 대기자를 깨운다)
     */
    long bump(Connection tx, Optional<String> namesDigest) throws SQLException {
        long next = current(tx) + 1;
        try (PreparedStatement statement = tx.prepareStatement("UPDATE data.forward_revision_head SET revision = ?, "
                + "updated_at = ?, names_digest = COALESCE(?, names_digest) WHERE singleton")) {
            statement.setLong(1, next);
            statement.setObject(2, at(now()));
            statement.setString(3, namesDigest.orElse(null));
            statement.executeUpdate();
        }
        try (PreparedStatement statement = tx.prepareStatement("SELECT pg_notify(?, ?)")) {
            statement.setString(1, CHANNEL);
            statement.setString(2, Long.toString(next));
            statement.execute();
        }
        return next;
    }

    /** 커밋한 뒤 같은 프로세스의 long-poll 대기자를 깨운다(다른 프로세스는 LISTEN으로 안다). */
    void committed(long revision) {
        signal.raise(revision);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static OffsetDateTime at(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
