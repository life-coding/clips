// 이 파일은 생성물이다. 손으로 고치지 않는다.
// 생성: ./gradlew :schema:generator:generate  (입력: schema/의 선언형 콘텐츠)
// 관련 문서: schema/README.md, ADR-0009(장비 중립성), spec/journal/record.proto
package dev.clipsplatform.data.schema;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * 로그 종류(module_id)와 장비 종류(device_type) 코드 (미결정 J4).
 * 전체 사전은 schema/dictionaries/module-id.json에 있고 여기에는 PoC 범위만 담는다.
 *
 * <p>스레드 안전: 전부 불변이다.
 */
public final class Modules {

    public static final int MODULE_TRAFFIC_ALLOW = 2101; // 허용 로그(Traffic_Allow)
    public static final int MODULE_TRAFFIC_DENY = 2102; // 차단 로그(Traffic_Deny)
    public static final int MODULE_SECURITY_IPS = 2201; // IPS 로그 (IPS)
    public static final int MODULE_DPXIPS = 3020; // IPS 로그
    public static final int MODULE_ATTACK_START = 3170; // 공격 시작 로그
    public static final int MODULE_ATTACK_END = 3171; // 공격 종료 로그
    public static final int MODULE_AIPS_EVENT = 1000004; // 탐지 로그
    public static final int MODULE_BRIDGEPORT = 3014; // 인터페이스(브리지) 통계 로그
    public static final int MODULE_PHYSICALPORT = 3013; // 인터페이스(이더넷 포트) 통계 로그
    public static final int MODULE_DPXSTATUS = 3011; // 시스템 상태 로그
    public static final int MODULE_NMS_PERFORMANCE_DATA = 3501; // NMS Performance 로그
    public static final int MODULE_STAT_INTERFACE = 2503; // 인터페이스 사용량 로그 (Interface_Traffic)
    public static final int MODULE_STAT_ALLOW_DENY_TRAFFIC = 2506; // 허용/차단별 트래픽 (Allow_Deny_Traffic)
    public static final int MODULE_STAT_SYSTEM = 2501; // 시스템 사용량 로그 (System_Usage)
    public static final int MODULE_AIPS_INTERFACE = 1000006; // Interface 로그
    public static final int MODULE_AIPS_SECURITYZONE = 1000008; // Szone(SecurityZone) 로그
    public static final int MODULE_AIPS_SYSTEM_RESOURCE = 1000013; // 시스템 로그 (리소스)

    // 장비 종류 코드
    public static final int DEVICE_TYPE_NGFW = 1; // 방화벽
    public static final int DEVICE_TYPE_DDOS = 4; // DDoS 방어
    public static final int DEVICE_TYPE_IPS = 5; // 침입방지
    public static final int DEVICE_TYPE_SYSTEM = 7; // 시스템
    public static final int DEVICE_TYPE_ATP = 8; // 지능형 위협 대응
    public static final int DEVICE_TYPE_EPP = 9; // 엔드포인트 보호

    /** 폐기한 장비 종류 코드(dictionaries/device-type.json retired_codes). 다시 쓰지 않는다. */
    public static final List<Integer> RETIRED_DEVICE_TYPE_CODES = List.of(2, 3, 6);

    /**
     * 로그 종류 하나의 뜻.
     *
     * @param key         원천 moduleId (예: traffic_allow)
     * @param columnCount 원천이 선언한 칸 수
     * @param sourceLogId 원천 logId (예: "2101", "event"). LEEF 헤더 eventid 토막과 같다 (작업 A4)
     */
    public record Module(
            int id,
            String key,
            String category,
            String parserId,
            List<String> deviceTypes,
            int columnCount,
            String sourceLogId) {

        // 표는 생성 시점에 정해지고 바뀌지 않는다. 방어적 복사로 불변을
        // 구조로 보장한다 (docs/coding-rules.md §4 Java).
        public Module {
            deviceTypes = List.copyOf(deviceTypes);
        }

        /** sourceLogId가 생기기 전(A4 이전)의 모양. 기존 호출자를 깨지 않으려고 둔다. */
        public Module(int id, String key, String category, String parserId,
                      List<String> deviceTypes, int columnCount) {
            this(id, key, category, parserId, deviceTypes, columnCount, "");
        }
    }

