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
    public static final int MODULE_TRAFFIC_BLACKLIST = 2103; // 블랙리스트 차단 로그(Blocklist)
    public static final int MODULE_SECURITY_CNC = 2209; // C&C 연결 차단 로그 (C&C_Filter)
    public static final int MODULE_SECURITY_SITEGUARD = 2208; // 유해 사이트 차단 로그 (Anti_MalSite_Filter)
    public static final int MODULE_SECURITY_DNS = 2204; // DNS 필터 로그 (DNS_Filter)
    public static final int MODULE_SECURITY_WEBFILTER = 2207; // 웹 필터 로그 (Website_Filter)
    public static final int MODULE_AIPS_BLACKLIST = 1000003; // 차단(블랙리스트) 로그
    public static final int MODULE_STAT_MONITOR = 2500; // 모니터링 상태 로그 (MONITORING STATE)
    public static final int MODULE_AIPS_SYSTEM_MONITOR = 1000012; // 모니터링 상태 로그
    public static final int MODULE_STAT_HA_TRAFFIC = 2505; // HA 트래픽 현황 (HA_Traffic)
    public static final int MODULE_NMS_ALARM = 3500; // NMS Alarm 로그
    public static final int MODULE_STAT_POLICY_TRAFFIC = 2504; // 정책별 트래픽 사용량 로그 (Policy_Traffic)
    public static final int MODULE_GEOIP_FILTER_STATUS = 3300; // 국가기반 차단 통계 로그
    public static final int MODULE_ANTI_SPOOFING_PROTECTION_DNS_STATUS = 3350; // Anti-Spoofing(DNS) 상태 로그
    public static final int MODULE_ANTI_SPOOFING_PROTECTION_DNS_NXDOMAIN_STATUS = 3460; // Anti-Spoofing (DNS NXDomain) 통계 로그
    public static final int MODULE_ANTI_SPOOFING_PROTECTION_UDP_STATUS = 3470; // Anti-Spoofing(UDP) 상태 로그
    public static final int MODULE_TCP_SESSION_LIMIT = 3392; // TCP Connection Limit 로그
    public static final int MODULE_THRESHOLD_BASED_PROTECTION_DDOS_STATUS = 3400; // 행위규칙(DDoS) 상태 로그
    public static final int MODULE_THRESHOLD_BASED_PROTECTION_DOS_STATUS = 3410; // 행위규칙(DoS) 상태 로그
    public static final int MODULE_THRESHOLD_BASED_PROTECTION_ANOMALY_STATUS = 3420; // 행위규칙(Anomaly) 상태 로그
    public static final int MODULE_THRESHOLD_BASED_PROTECTION_SCAN_STATUS = 3430; // 행위규칙(Scan) 상태 로그
    public static final int MODULE_SIGNATURE_BASED_PROTECTION_STATUS = 3440; // 시그니처 규칙 탐지 상태 로그
    public static final int MODULE_THRESHOLD_BASED_PROTECTION_DRDOS_STATUS = 3480; // 행위규칙(DrDoS) 상태 로그
    public static final int MODULE_SSL_VPN_AUTHENTICATION = 2402; // 사용자 인증 로그 (SSL_VPN_Authentication)
    public static final int MODULE_SSL_VPN_CONNECTION = 2403; // 사용자 접속 로그 (SSL_VPN_Connection)
    public static final int MODULE_IPSEC_VPN_STATE = 2401; // IPSec VPN 상태 로그 (IPSec_VPN_State)
    public static final int MODULE_LW_VPN_STATE = 2404; // LW VPN 상태 로그 (LW_VPN_STATE)
    public static final int MODULE_SYSTEM_ADMIN = 2301; // 관리자 로그 (Admin)
    public static final int MODULE_SYSTEM_INFO = 2302; // 이벤트 로그 (Event)
    public static final int MODULE_1001 = 1001; // 탐지 로그
    public static final int MODULE_VMCALLBACK = 1000028; // VM_Callback 로그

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
            new Module(1000013, "Aips_System_Resource", "metrics", "aips-leef2-v1", List.of("IPS"), 79, "system_resource"),
            new Module(2103, "traffic_blacklist", "traffic", "xtg-syslog-csv-v1", List.of("NGFW"), 77, "2103"),
            new Module(2209, "security_cnc", "threat", "xtg-syslog-csv-v1", List.of("NGFW"), 44, "2209"),
            new Module(2208, "security_siteguard", "threat", "xtg-syslog-csv-v1", List.of("NGFW"), 33, "2208"),
            new Module(2204, "security_dns", "threat", "xtg-syslog-csv-v1", List.of("NGFW"), 32, "2204"),
            new Module(2207, "security_webfilter", "threat", "xtg-syslog-csv-v1", List.of("NGFW"), 34, "2207"),
            new Module(1000003, "Aips_Blacklist", "threat", "aips-leef2-v1", List.of("IPS"), 64, "blacklist"),
            new Module(2500, "stat_monitor", "metrics", "xtg-syslog-csv-v1", List.of("NGFW"), 64, "2500"),
            new Module(1000012, "Aips_System_Monitor", "metrics", "aips-leef2-v1", List.of("IPS"), 37, "system_monitor"),
            new Module(2505, "stat_ha_traffic", "metrics", "xtg-syslog-csv-v1", List.of("NGFW"), 24, "2505"),
            new Module(3500, "NMS_Alarm", "metrics", "dpx-csv-v3", List.of("DDOS"), 15, "3500"),
            new Module(2504, "stat_policy_traffic", "metrics", "xtg-syslog-csv-v1", List.of("NGFW"), 14, "2504"),
            new Module(3300, "GeoIP_Filter_Status", "metrics", "dpx-csv-v3", List.of("DDOS"), 39, "3300"),
            new Module(3350, "Anti-Spoofing_Protection_DNS_Status", "metrics", "dpx-csv-v3", List.of("DDOS"), 21, "3350"),
            new Module(3460, "Anti-Spoofing_Protection_DNS_NXDomain_Status", "metrics", "dpx-csv-v3", List.of("DDOS"), 21, "3460"),
            new Module(3470, "Anti-Spoofing_Protection_UDP_Status", "metrics", "dpx-csv-v3", List.of("DDOS"), 17, "3470"),
            new Module(3392, "TCP_Session_Limit", "metrics", "dpx-csv-v3", List.of("DDOS"), 19, "3392"),
            new Module(3400, "Threshold-based_Protection_DDoS_Status", "metrics", "dpx-csv-v3", List.of("DDOS"), 27, "3400"),
            new Module(3410, "Threshold-based_Protection_DoS_Status", "metrics", "dpx-csv-v3", List.of("DDOS"), 39, "3410"),
            new Module(3420, "Threshold-based_Protection_Anomaly_Status", "metrics", "dpx-csv-v3", List.of("DDOS"), 39, "3420"),
            new Module(3430, "Threshold-based_Protection_Scan_Status", "metrics", "dpx-csv-v3", List.of("DDOS"), 39, "3430"),
            new Module(3440, "Signature-based_Protection_Status", "metrics", "dpx-csv-v3", List.of("DDOS"), 27, "3440"),
            new Module(3480, "Threshold-based_Protection_DrDoS_Status", "metrics", "dpx-csv-v3", List.of("DDOS"), 39, "3480"),
            new Module(2402, "ssl_vpn_authentication", "auth_vpn", "xtg-syslog-csv-v1", List.of("NGFW"), 28, "2402"),
            new Module(2403, "ssl_vpn_connection", "auth_vpn", "xtg-syslog-csv-v1", List.of("NGFW"), 19, "2403"),
            new Module(2401, "ipsec_vpn_state", "auth_vpn", "xtg-syslog-csv-v1", List.of("NGFW"), 11, "2401"),
            new Module(2404, "lw_vpn_state", "auth_vpn", "xtg-syslog-csv-v1", List.of("NGFW"), 12, "2404"),
            new Module(2301, "system_admin", "system", "xtg-syslog-csv-v1", List.of("NGFW"), 19, "2301"),
            new Module(2302, "system_info", "system", "xtg-syslog-csv-v1", List.of("NGFW"), 19, "2302"),
            new Module(1001, "1001", "file_malware", "mds-csv-v3", List.of("ATP"), 64, "1001"),
            new Module(1000028, "vmCallback", "threat", "mds-leef2-v1", List.of("ATP"), 23, "vm_callback"));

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
            Map.entry("system_resource", 1000013),
            Map.entry("2103", 2103),
            Map.entry("2209", 2209),
            Map.entry("2208", 2208),
            Map.entry("2204", 2204),
            Map.entry("2207", 2207),
            Map.entry("blacklist", 1000003),
            Map.entry("2500", 2500),
            Map.entry("system_monitor", 1000012),
            Map.entry("2505", 2505),
            Map.entry("3500", 3500),
            Map.entry("2504", 2504),
            Map.entry("3300", 3300),
            Map.entry("3350", 3350),
            Map.entry("3460", 3460),
            Map.entry("3470", 3470),
            Map.entry("3392", 3392),
            Map.entry("3400", 3400),
            Map.entry("3410", 3410),
            Map.entry("3420", 3420),
            Map.entry("3430", 3430),
            Map.entry("3440", 3440),
            Map.entry("3480", 3480),
            Map.entry("2402", 2402),
            Map.entry("2403", 2403),
            Map.entry("2401", 2401),
            Map.entry("2404", 2404),
            Map.entry("2301", 2301),
            Map.entry("2302", 2302),
            Map.entry("1001", 1001),
            Map.entry("vm_callback", 1000028));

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
