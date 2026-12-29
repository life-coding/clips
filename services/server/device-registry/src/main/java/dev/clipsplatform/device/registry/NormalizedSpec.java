package dev.clipsplatform.device.registry;

// 등록·수정 본문을 저장할 모양으로 바꾼 값과 그 검사 (spec/openapi/device-registry.yaml "검사 규칙과 오류").

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 정규화한 장비 본문. 같은 장비 안의 중복 키는 하나로 합쳤다(spec: 오류가 아니다).
 *
 * @param name 앞뒤 공백을 지운 이름
 * @param keys 저장할 키(종류, 화면에 보일 값, 비교 값)
 */
record NormalizedSpec(DeviceSpec spec, String name, List<Key> keys) {

    /** 식별 키 종류(DB {@code device.device_match_key.kind}). */
    enum KeyKind {
        IP("ip", "source_ips"),
        HOSTNAME("hostname", "hostnames"),
        HEADER_ID("header_id", "header_ids"),
        ALLOWED_SOURCE("allowed_source", "allowed_sources");

        final String wire;
        final String member;

        KeyKind(String wire, String member) {
            this.wire = wire;
            this.member = member;
        }

        static KeyKind of(String wire) {
            for (KeyKind kind : values()) {
                if (kind.wire.equals(wire)) {
                    return kind;
                }
            }
            throw new IllegalStateException("DB에 모르는 키 종류가 있다: " + wire);
        }

        /** 테넌트 안에서 장비 하나에만 속하는 키인가(허용 출발지는 장비끼리 겹쳐도 된다). */
        boolean exclusive() {
            return this != ALLOWED_SOURCE;
        }
    }

    /**
     * 키 하나.
     *
     * @param kind 종류
     * @param value 저장·응답에 쓰는 값(IP는 정규화, 호스트 이름·헤더 ID는 등록한 글자 그대로)
     * @param matchValue 비교 값(호스트 이름·헤더 ID는 소문자)
     * @param pointer 요청 본문의 위치(오류 항목에 쓴다)
     */
    record Key(KeyKind kind, String value, String matchValue, String pointer) {
    }

    /** spec DeviceSpec.name: 1~64자. 제어 문자는 화면·로그를 어지럽히므로 받지 않는다. */
    static final int MAX_NAME = 64;

    /** spec MatchKeys.hostnames: RFC 5424 PRINTUSASCII 1~255자. */
    private static final Pattern HOSTNAME = Pattern.compile("^[!-~]{1,255}$");

    /** spec MatchKeys.header_ids: 같은 글자 1~128자. */
    private static final Pattern HEADER_ID = Pattern.compile("^[!-~]{1,128}$");

    /** spec DeviceSpec.timezone 글자 규칙. 있는 이름인지는 server의 tz 데이터로 따로 본다. */
    private static final Pattern TIMEZONE = Pattern.compile("^[A-Za-z][A-Za-z0-9_+-]*(/[A-Za-z0-9_+-]+)*$");

    /** spec LogTypeRef. */
    private static final Pattern LOG_TYPE = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$");

    /** spec DeviceSpec.log_type_ids.maxItems·ingest-config.md IC-N17: 장비에만 붙인 유형 8개. */
    public static final int MAX_DEVICE_LOG_TYPES = 8;

    /** spec SiteId·DeviceTypeCode: uint32. */
    static final long MAX_UINT32 = 4_294_967_295L;

