package dev.clipsplatform.data.ingestconfig;

// 장비·장비 유형의 로그 유형 목록을 푸는 한 곳 (docs/spec/ingest-config.md v3 §4.11, IC-R22·IC-D31).
//
// 장비 API 응답(effective_log_types·log_kinds), 장비 유형 응답(log_types), 스냅샷(SnapshotDevice.log_type_ids), 겹침 검사(§4.12 R5)가
// 모두 이 표를 쓴다. 두 곳이 따로 풀다 어긋난 일(§5.2 #5 — ATP 기본)을 되풀이하지 않으려고 규칙을 여기 하나에 둔다.

import dev.clipsplatform.data.ingestconfig.mapping.MappingDocument;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.device.registry.LogTypeEntry;
import dev.clipsplatform.device.registry.SelectionIssue;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 한 시점의 목록 표. 불변이고 스레드 안전하다. */
final class LogTypeLists {

    private static final System.Logger LOG = System.getLogger(LogTypeLists.class.getName());

    /**
     * 사용자 로그 유형 하나.
     *
     * @param id 로그 유형 ID
     * @param displayName 화면 이름
     * @param active 적용된 판이 있나. 없으면 스냅샷에 실리지 않아 유효 목록에 넣지 않는다
     * @param selection 활성판의 고르기 키. 비면 "자기 형식 + 받는 쪽"
     */
    record UserLogType(String id, String displayName, boolean active, Optional<MappingDocument.Selection> selection) {
    }

    private final ContentPack content;
    /** 장비 유형 코드 → 붙인 사용자 유형(붙인 순, 적용 전 판 포함). */
    private final Map<Long, List<String>> attached;
    private final Map<String, UserLogType> users;
    /** 사용자 장비 유형 → 빌려 쓰는 기본 제공 묶음(data.device_type.default_log_type_id에 남은 기본 제공 ID, §4.16 이관 규칙). */
    private final Map<Long, String> borrowed;

    LogTypeLists(ContentPack content, Map<Long, List<String>> attached, Map<String, UserLogType> users,
            Map<Long, String> borrowed) {
        this.content = content;
        this.borrowed = Map.copyOf(borrowed);
        Map<Long, List<String>> copy = new HashMap<>();
        attached.forEach((code, ids) -> copy.put(code, List.copyOf(ids)));
        this.attached = Map.copyOf(copy);
        this.users = Map.copyOf(users);
    }

    /** 장비 유형 하나의 붙인 목록만 바꾼 표(저장 전에 새 목록으로 겹침을 본다). */
    LogTypeLists withAttached(long deviceTypeCode, List<String> ids) {
        Map<Long, List<String>> next = new HashMap<>(attached);
        next.put(deviceTypeCode, ids);
        return new LogTypeLists(content, next, users, borrowed);
    }

    /** 사용자 유형 하나를 적용할 판의 고르기 키로 활성인 것으로 본 표(적용 전에 새 판으로 겹침을 본다). */
    LogTypeLists withActive(String id, String displayName, Optional<MappingDocument.Selection> selection) {
        Map<String, UserLogType> next = new LinkedHashMap<>(users);
        next.put(id, new UserLogType(id, displayName, true, selection));
        return new LogTypeLists(content, attached, next, borrowed);
    }

    /** 호출자 트랜잭션에서 읽는다. */
    static LogTypeLists load(Connection tx, ContentPack content) throws SQLException {
        return new LogTypeLists(content, attached(tx), users(tx), borrowed(tx, content));
    }

