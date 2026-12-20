// 이 파일은 생성물이다. 손으로 고치지 않는다.
// 생성: ./gradlew :schema:generator:generate  (입력: schema/의 선언형 콘텐츠)
// 관련 문서: schema/README.md, ADR-0009(장비 중립성), spec/journal/record.proto
package dev.clipsplatform.data.schema;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 코드값 사전 (ADR-0009 콘텐츠 표). 장비 코드 → 공통 모델 값.
 *
 * <p>사전에 없는 코드는 대상 필드를 비우고 원래 값을 raw.&lt;칸&gt;으로 보존하며
 * FLAG_PARSE_PARTIAL을 세운다 — 조용히 버리지 않는다.
 *
 * <p>스레드 안전: 전부 불변이다.
 */
public final class Dicts {

    /**
     * 사전 하나.
     *
     * @param caseInsensitive true면 키를 대문자로 올려 찾는다
     * @param values          키 → 값. 값이 정수인 사전은 문자열로 담고 호출자가 바꾼다
     */
    public record Dict(
            String name,
            String targetField,
            boolean caseInsensitive,
            Map<String, String> values) {

        // 표는 생성 시점에 정해지고 바뀌지 않는다. 방어적 복사로 불변을
        // 구조로 보장한다 (docs/coding-rules.md §4 Java).
        public Dict {
            values = Map.copyOf(values);
        }

        /** @return 빈 값이면 사전에 없는 코드다. 호출자는 원래 값을 보존해야 한다 */
        public Optional<String> lookup(String rawKey) {
            return Optional.ofNullable(values.get(caseInsensitive ? rawKey.toUpperCase(Locale.ROOT) : rawKey));
        }
    }