    /**
     * 모양을 검사하고 정규화한다. 참조(장비 유형·로그 유형·시간대·사이트)는 {@link #checkReferences}가 본다.
     *
     * @throws RegistryRejection {@code INVALID}(위치 항목 포함), {@code TOO_MANY_KEYS}, {@code IDENT_MODE_INCOMPLETE}
     */
    static NormalizedSpec of(DeviceSpec spec) throws RegistryRejection {
        List<RegistryRejection.Item> problems = new ArrayList<>();
        String name = spec.name().strip();
        if (name.isEmpty() || name.length() > MAX_NAME || hasControl(name)) {
            problems.add(RegistryRejection.Item.at("/name", "앞뒤 공백을 뺀 1~64자, 제어 문자 없이"));
        }
        if (spec.deviceTypeCode() < 1 || spec.deviceTypeCode() > MAX_UINT32) {
            problems.add(RegistryRejection.Item.at("/device_type_code", "1~4294967295"));
        }
        if (spec.siteId() < 0 || spec.siteId() > MAX_UINT32) {
            problems.add(RegistryRejection.Item.at("/site_id", "0~4294967295"));
        }
        checkLogTypeShape(spec.logTypes(), problems);
        spec.timezone().filter(tz -> tz.length() > 64 || !TIMEZONE.matcher(tz).matches())
                .ifPresent(tz -> problems.add(RegistryRejection.Item.at("/timezone", "IANA 시간대 이름 형식이 아니다")));
        List<Key> keys = new ArrayList<>();
        Map<String, Key> seen = new LinkedHashMap<>();
        MatchKeys match = spec.match();
        addAll(match.sourceIps(), KeyKind.IP, seen, problems);
        addAll(match.hostnames(), KeyKind.HOSTNAME, seen, problems);
        addAll(match.headerIds(), KeyKind.HEADER_ID, seen, problems);
        addAll(match.allowedSources(), KeyKind.ALLOWED_SOURCE, seen, problems);
        if (!problems.isEmpty()) {
            throw new RegistryRejection(RegistryRejection.Kind.INVALID, "요청 본문의 값이 규칙에 맞지 않는다", problems);
        }
        if (spec.logTypes().logTypeIds().filter(ids -> ids.size() > MAX_DEVICE_LOG_TYPES).isPresent()) {
            throw new RegistryRejection(RegistryRejection.Kind.LIMIT_EXCEEDED,
                    "장비에만 붙인 로그 유형은 " + MAX_DEVICE_LOG_TYPES + "개까지다(IC-N17)");
        }
        keys.addAll(seen.values());
        if (keys.size() > MatchKeys.MAX_KEYS) {
            throw new RegistryRejection(RegistryRejection.Kind.TOO_MANY_KEYS,
                    "식별 키와 허용 출발지의 합계가 장비당 " + MatchKeys.MAX_KEYS + "개를 넘는다");
        }
        checkIdentMode(spec.identMode(), keys);
        return new NormalizedSpec(spec, name, List.copyOf(keys));
    }

    /**
     * IC-N5: 호스트 이름·헤더 ID 식별은 그 키와 허용 출발지가 함께 있어야 한다. 허용 출발지 없이 켜면 누구나 이름을
     * 꾸며 이 장비로 들어올 수 있다.
     */
    private static void checkIdentMode(IdentMode mode, List<Key> keys) throws RegistryRejection {
        KeyKind needed = switch (mode) {
            case IP -> null;
            case HOSTNAME_FIRST -> KeyKind.HOSTNAME;
            case HEADER_ID_FIRST -> KeyKind.HEADER_ID;
        };
        if (needed == null) {
            return;
        }
        boolean hasKey = keys.stream().anyMatch(key -> key.kind() == needed);
        boolean hasAllowed = keys.stream().anyMatch(key -> key.kind() == KeyKind.ALLOWED_SOURCE);
        if (!hasKey || !hasAllowed) {
            throw new RegistryRejection(RegistryRejection.Kind.IDENT_MODE_INCOMPLETE, "식별 방법 " + mode.wire()
                    + "에는 match." + needed.member + "와 match.allowed_sources가 각각 1개 이상 있어야 한다");
        }
    }

    /**
     * 장비 유형·로그 유형·시간대·사이트가 있는지 본다.
     *
     * @throws RegistryRejection {@code UNKNOWN_REFERENCE}(항목마다 칸 이름)
     */
    void checkReferences(DeviceReferences.View references, long tenantId) throws RegistryRejection {
        List<RegistryRejection.Item> unknown = new ArrayList<>();
        Optional<DeviceTypeRef> type = references.deviceType(spec.deviceTypeCode());
        if (type.isEmpty() || type.get().retired()) {
            unknown.add(RegistryRejection.Item.field("device_type_code", "없거나 폐기된 장비 유형이다"));
        }
        LogTypeRequest logTypes = spec.logTypes();
        if (logTypes.legacyLogTypeId().isPresent()
                && references.canonicalLogTypeId(logTypes.legacyLogTypeId().get()).isEmpty()) {
            unknown.add(RegistryRejection.Item.field("log_type_id", "없는 로그 유형이다"));
        }
        if (logTypes.logTypeIds().orElse(List.of()).stream()
                .anyMatch(id -> references.canonicalLogTypeId(id).isEmpty())) {
            unknown.add(RegistryRejection.Item.field("log_type_ids", "없는 로그 유형이 있다"));
        }
        if (spec.timezone().isPresent() && !ZoneIds.AVAILABLE.contains(spec.timezone().get())) {
            unknown.add(RegistryRejection.Item.field("timezone", "server의 IANA 시간대 데이터에 없는 이름이다"));
        }
        if (!references.siteExists(tenantId, spec.siteId())) {
            unknown.add(RegistryRejection.Item.field("site_id", "없는 사이트다. 온프레미스는 기본 사이트 0만 쓴다"));
        }
        if (!unknown.isEmpty()) {
            throw new RegistryRejection(RegistryRejection.Kind.UNKNOWN_REFERENCE, "모르는 참조가 있다", unknown);
        }
    }

