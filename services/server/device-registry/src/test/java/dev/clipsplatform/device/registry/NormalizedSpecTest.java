package dev.clipsplatform.device.registry;

// 장비 본문 검사·정규화 (device-registry.yaml "검사 규칙과 오류"): 잘못된 IP·CIDR·시간대 거절, 키 상한, 식별 방법 조건.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class NormalizedSpecTest {

    private static DeviceSpec spec(IdentMode mode, MatchKeys keys, Optional<String> timezone) {
        return new DeviceSpec("  FW-1  ", 1, 0, mode, keys, Optional.empty(), timezone, true);
    }

    private static MatchKeys ips(String... ips) {
        return new MatchKeys(List.of(ips), List.of(), List.of(), List.of());
    }

    @Test
    void normalizesAddressesAndMergesDuplicates() throws Exception {
        NormalizedSpec normalized = NormalizedSpec.of(spec(IdentMode.IP,
                new MatchKeys(List.of("10.0.0.1", "::ffff:10.0.0.1", "2001:DB8:0:0:0:0:0:1"), List.of("FW", "fw"),
                        List.of(), List.of("10.0.0.77/24")), Optional.empty()));
        assertEquals("FW-1", normalized.name(), "앞뒤 공백을 지운다");
        assertEquals(List.of("10.0.0.1", "2001:db8::1", "FW", "10.0.0.0/24"),
                normalized.keys().stream().map(NormalizedSpec.Key::value).toList(),
                "같은 장비 안의 중복은 하나로(호스트 이름은 대소문자 무시), CIDR은 네트워크 주소로");
    }

    @Test
    void rejectsBadAddressesWithPointers() {
        RegistryRejection rejection = assertThrows(RegistryRejection.class, () -> NormalizedSpec.of(spec(IdentMode.IP,
                new MatchKeys(List.of("10.0.0.256", "10.0.0.0/24", "fe80::1%eth0", "dead"), List.of("has space"),
                        List.of(), List.of("10.0.0.0/33")), Optional.empty())));
        assertEquals(RegistryRejection.Kind.INVALID, rejection.kind());
        assertEquals(List.of("/match/source_ips/0", "/match/source_ips/1", "/match/source_ips/2",
                "/match/source_ips/3", "/match/hostnames/0", "/match/allowed_sources/0"),
                rejection.items().stream().map(item -> item.pointer().orElseThrow()).toList());
    }

    @Test
    void rejectsBadTimezoneShapeAndUnknownZone() throws Exception {
        assertEquals(RegistryRejection.Kind.INVALID, assertThrows(RegistryRejection.class,
                () -> NormalizedSpec.of(spec(IdentMode.IP, ips(), Optional.of("../etc/passwd")))).kind());
        NormalizedSpec unknownZone = NormalizedSpec.of(spec(IdentMode.IP, ips(), Optional.of("Mars/Olympus")));
        RegistryRejection rejection = assertThrows(RegistryRejection.class,
                () -> unknownZone.checkReferences(new View(), 0));
        assertEquals(RegistryRejection.Kind.UNKNOWN_REFERENCE, rejection.kind());
        assertEquals(Optional.of("timezone"), rejection.items().get(0).field());
        NormalizedSpec.of(spec(IdentMode.IP, ips(), Optional.of("Asia/Seoul"))).checkReferences(new View(), 0);
    }

    @Test
    void enforcesKeyLimitAndIdentModeRequirements() {
        List<String> many = new ArrayList<>();
        for (int i = 0; i < MatchKeys.MAX_KEYS + 1; i++) {
            many.add("10.0.1." + i);
        }
        assertEquals(RegistryRejection.Kind.TOO_MANY_KEYS, assertThrows(RegistryRejection.class,
                () -> NormalizedSpec.of(spec(IdentMode.IP, ips(many.toArray(String[]::new)), Optional.empty()))).kind());
        assertEquals(RegistryRejection.Kind.IDENT_MODE_INCOMPLETE, assertThrows(RegistryRejection.class,
                () -> NormalizedSpec.of(spec(IdentMode.HOSTNAME_FIRST,
                        new MatchKeys(List.of(), List.of("fw"), List.of(), List.of()), Optional.empty()))).kind(),
                "호스트 이름 식별은 허용 출발지가 함께 있어야 한다(IC-N5)");
        assertEquals(RegistryRejection.Kind.IDENT_MODE_INCOMPLETE, assertThrows(RegistryRejection.class,
                () -> NormalizedSpec.of(spec(IdentMode.HEADER_ID_FIRST,
                        new MatchKeys(List.of(), List.of(), List.of(), List.of("10.0.0.0/8")), Optional.empty())))
                .kind());
    }

    @Test
    void tokensAre43CharBase64UrlAndHashIsLowerHex() {
        DeviceTokens tokens = new DeviceTokens();
        String token = tokens.newToken();
        assertTrue(token.matches("^[A-Za-z0-9_-]{43}$"));
        assertTrue(DeviceTokens.sha256Hex(token).matches("^[0-9a-f]{64}$"));
    }

    /** 장비 유형 1만 있는 참조 대장. */
    private static final class View implements DeviceReferences.View {
        private final Map<Long, DeviceTypeRef> types = Map.of(1L, new DeviceTypeRef(1, "NGFW", false,
                Optional.of("xtg-syslog-csv-v1")));

        @Override
        public Optional<DeviceTypeRef> deviceType(long code) {
            return Optional.ofNullable(types.get(code));
        }

        @Override
        public boolean logTypeExists(String logTypeId) {
            return false;
        }

        @Override
        public boolean siteExists(long tenantId, long siteId) {
            return true;
        }

        @Override
        public Optional<String> canonicalLogTypeId(String logTypeId) {
            return Optional.empty();
        }

        @Override
        public boolean inDeviceTypeList(long deviceTypeCode, String canonicalLogTypeId) {
            return false;
        }

        @Override
        public java.util.List<LogTypeEntry> deviceTypeLogTypes(long deviceTypeCode) {
            return java.util.List.of();
        }

        @Override
        public java.util.List<LogTypeEntry> effectiveLogTypes(long deviceTypeCode, boolean useDeviceTypeLogTypes,
                java.util.List<String> deviceLogTypeIds) {
            return java.util.List.of();
        }

        @Override
        public java.util.List<SelectionIssue> selectionIssues(java.util.List<String> effectiveLogTypeIds) {
            return java.util.List.of();
        }
    }
}
