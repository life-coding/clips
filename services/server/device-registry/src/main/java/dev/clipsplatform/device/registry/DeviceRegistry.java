package dev.clipsplatform.device.registry;

// 장비 대장 (docs/spec/ingest-config.md IC-R3·R5·R17·R19, spec/openapi/device-registry.yaml).
//
// 바꾸는 연산은 모두 한 트랜잭션이다: 설정 쓰기 잠금 → 검사 → 쓰기 → 리비전 +1 → 커밋 → 대기자 깨우기.
// 잠금(ConfigChangeLog.lock)이 설정 쓰기를 한 줄로 세우므로 "검사 후 쓰기"(이름·키 중복, 장비 수)가 엇갈리지 않는다.
// 유일 색인(device_live_name, device_match_key_owner)은 그래도 남겨 둔다 — 잠금을 빠뜨린 코드가 생겨도 DB가 막는다.

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;

/**
 * 장비 대장 서비스. 스레드 안전하다(상태는 DB에만 있고, 연결은 연산마다 데이터 소스에서 빌린다).
 *
 * <p>모든 연산은 호출자의 테넌트({@code tenantId}) 안에서만 본다(ADR-0002, docs/coding-rules.md §3.3). 테넌트는
 * 요청 본문이 아니라 호출자 범위에서 온다.
 */
public final class DeviceRegistry {

    /** spec "검사 규칙과 오류": 장비 수 상한 기본값(삭제되지 않은 것, 모든 테넌트 합계). 설정 {@code device.registry.max_devices}. */
    public static final int DEFAULT_MAX_DEVICES = 10_000;

    /** spec: 장비당 활성 토큰 2개(교체하는 동안 둘). */
    public static final int MAX_ACTIVE_TOKENS = 2;

    /** spec DeviceSpec.log_type_ids·ingest-config.md IC-N17(IC-D40): 장비에만 붙인 로그 유형 8개. */
    public static final int MAX_DEVICE_LOG_TYPES = NormalizedSpec.MAX_DEVICE_LOG_TYPES;

    /** spec common.yaml Cursor.maxLength. 넘는 커서는 우리가 만든 것이 아니다. */
    private static final int MAX_CURSOR_CHARS = 4096;

    private final DataSource dataSource;
    private final ConfigChangeLog changeLog;
    private final DeviceReferences references;
    private final Clock clock;
    private final int maxDevices;
    private final DeviceTokens tokens = new DeviceTokens();
    private final DeviceOutages outages;

    /**
     * @param dataSource device 스키마가 있는 DB. 마이그레이션은 {@link DeviceSchema#migrate}로 먼저 한다
     * @param changeLog 리비전 기록(data 계층이 구현)
     * @param references 장비 유형·로그 유형·사이트 대장(data 계층이 구현)
     * @param clock 등록·수정 시각
     * @param maxDevices 장비 수 상한(1 이상)
     */
    @SuppressFBWarnings(value = "EI_EXPOSE_REP2", justification = "데이터 소스·서비스는 server 전체가 함께 쓰는 공유 객체다(스레드 안전). 복사할 수 있는 값이 아니다")
    public DeviceRegistry(DataSource dataSource, ConfigChangeLog changeLog, DeviceReferences references, Clock clock,
            int maxDevices) {
        if (maxDevices < 1) {
            throw new IllegalArgumentException("device.registry.max_devices는 1 이상이다: " + maxDevices);
        }
        this.dataSource = dataSource;
        this.changeLog = changeLog;
        this.references = references;
        this.clock = clock;
        this.maxDevices = maxDevices;
        this.outages = new DeviceOutages(dataSource);
    }

    /** 장비 수신 끊김 기록(H39, RP-R10). 같은 DB의 device 스키마다. */
    public DeviceOutages outages() {
        return outages;
    }

    /**
     * 장비 목록 한 쪽.
     *
     * @throws RegistryRejection 커서가 이 서버가 만든 것이 아니다({@code INVALID})
     * @throws RegistryStorageException DB 실패
     */
    public DevicePage list(long tenantId, DeviceQuery query) throws RegistryRejection {
        Optional<DeviceStore.Cursor> after = query.cursor().isPresent()
                ? Optional.of(decodeCursor(query.cursor().get())) : Optional.empty();
        return read("장비 목록", tx -> {
            List<DeviceStore.Row> rows = DeviceStore.page(tx, tenantId, query, after, query.limit() + 1);
            boolean more = rows.size() > query.limit();
            List<DeviceStore.Row> shown = more ? rows.subList(0, query.limit()) : rows;
            List<Device> devices = assemble(tx, shown);
            Optional<String> next = more
                    ? Optional.of(encodeCursor(shown.get(shown.size() - 1))) : Optional.empty();
            return new DevicePage(devices, next, changeLog.current(tx));
        });
    }