    /**
     * 로그 유형 칸의 모양(spec DeviceSpec): 옛 칸과 새 칸을 함께 보내면 안 되고(이관 규칙 "함께 오면 400"), ID는 LogTypeRef 글자,
     * 목록은 겹치지 않는다(uniqueItems).
     */
    private static void checkLogTypeShape(LogTypeRequest logTypes, List<RegistryRejection.Item> problems) {
        if (logTypes.legacySent() && logTypes.listSent()) {
            problems.add(RegistryRejection.Item.at("/log_type_id",
                    "이관 중 옛 칸 log_type_id는 log_type_ids·use_device_type_log_types와 함께 보낼 수 없다"));
        }
        logTypes.legacyLogTypeId().filter(id -> !LOG_TYPE.matcher(id).matches())
                .ifPresent(id -> problems.add(RegistryRejection.Item.at("/log_type_id", "로그 유형 ID 형식이 아니다")));
        List<String> ids = logTypes.logTypeIds().orElse(List.of());
        Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i);
            if (!LOG_TYPE.matcher(id).matches()) {
                problems.add(RegistryRejection.Item.at("/log_type_ids/" + i, "로그 유형 ID 형식이 아니다"));
            } else if (!seen.add(id)) {
                problems.add(RegistryRejection.Item.at("/log_type_ids/" + i, "같은 로그 유형이 두 번 있다"));
            }
        }
    }

    private static void addAll(List<String> values, KeyKind kind, Map<String, Key> seen,
            List<RegistryRejection.Item> problems) {
        for (int i = 0; i < values.size(); i++) {
            String pointer = "/match/" + kind.member + "/" + i;
            Optional<Key> key = normalize(kind, values.get(i), pointer);
            if (key.isEmpty()) {
                problems.add(RegistryRejection.Item.at(pointer, reason(kind)));
                continue;
            }
            // 같은 장비 안의 중복은 하나로 합친다(spec: 오류가 아니다). 먼저 온 글자를 남긴다.
            seen.putIfAbsent(kind.wire + "\n" + key.get().matchValue(), key.get());
        }
    }

    private static Optional<Key> normalize(KeyKind kind, String value, String pointer) {
        return switch (kind) {
            case IP -> IpAddresses.normalizeAddress(value).map(ip -> new Key(kind, ip, ip, pointer));
            case ALLOWED_SOURCE -> IpAddresses.normalizeAddressOrCidr(value)
                    .map(cidr -> new Key(kind, cidr, cidr, pointer));
            case HOSTNAME -> HOSTNAME.matcher(value).matches()
                    ? Optional.of(new Key(kind, value, value.toLowerCase(Locale.ROOT), pointer)) : Optional.empty();
            case HEADER_ID -> HEADER_ID.matcher(value).matches()
                    ? Optional.of(new Key(kind, value, value.toLowerCase(Locale.ROOT), pointer)) : Optional.empty();
        };
    }

    private static String reason(KeyKind kind) {
        return switch (kind) {
            case IP -> "IP 주소 하나여야 한다(CIDR·존 ID는 받지 않는다)";
            case ALLOWED_SOURCE -> "IP 주소 또는 CIDR이어야 한다";
            case HOSTNAME -> "공백 없는 인쇄 가능 ASCII 1~255자";
            case HEADER_ID -> "공백 없는 인쇄 가능 ASCII 1~128자";
        };
    }

    private static boolean hasControl(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isISOControl(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /** server JDK의 tz 데이터. 한 번만 읽는다(호출마다 새 집합을 만든다). */
    private static final class ZoneIds {
        static final Set<String> AVAILABLE = Set.copyOf(ZoneId.getAvailableZoneIds());

        private ZoneIds() {
        }
    }
}
