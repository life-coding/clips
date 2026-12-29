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
}
