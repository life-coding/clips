package dev.clipsplatform.platform.audit;

// 보관 기간으로 잘린 지점 (docs/spec/access.md §4.4.4, platform.audit_checkpoint — V4). 값은 모두 바인딩한다(coding-rules §3.2).

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * 체크포인트 저장소. 스레드 안전하다(상태는 DB에만 있다).
 *
 * <h2>왜 필요한가</h2>
 *
 * 본체의 보관 기간(TTL)이 오래된 앞부분을 지우면 남은 첫 기록의 {@code prev_hash}가 가리키는 기록이 없다. 그것이 "보관 기간으로
 * 지운 것"인지 "누가 지운 것"인지 체인만으로는 가를 수 없다. 지워지기 직전의 (순번, 해시)를 여기 남겨 두면, 검사가 그 순번 이하의
 * 빠짐은 보관 기간 탓으로 본다.
 *
 * <p><b>못 막는 것:</b> 이 표도 server의 PostgreSQL 계정이 쓴다. DB를 쥔 사람이 체크포인트를 앞당겨 적으면 그 앞의 삭제를
 * 보관 기간으로 꾸밀 수 있다 — 외부 앵커가 없는 체인의 한계와 같다(HashChain 주석, AC-D14).
 */
public final class AuditCheckpoints {

    private final DataSource dataSource;

    /** @param dataSource platform 스키마가 있는 DB. {@link AuditSchema#migrate}를 먼저 한다 */
    public AuditCheckpoints(DataSource dataSource) {
        this.dataSource = java.util.Objects.requireNonNull(dataSource, "dataSource");
    }

    /**
     * 잘린 지점.
     *
     * @param seq 이 순번까지는 보관 기간으로 지워졌을 수 있다
     * @param hash 그 기록의 해시. 남은 첫 기록이 바로 다음이면 그 {@code prev_hash}와 같아야 한다
     */
    public record Checkpoint(long seq, String hash) {
    }

    /** 가장 앞선(순번이 큰) 체크포인트. */
    public Optional<Checkpoint> latest() {
        String sql = "SELECT cut_seq, cut_hash FROM platform.audit_checkpoint ORDER BY cut_seq DESC LIMIT 1";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet rows = statement.executeQuery()) {
            return rows.next() ? Optional.of(new Checkpoint(rows.getLong(1), rows.getString(2))) : Optional.empty();
        } catch (SQLException e) {
            throw new AuditStorageException("감사 체크포인트 읽기", e);
        }
    }

    /**
     * 남긴다. 이미 같거나 더 앞선 것이 있으면 아무것도 하지 않는다 — 뒤로 물리지 않는다.
     *
     * @return 새로 남겼나
     */
    public boolean record(Checkpoint checkpoint, java.time.Instant cutOccurredAt) {
        String sql = "INSERT INTO platform.audit_checkpoint (cut_seq, cut_hash, cut_occurred_at)"
                + " SELECT ?, ?, ? WHERE NOT EXISTS (SELECT 1 FROM platform.audit_checkpoint WHERE cut_seq >= ?)";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, checkpoint.seq());
            statement.setString(2, checkpoint.hash());
            statement.setObject(3, OffsetDateTime.ofInstant(cutOccurredAt, ZoneOffset.UTC));
            statement.setLong(4, checkpoint.seq());
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new AuditStorageException("감사 체크포인트 쓰기", e);
        }
    }

    /** 전달기가 본체에 넣은 마지막 순번(platform.audit_delivery). 검사가 범위 뒤의 빠짐을 볼 때 쓴다. */
    public long deliveredSeq() {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT delivered_seq FROM platform.audit_delivery WHERE id = true");
                ResultSet rows = statement.executeQuery()) {
            return rows.next() ? rows.getLong(1) : 0L;
        } catch (SQLException e) {
            throw new AuditStorageException("감사 전달 위치 읽기", e);
        }
    }
}