    /**
     * 장비 하나. 삭제된 장비도 돌려준다(IC-R19 — 검색 결과의 장비 이름을 풀 때 쓴다).
     *
     * @throws RegistryRejection 없다({@code NOT_FOUND})
     * @throws RegistryStorageException DB 실패
     */
    public Device get(long tenantId, long id) throws RegistryRejection {
        Optional<Device> device = read("장비 조회", tx -> {
            Optional<DeviceStore.Row> row = DeviceStore.find(tx, tenantId, id, false);
            return row.isPresent() ? Optional.of(assembleOne(tx, row.get())) : Optional.<Device>empty();
        });
        return device.orElseThrow(() -> new RegistryRejection(RegistryRejection.Kind.NOT_FOUND, "그런 장비가 없다"));
    }

    /** 삭제되지 않은 장비 전부(번호 오름차순). 장비별 수신 상태(IC-R10)가 쓴다. 키·토큰은 담는다. */
    public List<Device> liveDevices(long tenantId) {
        return read("장비 목록", tx -> assemble(tx, DeviceStore.live(tx, Optional.of(tenantId))));
    }

    /** 등록된 출발지 IP(정규화한 값). 미등록 출발지 목록에서 이미 등록한 출발지를 뺄 때 쓴다(spec listUnregisteredSources). */
    public Set<String> registeredSourceIps(long tenantId) {
        return read("출발지 IP 목록", tx -> Set.copyOf(DeviceStore.sourceIps(tx, tenantId)));
    }

    /**
     * 장비를 등록한다.
     *
     * @param actor 감사·리비전 기록에 남길 이름
     * @return 저장한 장비
     * @throws RegistryRejection spec "검사 규칙과 오류"의 400·409·422
     * @throws RegistryStorageException DB 실패
     */
    public Device create(long tenantId, DeviceSpec spec, String actor) throws RegistryRejection {
        NormalizedSpec normalized = NormalizedSpec.of(spec);
        return write("장비 등록", tx -> {
            DeviceReferences.View view = references.view(tx);
            normalized.checkReferences(view, tenantId);
            if (DeviceStore.countLive(tx) >= maxDevices) {
                throw new RegistryRejection(RegistryRejection.Kind.LIMIT_EXCEEDED,
                        "장비 수 상한(" + maxDevices + "대)에 닿았다");
            }
            checkConflicts(tx, tenantId, normalized, 0);
            Lists lists = chooseLists(normalized.spec(), Optional.empty(), view);
            checkLists(view, normalized.spec().deviceTypeCode(), lists);
            long id = DeviceStore.nextId(tx);
            Instant now = now();
            long revision = changeLog.record(tx, actor, "장비 등록 " + id);
            DeviceStore.insert(tx, row(id, tenantId, normalized, lists, revision, Optional.empty(), now, now));
            DeviceStore.replaceKeys(tx, tenantId, id, normalized.keys());
            DeviceStore.replaceLogTypes(tx, tenantId, id, lists.deviceOnly());
            return new Committed<>(assembleOne(tx, DeviceStore.find(tx, tenantId, id, false).orElseThrow()),
                    revision);
        });
    }

    /**
     * 장비를 본문 전체로 바꿔 쓴다. 토큰은 바꾸지 않는다.
     *
     * @return 앞뒤
     * @throws RegistryRejection 없다(404), 삭제됐다(409 {@code DELETED}), 그 밖은 등록과 같다
     * @throws RegistryStorageException DB 실패
     */
    public DeviceChange update(long tenantId, long id, DeviceSpec spec, String actor) throws RegistryRejection {
        NormalizedSpec normalized = NormalizedSpec.of(spec);
        return write("장비 수정", tx -> {
            DeviceStore.Row current = liveRowForUpdate(tx, tenantId, id);
            Device before = assembleOne(tx, current);
            DeviceReferences.View view = references.view(tx);
            normalized.checkReferences(view, tenantId);
            checkConflicts(tx, tenantId, normalized, id);
            Lists lists = chooseLists(normalized.spec(), Optional.of(new Lists(before.useDeviceTypeLogTypes(),
                    before.logTypeIds())), view);
            // IC-R31: 목록이 바뀌는 저장만 겹침을 본다. 이름만 고친 장비가, 콘텐츠가 올라 생긴 남의 겹침 때문에 막히지 않게.
            List<String> next = ids(view.effectiveLogTypes(normalized.spec().deviceTypeCode(), lists.useDeviceType(),
                    lists.deviceOnly()));
            if (!next.equals(before.effectiveLogTypeIds()) || !lists.deviceOnly().equals(before.logTypeIds())) {
                checkLists(view, normalized.spec().deviceTypeCode(), lists);
            }
            long revision = changeLog.record(tx, actor, "장비 수정 " + id);
            DeviceStore.update(tx, row(id, tenantId, normalized, lists, revision, Optional.empty(), current.createdAt(),
                    now()));
            DeviceStore.replaceKeys(tx, tenantId, id, normalized.keys());
            DeviceStore.replaceLogTypes(tx, tenantId, id, lists.deviceOnly());
            Device after = assembleOne(tx, DeviceStore.find(tx, tenantId, id, false).orElseThrow());
            return new Committed<>(new DeviceChange(before, after), revision);
        });
    }

