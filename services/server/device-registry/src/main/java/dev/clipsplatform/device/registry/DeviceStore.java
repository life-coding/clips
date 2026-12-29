package dev.clipsplatform.device.registry;

// device 스키마의 SQL. 값은 모두 바인딩하고 SQL 조각은 이 파일의 상수뿐이다(docs/coding-rules.md §3.2).
// 트랜잭션 경계는 부르는 쪽(DeviceRegistry, 또는 스냅샷을 만드는 data 계층)이 정한다.

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** SQL 모음. 상태가 없고 스레드 안전하다(연결은 호출자가 준다). */
final class DeviceStore {

    private static final String COLUMNS = "id, tenant_id, site_id, name, device_type_code, ident_mode, log_type_id,"
            + " timezone, enabled, revision, deleted_at, created_at, updated_at, use_device_type_log_types";

    private DeviceStore() {
    }

    /**
     * 장비 행 하나(키·토큰·목록 전).
     *
     * @param logTypeId <b>옛 칸</b>(이관 전 값). 새 쓰기는 늘 비운다 — 이관(§4.16)이 값이 있는 행만 옮기므로 다시 돌려도 같다
     * @param useDeviceTypeLogTypes 장비 유형 목록을 쓰나(v3)
     */
    record Row(long id, long tenantId, long siteId, String name, long deviceTypeCode, IdentMode identMode,
            Optional<String> logTypeId, Optional<String> timezone, boolean enabled, long revision,
            Optional<Instant> deletedAt, Instant createdAt, Instant updatedAt, boolean useDeviceTypeLogTypes) {
    }

    /** 토큰 행. */
    record TokenRow(DeviceToken token, String sha256) {
    }