    /** PoC 범위 모듈 전체. registry.json의 poc_modules 순서다. */
    public static final List<Module> MODULES = List.of(
            new Module(2101, "traffic_allow", "traffic", "xtg-syslog-csv-v1", List.of("NGFW"), 117, "2101"),
            new Module(2102, "traffic_deny", "traffic", "xtg-syslog-csv-v1", List.of("NGFW"), 108, "2102"),
            new Module(2201, "security_ips", "threat", "xtg-syslog-csv-v1", List.of("NGFW"), 50, "2201"),
            new Module(3020, "dpxIps", "threat", "dpx-csv-v3", List.of("DDOS"), 54, "3020"),
            new Module(3170, "Attack_Start", "ddos", "dpx-csv-v3", List.of("DDOS"), 14, "3170"),
            new Module(3171, "Attack_End", "ddos", "dpx-csv-v3", List.of("DDOS"), 14, "3171"),
            new Module(1000004, "Aips_Event", "threat", "aips-leef2-v1", List.of("IPS"), 93, "event"),
            new Module(3014, "bridgePort", "metrics", "dpx-csv-v3", List.of("DDOS"), 87, "3014"),
            new Module(3013, "physicalPort", "metrics", "dpx-csv-v3", List.of("DDOS"), 29, "3013"),
            new Module(3011, "dpxStatus", "metrics", "dpx-csv-v3", List.of("DDOS"), 38, "3011"),
            new Module(3501, "NMS_Performance_Data", "metrics", "dpx-csv-v3", List.of("DDOS"), 17, "3501"),
            new Module(2503, "stat_interface", "metrics", "xtg-syslog-csv-v1", List.of("NGFW"), 55, "2503"),
            new Module(2506, "stat_allow_deny_traffic", "metrics", "xtg-syslog-csv-v1", List.of("NGFW"), 11, "2506"),
            new Module(2501, "stat_system", "metrics", "xtg-syslog-csv-v1", List.of("NGFW"), 15, "2501"),
            new Module(1000006, "Aips_Interface", "metrics", "aips-leef2-v1", List.of("IPS"), 37, "interface"),
            new Module(1000008, "Aips_Securityzone", "metrics", "aips-leef2-v1", List.of("IPS"), 30, "securityzone"),
            new Module(1000013, "Aips_System_Resource", "metrics", "aips-leef2-v1", List.of("IPS"), 79, "system_resource"));

    /** 장비 종류 이름(Module·Parser의 deviceTypes 값) → 코드 (schema/dictionaries/device-type.json). */
    private static final Map<String, Integer> DEVICE_TYPE_BY_NAME = Map.ofEntries(
            Map.entry("NGFW", 1),
            Map.entry("DDOS", 4),
            Map.entry("IPS", 5),
            Map.entry("SYSTEM", 7),
            Map.entry("ATP", 8),
            Map.entry("EPP", 9));

    /** 원천 logId → module_id. LEEF는 헤더 eventid 토막으로 모듈을 고른다. */
    private static final Map<String, Integer> MODULE_ID_BY_SOURCE_LOG_ID = Map.ofEntries(
            Map.entry("2101", 2101),
            Map.entry("2102", 2102),
            Map.entry("2201", 2201),
            Map.entry("3020", 3020),
            Map.entry("3170", 3170),
            Map.entry("3171", 3171),
            Map.entry("event", 1000004),
            Map.entry("3014", 3014),
            Map.entry("3013", 3013),
            Map.entry("3011", 3011),
            Map.entry("3501", 3501),
            Map.entry("2503", 2503),
            Map.entry("2506", 2506),
            Map.entry("2501", 2501),
            Map.entry("interface", 1000006),
            Map.entry("securityzone", 1000008),
            Map.entry("system_resource", 1000013));

    private Modules() {
    }

    /** @return 빈 값이면 PoC 범위 밖의 로그 종류다. */
    public static Optional<Module> byId(int moduleId) {
        return MODULES.stream().filter(m -> m.id() == moduleId).findFirst();
    }

    /**
     * 원천 logId 문자열(LEEF 헤더 eventid 토막 등)로 로그 종류를 찾는다.
     *
     * @return 빈 값이면 PoC 범위 밖이다. 호출자는 unknown_module로 거절한다
     */
    public static OptionalInt moduleIdBySourceLogId(String sourceLogId) {
        Integer id = MODULE_ID_BY_SOURCE_LOG_ID.get(sourceLogId);
        return id == null ? OptionalInt.empty() : OptionalInt.of(id);
    }

    /**
     * 장비 종류 이름(예: "XTG")의 코드. JournalRecord.device_type에 들어간다.
     *
     * @return 빈 값이면 사전에 없는 이름이다
     */
    public static OptionalInt deviceTypeCode(String name) {
        Integer code = DEVICE_TYPE_BY_NAME.get(name);
        return code == null ? OptionalInt.empty() : OptionalInt.of(code);
    }
}
