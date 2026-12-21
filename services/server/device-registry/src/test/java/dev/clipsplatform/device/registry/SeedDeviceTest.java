package dev.clipsplatform.device.registry;

// H26: 씨앗 장비는 API 등록과 같은 본문(DeviceSpec)을 담는다 — 출발지 IP가 비어도 만들 수 있고(hostname_first 장비),
// 검사는 insertSeed가 NormalizedSpec으로 한다. 여기서는 모양만 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class SeedDeviceTest {

    private static DeviceSpec hostnameFirst(List<String> allowed) {
        return new DeviceSpec("fw-1", 1, 0, IdentMode.HOSTNAME_FIRST,
                new MatchKeys(List.of(), List.of("FW-01"), List.of(), allowed), Optional.empty(), Optional.empty(), true);
    }

    @Test
    void carriesHostnameIdentWithoutSourceIps() throws Exception {
        SeedDevice seed = new SeedDevice(7, 0, hostnameFirst(List.of("127.0.0.1")));
        assertEquals(IdentMode.HOSTNAME_FIRST, seed.spec().identMode());
        // insertSeed가 타는 검사와 같다: 빈 source_ips여도 호스트 이름 + 허용 출발지면 통과한다.
        assertEquals(2, NormalizedSpec.of(seed.spec()).keys().size());
    }

    @Test
    void sameRuleAsApiRejectsHostnameWithoutAllowedSources() {
        SeedDevice seed = new SeedDevice(7, 0, hostnameFirst(List.of()));
        RegistryRejection rejection = assertThrows(RegistryRejection.class, () -> NormalizedSpec.of(seed.spec()));
        assertEquals(RegistryRejection.Kind.IDENT_MODE_INCOMPLETE, rejection.kind());
    }

    @Test
    void rejectsNonPositiveId() {
        assertThrows(IllegalArgumentException.class, () -> new SeedDevice(0, 0, hostnameFirst(List.of("10.0.0.1"))));
    }
}