    /**
     * 장비를 삭제됨으로 표시한다(IC-R19): 키를 풀고, 토큰을 모두 폐기하고, 이름을 유일성 검사에서 뺀다. 행과 번호는 남는다.
     *
     * @return 삭제 전 장비. 이미 삭제돼 있었으면 빈 값(멱등, 리비전을 올리지 않는다)
     * @throws RegistryRejection 없는 번호({@code NOT_FOUND})
     * @throws RegistryStorageException DB 실패
     */
    public Optional<Device> delete(long tenantId, long id, String actor) throws RegistryRejection {
        return write("장비 삭제", tx -> {
            DeviceStore.Row current = DeviceStore.find(tx, tenantId, id, true)
                    .orElseThrow(() -> new RegistryRejection(RegistryRejection.Kind.NOT_FOUND, "그런 장비가 없다"));
            if (current.deletedAt().isPresent()) {
                return new Committed<>(Optional.<Device>empty(), 0);
            }
            Device before = assembleOne(tx, current);
            Instant now = now();
            long revision = changeLog.record(tx, actor, "장비 삭제 " + id);
            DeviceStore.deleteKeys(tx, id);
            DeviceStore.revokeTokens(tx, id, Optional.empty(), now);
            DeviceStore.update(tx, new DeviceStore.Row(current.id(), current.tenantId(), current.siteId(),
                    current.name(), current.deviceTypeCode(), current.identMode(), current.logTypeId(),
                    current.timezone(), current.enabled(), revision, Optional.of(now), current.createdAt(), now,
                    current.useDeviceTypeLogTypes()));
            return new Committed<>(Optional.of(before), revision);
        });
    }

    /**
     * HTTP 수집 토큰을 발급한다(IC-R17). 원문은 돌려주는 값에만 있다.
     *
     * @throws RegistryRejection 없다(404), 삭제됐다(409), 활성 토큰 2개(422 {@code LIMIT_EXCEEDED})
     * @throws RegistryStorageException DB 실패
     */
    public IssuedDeviceToken issueToken(long tenantId, long id, Optional<String> label, String actor)
            throws RegistryRejection {
        return write("토큰 발급", tx -> {
            DeviceStore.Row current = liveRowForUpdate(tx, tenantId, id);
            if (DeviceStore.countActiveTokens(tx, id) >= MAX_ACTIVE_TOKENS) {
                throw new RegistryRejection(RegistryRejection.Kind.LIMIT_EXCEEDED,
                        "장비당 활성 토큰은 " + MAX_ACTIVE_TOKENS + "개까지다. 옛 토큰을 먼저 폐기한다");
            }
            String token = tokens.newToken();
            String tokenId = tokens.newId();
            Instant now = now();
            long revision = changeLog.record(tx, actor, "장비 " + id + " 토큰 발급 " + tokenId);
            DeviceStore.insertToken(tx, tenantId, id, tokenId, label, DeviceTokens.sha256Hex(token), now);
            touch(tx, current, revision, now);
            return new Committed<>(new IssuedDeviceToken(tokenId, id, token, label, now, revision), revision);
        });
    }

    /**
     * 토큰을 폐기한다. 멱등이다 — 없거나 이미 폐기한 토큰이면 {@code false}이고 리비전을 올리지 않는다.
     *
     * @return 폐기했으면 {@code true}
     * @throws RegistryRejection 없는 장비({@code NOT_FOUND})
     * @throws RegistryStorageException DB 실패
     */
    public boolean revokeToken(long tenantId, long id, String tokenId, String actor) throws RegistryRejection {
        return write("토큰 폐기", tx -> {
            DeviceStore.Row current = DeviceStore.find(tx, tenantId, id, true)
                    .orElseThrow(() -> new RegistryRejection(RegistryRejection.Kind.NOT_FOUND, "그런 장비가 없다"));
            Instant now = now();
            if (DeviceStore.revokeTokens(tx, id, Optional.of(tokenId), now) == 0) {
                return new Committed<>(false, 0);
            }
            long revision = changeLog.record(tx, actor, "장비 " + id + " 토큰 폐기 " + tokenId);
            touch(tx, current, revision, now);
            return new Committed<>(true, revision);
        });
    }

    // --- data 계층(스냅샷·씨앗·장비 유형 폐기)이 자기 트랜잭션 안에서 부른다 -------------------------------------

