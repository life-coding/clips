package dev.clipsplatform.data.ingestconfig;

// 이관: 로그 유형 하나 → 목록 (docs/spec/ingest-config.md v3 §4.16, IC-D32, 작업 H40 할 일 1·10).
//
// 왜 Flyway SQL이 아니라 여기서 하나: "X가 그 장비 유형의 기본인가"는 콘텐츠 팩(내장 장비 유형의 기본 제공 묶음)을 알아야 한다.
// 그래서 표·칸은 마이그레이션(device V3·data V4)이 만들고, 값 옮기기는 server 기동 때(그리고 옛 백업을 복원할 때) 이 코드가 한다.
//
// 규칙(지금 동작을 지킨다 — 이관 때 읽는 종류가 늘거나 줄면 저장이 바뀐다):
//   사용자 장비 유형 default_log_type_id = Y(사용자 유형) → data.device_type_log_type [Y]
//   사용자 장비 유형 default_log_type_id = Y(기본 제공) → 그대로 둔다. 기본 제공 묶음은 장비 유형 표에 쓰지 않으므로(§4.15)
//       그 칸이 "이 사용자 장비 유형이 빌려 쓰는 기본 제공 묶음"이다(LogTypeLists.borrowed가 읽을 때 묶음 ID로 바꾼다).
//       값을 고쳐 쓰지 않는다 — 스냅샷의 옛 칸 값이 그대로여야 D9 전의 ingest가 읽는 종류가 같다
//   장비 log_type_id = null / 장비 유형 목록에 있음 → use_device_type_log_types = true, []
//   장비 log_type_id = X(목록에 없음) → false, [X]
// 옮긴 칸은 비운다 — 그래서 다시 돌려도 같은 결과다. 유효 목록이 이관 전 규칙과 같은 종류를 읽으므로 리비전을 올리지 않는다
// (스냅샷의 옛 칸 값도 그대로 — 장비 log_type_id·장비 유형 default_log_type_id를 목록에서 거꾸로 다시 만든다).

import dev.clipsplatform.device.registry.DeviceRegistry;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;

/** 상태가 없다. */
final class LogTypeListMigration {

    /** 붙인 사람 칸(data.device_type_log_type.attached_by). 사람이 아니라 이관이 붙였다. */
    static final String ACTOR = "system:migration";

    private static final System.Logger LOG = System.getLogger(LogTypeListMigration.class.getName());

    private LogTypeListMigration() {
    }

    /**
     * 옮긴 수.
     *
     * @param deviceTypes 기본을 목록으로 옮긴 사용자 장비 유형 수
     * @param devices 옛 칸을 목록으로 옮긴 장비 수
     */
    record Result(int deviceTypes, int devices) {

        boolean changed() {
            return deviceTypes > 0 || devices > 0;
        }
    }

    /**
     * 기동 때 한 번: 설정 쓰기 잠금 안에서 옮기고 커밋한다. 리비전 머리 행이 있어야 한다({@link ConfigRevisions#initialize} 뒤).
     *
     * @throws ConfigStorageException DB 실패(server 기동을 멈춘다 — 반쯤 옮긴 상태로 돌지 않게)
     */
    static Result start(DataSource dataSource, ConfigRevisions revisions, ContentPack content, Clock clock) {
        try (Connection tx = dataSource.getConnection()) {
            tx.setAutoCommit(false);
            try {
                revisions.lock(tx);
                Result result = run(tx, content, clock);
                tx.commit();
                if (result.changed()) {
                    LOG.log(System.Logger.Level.INFO, "로그 유형 목록 이관(§4.16): 장비 유형 {0}개, 장비 {1}대",
                            result.deviceTypes(), result.devices());
                }
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    tx.rollback();
                } catch (SQLException rollback) {
                    e.addSuppressed(rollback);
                }
                throw e;
            }
        } catch (SQLException e) {
            throw new ConfigStorageException("로그 유형 목록 이관", e);
        }
    }

    /**
     * 호출자 트랜잭션에서 옮긴다(기동·백업 복원이 같이 쓴다). 잠금·커밋은 호출자가 한다.
     */
    static Result run(Connection tx, ContentPack content, Clock clock) throws SQLException {
        Set<String> userLogTypes = LogTypeStore.ids(tx);
        List<Long> moved = new ArrayList<>();
        try (PreparedStatement statement = tx.prepareStatement("SELECT code, default_log_type_id FROM data.device_type"
                + " WHERE default_log_type_id IS NOT NULL ORDER BY code FOR UPDATE");
                ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                long code = rows.getLong(1);
                String id = rows.getString(2);
                if (content.logTypeIds().contains(id)) {
                    continue;
                }
                moved.add(code);
                if (userLogTypes.contains(id)) {
                    List<String> attached = new ArrayList<>(LogTypeLists.attached(tx).getOrDefault(code, List.of()));
                    if (!attached.contains(id)) {
                        attached.add(0, id);
                        DeviceTypes.writeAttached(tx, code, attached, ACTOR, clock);
                    }
                } else {
                    // 없는 로그 유형을 가리키던 기본 — 지금도 ingest가 읽지 못한다. 옮길 것이 없다. 값은 로그에 남기지 않는다(이름만 안다).
                    LOG.log(System.Logger.Level.WARNING, "장비 유형 {0}의 기본 로그 유형이 없는 유형이라 옮기지 않는다", code);
                }
            }
        }
        try (PreparedStatement statement = tx.prepareStatement(
                "UPDATE data.device_type SET default_log_type_id = NULL WHERE code = ?")) {
            for (long code : moved) {
                statement.setLong(1, code);
                statement.addBatch();
            }
            statement.executeBatch();
        }
        int devices = DeviceRegistry.migrateLegacyLogTypes(tx, new ReferenceCatalog(content).view(tx));
        return new Result(moved.size(), devices);
    }
}