    /**
     * 사용자 장비 유형이 기본으로 가리키는 기본 제공 묶음. 옛 API·이관 전 값이 기본 제공 파서를 사용자 장비 유형의 기본으로 둔 경우다 —
     * 기본 제공 묶음은 붙인 목록 표에 쓰지 않으므로(§4.15) 그 유형의 기본 제공 묶음으로 본다(지금 동작을 지킨다).
     */
    static Map<Long, String> borrowed(Connection tx, ContentPack content) throws SQLException {
        Map<Long, String> out = new LinkedHashMap<>();
        try (PreparedStatement statement = tx.prepareStatement("SELECT code, default_log_type_id FROM data.device_type"
                + " WHERE default_log_type_id IS NOT NULL");
                ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                String id = rows.getString(2);
                if (content.logTypeIds().contains(id)) {
                    out.put(rows.getLong(1), content.bundleOf(id).map(ContentPack.BuiltinBundle::id).orElse(id));
                }
            }
        }
        return out;
    }

    /** 장비 유형의 기본 제공 묶음: 내장은 콘텐츠, 사용자 정의는 빌려 쓰는 것(없으면 없다). */
    private List<ContentPack.BuiltinBundle> bundles(long deviceTypeCode) {
        if (deviceTypeCode <= ContentPack.MAX_BUILTIN_CODE) {
            return content.bundlesOf(deviceTypeCode);
        }
        String id = borrowed.get(deviceTypeCode);
        return id == null ? List.of() : content.bundleOf(id).map(List::of).orElse(List.of());
    }

    /** 장비 유형마다 붙인 사용자 유형(붙인 순). */
    static Map<Long, List<String>> attached(Connection tx) throws SQLException {
        Map<Long, List<String>> out = new LinkedHashMap<>();
        try (PreparedStatement statement = tx.prepareStatement("SELECT device_type_code, log_type_id"
                + " FROM data.device_type_log_type ORDER BY device_type_code, position");
                ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                out.computeIfAbsent(rows.getLong(1), ignored -> new ArrayList<>()).add(rows.getString(2));
            }
        }
        return out;
    }

    /** 사용자 유형과 활성판의 고르기 키. 문서 전체가 아니라 {@code selection} 칸만 읽는다 — 장비 조회마다 부른다. */
    private static Map<String, UserLogType> users(Connection tx) throws SQLException {
        Map<String, UserLogType> out = new LinkedHashMap<>();
        try (PreparedStatement statement = tx.prepareStatement("SELECT l.id, l.display_name,"
                + " l.active_version IS NOT NULL AND v.version IS NOT NULL, (v.mapping -> 'selection')::text"
                + " FROM data.log_type l LEFT JOIN data.log_type_version v ON v.log_type_id = l.id AND v.state = 'active'"
                + " ORDER BY l.id");
                ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                String id = rows.getString(1);
                out.put(id, new UserLogType(id, rows.getString(2), rows.getBoolean(3), selection(id, rows.getString(4))));
            }
        }
        return out;
    }

    private static Optional<MappingDocument.Selection> selection(String id, String text) {
        if (text == null) {
            return Optional.empty();
        }
        try {
            return MappingDocument.readSelection(Json.parse(text));
        } catch (JsonParseException e) {
            // DB의 jsonb에서 꺼낸 글자라 깨질 수 없다. 깨졌다면 "자기 형식 + 받는 쪽"으로 보고 남긴다 — 목록 전체를 막지 않는다.
            LOG.log(System.Logger.Level.WARNING, "로그 유형 {0}의 고르기 키를 읽지 못해 기본 모양으로 본다", id);
            return Optional.empty();
        }
    }

    // --- 푸는 규칙 ---------------------------------------------------------------------------------------

    /** 목록에 저장할 ID(§4.11): 기본 제공 묶음의 멤버 → 그 묶음 ID. 모르면 빈 값. */
    Optional<String> canonical(String id) {
        if (content.logTypeIds().contains(id)) {
            return Optional.of(content.bundleOf(id).map(ContentPack.BuiltinBundle::id).orElse(id));
        }
        return users.containsKey(id) ? Optional.of(id) : Optional.empty();
    }

    /** 기본 제공 묶음 ID인가. */
    boolean builtin(String id) {
        return content.bundleOf(id).filter(bundle -> bundle.id().equals(id)).isPresent();
    }

    /** 사용자 유형(적용 전 판 포함). */
    Optional<UserLogType> user(String id) {
        return Optional.ofNullable(users.get(id));
    }

    /** 장비 유형에 붙인 사용자 유형(붙인 순, 적용 전 판 포함). */
    List<String> attachedTo(long deviceTypeCode) {
        return attached.getOrDefault(deviceTypeCode, List.of());
    }

    /** 장비 유형 목록에 있나(기본 제공 묶음 또는 붙인 것). */
    boolean inDeviceTypeList(long deviceTypeCode, String canonicalId) {
        return bundles(deviceTypeCode).stream().anyMatch(bundle -> bundle.id().equals(canonicalId))
                || attachedTo(deviceTypeCode).contains(canonicalId);
    }

    /** 장비 유형 목록 = 기본 제공 묶음 + 붙인 사용자 유형(적용된 것만). */
    List<LogTypeEntry> deviceType(long deviceTypeCode) {
        List<LogTypeEntry> out = new ArrayList<>();
        for (ContentPack.BuiltinBundle bundle : bundles(deviceTypeCode)) {
            out.add(builtinEntry(bundle, LogTypeEntry.Via.CONTENT));
        }
        for (String id : attachedTo(deviceTypeCode)) {
            userEntry(id, LogTypeEntry.Via.DEVICE_TYPE).ifPresent(out::add);
        }
        return out;
    }

    /**
     * 장비의 유효 목록(§4.11): (장비 유형 목록을 쓰면) 장비 유형 목록 + 장비에만 붙인 것. 같은 ID는 앞의 것만. 적용된 판이 없는 사용자
     * 유형은 넣지 않는다 — 스냅샷 {@code log_types[]}에 없는 ID를 실으면 ingest가 스냅샷 전체를 거절한다(IC-N9).
     */
    List<LogTypeEntry> device(long deviceTypeCode, boolean useDeviceTypeList, List<String> deviceOnly) {
        Map<String, LogTypeEntry> out = new LinkedHashMap<>();
        if (useDeviceTypeList) {
            deviceType(deviceTypeCode).forEach(entry -> out.putIfAbsent(entry.logTypeId(), entry));
        }
        for (String id : deviceOnly) {
            Optional<LogTypeEntry> entry = builtin(id)
                    ? content.bundleOf(id).map(bundle -> builtinEntry(bundle, LogTypeEntry.Via.DEVICE))
                    : userEntry(id, LogTypeEntry.Via.DEVICE);
            entry.ifPresent(e -> out.putIfAbsent(e.logTypeId(), e));
        }
        return List.copyOf(out.values());
    }

    /** 목록 하나의 겹침·상한(§4.12 R5). 사용자 유형의 키는 활성판의 것이다. */
    List<SelectionIssue> issues(List<String> ids) {
        return issues(ids, Map.of());
    }

    /**
     * 목록 하나의 겹침·상한. 적용할 판처럼 아직 활성이 아닌 키로 보려면 {@code overrides}에 준다.
     *
     * @param overrides 사용자 유형 → 대신 쓸 고르기 키
     */
    List<SelectionIssue> issues(List<String> ids, Map<String, Optional<MappingDocument.Selection>> overrides) {
        Map<String, Optional<MappingDocument.Selection>> keys = new HashMap<>();
        users.forEach((id, user) -> keys.put(id, user.selection()));
        keys.putAll(overrides);
        return SelectionRules.check(ids, content, keys);
    }

    /**
     * 장비 유형의 옛 칸 {@code default_log_type_id}(이관 중 응답·스냅샷): 사용자 장비 유형은 붙인 첫 유형(§4.16 이관의 거꾸로 — 이관 전
     * 값과 같다), 내장 유형은 콘텐츠의 기본.
     */
    Optional<String> legacyDefault(DeviceType type) {
        if (type.builtin()) {
            return type.defaultLogTypeId();
        }
        return Optional.ofNullable(borrowed.get(type.code())).or(() -> attachedTo(type.code()).stream().findFirst());
    }

    private static LogTypeEntry builtinEntry(ContentPack.BuiltinBundle bundle, LogTypeEntry.Via via) {
        return new LogTypeEntry(bundle.id(), Optional.of(bundle.id()), LogTypeEntry.Origin.BUILTIN, via, bundle.kinds());
    }

    private Optional<LogTypeEntry> userEntry(String id, LogTypeEntry.Via via) {
        UserLogType user = users.get(id);
        if (user == null || !user.active()) {
            return Optional.empty();
        }
        return Optional.of(new LogTypeEntry(id, Optional.of(user.displayName()), LogTypeEntry.Origin.CUSTOM, via, 1));
    }
}