    static Optional<Row> find(Connection tx, long tenantId, long id, boolean forUpdate) throws SQLException {
        String sql = "SELECT " + COLUMNS + " FROM device.device WHERE tenant_id = ? AND id = ?"
                + (forUpdate ? " FOR UPDATE" : "");
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setLong(1, tenantId);
            statement.setLong(2, id);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(row(rows)) : Optional.empty();
            }
        }
    }

    /**
     * 목록 한 쪽. 정렬은 (이름, 번호). 커서가 있으면 그 뒤부터.
     *
     * @param after 앞 쪽 마지막 행의 (이름, 번호)
     * @param fetch 읽을 행 수(다음 쪽이 있는지 보려고 한 행 더 읽는다)
     */
    static List<Row> page(Connection tx, long tenantId, DeviceQuery query, Optional<Cursor> after, int fetch)
            throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT ").append(COLUMNS)
                .append(" FROM device.device d WHERE tenant_id = ?");
        List<Object> values = new ArrayList<>();
        values.add(tenantId);
        if (!query.includeDeleted()) {
            sql.append(" AND deleted_at IS NULL");
        }
        if (query.deviceTypeCode().isPresent()) {
            sql.append(" AND device_type_code = ?");
            values.add(query.deviceTypeCode().get());
        }
        if (query.siteId().isPresent()) {
            sql.append(" AND site_id = ?");
            values.add(query.siteId().get());
        }
        if (query.text().isPresent()) {
            // LIKE를 쓰지 않는다: 입력의 %·_를 이스케이프하지 않아도 되고 글자 그대로 비교한다.
            sql.append(" AND (position(lower(?) IN lower(name)) > 0 OR EXISTS (SELECT 1 FROM device.device_match_key k"
                    + " WHERE k.device_id = d.id AND position(lower(?) IN k.match_value) > 0))");
            values.add(query.text().get());
            values.add(query.text().get());
        }
        if (after.isPresent()) {
            sql.append(" AND (name COLLATE \"C\", id) > (? COLLATE \"C\", ?)");
            values.add(after.get().name());
            values.add(after.get().id());
        }
        // 이름 비교는 DB 정렬 규칙이 아니라 바이트 순서로 한다(커서의 (이름, 번호) 비교와 같은 규칙이어야 한다).
        sql.append(" ORDER BY name COLLATE \"C\", id LIMIT ?");
        values.add((long) fetch);
        try (PreparedStatement statement = tx.prepareStatement(sql.toString())) {
            bind(statement, values);
            return rows(statement);
        }
    }

    /** 삭제되지 않은 장비(테넌트 하나, 또는 {@code tenantId}가 빈 값이면 모든 테넌트). 번호 오름차순. */
    static List<Row> live(Connection tx, Optional<Long> tenantId) throws SQLException {
        String sql = "SELECT " + COLUMNS + " FROM device.device WHERE deleted_at IS NULL"
                + (tenantId.isPresent() ? " AND tenant_id = ?" : "") + " ORDER BY id";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            if (tenantId.isPresent()) {
                statement.setLong(1, tenantId.get());
            }
            return rows(statement);
        }
    }

    /** 장비들의 식별 키(요청 순서대로). */
    static Map<Long, MatchKeys> keys(Connection tx, List<Long> deviceIds) throws SQLException {
        Map<Long, List<List<String>>> byDevice = new HashMap<>();
        if (deviceIds.isEmpty()) {
            return Map.of();
        }
        String sql = "SELECT device_id, kind, value FROM device.device_match_key WHERE device_id = ANY(?)"
                + " ORDER BY device_id, kind, position";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            Array ids = tx.createArrayOf("bigint", deviceIds.toArray(new Long[0]));
            statement.setArray(1, ids);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    List<List<String>> lists = byDevice.computeIfAbsent(rows.getLong(1), ignored -> newKeyLists());
                    lists.get(NormalizedSpec.KeyKind.of(rows.getString(2)).ordinal()).add(rows.getString(3));
                }
            } finally {
                ids.free();
            }
        }
        Map<Long, MatchKeys> out = new HashMap<>();
        byDevice.forEach((id, lists) -> out.put(id, new MatchKeys(lists.get(0), lists.get(1), lists.get(2),
                lists.get(3))));
        return out;
    }

    private static List<List<String>> newKeyLists() {
        List<List<String>> lists = new ArrayList<>();
        for (int i = 0; i < NormalizedSpec.KeyKind.values().length; i++) {
            lists.add(new ArrayList<>());
        }
        return lists;
    }

    /** 장비들의 활성 토큰(발급 순). */
    static Map<Long, List<TokenRow>> tokens(Connection tx, List<Long> deviceIds) throws SQLException {
        Map<Long, List<TokenRow>> out = new LinkedHashMap<>();
        if (deviceIds.isEmpty()) {
            return out;
        }
        String sql = "SELECT device_id, id, label, created_at, last_used_at, token_hash FROM device.device_token"
                + " WHERE device_id = ANY(?) AND revoked_at IS NULL ORDER BY device_id, created_at, id";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            Array ids = tx.createArrayOf("bigint", deviceIds.toArray(new Long[0]));
            statement.setArray(1, ids);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    DeviceToken token = new DeviceToken(rows.getString(2), Optional.ofNullable(rows.getString(3)),
                            instant(rows, 4).orElseThrow(), instant(rows, 5));
                    out.computeIfAbsent(rows.getLong(1), ignored -> new ArrayList<>())
                            .add(new TokenRow(token, rows.getString(6).strip()));
                }
            } finally {
                ids.free();
            }
        }
        return out;
    }

    /** 장비들에만 붙인 로그 유형(붙인 순). 없는 장비는 빠진다. */
    static Map<Long, List<String>> logTypes(Connection tx, List<Long> deviceIds) throws SQLException {
        Map<Long, List<String>> out = new HashMap<>();
        if (deviceIds.isEmpty()) {
            return out;
        }
        String sql = "SELECT device_id, log_type_id FROM device.device_log_type WHERE device_id = ANY(?)"
                + " ORDER BY device_id, position";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            Array ids = tx.createArrayOf("bigint", deviceIds.toArray(new Long[0]));
            statement.setArray(1, ids);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    out.computeIfAbsent(rows.getLong(1), ignored -> new ArrayList<>()).add(rows.getString(2));
                }
            } finally {
                ids.free();
            }
        }
        return out;
    }

    /** 그 장비에만 붙인 목록을 통째로 바꾼다. */
    static void replaceLogTypes(Connection tx, long tenantId, long deviceId, List<String> logTypeIds)
            throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "DELETE FROM device.device_log_type WHERE device_id = ?")) {
            statement.setLong(1, deviceId);
            statement.executeUpdate();
        }
        if (logTypeIds.isEmpty()) {
            return;
        }
        String sql = "INSERT INTO device.device_log_type (tenant_id, device_id, log_type_id, position)"
                + " VALUES (?, ?, ?, ?)";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            int position = 0;
            for (String id : logTypeIds) {
                statement.setLong(1, tenantId);
                statement.setLong(2, deviceId);
                statement.setString(3, id);
                statement.setInt(4, position++);
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    /** 옛 칸 {@code log_type_id}가 남은 행(삭제된 장비 포함, 번호 순, 잠근다) — 이관(§4.16)이 옮긴다. */
    static List<Row> legacyLogTypeRows(Connection tx) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT " + COLUMNS
                + " FROM device.device WHERE log_type_id IS NOT NULL ORDER BY id FOR UPDATE")) {
            return rows(statement);
        }
    }

    static boolean nameTaken(Connection tx, long tenantId, String name, long exceptId) throws SQLException {
        String sql = "SELECT 1 FROM device.device WHERE tenant_id = ? AND name = ? AND deleted_at IS NULL AND id <> ?";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setLong(1, tenantId);
            statement.setString(2, name);
            statement.setLong(3, exceptId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    /**
     * 다른 장비가 가진 식별 키. 허용 출발지는 겹쳐도 되므로 보지 않는다.
     *
     * @return 키 → 가진 장비 번호
     */
    static Map<NormalizedSpec.Key, Long> keyOwners(Connection tx, long tenantId, List<NormalizedSpec.Key> keys,
            long exceptId) throws SQLException {
        List<NormalizedSpec.Key> exclusive = keys.stream().filter(key -> key.kind().exclusive()).toList();
        Map<NormalizedSpec.Key, Long> owners = new LinkedHashMap<>();
        if (exclusive.isEmpty()) {
            return owners;
        }
        String sql = "SELECT kind, match_value, device_id FROM device.device_match_key WHERE tenant_id = ?"
                + " AND kind <> 'allowed_source' AND device_id <> ? AND match_value = ANY(?)";
        Map<String, Long> found = new HashMap<>();
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setLong(1, tenantId);
            statement.setLong(2, exceptId);
            Array values = tx.createArrayOf("varchar",
                    exclusive.stream().map(NormalizedSpec.Key::matchValue).toArray(String[]::new));
            statement.setArray(3, values);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    found.put(rows.getString(1) + "\n" + rows.getString(2), rows.getLong(3));
                }
            } finally {
                values.free();
            }
        }
        for (NormalizedSpec.Key key : exclusive) {
            Long owner = found.get(key.kind().wire + "\n" + key.matchValue());
            if (owner != null) {
                owners.put(key, owner);
            }
        }
        return owners;
    }

    static long countLive(Connection tx) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT count(*) FROM device.device WHERE deleted_at IS NULL");
                ResultSet rows = statement.executeQuery()) {
            rows.next();
            return rows.getLong(1);
        }
    }

    static long countLiveUsingType(Connection tx, long code) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT count(*) FROM device.device WHERE deleted_at IS NULL AND device_type_code = ?")) {
            statement.setLong(1, code);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    static boolean empty(Connection tx) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT NOT EXISTS (SELECT 1 FROM device.device)");
                ResultSet rows = statement.executeQuery()) {
            rows.next();
            return rows.getBoolean(1);
        }
    }

    static long nextId(Connection tx) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT nextval('device.device_id_seq')");
                ResultSet rows = statement.executeQuery()) {
            rows.next();
            return rows.getLong(1);
        }
    }

    /** 씨앗이 번호를 정해 넣은 뒤, 다음 번호가 그보다 크게 한다(번호를 다시 쓰지 않는다). */
    static void advanceIdsPast(Connection tx, long id) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT setval('device.device_id_seq', greatest(?, (SELECT last_value FROM device.device_id_seq)))")) {
            statement.setLong(1, id);
            statement.execute();
        }
    }

    static void insert(Connection tx, Row row) throws SQLException {
        String sql = "INSERT INTO device.device (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setLong(1, row.id());
            statement.setLong(2, row.tenantId());
            statement.setLong(3, row.siteId());
            statement.setString(4, row.name());
            statement.setLong(5, row.deviceTypeCode());
            statement.setString(6, row.identMode().wire());
            setText(statement, 7, row.logTypeId());
            setText(statement, 8, row.timezone());
            statement.setBoolean(9, row.enabled());
            statement.setLong(10, row.revision());
            setTime(statement, 11, row.deletedAt());
            setTime(statement, 12, Optional.of(row.createdAt()));
            setTime(statement, 13, Optional.of(row.updatedAt()));
            statement.setBoolean(14, row.useDeviceTypeLogTypes());
            statement.executeUpdate();
        }
    }

    static void update(Connection tx, Row row) throws SQLException {
        String sql = "UPDATE device.device SET site_id = ?, name = ?, device_type_code = ?, ident_mode = ?,"
                + " log_type_id = ?, timezone = ?, enabled = ?, revision = ?, deleted_at = ?, updated_at = ?,"
                + " use_device_type_log_types = ? WHERE id = ?";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setLong(1, row.siteId());
            statement.setString(2, row.name());
            statement.setLong(3, row.deviceTypeCode());
            statement.setString(4, row.identMode().wire());
            setText(statement, 5, row.logTypeId());
            setText(statement, 6, row.timezone());
            statement.setBoolean(7, row.enabled());
            statement.setLong(8, row.revision());
            setTime(statement, 9, row.deletedAt());
            setTime(statement, 10, Optional.of(row.updatedAt()));
            statement.setBoolean(11, row.useDeviceTypeLogTypes());
            statement.setLong(12, row.id());
            statement.executeUpdate();
        }
    }

    static void replaceKeys(Connection tx, long tenantId, long deviceId, List<NormalizedSpec.Key> keys)
            throws SQLException {
        deleteKeys(tx, deviceId);
        String sql = "INSERT INTO device.device_match_key (device_id, tenant_id, kind, position, value, match_value)"
                + " VALUES (?, ?, ?, ?, ?, ?)";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            int position = 0;
            for (NormalizedSpec.Key key : keys) {
                statement.setLong(1, deviceId);
                statement.setLong(2, tenantId);
                statement.setString(3, key.kind().wire);
                statement.setInt(4, position++);
                statement.setString(5, key.value());
                statement.setString(6, key.matchValue());
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    static void deleteKeys(Connection tx, long deviceId) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "DELETE FROM device.device_match_key WHERE device_id = ?")) {
            statement.setLong(1, deviceId);
            statement.executeUpdate();
        }
    }

    static int countActiveTokens(Connection tx, long deviceId) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT count(*) FROM device.device_token WHERE device_id = ? AND revoked_at IS NULL")) {
            statement.setLong(1, deviceId);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    static void insertToken(Connection tx, long tenantId, long deviceId, String id, Optional<String> label,
            String sha256, Instant createdAt) throws SQLException {
        String sql = "INSERT INTO device.device_token (id, device_id, tenant_id, label, token_hash, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?)";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setString(1, id);
            statement.setLong(2, deviceId);
            statement.setLong(3, tenantId);
            setText(statement, 4, label);
            statement.setString(5, sha256);
            setTime(statement, 6, Optional.of(createdAt));
            statement.executeUpdate();
        }
    }

    /**
     * 토큰을 폐기한다.
     *
     * @param tokenId 빈 값이면 그 장비의 활성 토큰 전부
     * @return 폐기한 수
     */
    static int revokeTokens(Connection tx, long deviceId, Optional<String> tokenId, Instant at) throws SQLException {
        String sql = "UPDATE device.device_token SET revoked_at = ? WHERE device_id = ? AND revoked_at IS NULL"
                + (tokenId.isPresent() ? " AND id = ?" : "");
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            setTime(statement, 1, Optional.of(at));
            statement.setLong(2, deviceId);
            if (tokenId.isPresent()) {
                statement.setString(3, tokenId.get());
            }
            return statement.executeUpdate();
        }
    }

    /** 출발지 IP 키 전부(삭제되지 않은 장비의 것). */
    static List<String> sourceIps(Connection tx, long tenantId) throws SQLException {
        String sql = "SELECT match_value FROM device.device_match_key WHERE tenant_id = ? AND kind = 'ip'";
        List<String> out = new ArrayList<>();
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setLong(1, tenantId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    out.add(rows.getString(1));
                }
            }
        }
        return out;
    }

    private static List<Row> rows(PreparedStatement statement) throws SQLException {
        List<Row> out = new ArrayList<>();
        try (ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                out.add(row(rows));
            }
        }
        return out;
    }

    private static Row row(ResultSet rows) throws SQLException {
        String mode = rows.getString(6);
        return new Row(rows.getLong(1), rows.getLong(2), rows.getLong(3), rows.getString(4), rows.getLong(5),
                IdentMode.of(mode).orElseThrow(() -> new IllegalStateException("DB에 모르는 식별 방법: " + mode)),
                Optional.ofNullable(rows.getString(7)), Optional.ofNullable(rows.getString(8)), rows.getBoolean(9),
                rows.getLong(10), instant(rows, 11), instant(rows, 12).orElseThrow(),
                instant(rows, 13).orElseThrow(), rows.getBoolean(14));
    }

    private static Optional<Instant> instant(ResultSet rows, int column) throws SQLException {
        OffsetDateTime value = rows.getObject(column, OffsetDateTime.class);
        return value == null ? Optional.empty() : Optional.of(value.toInstant());
    }

    private static void setText(PreparedStatement statement, int index, Optional<String> value) throws SQLException {
        if (value.isPresent()) {
            statement.setString(index, value.get());
        } else {
            statement.setNull(index, Types.VARCHAR);
        }
    }

    private static void setTime(PreparedStatement statement, int index, Optional<Instant> value)
            throws SQLException {
        if (value.isPresent()) {
            statement.setObject(index, OffsetDateTime.ofInstant(value.get(), ZoneOffset.UTC));
        } else {
            statement.setNull(index, Types.TIMESTAMP_WITH_TIMEZONE);
        }
    }

    private static void bind(PreparedStatement statement, List<Object> values) throws SQLException {
        for (int i = 0; i < values.size(); i++) {
            Object value = values.get(i);
            if (value instanceof Long number) {
                statement.setLong(i + 1, number);
            } else {
                statement.setString(i + 1, (String) value);
            }
        }
    }

    /**
     * 목록 커서의 내용: 앞 쪽 마지막 행의 (이름, 번호).
     *
     * @param name 이름
     * @param id 번호
     */
    record Cursor(String name, long id) {
    }
}