    /**
     * 스냅샷에 넣을 장비 전부(모든 테넌트, 삭제되지 않은 것, 번호 오름차순). 호출자의 트랜잭션에서 읽는다 — 리스너·로그
     * 유형과 같은 시점의 값이 되게.
     */
    public List<RegisteredDevice> snapshot(Connection tx) throws SQLException {
        List<DeviceStore.Row> rows = DeviceStore.live(tx, Optional.empty());
        List<Long> ids = rows.stream().map(DeviceStore.Row::id).toList();
        Map<Long, MatchKeys> keys = DeviceStore.keys(tx, ids);
        Map<Long, List<DeviceStore.TokenRow>> tokenRows = DeviceStore.tokens(tx, ids);
        Map<Long, List<String>> logTypes = DeviceStore.logTypes(tx, ids);
        DeviceReferences.View view = references.view(tx);
        List<RegisteredDevice> out = new ArrayList<>(rows.size());
        for (DeviceStore.Row row : rows) {
            List<DeviceStore.TokenRow> active = tokenRows.getOrDefault(row.id(), List.of());
            Device device = device(row, keys.getOrDefault(row.id(), MatchKeys.none()), active,
                    logTypes.getOrDefault(row.id(), List.of()), view);
            out.add(new RegisteredDevice(device, active.stream()
                    .map(token -> new TokenDigest(token.token().id(), token.sha256())).toList()));
        }
        return out;
    }

    /** 이 장비 유형을 쓰는 삭제되지 않은 장비 수(spec retireDeviceType "in-use"). 호출자 트랜잭션에서 읽는다. */
    public long countLiveUsingType(Connection tx, long deviceTypeCode) throws SQLException {
        return DeviceStore.countLiveUsingType(tx, deviceTypeCode);
    }

    /** 장비가 한 번도 없었는가(삭제된 것도 없다). 씨앗(IC-D10)은 DB가 비었을 때만 넣는다. */
    public boolean empty(Connection tx) throws SQLException {
        return DeviceStore.empty(tx);
    }

    /**
     * 씨앗 장비 한 대를 넣는다. 호출자가 잠금·리비전·커밋을 맡는다. 번호는 씨앗이 정한 값이다.
     *
     * <p>검사는 API 등록({@link #create})과 같다 — 모양·식별 방법 조건(IC-N5: 호스트 이름·헤더 ID 식별에는 허용 출발지),
     * 참조(장비 유형·로그 유형·시간대·사이트), 이름·키 겹침. 씨앗만 느슨하면 화면에서 못 만드는 장비가 생긴다.
     *
     * @throws RegistryRejection 본문이 규칙에 맞지 않는다, 이름·키·번호가 이미 있다, 참조를 모른다
     */
    public void insertSeed(Connection tx, SeedDevice seed, long revision) throws SQLException, RegistryRejection {
        NormalizedSpec normalized = NormalizedSpec.of(seed.spec());
        DeviceReferences.View view = references.view(tx);
        normalized.checkReferences(view, seed.tenantId());
        checkConflicts(tx, seed.tenantId(), normalized, seed.id());
        if (DeviceStore.find(tx, seed.tenantId(), seed.id(), false).isPresent()) {
            throw new RegistryRejection(RegistryRejection.Kind.KEY_CONFLICT, "같은 번호의 장비가 이미 있다");
        }
        Lists lists = chooseLists(normalized.spec(), Optional.empty(), view);
        checkLists(view, normalized.spec().deviceTypeCode(), lists);
        Instant now = now();
        DeviceStore.insert(tx, row(seed.id(), seed.tenantId(), normalized, lists, revision, Optional.empty(), now,
                now));
        DeviceStore.replaceKeys(tx, seed.tenantId(), seed.id(), normalized.keys());
        DeviceStore.replaceLogTypes(tx, seed.tenantId(), seed.id(), lists.deviceOnly());
        DeviceStore.advanceIdsPast(tx, seed.id());
    }

    // --- 내부 ---------------------------------------------------------------------------------------------

    private DeviceStore.Row liveRowForUpdate(Connection tx, long tenantId, long id) throws SQLException,
            RegistryRejection {
        DeviceStore.Row current = DeviceStore.find(tx, tenantId, id, true)
                .orElseThrow(() -> new RegistryRejection(RegistryRejection.Kind.NOT_FOUND, "그런 장비가 없다"));
        if (current.deletedAt().isPresent()) {
            throw new RegistryRejection(RegistryRejection.Kind.DELETED, "삭제된 장비는 고치거나 토큰을 발급할 수 없다");
        }
        return current;
    }

    private static void touch(Connection tx, DeviceStore.Row current, long revision, Instant now)
            throws SQLException {
        DeviceStore.update(tx, new DeviceStore.Row(current.id(), current.tenantId(), current.siteId(), current.name(),
                current.deviceTypeCode(), current.identMode(), current.logTypeId(), current.timezone(),
                current.enabled(), revision, current.deletedAt(), current.createdAt(), now,
                current.useDeviceTypeLogTypes()));
    }