    private static final Map<String, Dict> DICTS = Map.ofEntries(
            Map.entry("mds_callback_action", new Dict("mds_callback_action", "action", true, Map.ofEntries(
                    Map.entry("BLOCK", "deny"),
                    Map.entry("ALLOW", "allow")
            ))),
            Map.entry("mds_action", new Dict("mds_action", "action", false, Map.ofEntries(
                    Map.entry("-1", "unknown"),
                    Map.entry("0", "allow"),
                    Map.entry("1", "deny"),
                    Map.entry("2", "allow"),
                    Map.entry("3", "allow"),
                    Map.entry("4", "allow")
            ))),
            Map.entry("xtg_ips_action", new Dict("xtg_ips_action", "action", false, Map.ofEntries(
                    Map.entry("3001", "deny"),
                    Map.entry("3002", "quarantine"),
                    Map.entry("3003", "detect"),
                    Map.entry("3006", "reset"),
                    Map.entry("3007", "rate_limit"),
                    Map.entry("3009", "deny"),
                    Map.entry("3010", "deny")
            ))),
            Map.entry("dpx_action", new Dict("dpx_action", "action", false, Map.ofEntries(
                    Map.entry("3001", "deny"),
                    Map.entry("3002", "quarantine"),
                    Map.entry("3003", "allow"),
                    Map.entry("3006", "reset"),
                    Map.entry("3007", "rate_limit"),
                    Map.entry("3008", "rate_limit"),
                    Map.entry("3009", "deny"),
                    Map.entry("3010", "deny")
            ))),
            Map.entry("xtg_content_action", new Dict("xtg_content_action", "action", false, Map.ofEntries(
                    Map.entry("3001", "deny"),
                    Map.entry("3002", "quarantine"),
                    Map.entry("3003", "detect"),
                    Map.entry("3005", "redirect"),
                    Map.entry("3006", "reset"),
                    Map.entry("3007", "rate_limit"),
                    Map.entry("3009", "deny"),
                    Map.entry("3010", "deny")
            ))),
            Map.entry("xtg_blacklist_action", new Dict("xtg_blacklist_action", "action", false, Map.ofEntries(
                    Map.entry("1", "detect"),
                    Map.entry("2", "deny")
            ))),
            Map.entry("aips_block", new Dict("aips_block", "action", true, Map.ofEntries(
                    Map.entry("ALLOW", "detect"),
                    Map.entry("BLOCK", "deny")
            ))),
            Map.entry("dpx_attack_zone_type", new Dict("dpx_attack_zone_type", "attack_ip_version", false, Map.ofEntries(
                    Map.entry("0", "all"),
                    Map.entry("1", "ipv4"),
                    Map.entry("2", "ipv6")
            ))),
            Map.entry("dpx_direction", new Dict("dpx_direction", "direction", false, Map.ofEntries(
                    Map.entry("0", "unknown"),
                    Map.entry("1", "inbound"),
                    Map.entry("2", "outbound")
            ))),
            Map.entry("aips_pkt_dir", new Dict("aips_pkt_dir", "direction", true, Map.ofEntries(
                    Map.entry("EI", "inbound"),
                    Map.entry("IE", "outbound"),
                    Map.entry("II", "unknown"),
                    Map.entry("NONE", "unknown"),
                    Map.entry("INBOUND", "inbound"),
                    Map.entry("OUTBOUND", "outbound")
            ))),
            Map.entry("dpx_filter_status", new Dict("dpx_filter_status", "filter_status", false, Map.ofEntries(
                    Map.entry("0", "off"),
                    Map.entry("1", "idle"),
                    Map.entry("2", "blocking"),
                    Map.entry("3", "mostly_blocking")
            ))),
            Map.entry("proto_labels", new Dict("proto_labels", "proto", true, Map.ofEntries(
                    Map.entry("IP", "0"),
                    Map.entry("ICMP", "1"),
                    Map.entry("IGMP", "2"),
                    Map.entry("TCP", "6"),
                    Map.entry("UDP", "17"),
                    Map.entry("IPV6", "41"),
                    Map.entry("GRE", "47"),
                    Map.entry("ESP", "50"),
                    Map.entry("AH", "51"),
                    Map.entry("ICMPV6", "58"),
                    Map.entry("SCTP", "132")
            ))),
            Map.entry("xtg_fw_session", new Dict("xtg_fw_session", "session_state", false, Map.ofEntries(
                    Map.entry("1", "created"),
                    Map.entry("2", "packet_denied"),
                    Map.entry("3", "closed"),
                    Map.entry("4", "alive"),
                    Map.entry("5", "packet_allowed"),
                    Map.entry("6", "app_closed")
            ))),
            Map.entry("sev_desc5", new Dict("sev_desc5", "severity", false, Map.ofEntries(
                    Map.entry("1", "5"),
                    Map.entry("2", "4"),
                    Map.entry("3", "3"),
                    Map.entry("4", "2"),
                    Map.entry("5", "1")
            ))),
            Map.entry("aips_priority", new Dict("aips_priority", "severity", true, Map.ofEntries(
                    Map.entry("VERY_LOW", "1"),
                    Map.entry("LOW", "2"),
                    Map.entry("MEDIUM", "3"),
                    Map.entry("HIGH", "4"),
                    Map.entry("VERY_HIGH", "5")
            ))),
            Map.entry("mds_severity_level", new Dict("mds_severity_level", "severity", true, Map.ofEntries(
                    Map.entry("LOW", "2"),
                    Map.entry("MEDIUM", "3"),
                    Map.entry("HIGH", "4"),
                    Map.entry("CRITICAL", "5")
            ))),
            Map.entry("mds_severity", new Dict("mds_severity", "severity", false, Map.ofEntries(
                    Map.entry("0", "1"),
                    Map.entry("1", "1"),
                    Map.entry("2", "2"),
                    Map.entry("3", "3"),
                    Map.entry("4", "2"),
                    Map.entry("5", "3"),
                    Map.entry("6", "4"),
                    Map.entry("7", "5"),
                    Map.entry("8", "5")
            ))),
            Map.entry("xtg_event_log_level", new Dict("xtg_event_log_level", "severity", false, Map.ofEntries(
                    Map.entry("1", "1"),
                    Map.entry("2", "1"),
                    Map.entry("3", "3"),
                    Map.entry("4", "4"),
                    Map.entry("5", "5")
            ))),
            Map.entry("aips_szone_pkt_dir", new Dict("aips_szone_pkt_dir", "stat_direction", true, Map.ofEntries(
                    Map.entry("EI", "inbound"),
                    Map.entry("IE", "outbound"),
                    Map.entry("II", "unknown"),
                    Map.entry("NONE", "unknown"),
                    Map.entry("INBOUND", "inbound"),
                    Map.entry("OUTBOUND", "outbound")
            ))),
            Map.entry("dpx_zone_type", new Dict("dpx_zone_type", "stat_ip_version", false, Map.ofEntries(
                    Map.entry("0", "all"),
                    Map.entry("1", "ipv4"),
                    Map.entry("2", "ipv6")
            ))),
            Map.entry("summary_flag", new Dict("summary_flag", "summary", false, Map.ofEntries(
                    Map.entry("0", "false"),
                    Map.entry("1", "true")
            ))),
            Map.entry("xtg_vpn_login_activity", new Dict("xtg_vpn_login_activity", "activity_id", false, Map.ofEntries(
                    Map.entry("1", "1"),
                    Map.entry("2", "1"),
                    Map.entry("3", "3"),
                    Map.entry("4", "3"),
                    Map.entry("5", "1"),
                    Map.entry("6", "2"),
                    Map.entry("7", "2")
            ))),
            Map.entry("xtg_vpn_login_status", new Dict("xtg_vpn_login_status", "status_id", false, Map.ofEntries(
                    Map.entry("1", "1"),
                    Map.entry("2", "2"),
                    Map.entry("3", "1"),
                    Map.entry("4", "1"),
                    Map.entry("5", "1"),
                    Map.entry("6", "99"),
                    Map.entry("7", "1")
            ))),
            Map.entry("xtg_vpn_tunnel_result", new Dict("xtg_vpn_tunnel_result", "status_id", false, Map.ofEntries(
                    Map.entry("1", "1"),
                    Map.entry("2", "2")
            ))),
            Map.entry("mds_action.action_id", new Dict("mds_action.action_id", "action_id", false, Map.ofEntries(
                    Map.entry("-1", "0"),
                    Map.entry("0", "1"),
                    Map.entry("1", "2"),
                    Map.entry("2", "1"),
                    Map.entry("3", "1"),
                    Map.entry("4", "1")
            ))),
            Map.entry("mds_action.disposition_id", new Dict("mds_action.disposition_id", "disposition_id", false, Map.ofEntries(
                    Map.entry("-1", "0"),
                    Map.entry("0", "1"),
                    Map.entry("1", "2"),
                    Map.entry("2", "1"),
                    Map.entry("3", "1"),
                    Map.entry("4", "1")
            ))),
            Map.entry("aips_block.action_id", new Dict("aips_block.action_id", "action_id", true, Map.ofEntries(
                    Map.entry("ALLOW", "3"),
                    Map.entry("BLOCK", "2")
            ))),
            Map.entry("aips_block.disposition_id", new Dict("aips_block.disposition_id", "disposition_id", true, Map.ofEntries(
                    Map.entry("ALLOW", "15"),
                    Map.entry("BLOCK", "2")
            ))),
            Map.entry("dpx_action.action_id", new Dict("dpx_action.action_id", "action_id", false, Map.ofEntries(
                    Map.entry("3001", "2"),
                    Map.entry("3002", "2"),
                    Map.entry("3003", "1"),
                    Map.entry("3006", "2"),
                    Map.entry("3007", "4"),
                    Map.entry("3008", "4"),
                    Map.entry("3009", "2"),
                    Map.entry("3010", "2")
            ))),
            Map.entry("dpx_action.disposition_id", new Dict("dpx_action.disposition_id", "disposition_id", false, Map.ofEntries(
                    Map.entry("3001", "2"),
                    Map.entry("3002", "4"),
                    Map.entry("3003", "1"),
                    Map.entry("3006", "21"),
                    Map.entry("3007", "99"),
                    Map.entry("3008", "99"),
                    Map.entry("3009", "2"),
                    Map.entry("3010", "2")
            ))),
            Map.entry("xtg_content_action.action_id", new Dict("xtg_content_action.action_id", "action_id", false, Map.ofEntries(
                    Map.entry("3001", "2"),
                    Map.entry("3002", "2"),
                    Map.entry("3003", "3"),
                    Map.entry("3005", "4"),
                    Map.entry("3006", "2"),
                    Map.entry("3007", "4"),
                    Map.entry("3009", "2"),
                    Map.entry("3010", "2")
            ))),
            Map.entry("xtg_content_action.disposition_id", new Dict("xtg_content_action.disposition_id", "disposition_id", false, Map.ofEntries(
                    Map.entry("3001", "2"),
                    Map.entry("3002", "4"),
                    Map.entry("3003", "15"),
                    Map.entry("3005", "99"),
                    Map.entry("3006", "21"),
                    Map.entry("3007", "99"),
                    Map.entry("3009", "2"),
                    Map.entry("3010", "2")
            ))),
            Map.entry("xtg_ips_action.action_id", new Dict("xtg_ips_action.action_id", "action_id", false, Map.ofEntries(
                    Map.entry("3001", "2"),
                    Map.entry("3002", "2"),
                    Map.entry("3003", "3"),
                    Map.entry("3006", "2"),
                    Map.entry("3007", "4"),
                    Map.entry("3009", "2"),
                    Map.entry("3010", "2")
            ))),
            Map.entry("xtg_ips_action.disposition_id", new Dict("xtg_ips_action.disposition_id", "disposition_id", false, Map.ofEntries(
                    Map.entry("3001", "2"),
                    Map.entry("3002", "4"),
                    Map.entry("3003", "15"),
                    Map.entry("3006", "21"),
                    Map.entry("3007", "99"),
                    Map.entry("3009", "2"),
                    Map.entry("3010", "2")
            ))),
            Map.entry("xtg_vpn_login_activity.type_uid", new Dict("xtg_vpn_login_activity.type_uid", "type_uid", false, Map.ofEntries(
                    Map.entry("1", "300201"),
                    Map.entry("2", "300201"),
                    Map.entry("3", "300203"),
                    Map.entry("4", "300203"),
                    Map.entry("5", "300201"),
                    Map.entry("6", "300202"),
                    Map.entry("7", "300202")
            ))),
            Map.entry("xtg_blacklist_action.action_id", new Dict("xtg_blacklist_action.action_id", "action_id", false, Map.ofEntries(
                    Map.entry("1", "3"),
                    Map.entry("2", "2")
            ))),
            Map.entry("xtg_blacklist_action.disposition_id", new Dict("xtg_blacklist_action.disposition_id", "disposition_id", false, Map.ofEntries(
                    Map.entry("1", "15"),
                    Map.entry("2", "2")
            ))),
            Map.entry("mds_callback_action.action_id", new Dict("mds_callback_action.action_id", "action_id", true, Map.ofEntries(
                    Map.entry("BLOCK", "2"),
                    Map.entry("ALLOW", "1")
            ))),
            Map.entry("mds_callback_action.disposition_id", new Dict("mds_callback_action.disposition_id", "disposition_id", true, Map.ofEntries(
                    Map.entry("BLOCK", "2"),
                    Map.entry("ALLOW", "1")
            )))
    );

    private Dicts() {
    }

    /** @return 빈 값이면 그런 이름의 사전이 없다 */
    public static Optional<Dict> byName(String name) {
        return Optional.ofNullable(DICTS.get(name));
    }
}
