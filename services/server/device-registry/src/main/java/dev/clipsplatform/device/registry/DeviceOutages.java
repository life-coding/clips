package dev.clipsplatform.device.registry;

// 장비 수신 끊김 기록 (작업 H39 할 일 6, docs/spec/report.md RP-R10, spec/openapi/device-registry.yaml listDeviceOutages).
//
// 표 device.device_outage(V2). 끊김 하나 = 행 하나: 시작(끊기기 전 마지막 수신)과 끝(다시 받은 것을 본 시각, 열려 있으면 null).
// 여는·닫는 판단은 기록기(app-visibility-ops OutageRecorder)가 한다 — 이 클래스는 저장과 기간 합계만 한다. 합계는 SQL에서 낸다:
// 보고서 머리와 위젯·API가 같은 계산을 쓰게 해 화면과 파일의 숫자가 같다(RP-R12).

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;

/** 끊김 저장소. 상태가 없고 DB가 동시성을 맡으므로 스레드 안전하다. */
public final class DeviceOutages {

    /** 보관(일). 1h 롤업 보관(400일)과 같다 — 보고서가 되돌아보는 가장 긴 지평이다(storage.properties rollup.retention_days.1h). */
    public static final int RETENTION_DAYS = 400;

    private final DataSource dataSource;

    /** @param dataSource device 스키마(V2 이상)가 있는 DB */
    @SuppressFBWarnings(value = "EI_EXPOSE_REP2", justification = "데이터 소스는 server 전체가 함께 쓰는 공유 객체다(스레드 안전)")
    public DeviceOutages(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** 열린 끊김 하나. */
    public record Open(long tenantId, long deviceId, Instant startedAt) {
    }

    /**
     * 기간 안 장비 하나의 합계.
     *
     * @param outageSeconds {@code [from, to)}에 걸친 끊긴 시간(초). 열린 끊김은 {@code min(now, to)}까지
     */
    public record DeviceTotal(long deviceId, String name, long deviceTypeCode, long outageSeconds, int outages,
            boolean open) {
    }

    /** 기간 합계. {@code devices}는 끊긴 시간 내림차순, 같으면 장비 번호 오름차순. */
    public record Totals(List<DeviceTotal> devices, Optional<Instant> recordedSince) {

        public Totals {
            devices = List.copyOf(devices);
        }

        /** 끊김이 있던 장비 수. */
        public int deviceCount() {
            return devices.size();
        }

        /** 끊긴 시간 합(초). */
        public long totalSeconds() {
            return devices.stream().mapToLong(DeviceTotal::outageSeconds).sum();
        }
    }

    /**
     * 기록기가 처음 돈 시각을 남긴다(이미 있으면 그대로). recorded_since의 근거다.
     *
     * @throws RegistryStorageException DB 실패
     */
    public void markRecorderStarted(Instant now) {
        update("끊김 기록 시작 표시", "INSERT INTO device.device_outage_recorder (id, started_at) VALUES (1, ?) "
                + "ON CONFLICT (id) DO NOTHING", statement -> statement.setObject(1, utc(now)));
    }

    /**
     * 열린 끊김 전부(모든 테넌트). 기록기가 기동 때 한 번 읽는다.
     *
     * @throws RegistryStorageException DB 실패
     */
    public List<Open> openOutages() {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT tenant_id, device_id, started_at FROM device.device_outage WHERE ended_at IS NULL");
                ResultSet rows = statement.executeQuery()) {
            List<Open> out = new ArrayList<>();
            while (rows.next()) {
                out.add(new Open(rows.getLong(1), rows.getLong(2), rows.getObject(3, OffsetDateTime.class).toInstant()));
            }
            return out;
        } catch (SQLException e) {
            throw new RegistryStorageException("열린 끊김 읽기", e);
        }
    }

    /**
     * 끊김을 연다. 그 장비에 이미 열린 끊김이 있거나 같은 시작이 있으면 아무것도 하지 않는다(다시 불러도 된다).
     *
     * @throws RegistryStorageException DB 실패(장비가 대장에 없으면 외래 키 위반도 여기다)
     */
    public void open(long tenantId, long deviceId, Instant startedAt) {
        update("끊김 열기", "INSERT INTO device.device_outage (tenant_id, device_id, started_at) VALUES (?, ?, ?) "
                + "ON CONFLICT DO NOTHING", statement -> {
                    statement.setLong(1, tenantId);
                    statement.setLong(2, deviceId);
                    statement.setObject(3, utc(startedAt));
                });
    }