    private static void checkConflicts(Connection tx, long tenantId, NormalizedSpec normalized, long exceptId)
            throws SQLException, RegistryRejection {
        if (DeviceStore.nameTaken(tx, tenantId, normalized.name(), exceptId)) {
            throw new RegistryRejection(RegistryRejection.Kind.NAME_CONFLICT, "같은 이름의 장비가 이미 있다");
        }
        Map<NormalizedSpec.Key, Long> owners = DeviceStore.keyOwners(tx, tenantId, normalized.keys(), exceptId);
        if (!owners.isEmpty()) {
            List<RegistryRejection.Item> items = new ArrayList<>();
            // spec: errors[]마다 pointer(이 요청의 위치)와 reason(가진 장비의 id). 키 값 자체는 되돌리지 않는다.
            owners.forEach((key, owner) -> items.add(RegistryRejection.Item.at(key.pointer(), String.valueOf(owner))));
            throw new RegistryRejection(RegistryRejection.Kind.KEY_CONFLICT, "다른 장비가 이미 가진 식별 키가 있다",
                    items);
        }
    }

    /** 새 쓰기는 옛 칸 {@code log_type_id}를 늘 비운다 — 목록이 기준이고, 이관을 다시 돌려도 이 행을 건드리지 않게. */
    private static DeviceStore.Row row(long id, long tenantId, NormalizedSpec normalized, Lists lists, long revision,
            Optional<Instant> deletedAt, Instant createdAt, Instant updatedAt) {
        DeviceSpec spec = normalized.spec();
        return new DeviceStore.Row(id, tenantId, spec.siteId(), normalized.name(), spec.deviceTypeCode(),
                spec.identMode(), Optional.empty(), spec.timezone(), spec.enabled(), revision, deletedAt, createdAt,
                updatedAt, lists.useDeviceType());
    }

    private List<Device> assemble(Connection tx, List<DeviceStore.Row> rows) throws SQLException {
        List<Long> ids = rows.stream().map(DeviceStore.Row::id).toList();
        Map<Long, MatchKeys> keys = DeviceStore.keys(tx, ids);
        Map<Long, List<DeviceStore.TokenRow>> tokenRows = DeviceStore.tokens(tx, ids);
        Map<Long, List<String>> logTypes = DeviceStore.logTypes(tx, ids);
        DeviceReferences.View view = references.view(tx);
        List<Device> out = new ArrayList<>(rows.size());
        for (DeviceStore.Row row : rows) {
            out.add(device(row, keys.getOrDefault(row.id(), MatchKeys.none()),
                    tokenRows.getOrDefault(row.id(), List.of()), logTypes.getOrDefault(row.id(), List.of()), view));
        }
        return out;
    }

    private Device assembleOne(Connection tx, DeviceStore.Row row) throws SQLException {
        return assemble(tx, List.of(row)).get(0);
    }

    private static Device device(DeviceStore.Row row, MatchKeys keys, List<DeviceStore.TokenRow> tokenRows,
            List<String> deviceOnly, DeviceReferences.View view) {
        Optional<DeviceTypeRef> type = view.deviceType(row.deviceTypeCode());
        // v3 §4.11: 유효 목록 = (장비 유형 목록을 쓰면) 장비 유형 목록 + 장비에만 붙인 것. 푸는 일은 data 계층 한 곳이 한다(IC-D31).
        List<LogTypeEntry> effective = view.effectiveLogTypes(row.deviceTypeCode(), row.useDeviceTypeLogTypes(),
                deviceOnly);
        return new Device(row.id(), row.tenantId(), row.siteId(), row.name(), row.deviceTypeCode(),
                type.map(DeviceTypeRef::name), row.identMode(), keys, legacyLogTypeId(row, deviceOnly),
                effective.stream().findFirst().map(LogTypeEntry::logTypeId), row.useDeviceTypeLogTypes(), deviceOnly,
                effective, LogKinds.of(effective), row.timezone(), row.enabled(),
                tokenRows.stream().map(DeviceStore.TokenRow::token).toList(), row.deletedAt(), row.createdAt(),
                row.updatedAt(), row.revision());
    }

    /**
     * 옛 칸 {@code log_type_id}(이관 중 응답·스냅샷): §4.16 이관의 거꾸로다. 장비 유형 목록을 쓰지 않는 장비만 첫 유형을 내고, 그 밖에는
     * 비운다("장비 유형 기본"). 이관한 장비는 이관 전 값과 같은 값을 내므로 옛 ingest가 읽는 종류가 바뀌지 않는다.
     *
     * <p>옛 칸으로 나타낼 수 없는 목록(장비 유형 목록 + 장비에만 붙인 것)은 비운다 — D9 전의 ingest는 장비 유형 기본만 읽는다.
     */
    private static Optional<String> legacyLogTypeId(DeviceStore.Row row, List<String> deviceOnly) {
        return row.useDeviceTypeLogTypes() ? Optional.empty() : deviceOnly.stream().findFirst();
    }

