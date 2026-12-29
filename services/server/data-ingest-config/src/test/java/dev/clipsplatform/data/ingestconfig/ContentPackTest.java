package dev.clipsplatform.data.ingestconfig;

// 내장 장비 유형의 기본 로그 유형(IC-R6 2단계, S33 §5.2 #5·IC-Q36).
//
// 왜 이 시험이 있나: server는 "첫 정의", ingest는 "정의가 하나일 때만"으로 기본을 풀어 ATP에서 어긋났다 — 화면은 mds-csv-v3를
// 보이는데 ingest는 본문을 읽지 않았다. 아래 표는 ingest 시험(services/ingest/go/internal/confsync/defaults_test.go
// builtinDefaults)과 같다. 하나를 바꾸면 둘 다 바꾼다.

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ContentPackTest {

    /** 내장 장비 유형 → 기본 로그 유형(빈 값 = 기본 없음). ingest 시험의 표와 같다. */
    private static final Map<String, String> BUILTIN_DEFAULTS = Map.of(
            "NGFW", "xtg-syslog-csv-v1",
            "IPS", "aips-leef2-v1",
            "DDOS", "dpx-csv-v3",
            "ATP", "mds-csv-v3", // 형식 묶음 mds의 기본 정의(when 없음)
            "EPP", "");          // 콘텐츠 정의가 없다

    @Test
    void builtinDefaultsMatchIngest() {
        ContentPack pack = ContentPack.load();
        Map<String, String> got = new LinkedHashMap<>();
        for (DeviceType type : pack.deviceTypes().values()) {
            if (BUILTIN_DEFAULTS.containsKey(type.name()) && !type.retired()) {
                got.put(type.name(), type.defaultLogTypeId().orElse(""));
            }
        }
        assertEquals(BUILTIN_DEFAULTS, got);
    }

    @Test
    void defaultsAreKnownLogTypes() {
        ContentPack pack = ContentPack.load();
        for (DeviceType type : pack.deviceTypes().values()) {
            Optional<String> id = type.defaultLogTypeId();
            id.ifPresent(value -> assertEquals(true, pack.logTypeIds().contains(value), type.name() + " → " + value));
        }
    }

    /**
     * H40 완료 기준: ATP의 기본 제공 묶음은 mds 하나이고(ID = 위 기본 규칙의 대표 정의), 종류 수는 두 정의의 모듈 합이다.
     * 묶음 ID가 ingest의 장비 유형 기본과 같아야 스냅샷 log_type_ids를 ingest가 같은 묶음으로 푼다(IC-D31·IC-D36).
     */
    @Test
    void atpBundleIsTheWholeShapeGroup() {
        ContentPack pack = ContentPack.load();
        long atp = pack.deviceTypes().values().stream().filter(t -> t.name().equals("ATP") && !t.retired())
                .findFirst().orElseThrow().code();
        java.util.List<ContentPack.BuiltinBundle> bundles = pack.bundlesOf(atp);
        assertEquals(1, bundles.size());
        ContentPack.BuiltinBundle mds = bundles.get(0);
        assertEquals("mds-csv-v3", mds.id());
        assertEquals(java.util.List.of("mds-leef2-v1", "mds-csv-v3"), mds.members(), "order 순(줄마다 보는 순서)");
        long modules = dev.clipsplatform.data.schema.Modules.MODULES.stream()
                .filter(m -> m.parserId().equals("mds-csv-v3") || m.parserId().equals("mds-leef2-v1")).count();
        assertEquals(modules, mds.kinds());
        assertEquals(mds, pack.bundleOf("mds-leef2-v1").orElseThrow(), "멤버로 찾아도 같은 묶음");
    }

    /** 모든 내장 유형의 묶음 ID는 #483 기본 규칙과 같다(EPP처럼 정의가 없으면 묶음도 없다). */
    @Test
    void bundleIdsAreTheBuiltinDefaults() {
        ContentPack pack = ContentPack.load();
        for (DeviceType type : pack.deviceTypes().values()) {
            if (type.retired()) {
                continue;
            }
            java.util.List<ContentPack.BuiltinBundle> bundles = pack.bundlesOf(type.code());
            assertEquals(type.defaultLogTypeId(), bundles.size() == 1 ? Optional.of(bundles.get(0).id()) : Optional.empty(),
                    type.name());
        }
    }
}