    /**
     * 열린 끊김을 닫는다. 끝이 시작보다 이르면 시작으로 둔다(시계 차이). 열린 것이 없으면 아무것도 하지 않는다.
     *
     * @throws RegistryStorageException DB 실패
     */
    public void close(long tenantId, long deviceId, Instant endedAt) {
        update("끊김 닫기", "UPDATE device.device_outage SET ended_at = greatest(started_at, ?) "
                + "WHERE tenant_id = ? AND device_id = ? AND ended_at IS NULL", statement -> {
                    statement.setObject(1, utc(endedAt));
                    statement.setLong(2, tenantId);
                    statement.setLong(3, deviceId);
                });
    }

    /**
     * 보관 기간이 지난 닫힌 끊김을 지운다.
     *
     * @return 지운 행 수
     * @throws RegistryStorageException DB 실패
     */
    public int purge(Instant now) {
        Instant before = now.minus(java.time.Duration.ofDays(RETENTION_DAYS));
        return update("지난 끊김 지우기", "DELETE FROM device.device_outage WHERE ended_at IS NOT NULL AND ended_at < ?",
                statement -> statement.setObject(1, utc(before)));
    }

    /**
     * 기간 {@code [from, to)} 안의 장비별 끊긴 시간. 삭제된 장비는 뺀다.
     *
     * @param types 장비 유형 코드. 비면 모든 유형
     * @param now 열린 끊김의 끝으로 쓴다({@code min(now, to)})
     * @throws IllegalArgumentException {@code from}이 {@code to}보다 늦다
     * @throws RegistryStorageException DB 실패
     */
    public Totals totals(long tenantId, Instant from, Instant to, Set<Long> types, Instant now) {
        if (from.isAfter(to)) {
            throw new IllegalArgumentException("from이 to보다 늦다");
        }
        Instant cap = now.isBefore(to) ? now : to;
        // 걸친 부분 = least(끝 또는 cap, to) − greatest(시작, from). 음수(아직 시작 전 등)는 빼려고 WHERE에서 다시 거른다.
        String sql = "SELECT o.device_id, d.name, d.device_type_code, "
                + "sum(extract(epoch FROM least(coalesce(o.ended_at, ?), ?) - greatest(o.started_at, ?)))::bigint, "
                + "count(*), bool_or(o.ended_at IS NULL) "
                + "FROM device.device_outage o JOIN device.device d ON d.id = o.device_id AND d.deleted_at IS NULL "
                + "WHERE o.tenant_id = ? AND o.started_at < ? AND (o.ended_at IS NULL OR o.ended_at > ?) "
                + "AND least(coalesce(o.ended_at, ?), ?) > greatest(o.started_at, ?) "
                + "AND (cardinality(?::bigint[]) = 0 OR d.device_type_code = ANY(?::bigint[])) "
                + "GROUP BY o.device_id, d.name, d.device_type_code ORDER BY 4 DESC, 1";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            Array codes = connection.createArrayOf("bigint", types.toArray(new Long[0]));
            int at = 1;
            statement.setObject(at++, utc(cap));
            statement.setObject(at++, utc(to));
            statement.setObject(at++, utc(from));
            statement.setLong(at++, tenantId);
            statement.setObject(at++, utc(to));
            statement.setObject(at++, utc(from));
            statement.setObject(at++, utc(cap));
            statement.setObject(at++, utc(to));
            statement.setObject(at++, utc(from));
            statement.setArray(at++, codes);
            statement.setArray(at, codes);
            List<DeviceTotal> devices = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    devices.add(new DeviceTotal(rows.getLong(1), rows.getString(2), rows.getLong(3),
                            Math.max(0, rows.getLong(4)), rows.getInt(5), rows.getBoolean(6)));
                }
            }
            return new Totals(devices, recordedSince(connection));
        } catch (SQLException e) {
            throw new RegistryStorageException("기간 끊김 합계", e);
        }
    }

    /** 기록을 시작한 시각 = 기록기 표시와 가장 이른 끊김 중 이른 것. */
    private static Optional<Instant> recordedSince(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT least((SELECT started_at FROM device.device_outage_recorder WHERE id = 1), "
                        + "(SELECT min(started_at) FROM device.device_outage))");
                ResultSet rows = statement.executeQuery()) {
            OffsetDateTime at = rows.next() ? rows.getObject(1, OffsetDateTime.class) : null;
            return Optional.ofNullable(at).map(OffsetDateTime::toInstant);
        }
    }

    @FunctionalInterface
    private interface Binder {
        void bind(PreparedStatement statement) throws SQLException;
    }

    private int update(String what, String sql, Binder binder) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            binder.bind(statement);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new RegistryStorageException(what, e);
        }
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
