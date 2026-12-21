package dev.clipsplatform.data.ingestconfig;

// 장비 유형: 내장(콘텐츠 팩, 읽기만) + 사용자 정의(data.device_type, 코드 1000+).
// 규칙: spec/openapi/device-registry.yaml /api/v1/device-types, data-query.yaml DeviceTypeDefinition(A9 확정).

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import dev.clipsplatform.device.registry.ConfigChangeLog;
import dev.clipsplatform.device.registry.DeviceRegistry;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/** 장비 유형 서비스. 스레드 안전하다(상태는 DB와 불변 콘텐츠에만 있다). */
public final class DeviceTypes {

    /** spec: 사용자 정의 코드는 1000부터. */
    public static final long FIRST_CUSTOM_CODE = 1000;

    /** spec: 사용자 정의 상한 1,000개(폐기 포함 — 코드를 다시 쓰지 않으므로). */
    public static final int MAX_CUSTOM = 1000;

    /** spec DeviceTypeDefinition.name(대문자로 바꾼 뒤). */
    private static final Pattern NAME = Pattern.compile("^[A-Z][A-Z0-9]*(?:[-_][A-Z0-9]+)*$");

    /** spec: 미분류 묶음 예약어. */
    private static final String RESERVED = "OTHER";

    private static final int MIN_NAME = 2;
    private static final int MAX_NAME = 32;
    private static final int MAX_DISPLAY_NAME = 32;

    private final DataSource dataSource;
    private final ConfigChangeLog changeLog;
    private final ContentPack content;
    private final DeviceRegistry registry;
    private final Clock clock;

    @SuppressFBWarnings(value = "EI_EXPOSE_REP2", justification = "데이터 소스·서비스는 server 전체가 함께 쓰는 공유 객체다(스레드 안전). 복사할 수 있는 값이 아니다")
    public DeviceTypes(DataSource dataSource, ConfigChangeLog changeLog, ContentPack content, DeviceRegistry registry,
            Clock clock) {
        this.dataSource = dataSource;
        this.changeLog = changeLog;
        this.content = content;
        this.registry = registry;
        this.clock = clock;
    }

    /**
     * 장비 유형 목록(코드 오름차순).
     *
     * @param builtin 빈 값이면 모두, {@code true}면 내장만, {@code false}면 사용자 정의만
     * @param includeRetired 폐기된 유형도 담는가
     */
    public List<DeviceType> list(Optional<Boolean> builtin, boolean includeRetired) {
        List<DeviceType> all = new ArrayList<>();
        if (builtin.isEmpty() || builtin.get()) {
            all.addAll(content.deviceTypes().values());
        }
        if (builtin.isEmpty() || !builtin.get()) {
            all.addAll(Tx.read(dataSource, "장비 유형 목록", DeviceTypes::custom));
        }
        return all.stream().filter(type -> includeRetired || !type.retired())
                .sorted(Comparator.comparingLong(DeviceType::code)).toList();
    }