    // --- 로그 유형 목록 (v3, ingest-config.md §4.11·§4.16) -----------------------------------------------------

    /**
     * 저장할 목록 칸.
     *
     * @param useDeviceType 장비 유형 목록을 쓰나
     * @param deviceOnly 장비에만 붙인 것(정규화한 ID, 붙인 순)
     */
    private record Lists(boolean useDeviceType, List<String> deviceOnly) {

        Lists {
            deviceOnly = List.copyOf(deviceOnly);
        }
    }

    /**
     * 요청 → 저장할 목록. 새 칸이 오면 그것(빠진 칸은 지금 값, 등록이면 기본), 옛 칸이 오면 §4.16 이관 규칙, 아무것도 오지 않으면
     * 지금 값(등록이면 장비 유형 목록만).
     */
    private static Lists chooseLists(DeviceSpec spec, Optional<Lists> current, DeviceReferences.View view) {
        LogTypeRequest request = spec.logTypes();
        Lists base = current.orElse(new Lists(true, List.of()));
        if (request.legacySent()) {
            return fromLegacy(request.legacyLogTypeId().flatMap(view::canonicalLogTypeId), spec.deviceTypeCode(), view);
        }
        if (!request.listSent()) {
            return base;
        }
        List<String> ids = request.logTypeIds().map(list -> canonical(list, view)).orElse(base.deviceOnly());
        return new Lists(request.useDeviceTypeLogTypes().orElse(base.useDeviceType()), ids);
    }

    /**
     * §4.16 이관 규칙 하나(API의 옛 칸과 기동 이관이 같이 쓴다): 없거나 그 장비 유형 목록에 이미 있으면 "장비 유형 목록 쓰기",
     * 아니면 "장비 유형 목록을 쓰지 않음 + [X]" — 그 장비는 X 하나만 읽고 있었다(지금 동작을 지킨다, IC-D32).
     */
    private static Lists fromLegacy(Optional<String> logTypeId, long deviceTypeCode, DeviceReferences.View view) {
        if (logTypeId.isEmpty() || view.inDeviceTypeList(deviceTypeCode, logTypeId.get())) {
            return new Lists(true, List.of());
        }
        return new Lists(false, List.of(logTypeId.get()));
    }

    /** 묶음 멤버 → 묶음 ID로 바꾸고, 바꾼 뒤 겹친 것은 앞의 것만 둔다. 모르는 ID는 참조 검사가 이미 막았다. */
    private static List<String> canonical(List<String> ids, DeviceReferences.View view) {
        List<String> out = new ArrayList<>();
        for (String id : ids) {
            String canonical = view.canonicalLogTypeId(id).orElse(id);
            if (!out.contains(canonical)) {
                out.add(canonical);
            }
        }
        return out;
    }

    /**
     * 새 유효 목록의 상한·겹침(IC-N17·IC-R31). 상한은 422, 겹침은 409 — 항목마다 이유(겹친 유형·종류 칸 값).
     *
     * @throws RegistryRejection {@code LIMIT_EXCEEDED}, {@code SELECTION_CONFLICT}
     */
    private static void checkLists(DeviceReferences.View view, long deviceTypeCode, Lists lists)
            throws RegistryRejection {
        List<String> effective = ids(view.effectiveLogTypes(deviceTypeCode, lists.useDeviceType(), lists.deviceOnly()));
        rejectIssues(view.selectionIssues(effective), "/log_type_ids");
    }

    /**
     * 겹침·상한 문제를 거절로 바꾼다. data 계층이 장비 유형 목록·적용 검사에서도 같은 모양을 쓴다.
     *
     * @param pointer 요청 본문에서 목록 칸의 위치
     * @throws RegistryRejection 문제가 있으면. 상한이 하나라도 있으면 {@code LIMIT_EXCEEDED}, 아니면 {@code SELECTION_CONFLICT}
     */
    public static void rejectIssues(List<SelectionIssue> issues, String pointer) throws RegistryRejection {
        if (issues.isEmpty()) {
            return;
        }
        List<RegistryRejection.Item> items = new ArrayList<>();
        issues.stream().limit(MAX_ISSUE_ITEMS).forEach(issue -> items.add(RegistryRejection.Item.at(pointer,
                issue.reason())));
        boolean limit = issues.stream().anyMatch(issue -> issue.kind() == SelectionIssue.Kind.LIMIT);
        throw limit
                ? new RegistryRejection(RegistryRejection.Kind.LIMIT_EXCEEDED,
                        "로그 유형 목록이 상한(유효 목록 32·형식 칸 8, IC-N17)을 넘는다", items)
                : new RegistryRejection(RegistryRejection.Kind.SELECTION_CONFLICT,
                        "로그 유형 목록이 줄마다 고르는 규칙(ingest-config.md §4.12 R5)과 겹친다", items);
    }

