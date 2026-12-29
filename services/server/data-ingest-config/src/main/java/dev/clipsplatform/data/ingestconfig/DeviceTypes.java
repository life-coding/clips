package dev.clipsplatform.data.ingestconfig;

// 장비 유형: 내장(콘텐츠 팩, 읽기만) + 사용자 정의(data.device_type, 코드 1000+).
// 규칙: spec/openapi/device-registry.yaml /api/v1/device-types, data-query.yaml DeviceTypeDefinition(A9 확정).

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import dev.clipsplatform.device.registry.ConfigChangeLog;
import dev.clipsplatform.device.registry.DeviceRegistry;
import dev.clipsplatform.device.registry.LogTypeEntry;
import dev.clipsplatform.device.registry.SelectionIssue;
import java.util.Map;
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

    static final int MIN_NAME = 2;
    static final int MAX_NAME = 32;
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
        return Tx.read(dataSource, "장비 유형 목록", tx -> {
            LogTypeLists lists = LogTypeLists.load(tx, content);
            List<DeviceType> all = new ArrayList<>();
            if (builtin.isEmpty() || builtin.get()) {
                all.addAll(content.deviceTypes().values());
            }
            if (builtin.isEmpty() || !builtin.get()) {
                all.addAll(custom(tx));
            }
            return all.stream().filter(type -> includeRetired || !type.retired())
                    .sorted(Comparator.comparingLong(DeviceType::code)).map(type -> type.withLists(lists)).toList();
        });
    }

    /** 장비 유형 하나(폐기된 것 포함). 목록(v3 {@code log_types})을 푼 값이다. */
    public Optional<DeviceType> get(long code) {
        return Tx.read(dataSource, "장비 유형 조회", tx -> find(tx, code).map(type -> {
            try {
                return type.withLists(LogTypeLists.load(tx, content));
            } catch (SQLException e) {
                throw new ConfigStorageException("장비 유형 목록 조회", e);
            }
        }));
    }

    /** 내장은 콘텐츠, 사용자 정의는 표에서(폐기된 것 포함). 목록은 풀지 않은 값이다. */
    private Optional<DeviceType> find(Connection tx, long code) throws SQLException {
        return code <= ContentPack.MAX_BUILTIN_CODE ? Optional.ofNullable(content.deviceTypes().get(code))
                : find(tx, code, false);
    }

    /**
     * 장비 유형에 붙인 사용자 유형 목록을 통째로 바꾼다(spec putDeviceTypeLogTypes, ingest-config.md §4.14 붙이기·떼기). 내장·사용자 유형
     * 모두 된다. 이 유형을 쓰는 장비마다의 새 유효 목록(그리고 장비 유형 목록 자체)을 §4.12 R5로 본 뒤 저장하고 리비전을 하나 올린다.
     *
     * @param logTypeIds 붙일 사용자 유형(이 순서). 겹치면 앞의 것만
     * @return 앞뒤(감사가 전후 목록을 남긴다 — IC-N18·AC-R15)
     * @throws ConfigRejection 404 없는 장비 유형, 409 폐기됨({@code DEVICE_TYPE_RETIRED})·겹침({@code SELECTION_CONFLICT}),
     *     422 모르는 로그 유형·기본 제공 묶음({@code UNKNOWN_REFERENCE})·상한({@code LIMIT_EXCEEDED})
     */
    public Change putLogTypes(long code, List<String> logTypeIds, String actor) throws ConfigRejection {
        return Tx.write(dataSource, changeLog, "장비 유형 로그 유형 목록", tx -> {
            DeviceType stored = (code <= ContentPack.MAX_BUILTIN_CODE ? find(tx, code) : find(tx, code, true))
                    .orElseThrow(() -> new ConfigRejection(ConfigRejection.Kind.NOT_FOUND, "그런 장비 유형이 없다"));
            if (stored.retired()) {
                throw new ConfigRejection(ConfigRejection.Kind.DEVICE_TYPE_RETIRED, "폐기된 장비 유형의 목록은 바꿀 수 없다");
            }
            LogTypeLists lists = LogTypeLists.load(tx, content);
            List<String> next = attachable(lists, logTypeIds, "/log_type_ids");
            DeviceType before = stored.withLists(lists);
            if (next.equals(lists.attachedTo(code))) {
                return new Tx.Committed<>(new Change(before, before), 0);
            }
            LogTypeLists changed = lists.withAttached(code, next);
            checkDeviceTypeLists(tx, changed, code, Map.of());
            long revision = changeLog.record(tx, actor, "장비 유형 " + code + " 로그 유형 목록");
            writeAttached(tx, code, next, actor, clock);
            if (!stored.builtin()) {
                touch(tx, code, revision);
            }
            DeviceType after = new DeviceType(stored.code(), stored.name(), stored.displayName(), stored.builtin(),
                    stored.ocsfDeviceTypeId(), stored.retired(), stored.defaultLogTypeId(),
                    stored.builtin() ? stored.revision() : OptionalLong.of(revision)).withLists(changed);
            return new Tx.Committed<>(new Change(before, after), revision);
        });
    }

    /**
     * 붙일 수 있는 목록인가: 사용자 유형만(기본 제공 묶음은 콘텐츠가 정한다), 있는 유형, 상한 32(IC-N17). 겹친 ID는 앞의 것만 둔다.
     *
     * @throws ConfigRejection {@code UNKNOWN_REFERENCE}, {@code LIMIT_EXCEEDED}
     */
    static List<String> attachable(LogTypeLists lists, List<String> logTypeIds, String pointer) throws ConfigRejection {
        List<ConfigRejection.Item> unknown = new ArrayList<>();
        List<String> out = new ArrayList<>();
        for (int i = 0; i < logTypeIds.size(); i++) {
            String id = logTypeIds.get(i);
            if (lists.user(id).isEmpty()) {
                unknown.add(ConfigRejection.Item.at(pointer + "/" + i, lists.canonical(id).isPresent()
                        ? "기본 제공 묶음은 붙이지 않는다(콘텐츠가 정한다)" : "없는 로그 유형이다"));
            } else if (!out.contains(id)) {
                out.add(id);
            }
        }
        if (!unknown.isEmpty()) {
            throw new ConfigRejection(ConfigRejection.Kind.UNKNOWN_REFERENCE, "붙일 수 없는 로그 유형이 있다", unknown);
        }
        if (out.size() > SelectionRules.MAX_DEVICE_TYPE_ATTACHED) {
            throw new ConfigRejection(ConfigRejection.Kind.LIMIT_EXCEEDED,
                    "장비 유형에 붙인 로그 유형은 " + SelectionRules.MAX_DEVICE_TYPE_ATTACHED + "개까지다(IC-N17)");
        }
        return out;
    }

    /**
     * 장비 유형 목록이 바뀔 때 영향받는 유효 목록마다 §4.12 R5(IC-R31): 장비 유형 목록 자체(앞으로 등록할 장비)와, 그 유형을 쓰는
     * 장비의 서로 다른 목록. 같은 목록은 한 번만 본다(장비 1만 대라도 서로 다른 목록은 몇 개뿐이다 — §4.13).
     *
     * @param overrides 적용할 판처럼 아직 활성이 아닌 고르기 키
     * @throws ConfigRejection {@code SELECTION_CONFLICT} 또는 {@code LIMIT_EXCEEDED}(항목마다 어느 장비·목록인지)
     */
    void checkDeviceTypeLists(Connection tx, LogTypeLists lists, long code,
            Map<String, Optional<dev.clipsplatform.data.ingestconfig.mapping.MappingDocument.Selection>> overrides)
            throws SQLException, ConfigRejection {
        Map<List<String>, String> distinct = new java.util.LinkedHashMap<>();
        distinct.put(ids(lists.device(code, true, List.of())), "장비 유형 " + code + " 목록");
        for (dev.clipsplatform.device.registry.DeviceLogTypes device : registry.logTypeLists(tx, Optional.of(code))) {
            distinct.putIfAbsent(ids(lists.device(code, device.useDeviceTypeLogTypes(), device.logTypeIds())),
                    "장비 " + device.deviceId());
        }
        List<SelectionIssue> issues = new ArrayList<>();
        distinct.forEach((ids, where) -> lists.issues(ids, overrides).forEach(issue -> issues.add(issue.in(where))));
        reject(issues, "/log_type_ids");
    }

    /**
     * 겹침·상한 문제 → 거절. 상한이 하나라도 있으면 422, 아니면 409.
     *
     * @throws ConfigRejection 문제가 있으면
     */
    static void reject(List<SelectionIssue> issues, String pointer) throws ConfigRejection {
        if (issues.isEmpty()) {
            return;
        }
        List<ConfigRejection.Item> items = new ArrayList<>();
        issues.stream().limit(MAX_ISSUE_ITEMS).forEach(issue -> items.add(ConfigRejection.Item.at(pointer, issue.reason())));
        boolean limit = issues.stream().anyMatch(issue -> issue.kind() == SelectionIssue.Kind.LIMIT);
        throw limit
                ? new ConfigRejection(ConfigRejection.Kind.LIMIT_EXCEEDED,
                        "로그 유형 목록이 상한(유효 목록 32·형식 칸 8, IC-N17)을 넘는다", items)
                : new ConfigRejection(ConfigRejection.Kind.SELECTION_CONFLICT,
                        "로그 유형 목록이 줄마다 고르는 규칙(ingest-config.md §4.12 R5)과 겹친다", items);
    }

    /** spec common.yaml Problem.errors 상한. */
    private static final int MAX_ISSUE_ITEMS = 100;

    private static List<String> ids(List<LogTypeEntry> entries) {
        return entries.stream().map(LogTypeEntry::logTypeId).toList();
    }

    /** 붙인 목록을 통째로 바꾼다. 이미 붙어 있던 유형은 처음 붙인 시각·사람을 그대로 둔다. */
    static void writeAttached(Connection tx, long code, List<String> ids, String actor, Clock clock)
            throws SQLException {
        Map<String, Object[]> kept = new java.util.HashMap<>();
        try (PreparedStatement statement = tx.prepareStatement("SELECT log_type_id, attached_at, attached_by"
                + " FROM data.device_type_log_type WHERE tenant_id = 0 AND device_type_code = ?")) {
            statement.setLong(1, code);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    kept.put(rows.getString(1), new Object[] {rows.getObject(2, OffsetDateTime.class), rows.getString(3)});
                }
            }
        }
        try (PreparedStatement statement = tx.prepareStatement(
                "DELETE FROM data.device_type_log_type WHERE tenant_id = 0 AND device_type_code = ?")) {
            statement.setLong(1, code);
            statement.executeUpdate();
        }
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.device_type_log_type (tenant_id,"
                + " device_type_code, log_type_id, position, attached_at, attached_by) VALUES (0, ?, ?, ?, ?, ?)")) {
            int position = 0;
            for (String id : ids) {
                Object[] old = kept.get(id);
                statement.setLong(1, code);
                statement.setString(2, id);
                statement.setInt(3, position++);
                statement.setObject(4, old == null ? now : old[0]);
                statement.setString(5, old == null ? actor : (String) old[1]);
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void touch(Connection tx, long code, long revision) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "UPDATE data.device_type SET revision = ? WHERE code = ?")) {
            statement.setLong(1, revision);
            statement.setLong(2, code);
            statement.executeUpdate();
        }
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
            LogTypeLists lists = LogTypeLists.load(tx, content);
            List<String> attached = attachable(lists, requestedList(spec).orElse(List.of()), "/log_type_ids");
            long code = custom.stream().mapToLong(DeviceType::code).max().orElse(FIRST_CUSTOM_CODE - 1) + 1;
            // 새 유형에는 장비가 없다 — 장비 유형 목록 자체만 본다.
            reject(lists.withAttached(code, attached).issues(ids(lists.withAttached(code, attached).device(code, true,
                    List.of()))), "/log_type_ids");
            long revision = changeLog.record(tx, actor, "장비 유형 등록 " + code);
            DeviceType created = new DeviceType(code, normalized.name(), normalized.displayName(), false,
                    spec.ocsfDeviceTypeId(), false, borrowedBuiltin(spec, Optional.empty()), OptionalLong.of(revision));
            insert(tx, created);
            writeAttached(tx, code, attached, actor, clock);
            return new Tx.Committed<>(created.withLists(LogTypeLists.load(tx, content)), revision);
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
            LogTypeLists lists = LogTypeLists.load(tx, content);
            Optional<List<String>> requested = requestedList(spec);
            List<String> attached = requested.isPresent() ? attachable(lists, requested.get(), "/log_type_ids")
                    : lists.attachedTo(code);
            LogTypeLists changed = lists.withAttached(code, attached);
            if (!attached.equals(lists.attachedTo(code))) {
                checkDeviceTypeLists(tx, changed, code, Map.of());
            }
            long revision = changeLog.record(tx, actor, "장비 유형 수정 " + code);
            DeviceType after = new DeviceType(code, normalized.name(), normalized.displayName(), false,
                    spec.ocsfDeviceTypeId(), false, borrowedBuiltin(spec, before.defaultLogTypeId()),
                    OptionalLong.of(revision));
            update(tx, after, false);
            if (requested.isPresent()) {
                writeAttached(tx, code, attached, actor, clock);
            }
            return new Tx.Committed<>(new Change(before.withLists(lists), after.withLists(LogTypeLists.load(tx, content))),
                    revision);
        });
    }

    /**
     * 요청의 목록 칸(v3 {@code log_type_ids}, 이관 중이면 옛 칸 {@code default_log_type_id} → {@code [그 값]}, §4.16). 비면 보내지 않았다.
     * 둘을 함께 보내는 요청은 HTTP 쪽이 400으로 막는다(spec DeviceTypeSpec).
     */
    private Optional<List<String>> requestedList(DeviceTypeSpec spec) {
        return spec.logTypeIds().or(() -> spec.defaultLogTypeId().filter(id -> !content.logTypeIds().contains(id))
                .map(List::of));
    }

    /**
     * 옛 칸이 기본 제공 파서를 가리키면 그 칸에 남긴다 — 사용자 장비 유형이 빌려 쓰는 기본 제공 묶음이다(붙인 목록 표는 사용자
     * 유형만 담는다, §4.15). 사용자 유형을 가리키면 목록으로 옮기므로 칸은 비운다. 새 칸만 보낸 수정은 지금 값을 그대로 둔다.
     */
    private Optional<String> borrowedBuiltin(DeviceTypeSpec spec, Optional<String> current) {
        if (spec.defaultLogTypeId().isEmpty()) {
            return spec.logTypeIds().isPresent() ? current : Optional.empty();
        }
        String id = spec.defaultLogTypeId().get();
        // 받은 값 그대로 둔다(묶음 ID로 바꾸지 않는다) — 스냅샷의 옛 칸이 옛 API와 같은 값이어야 D9 전의 ingest가 같게 읽는다.
        return content.logTypeIds().contains(id) ? Optional.of(id) : Optional.empty();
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