    /**
     * 장비 유형 이름 → 코드(알람 룰 {@code applies_to} 풀이, 작업 H35). 이름 비교는 유일성 규칙과 같다(대소문자 무시, {@code -}와
     * {@code _}는 같은 글자 — {@link #nameKey}). 폐기된 유형은 풀지 않는다 — 옛 IPS(코드 6)처럼 같은 이름을 다른 코드가 이어받았을 수 있다.
     * 내장은 메모리에서, 사용자 정의는 DB에서 찾는다.
     *
     * @param name 룰에 적힌 이름(사용자 입력이다 — 길이 규칙 밖이면 찾지 않는다)
     * @return 코드. 모르는 이름·폐기된 유형이면 빈 값
     * @throws ConfigStorageException 사용자 정의 유형을 읽을 수 없다
     */
    public OptionalLong codeOf(String name) {
        if (name == null || name.length() < MIN_NAME || name.length() > MAX_NAME) {
            return OptionalLong.empty();
        }
        String key = nameKey(name);
        for (DeviceType type : content.deviceTypes().values()) {
            if (!type.retired() && nameKey(type.name()).equals(key)) {
                return OptionalLong.of(type.code());
            }
        }
        return Tx.read(dataSource, "장비 유형 이름 조회", tx -> {
            try (PreparedStatement statement = tx.prepareStatement(
                    "SELECT code FROM data.device_type WHERE name_key = ? AND NOT retired")) {
                statement.setString(1, key);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? OptionalLong.of(rows.getLong(1)) : OptionalLong.empty();
                }
            }
        });
    }

    /** 장비 유형 하나(폐기된 것 포함). */
    public Optional<DeviceType> get(long code) {
        if (code <= ContentPack.MAX_BUILTIN_CODE) {
            return Optional.ofNullable(content.deviceTypes().get(code));
        }
        return Tx.read(dataSource, "장비 유형 조회", tx -> find(tx, code, false));
    }

    /**
     * 사용자 정의 장비 유형을 등록하고 리비전을 올린다.
     *
     * @throws ConfigRejection 400 모양, 409 이름 겹침, 422 없는 기본 로그 유형·상한
     * @throws ConfigStorageException DB 실패
     */
    public DeviceType create(DeviceTypeSpec spec, String actor) throws ConfigRejection {
        Normalized normalized = normalize(spec);
        return Tx.write(dataSource, changeLog, "장비 유형 등록", tx -> {
            List<DeviceType> custom = custom(tx);
            if (custom.size() >= MAX_CUSTOM) {
                throw new ConfigRejection(ConfigRejection.Kind.DEVICE_TYPE_REJECTED,
                        "사용자 정의 장비 유형 상한(" + MAX_CUSTOM + "개, 폐기 포함)에 닿았다");
            }
            checkName(normalized.name(), custom, OptionalLong.empty());
            checkLogType(tx, spec.defaultLogTypeId());
            long code = custom.stream().mapToLong(DeviceType::code).max().orElse(FIRST_CUSTOM_CODE - 1) + 1;
            long revision = changeLog.record(tx, actor, "장비 유형 등록 " + code);
            DeviceType created = new DeviceType(code, normalized.name(), normalized.displayName(), false,
                    spec.ocsfDeviceTypeId(), false, spec.defaultLogTypeId(), OptionalLong.of(revision));
            insert(tx, created);
            return new Tx.Committed<>(created, revision);
        });
    }

    /**
     * 사용자 정의 장비 유형을 본문 전체로 바꿔 쓴다. 코드는 바뀌지 않는다.
     *
     * @return 앞뒤
     * @throws ConfigRejection 404, 409 내장·폐기·이름 겹침, 422 없는 기본 로그 유형
     * @throws ConfigStorageException DB 실패
     */
    public Change update(long code, DeviceTypeSpec spec, String actor) throws ConfigRejection {
        if (code <= ContentPack.MAX_BUILTIN_CODE) {
            throw builtinOrMissing(code);
        }
        Normalized normalized = normalize(spec);
        return Tx.write(dataSource, changeLog, "장비 유형 수정", tx -> {
            DeviceType before = find(tx, code, true)
                    .orElseThrow(() -> new ConfigRejection(ConfigRejection.Kind.NOT_FOUND, "그런 장비 유형이 없다"));
            if (before.retired()) {
                throw new ConfigRejection(ConfigRejection.Kind.DEVICE_TYPE_RETIRED, "폐기된 장비 유형은 고칠 수 없다");
            }
            checkName(normalized.name(), custom(tx), OptionalLong.of(code));
            checkLogType(tx, spec.defaultLogTypeId());
            long revision = changeLog.record(tx, actor, "장비 유형 수정 " + code);
            DeviceType after = new DeviceType(code, normalized.name(), normalized.displayName(), false,
                    spec.ocsfDeviceTypeId(), false, spec.defaultLogTypeId(), OptionalLong.of(revision));
            update(tx, after, false);
            return new Tx.Committed<>(new Change(before, after), revision);
        });
    }

    /**
     * 수정 앞뒤.
     *
     * @param before 바꾸기 전
     * @param after 바꾼 뒤
     */
    public record Change(DeviceType before, DeviceType after) {
    }

    /**
     * 사용자 정의 장비 유형을 폐기한다. 멱등이다.
     *
     * @return 폐기 전 유형. 이미 폐기됐으면 빈 값(리비전을 올리지 않는다)
     * @throws ConfigRejection 404, 409 내장·쓰는 장비가 있다(detail에 장비 수)
     * @throws ConfigStorageException DB 실패
     */
    public Optional<DeviceType> retire(long code, String actor) throws ConfigRejection {
        if (code <= ContentPack.MAX_BUILTIN_CODE) {
            throw builtinOrMissing(code);
        }
        return Tx.write(dataSource, changeLog, "장비 유형 폐기", tx -> {
            DeviceType before = find(tx, code, true)
                    .orElseThrow(() -> new ConfigRejection(ConfigRejection.Kind.NOT_FOUND, "그런 장비 유형이 없다"));
            if (before.retired()) {
                return new Tx.Committed<>(Optional.<DeviceType>empty(), 0);
            }
            long inUse = registry.countLiveUsingType(tx, code);
            if (inUse > 0) {
                // spec: 장비의 파서 선택이 갑자기 바뀌지 않게 막는다. detail에 장비 수를 적는다.
                throw new ConfigRejection(ConfigRejection.Kind.DEVICE_TYPE_IN_USE,
                        "삭제되지 않은 장비 " + inUse + "대가 이 장비 유형을 쓴다");
            }
            long revision = changeLog.record(tx, actor, "장비 유형 폐기 " + code);
            update(tx, new DeviceType(code, before.name(), before.displayName(), false, before.ocsfDeviceTypeId(),
                    true, before.defaultLogTypeId(), OptionalLong.of(revision)), true);
            return new Tx.Committed<>(Optional.of(before), revision);
        });
    }

    /** 사용자 정의 장비 유형 전부(폐기 포함, 코드 오름차순). 스냅샷과 참조 대장이 자기 트랜잭션에서 읽는다. */
    static List<DeviceType> custom(Connection tx) throws SQLException {
        List<DeviceType> out = new ArrayList<>();
        try (PreparedStatement statement = tx.prepareStatement("SELECT code, name, display_name, ocsf_device_type_id,"
                + " retired, default_log_type_id, revision FROM data.device_type ORDER BY code");
                ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                out.add(row(rows));
            }
        }
        return out;
    }

    private ConfigRejection builtinOrMissing(long code) {
        return content.deviceTypes().containsKey(code)
                ? new ConfigRejection(ConfigRejection.Kind.DEVICE_TYPE_BUILTIN, "내장 장비 유형은 고치거나 폐기할 수 없다")
                : new ConfigRejection(ConfigRejection.Kind.NOT_FOUND, "그런 장비 유형이 없다");
    }

    /**
     * 이름 규칙(spec DeviceTypeDefinition "ID 규칙"): 앞뒤 공백 제거, 로케일 무관 대문자, 패턴·길이, {@code OTHER} 금지.
     */
    private static Normalized normalize(DeviceTypeSpec spec) throws ConfigRejection {
        List<ConfigRejection.Item> problems = new ArrayList<>();
        String name = spec.name().strip().toUpperCase(Locale.ROOT);
        if (name.length() < MIN_NAME || name.length() > MAX_NAME || !NAME.matcher(name).matches()
                || RESERVED.equals(name)) {
            problems.add(ConfigRejection.Item.at("/name",
                    "2~32자, A-Z·0-9·_·-, 글자로 시작하고 글자·숫자로 끝나며 구분자가 이어지지 않는다. OTHER는 예약어다"));
        }
        String displayName = spec.displayName().strip();
        if (displayName.isEmpty() || displayName.length() > MAX_DISPLAY_NAME) {
            problems.add(ConfigRejection.Item.at("/display_name", "1~32자"));
        }
        if (spec.ocsfDeviceTypeId().filter(id -> id < 0 || id > Integer.MAX_VALUE).isPresent()) {
            problems.add(ConfigRejection.Item.at("/ocsf_device_type_id", "0 이상의 정수"));
        }
        if (!problems.isEmpty()) {
            throw new ConfigRejection(ConfigRejection.Kind.INVALID, "요청 본문의 값이 규칙에 맞지 않는다", problems);
        }
        return new Normalized(name, displayName);
    }

    private record Normalized(String name, String displayName) {
    }

    /** 유일성: 대소문자 무시, {@code -}와 {@code _}를 같은 글자로. 비교 대상은 폐기되지 않은 내장·사용자 유형이다. */
    private void checkName(String name, List<DeviceType> custom, OptionalLong exceptCode) throws ConfigRejection {
        String key = nameKey(name);
        List<DeviceType> live = new ArrayList<>(content.deviceTypes().values());
        live.addAll(custom);
        for (DeviceType type : live) {
            boolean self = exceptCode.isPresent() && exceptCode.getAsLong() == type.code();
            if (!self && !type.retired() && nameKey(type.name()).equals(key)) {
                throw new ConfigRejection(ConfigRejection.Kind.DEVICE_TYPE_NAME_CONFLICT,
                        "같은 이름의 장비 유형이 이미 있다(대소문자 무시, -와 _는 같은 글자)");
            }
        }
    }

    private void checkLogType(Connection tx, Optional<String> logTypeId) throws SQLException, ConfigRejection {
        if (logTypeId.isPresent() && !content.logTypeIds().contains(logTypeId.get())
                && !LogTypeStore.ids(tx).contains(logTypeId.get())) {
            throw new ConfigRejection(ConfigRejection.Kind.DEVICE_TYPE_REJECTED, "default_log_type_id가 없는 로그 유형이다");
        }
    }

    static String nameKey(String name) {
        return name.toUpperCase(Locale.ROOT).replace('-', '_');
    }

    private static Optional<DeviceType> find(Connection tx, long code, boolean forUpdate) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT code, name, display_name, ocsf_device_type_id,"
                + " retired, default_log_type_id, revision FROM data.device_type WHERE code = ?"
                + (forUpdate ? " FOR UPDATE" : ""))) {
            statement.setLong(1, code);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(row(rows)) : Optional.empty();
            }
        }
    }

    private void insert(Connection tx, DeviceType type) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.device_type (code, name, name_key,"
                + " display_name, ocsf_device_type_id, default_log_type_id, retired, revision, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            OffsetDateTime now = now();
            statement.setLong(1, type.code());
            statement.setString(2, type.name());
            statement.setString(3, nameKey(type.name()));
            statement.setString(4, type.displayName());
            setOcsf(statement, 5, type.ocsfDeviceTypeId());
            Tx.setText(statement, 6, type.defaultLogTypeId());
            statement.setBoolean(7, type.retired());
            statement.setLong(8, type.revision().orElseThrow());
            statement.setObject(9, now);
            statement.setObject(10, now);
            statement.executeUpdate();
        }
    }

    private void update(Connection tx, DeviceType type, boolean retired) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("UPDATE data.device_type SET name = ?, name_key = ?,"
                + " display_name = ?, ocsf_device_type_id = ?, default_log_type_id = ?, retired = ?, revision = ?,"
                + " updated_at = ? WHERE code = ?")) {
            statement.setString(1, type.name());
            statement.setString(2, nameKey(type.name()));
            statement.setString(3, type.displayName());
            setOcsf(statement, 4, type.ocsfDeviceTypeId());
            Tx.setText(statement, 5, type.defaultLogTypeId());
            statement.setBoolean(6, retired);
            statement.setLong(7, type.revision().orElseThrow());
            statement.setObject(8, now());
            statement.setLong(9, type.code());
            statement.executeUpdate();
        }
    }

    private static void setOcsf(PreparedStatement statement, int index, Optional<Long> value) throws SQLException {
        if (value.isPresent()) {
            statement.setInt(index, Math.toIntExact(value.get()));
        } else {
            statement.setNull(index, Types.INTEGER);
        }
    }

    private static DeviceType row(ResultSet rows) throws SQLException {
        int ocsf = rows.getInt(4);
        Optional<Long> ocsfId = rows.wasNull() ? Optional.empty() : Optional.of((long) ocsf);
        return new DeviceType(rows.getLong(1), rows.getString(2), rows.getString(3), false, ocsfId,
                rows.getBoolean(5), Optional.ofNullable(rows.getString(6)), OptionalLong.of(rows.getLong(7)));
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }
}