    /** spec common.yaml Problem.errors 상한에 맞춘 문제 항목 수. */
    private static final int MAX_ISSUE_ITEMS = 100;

    private static List<String> ids(List<LogTypeEntry> entries) {
        return entries.stream().map(LogTypeEntry::logTypeId).toList();
    }

    /**
     * 삭제되지 않은 장비의 목록 칸(모든 테넌트, 번호 순). 호출자 트랜잭션에서 읽는다 — 장비 유형 목록을 바꾸거나 적용으로 붙일 때
     * 영향받는 유효 목록을 찾는 데 쓴다(§4.14).
     *
     * @param deviceTypeCode 빈 값이면 모든 장비 유형
     */
    public List<DeviceLogTypes> logTypeLists(Connection tx, Optional<Long> deviceTypeCode) throws SQLException {
        List<DeviceStore.Row> rows = DeviceStore.live(tx, Optional.empty()).stream()
                .filter(row -> deviceTypeCode.isEmpty() || row.deviceTypeCode() == deviceTypeCode.get()).toList();
        Map<Long, List<String>> logTypes = DeviceStore.logTypes(tx, rows.stream().map(DeviceStore.Row::id).toList());
        List<DeviceLogTypes> out = new ArrayList<>(rows.size());
        for (DeviceStore.Row row : rows) {
            out.add(new DeviceLogTypes(row.id(), row.tenantId(), row.deviceTypeCode(), row.useDeviceTypeLogTypes(),
                    logTypes.getOrDefault(row.id(), List.of())));
        }
        return out;
    }

    /**
     * 장비 하나의 목록 칸(삭제되지 않은 것). 호출자 트랜잭션에서 읽고 행을 잠근다(뒤이어 {@link #attachLogType}을 부른다).
     *
     * @throws RegistryRejection 없다({@code NOT_FOUND}), 삭제됐다({@code DELETED})
     */
    public DeviceLogTypes logTypeListForUpdate(Connection tx, long tenantId, long id)
            throws SQLException, RegistryRejection {
        DeviceStore.Row row = liveRowForUpdate(tx, tenantId, id);
        return new DeviceLogTypes(row.id(), row.tenantId(), row.deviceTypeCode(), row.useDeviceTypeLogTypes(),
                DeviceStore.logTypes(tx, List.of(id)).getOrDefault(id, List.of()));
    }

    /**
     * 그 장비에만 로그 유형 하나를 더 붙인다(적용 + 붙이기, ingest-config.md IC-R25). 호출자가 잠금·리비전·겹침 검사·커밋을 맡는다
     * — 새 판의 고르기 키로 겹침을 봐야 해서 검사는 data 계층이 한다. 이미 붙어 있으면 바꾸지 않는다(멱등).
     *
     * @return 붙인 뒤의 목록 칸
     * @throws RegistryRejection 없다·삭제됐다, 장비에만 붙인 것이 8개(IC-N17, {@code LIMIT_EXCEEDED})
     */
    public DeviceLogTypes attachLogType(Connection tx, long tenantId, long id, String logTypeId, long revision)
            throws SQLException, RegistryRejection {
        DeviceLogTypes current = logTypeListForUpdate(tx, tenantId, id);
        if (current.logTypeIds().contains(logTypeId)) {
            return current;
        }
        if (current.logTypeIds().size() >= NormalizedSpec.MAX_DEVICE_LOG_TYPES) {
            throw new RegistryRejection(RegistryRejection.Kind.LIMIT_EXCEEDED,
                    "장비에만 붙인 로그 유형은 " + NormalizedSpec.MAX_DEVICE_LOG_TYPES + "개까지다(IC-N17)");
        }
        List<String> next = new ArrayList<>(current.logTypeIds());
        next.add(logTypeId);
        DeviceStore.replaceLogTypes(tx, tenantId, id, next);
        DeviceStore.Row row = DeviceStore.find(tx, tenantId, id, false).orElseThrow();
        touch(tx, row, revision, now());
        return new DeviceLogTypes(id, tenantId, current.deviceTypeCode(), current.useDeviceTypeLogTypes(), next);
    }

