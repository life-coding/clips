// 이 파일은 생성물이다. 손으로 고치지 않는다.
// 생성: ./gradlew :schema:generator:generate  (입력: schema/의 선언형 콘텐츠)
// 관련 문서: schema/README.md, ADR-0009(장비 중립성), spec/journal/record.proto
package dev.clipsplatform.data.schema;

import java.util.List;
import java.util.Optional;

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
    public static final int MODULE_TGFIREWALLALLOW = 1020; // 1020 - 방화벽 로그 (허용)
    public static final int MODULE_TGFIREWALLBLOCK = 1021; // 1021 - 방화벽 로그 (차단)
    public static final int MODULE_TGIPS = 1100; // 1100 - IPS 로그
    public static final int MODULE_AIPS_EVENT = 1000004; // 탐지 로그

    // 장비 종류 코드
    public static final int DEVICE_TYPE_XTG = 1; // XTG / NGFW
    public static final int DEVICE_TYPE_NGFW_C = 2; // NGFW C
    public static final int DEVICE_TYPE_TG = 3; // TrusGuard
    public static final int DEVICE_TYPE_DPX = 4; // DPX
    public static final int DEVICE_TYPE_AIPS = 5; // AIPS
    public static final int DEVICE_TYPE_IPS = 6; // IPS
    public static final int DEVICE_TYPE_TMS = 7; // TMS
    public static final int DEVICE_TYPE_MDS = 8; // MDS
    public static final int DEVICE_TYPE_EPP = 9; // EPP

    /**
     * 로그 종류 하나의 뜻.
     *
     * @param key         원천 moduleId (예: traffic_allow)
     * @param columnCount 원천이 선언한 칸 수
     */
    public record Module(
            int id,
            String key,
            String category,
            String parserId,
            List<String> deviceTypes,
            int columnCount) {

        // 표는 생성 시점에 정해지고 바뀌지 않는다. 방어적 복사로 불변을
        // 구조로 보장한다 (docs/coding-rules.md §4 Java).
        public Module {
            deviceTypes = List.copyOf(deviceTypes);
        }
    }

    /** PoC 범위 모듈 전체. registry.json의 poc_modules 순서다. */
    public static final List<Module> MODULES = List.of(
            new Module(2101, "traffic_allow", "traffic", "xtg-syslog-csv-v1", List.of("XTG", "NGFW_C"), 117),
            new Module(2102, "traffic_deny", "traffic", "xtg-syslog-csv-v1", List.of("XTG", "NGFW_C"), 108),
            new Module(2201, "security_ips", "threat", "xtg-syslog-csv-v1", List.of("XTG", "NGFW_C"), 50),
            new Module(3020, "dpxIps", "threat", "dpx-csv-v3", List.of("DPX"), 54),
            new Module(3170, "Attack_Start", "ddos", "dpx-csv-v3", List.of("DPX"), 14),
            new Module(3171, "Attack_End", "ddos", "dpx-csv-v3", List.of("DPX"), 14),
            new Module(1020, "tgFirewallAllow", "traffic", "tg-csv-v3", List.of("TG"), 71),
            new Module(1021, "tgFirewallBlock", "traffic", "tg-csv-v3", List.of("TG"), 71),
            new Module(1100, "tgIps", "threat", "tg-csv-v3", List.of("TG"), 48),
            new Module(1000004, "Aips_Event", "threat", "aips-leef2-v1", List.of("AIPS", "IPS"), 93));

    private Modules() {
    }

    /** @return 빈 값이면 PoC 범위 밖의 로그 종류다. */
    public static Optional<Module> byId(int moduleId) {
        return MODULES.stream().filter(m -> m.id() == moduleId).findFirst();
    }
}