    /**
     * 이관(ingest-config.md §4.16): 옛 칸 {@code log_type_id}가 남은 장비를 목록으로 옮기고 옛 칸을 비운다. 호출자가 잠금·커밋을 맡는다.
     * 장비 유형 쪽 이관(사용자 장비 유형의 기본 → 붙인 목록)을 <b>먼저</b> 끝낸 {@code view}를 받는다 — "기본인가"를 그 목록으로 본다.
     *
     * <p>다시 돌려도 같다: 옮긴 행은 옛 칸이 비어 다시 고르지 않는다. 유효 목록은 이관 전 규칙(장비 → 장비 유형 기본)과 같은 종류를
     * 읽는다 — 리비전을 올리지 않는다(스냅샷의 옛 칸 값이 그대로다).
     *
     * @return 옮긴 장비 수
     */
    public static int migrateLegacyLogTypes(Connection tx, DeviceReferences.View view) throws SQLException {
        List<DeviceStore.Row> rows = DeviceStore.legacyLogTypeRows(tx);
        for (DeviceStore.Row row : rows) {
            String legacy = row.logTypeId().orElseThrow();
            // 모르는 ID(지운 사용자 유형 등)도 그대로 옮긴다 — 지금 그 장비가 가리키는 값을 지키고, 유효 목록이 적용된 유형만 담는다.
            Lists lists = fromLegacy(Optional.of(view.canonicalLogTypeId(legacy).orElse(legacy)), row.deviceTypeCode(),
                    view);
            DeviceStore.update(tx, new DeviceStore.Row(row.id(), row.tenantId(), row.siteId(), row.name(),
                    row.deviceTypeCode(), row.identMode(), Optional.empty(), row.timezone(), row.enabled(),
                    row.revision(), row.deletedAt(), row.createdAt(), row.updatedAt(), lists.useDeviceType()));
            DeviceStore.replaceLogTypes(tx, row.tenantId(), row.id(), lists.deviceOnly());
        }
        return rows.size();
    }

    /** DB 정밀도(마이크로초)로 자른 지금. 돌려준 값과 다시 읽은 값이 같게. */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static String encodeCursor(DeviceStore.Row last) {
        String raw = last.id() + "\n" + last.name();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static DeviceStore.Cursor decodeCursor(String cursor) throws RegistryRejection {
        RegistryRejection invalid = new RegistryRejection(RegistryRejection.Kind.INVALID,
                "커서가 이 서버가 만든 것이 아니다", List.of(RegistryRejection.Item.field("cursor", "알 수 없는 커서")));
        if (cursor.isEmpty() || cursor.length() > MAX_CURSOR_CHARS) {
            throw invalid;
        }
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            int newline = raw.indexOf('\n');
            if (newline <= 0) {
                throw invalid;
            }
            return new DeviceStore.Cursor(raw.substring(newline + 1), Long.parseLong(raw.substring(0, newline)));
        } catch (IllegalArgumentException e) {
            // base64·숫자가 깨졌다. 클라이언트가 만든 값이다 — 400으로 알리면 되고 원인은 필요 없다.
            throw invalid;
        }
    }

    // --- 트랜잭션 ---------------------------------------------------------------------------------------

    /** 트랜잭션 안의 일. */
    @FunctionalInterface
    private interface Work<T> {
        T run(Connection tx) throws SQLException, RegistryRejection;
    }

    /** 읽기 전용 일(거절이 없다). */
    @FunctionalInterface
    private interface ReadWork<T> {
        T run(Connection tx) throws SQLException;
    }

    /**
     * 쓰기 결과와 그 리비전.
     *
     * @param value 돌려줄 값
     * @param revision 올린 리비전. 0이면 바꾼 것이 없다(멱등 연산)
     */
    private record Committed<T>(T value, long revision) {
    }

    private <T> T read(String what, ReadWork<T> work) {
        try (Connection tx = dataSource.getConnection()) {
            tx.setReadOnly(true);
            // 장비·키·토큰·참조를 같은 시점으로 읽는다.
            tx.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            tx.setAutoCommit(false);
            try {
                T value = work.run(tx);
                tx.commit();
                return value;
            } catch (SQLException | RuntimeException e) {
                rollback(tx, e);
                throw e;
            }
        } catch (SQLException e) {
            throw new RegistryStorageException(what, e);
        }
    }

    private <T> T write(String what, Work<Committed<T>> work) throws RegistryRejection {
        Committed<T> committed;
        try (Connection tx = dataSource.getConnection()) {
            tx.setAutoCommit(false);
            try {
                changeLog.lock(tx);
                committed = work.run(tx);
                // 걸어 둔 감사가 있으면 같은 트랜잭션에 넣는다(작업 P5, AC-N10). 감사를 못 쓰면 예외 → 아래에서 변경까지 되돌린다.
                dev.clipsplatform.platform.audit.TransactionAudit.beforeCommit(tx, committed.value());
                tx.commit();
            } catch (SQLException | RegistryRejection | RuntimeException e) {
                rollback(tx, e);
                throw e;
            }
        } catch (SQLException e) {
            throw new RegistryStorageException(what, e);
        }
        if (committed.revision() > 0) {
            changeLog.committed(committed.revision());
        }
        return committed.value();
    }

    private static void rollback(Connection tx, Exception cause) {
        try {
            tx.rollback();
        } catch (SQLException e) {
            // 되돌리기도 실패했다(연결이 끊겼다). 원래 실패가 더 중요하므로 그것을 올리고 이것은 덧붙인다.
            cause.addSuppressed(e);
        }
    }
}
