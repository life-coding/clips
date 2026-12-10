// 이 파일은 생성물이다. 손으로 고치지 않는다.
// 생성: ./gradlew :schema:generator:generate  (입력: schema/의 선언형 콘텐츠)
// 관련 문서: schema/README.md, ADR-0009(장비 중립성), spec/journal/record.proto
package dev.clipsplatform.data.schema;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 공통·카테고리 필드의 field_id와 뜻. 장비 고유 필드는 {@link Parsers}의 칸 표에 있다.
 *
 * <p>스레드 안전: 전부 불변이다.
 */
public final class FieldIds {

    /** 이 표를 만든 콘텐츠 버전. JournalRecord.schema_version에 담는다 (ADR-0009 §4). */
    public static final int SCHEMA_VERSION = 12;

    /** 표준 타입. Journal Field의 oneof 칸과 1:1로 대응한다 (spec/journal/README.md §2). */
    public enum FieldType {
        STRING("ci", ""), // string → Field.str
        INT32("n/a", ""), // int32 → Field.i64
        INT64("n/a", ""), // int64 → Field.i64
        DOUBLE("n/a", ""), // double → Field.f64
        BOOL("n/a", ""), // bool → Field.b
        IP("n/a", ""), // ip → Field.ip
        COUNTRY("cs", "upper_ascii"), // country → Field.str
        TIMESTAMP("n/a", ""), // timestamp → Field.ts_us
        STRING_LIST("ci", ""), // string[] → Field.str_list
        INT64_LIST("n/a", ""); // int64[] → Field.i64_list

        private final String defaultCollation;
        private final String normalize;

        FieldType(String defaultCollation, String normalize) {
            this.defaultCollation = defaultCollation;
            this.normalize = normalize;
        }

        /** 이 타입의 기본 비교 규칙. "ci" | "cs" | "n/a" (types.json의 default_collation). */
        public String defaultCollation() {
            return defaultCollation;
        }

        /** 이 타입의 저장 전 정규화 이름. 없으면 빈 문자열 (types.json의 normalize). */
        public String normalize() {
            return normalize;
        }
    }

    // 공통 필드 (1계층)
    public static final int EVENT_TIME = 1; // timestamp, header:event_time_us
    public static final int RECV_TIME = 2; // timestamp, header:recv_time_us
    public static final int TENANT_ID = 3; // int32, header:tenant_id
    public static final int SITE_ID = 4; // int32, header:site_id
    public static final int DEVICE_ID = 5; // int64, header:device_id
    public static final int DEVICE_TYPE = 6; // int32, header:device_type
    public static final int MODULE_ID = 7; // int32, header:module_id
    public static final int CATEGORY = 8; // string
    public static final int ACTION = 9; // string
    public static final int SEVERITY = 10; // int32
    public static final int SRC_IP = 11; // ip
    public static final int SRC_PORT = 12; // int32
    public static final int SRC_COUNTRY = 13; // country
    public static final int DST_IP = 14; // ip
    public static final int DST_PORT = 15; // int32
    public static final int DST_COUNTRY = 16; // country
    public static final int PROTO = 17; // int32
    public static final int USER = 18; // string
    public static final int RULE = 19; // string
    public static final int BYTES = 20; // int64
    public static final int PKTS = 21; // int64
    public static final int SESSION_ID = 22; // string
    public static final int CLASS_UID = 23; // int32
    public static final int CATEGORY_UID = 24; // int32
    public static final int ACTIVITY_ID = 25; // int32
    public static final int TYPE_UID = 26; // int64
    public static final int STATUS_ID = 27; // int32
    public static final int ACTION_ID = 28; // int32
    public static final int DISPOSITION_ID = 29; // int32
    public static final int SRC_MAC = 30; // string
    public static final int DST_MAC = 31; // string
    public static final int THREAT_INTEL_TYPE = 32; // string

    // 카테고리 필드 (2계층): traffic
    public static final int TRAFFIC_POLICY = 1000; // string
    public static final int TRAFFIC_SRC_ZONE = 1001; // string
    public static final int TRAFFIC_DST_ZONE = 1002; // string
    public static final int TRAFFIC_SRC_IFACE = 1003; // string
    public static final int TRAFFIC_DST_IFACE = 1004; // string
    public static final int TRAFFIC_NAT_TYPE = 1005; // string
    public static final int TRAFFIC_NAT_SRC_IP = 1006; // ip
    public static final int TRAFFIC_NAT_SRC_PORT = 1007; // int32
    public static final int TRAFFIC_NAT_DST_IP = 1008; // ip
    public static final int TRAFFIC_NAT_DST_PORT = 1009; // int32
    public static final int TRAFFIC_APP = 1010; // string
    public static final int TRAFFIC_SERVICE = 1011; // string
    public static final int TRAFFIC_SESSION_STATE = 1012; // string
    public static final int TRAFFIC_DURATION_S = 1013; // int64
    public static final int TRAFFIC_TX_BYTES = 1014; // int64
    public static final int TRAFFIC_RX_BYTES = 1015; // int64
    public static final int TRAFFIC_TX_PKTS = 1016; // int64
    public static final int TRAFFIC_RX_PKTS = 1017; // int64
    public static final int TRAFFIC_SRC_HOSTNAME = 1018; // string
    public static final int TRAFFIC_DST_HOSTNAME = 1019; // string
    public static final int TRAFFIC_TCP_FLAG_HISTORY = 1020; // string

    // 카테고리 필드 (2계층): threat
    public static final int THREAT_SIGNATURE = 2000; // string
    public static final int THREAT_SIGNATURE_ID = 2001; // int64
    public static final int THREAT_THREAT_CATEGORY = 2002; // string
    public static final int THREAT_DIRECTION = 2003; // string
    public static final int THREAT_PROFILE = 2004; // string
    public static final int THREAT_DETECT_PKTS = 2005; // int64
    public static final int THREAT_DETECT_BYTES = 2006; // int64
    public static final int THREAT_URL = 2007; // string
    public static final int THREAT_THREAT_ZONE = 2008; // string
    public static final int THREAT_THREAT_ATTACK_ID = 2009; // string
    public static final int THREAT_THREAT_RATE = 2010; // int64
    public static final int THREAT_CVE_UID = 2011; // string
    public static final int THREAT_FINDING_KILL_CHAIN_PHASE = 2012; // string
    public static final int THREAT_THREAT_TRY_COUNT = 2013; // int64
    public static final int THREAT_THREAT_VULN_ID = 2014; // string
    public static final int THREAT_SRC_OS_NAME = 2015; // string
    public static final int THREAT_DST_OS_NAME = 2016; // string
    public static final int THREAT_SRC_BROWSER = 2017; // string
    public static final int THREAT_DST_BROWSER = 2018; // string
    public static final int THREAT_SRC_USER_FULL_NAME = 2019; // string
    public static final int THREAT_SRC_USER_OU_NAME = 2020; // string
    public static final int THREAT_DST_USER_UID = 2021; // string
    public static final int THREAT_DST_USER_FULL_NAME = 2022; // string
    public static final int THREAT_DST_USER_OU_NAME = 2023; // string
    public static final int THREAT_QUERY_HOSTNAME = 2024; // string

    // 카테고리 필드 (2계층): ddos
    public static final int DDOS_ATTACK_ID = 3000; // string
    public static final int DDOS_ATTACK_PHASE = 3001; // string
    public static final int DDOS_ZONE = 3002; // string
    public static final int DDOS_RATE = 3003; // int64
    public static final int DDOS_THRESHOLD_PKTS = 3004; // int64
    public static final int DDOS_THRESHOLD_BYTES = 3005; // int64
    public static final int DDOS_ATTACK_DURATION_MS = 3006; // int64
    public static final int DDOS_ATTACK_IP_VERSION = 3007; // string

    // 카테고리 필드 (2계층): auth_vpn
    public static final int AUTH_VPN_USER_NAME = 4000; // string
    public static final int AUTH_VPN_USER_UID = 4001; // string
    public static final int AUTH_VPN_AUTH_PROTOCOL = 4002; // string
    public static final int AUTH_VPN_LOGON_TYPE = 4003; // string
    public static final int AUTH_VPN_STATUS_DETAIL = 4004; // string
    public static final int AUTH_VPN_VIRTUAL_IP = 4005; // ip
    public static final int AUTH_VPN_TUNNEL_NAME = 4006; // string

    // 카테고리 필드 (2계층): file_malware
    public static final int FILE_MALWARE_TARGET_FILE_NAME = 5000; // string
    public static final int FILE_MALWARE_TARGET_FILE_TYPE = 5001; // string
    public static final int FILE_MALWARE_TARGET_FILE_SIZE = 5002; // int64
    public static final int FILE_MALWARE_TARGET_FILE_MD5 = 5003; // string
    public static final int FILE_MALWARE_TARGET_FILE_SHA256 = 5004; // string
    public static final int FILE_MALWARE_MALWARE_NAME = 5005; // string

    // 카테고리 필드 (2계층): system
    public static final int SYSTEM_ENTITY_NAME = 6000; // string
    public static final int SYSTEM_ENTITY_TYPE = 6001; // string
    public static final int SYSTEM_ENTITY_UID = 6002; // string
    public static final int SYSTEM_EVENT_MESSAGE = 6004; // string

    // 카테고리 필드 (2계층): metrics
    public static final int METRICS_CPU_USAGE = 7000; // double
    public static final int METRICS_MEMORY_USAGE = 7001; // double
    public static final int METRICS_DISK_USAGE = 7002; // double
    public static final int METRICS_SESSION_COUNT = 7003; // int64
    public static final int METRICS_INTERFACE_NAME = 7004; // string
    public static final int METRICS_STAT_ZONE = 7005; // string
    public static final int METRICS_STAT_DIRECTION = 7006; // string
    public static final int METRICS_OUTCOME = 7007; // string
    public static final int METRICS_INTERVAL_MS = 7008; // int64
    public static final int METRICS_SUMMARY = 7009; // bool
    public static final int METRICS_CPU_USAGE_MAX = 7010; // double
    public static final int METRICS_MEMORY_USAGE_MAX = 7011; // double
    public static final int METRICS_DISK_USAGE_MAX = 7012; // double
    public static final int METRICS_STAT_IP_VERSION = 7013; // string
    public static final int METRICS_LINK_SPEED_MBPS = 7014; // int64
    public static final int METRICS_FILTER_STATUS = 7015; // string
    public static final int METRICS_UPTIME_S = 7016; // int64
    public static final int METRICS_HA_STATE = 7017; // string
    public static final int METRICS_HA_LINK = 7018; // string
    public static final int METRICS_STAT_POLICY = 7019; // string
    public static final int METRICS_STAT_POLICY_UID = 7020; // string
    public static final int METRICS_POLICY_HIT_COUNT = 7021; // int64
    public static final int METRICS_ALARM_UID = 7022; // string
    public static final int METRICS_ALARM_MESSAGE = 7023; // string

    /**
     * 필드 하나의 뜻.
     *
     * @param collation "ci" | "cs" | "n/a" (미결정 I3의 결정)
     * @param inHeader  true면 값이 JournalRecord 헤더에 있고 Field로 담지 않는다
     * @param normalize 저장 전 정규화 이름(예: "upper_ascii"). 없으면 빈 문자열. eq·in은 collation과
     *                  함께 이 규칙을 따른다(spec/ir §3.6)
     */
    public record FieldMeta(
            int id,
            String name,
            FieldType type,
            String collation,
            String layer,
            String category,
            String ocsfPath,
            boolean inHeader,
            String normalize) {

        /** A5 이전 모양. 정규화가 없는 것으로 둔다 — 기존 호출을 깨지 않으려고 남긴다. */
        public FieldMeta(int id, String name, FieldType type, String collation, String layer,
                         String category, String ocsfPath, boolean inHeader) {
            this(id, name, type, collation, layer, category, ocsfPath, inHeader, "");
        }
    }

    /** 공통·카테고리 필드 전체. field_id 오름차순이다. */
    public static final List<FieldMeta> MODEL_FIELDS = List.of(
            new FieldMeta(1, "event_time", FieldType.TIMESTAMP, "n/a", "common", "", "time", true, ""),
            new FieldMeta(2, "recv_time", FieldType.TIMESTAMP, "n/a", "common", "", "metadata.processed_time", true, ""),
            new FieldMeta(3, "tenant_id", FieldType.INT32, "n/a", "common", "", "metadata.tenant_uid", true, ""),
            new FieldMeta(4, "site_id", FieldType.INT32, "n/a", "common", "", "site_uid", true, ""),
            new FieldMeta(5, "device_id", FieldType.INT64, "n/a", "common", "", "device.uid", true, ""),
            new FieldMeta(6, "device_type", FieldType.INT32, "n/a", "common", "", "device.type_id", true, ""),
            new FieldMeta(7, "module_id", FieldType.INT32, "n/a", "common", "", "metadata.event_code", true, ""),
            new FieldMeta(8, "category", FieldType.STRING, "ci", "common", "", "", false, ""),
            new FieldMeta(9, "action", FieldType.STRING, "ci", "common", "", "", false, ""),
            new FieldMeta(10, "severity", FieldType.INT32, "n/a", "common", "", "severity_id", false, ""),
            new FieldMeta(11, "src_ip", FieldType.IP, "n/a", "common", "", "src_endpoint.ip", false, ""),
            new FieldMeta(12, "src_port", FieldType.INT32, "n/a", "common", "", "src_endpoint.port", false, ""),
            new FieldMeta(13, "src_country", FieldType.COUNTRY, "cs", "common", "", "src_endpoint.location.country", false, "upper_ascii"),
            new FieldMeta(14, "dst_ip", FieldType.IP, "n/a", "common", "", "dst_endpoint.ip", false, ""),
            new FieldMeta(15, "dst_port", FieldType.INT32, "n/a", "common", "", "dst_endpoint.port", false, ""),
            new FieldMeta(16, "dst_country", FieldType.COUNTRY, "cs", "common", "", "dst_endpoint.location.country", false, "upper_ascii"),
            new FieldMeta(17, "proto", FieldType.INT32, "n/a", "common", "", "connection_info.protocol_num", false, ""),
            new FieldMeta(18, "user", FieldType.STRING, "ci", "common", "", "actor.user.name", false, ""),
            new FieldMeta(19, "rule", FieldType.STRING, "ci", "common", "", "firewall_rule.name", false, ""),
            new FieldMeta(20, "bytes", FieldType.INT64, "n/a", "common", "", "traffic.bytes", false, ""),
            new FieldMeta(21, "pkts", FieldType.INT64, "n/a", "common", "", "traffic.packets", false, ""),
            new FieldMeta(22, "session_id", FieldType.STRING, "cs", "common", "", "connection_info.session.uid", false, ""),
            new FieldMeta(23, "class_uid", FieldType.INT32, "n/a", "common", "", "class_uid", false, ""),
            new FieldMeta(24, "category_uid", FieldType.INT32, "n/a", "common", "", "category_uid", false, ""),
            new FieldMeta(25, "activity_id", FieldType.INT32, "n/a", "common", "", "activity_id", false, ""),
            new FieldMeta(26, "type_uid", FieldType.INT64, "n/a", "common", "", "type_uid", false, ""),
            new FieldMeta(27, "status_id", FieldType.INT32, "n/a", "common", "", "status_id", false, ""),
            new FieldMeta(28, "action_id", FieldType.INT32, "n/a", "common", "", "action_id", false, ""),
            new FieldMeta(29, "disposition_id", FieldType.INT32, "n/a", "common", "", "disposition_id", false, ""),
            new FieldMeta(30, "src_mac", FieldType.STRING, "ci", "common", "", "src_endpoint.mac", false, ""),
            new FieldMeta(31, "dst_mac", FieldType.STRING, "ci", "common", "", "dst_endpoint.mac", false, ""),
            new FieldMeta(32, "threat_intel_type", FieldType.STRING, "ci", "common", "", "unmapped.threat_intel_type", false, ""),
            new FieldMeta(1000, "policy", FieldType.STRING, "ci", "category", "traffic", "firewall_rule.uid", false, ""),
            new FieldMeta(1001, "src_zone", FieldType.STRING, "ci", "category", "traffic", "src_endpoint.zone", false, ""),
            new FieldMeta(1002, "dst_zone", FieldType.STRING, "ci", "category", "traffic", "dst_endpoint.zone", false, ""),
            new FieldMeta(1003, "src_iface", FieldType.STRING, "ci", "category", "traffic", "src_endpoint.interface_name", false, ""),
            new FieldMeta(1004, "dst_iface", FieldType.STRING, "ci", "category", "traffic", "dst_endpoint.interface_name", false, ""),
            new FieldMeta(1005, "nat_type", FieldType.STRING, "ci", "category", "traffic", "unmapped.nat_type", false, ""),
            new FieldMeta(1006, "nat_src_ip", FieldType.IP, "n/a", "category", "traffic", "src_endpoint.intermediate_ips", false, ""),
            new FieldMeta(1007, "nat_src_port", FieldType.INT32, "n/a", "category", "traffic", "unmapped.nat_src_port", false, ""),
            new FieldMeta(1008, "nat_dst_ip", FieldType.IP, "n/a", "category", "traffic", "dst_endpoint.intermediate_ips", false, ""),
            new FieldMeta(1009, "nat_dst_port", FieldType.INT32, "n/a", "category", "traffic", "unmapped.nat_dst_port", false, ""),
            new FieldMeta(1010, "app", FieldType.STRING, "ci", "category", "traffic", "app_name", false, ""),
            new FieldMeta(1011, "service", FieldType.STRING, "ci", "category", "traffic", "dst_endpoint.svc_name", false, ""),
            new FieldMeta(1012, "session_state", FieldType.STRING, "ci", "category", "traffic", "unmapped.session_state", false, ""),
            new FieldMeta(1013, "duration_s", FieldType.INT64, "n/a", "category", "traffic", "duration", false, ""),
            new FieldMeta(1014, "tx_bytes", FieldType.INT64, "n/a", "category", "traffic", "traffic.bytes_out", false, ""),
            new FieldMeta(1015, "rx_bytes", FieldType.INT64, "n/a", "category", "traffic", "traffic.bytes_in", false, ""),
            new FieldMeta(1016, "tx_pkts", FieldType.INT64, "n/a", "category", "traffic", "traffic.packets_out", false, ""),
            new FieldMeta(1017, "rx_pkts", FieldType.INT64, "n/a", "category", "traffic", "traffic.packets_in", false, ""),
            new FieldMeta(1018, "src_hostname", FieldType.STRING, "ci", "category", "traffic", "src_endpoint.hostname", false, ""),
            new FieldMeta(1019, "dst_hostname", FieldType.STRING, "ci", "category", "traffic", "dst_endpoint.hostname", false, ""),
            new FieldMeta(1020, "tcp_flag_history", FieldType.STRING, "ci", "category", "traffic", "connection_info.flag_history", false, ""),
            new FieldMeta(2000, "signature", FieldType.STRING, "ci", "category", "threat", "finding_info.title", false, ""),
            new FieldMeta(2001, "signature_id", FieldType.INT64, "n/a", "category", "threat", "finding_info.uid", false, ""),
            new FieldMeta(2002, "threat_category", FieldType.STRING, "ci", "category", "threat", "finding_info.types", false, ""),
            new FieldMeta(2003, "direction", FieldType.STRING, "ci", "category", "threat", "evidences.connection_info.direction", false, ""),
            new FieldMeta(2004, "profile", FieldType.STRING, "ci", "category", "threat", "unmapped.profile_name", false, ""),
            new FieldMeta(2005, "detect_pkts", FieldType.INT64, "n/a", "category", "threat", "unmapped.detect_packets", false, ""),
            new FieldMeta(2006, "detect_bytes", FieldType.INT64, "n/a", "category", "threat", "unmapped.detect_bytes", false, ""),
            new FieldMeta(2007, "url", FieldType.STRING, "ci", "category", "threat", "evidences.http_request.url.path", false, ""),
            new FieldMeta(2008, "threat_zone", FieldType.STRING, "ci", "category", "threat", "unmapped.zone_name", false, ""),
            new FieldMeta(2009, "threat_attack_id", FieldType.STRING, "cs", "category", "threat", "unmapped.attack_id", false, ""),
            new FieldMeta(2010, "threat_rate", FieldType.INT64, "n/a", "category", "threat", "unmapped.attack_rate", false, ""),
            new FieldMeta(2011, "cve_uid", FieldType.STRING, "cs", "category", "threat", "vulnerabilities.cve.uid", false, ""),
            new FieldMeta(2012, "finding_kill_chain_phase", FieldType.STRING, "ci", "category", "threat", "finding_info.kill_chain.phase", false, ""),
            new FieldMeta(2013, "threat_try_count", FieldType.INT64, "n/a", "category", "threat", "count", false, ""),
            new FieldMeta(2014, "threat_vuln_id", FieldType.STRING, "cs", "category", "threat", "unmapped.vulnerability_id", false, ""),
            new FieldMeta(2015, "src_os_name", FieldType.STRING, "ci", "category", "threat", "evidences.src_endpoint.os.name", false, ""),
            new FieldMeta(2016, "dst_os_name", FieldType.STRING, "ci", "category", "threat", "evidences.dst_endpoint.os.name", false, ""),
            new FieldMeta(2017, "src_browser", FieldType.STRING, "ci", "category", "threat", "unmapped.src_browser", false, ""),
            new FieldMeta(2018, "dst_browser", FieldType.STRING, "ci", "category", "threat", "unmapped.dst_browser", false, ""),
            new FieldMeta(2019, "src_user_full_name", FieldType.STRING, "ci", "category", "threat", "evidences.src_endpoint.owner.full_name", false, ""),
            new FieldMeta(2020, "src_user_ou_name", FieldType.STRING, "ci", "category", "threat", "evidences.src_endpoint.owner.org.ou_name", false, ""),
            new FieldMeta(2021, "dst_user_uid", FieldType.STRING, "ci", "category", "threat", "evidences.dst_endpoint.owner.uid", false, ""),
            new FieldMeta(2022, "dst_user_full_name", FieldType.STRING, "ci", "category", "threat", "evidences.dst_endpoint.owner.full_name", false, ""),
            new FieldMeta(2023, "dst_user_ou_name", FieldType.STRING, "ci", "category", "threat", "evidences.dst_endpoint.owner.org.ou_name", false, ""),
            new FieldMeta(2024, "query_hostname", FieldType.STRING, "ci", "category", "threat", "evidences.query.hostname", false, ""),
            new FieldMeta(3000, "attack_id", FieldType.STRING, "cs", "category", "ddos", "finding_info.uid", false, ""),
            new FieldMeta(3001, "attack_phase", FieldType.STRING, "ci", "category", "ddos", "unmapped.attack_phase", false, ""),
            new FieldMeta(3002, "zone", FieldType.STRING, "ci", "category", "ddos", "unmapped.zone_name", false, ""),
            new FieldMeta(3003, "rate", FieldType.INT64, "n/a", "category", "ddos", "unmapped.attack_rate", false, ""),
            new FieldMeta(3004, "threshold_pkts", FieldType.INT64, "n/a", "category", "ddos", "unmapped.threshold_packets", false, ""),
            new FieldMeta(3005, "threshold_bytes", FieldType.INT64, "n/a", "category", "ddos", "unmapped.threshold_bytes", false, ""),
            new FieldMeta(3006, "attack_duration_ms", FieldType.INT64, "n/a", "category", "ddos", "duration", false, ""),
            new FieldMeta(3007, "attack_ip_version", FieldType.STRING, "ci", "category", "ddos", "unmapped.attack_ip_version", false, ""),
            new FieldMeta(4000, "user_name", FieldType.STRING, "ci", "category", "auth_vpn", "user.name", false, ""),
            new FieldMeta(4001, "user_uid", FieldType.STRING, "cs", "category", "auth_vpn", "user.uid", false, ""),
            new FieldMeta(4002, "auth_protocol", FieldType.STRING, "ci", "category", "auth_vpn", "auth_protocol", false, ""),
            new FieldMeta(4003, "logon_type", FieldType.STRING, "ci", "category", "auth_vpn", "logon_type", false, ""),
            new FieldMeta(4004, "status_detail", FieldType.STRING, "ci", "category", "auth_vpn", "status_detail", false, ""),
            new FieldMeta(4005, "virtual_ip", FieldType.IP, "n/a", "category", "auth_vpn", "unmapped.virtual_ip", false, ""),
            new FieldMeta(4006, "tunnel_name", FieldType.STRING, "ci", "category", "auth_vpn", "unmapped.tunnel_name", false, ""),
            new FieldMeta(5000, "target_file_name", FieldType.STRING, "ci", "category", "file_malware", "file.name", false, ""),
            new FieldMeta(5001, "target_file_type", FieldType.STRING, "ci", "category", "file_malware", "file.type", false, ""),
            new FieldMeta(5002, "target_file_size", FieldType.INT64, "n/a", "category", "file_malware", "file.size", false, ""),
            new FieldMeta(5003, "target_file_md5", FieldType.STRING, "ci", "category", "file_malware", "file.hashes.value", false, ""),
            new FieldMeta(5004, "target_file_sha256", FieldType.STRING, "ci", "category", "file_malware", "file.hashes.value", false, ""),
            new FieldMeta(5005, "malware_name", FieldType.STRING, "ci", "category", "file_malware", "malware.name", false, ""),
            new FieldMeta(6000, "entity_name", FieldType.STRING, "ci", "category", "system", "entity.name", false, ""),
            new FieldMeta(6001, "entity_type", FieldType.STRING, "ci", "category", "system", "entity.type", false, ""),
            new FieldMeta(6002, "entity_uid", FieldType.STRING, "cs", "category", "system", "entity.uid", false, ""),
            new FieldMeta(6004, "event_message", FieldType.STRING, "ci", "category", "system", "message", false, ""),
            new FieldMeta(7000, "cpu_usage", FieldType.DOUBLE, "n/a", "category", "metrics", "cpu_usage", false, ""),
            new FieldMeta(7001, "memory_usage", FieldType.DOUBLE, "n/a", "category", "metrics", "memory_usage", false, ""),
            new FieldMeta(7002, "disk_usage", FieldType.DOUBLE, "n/a", "category", "metrics", "disk_usage", false, ""),
            new FieldMeta(7003, "session_count", FieldType.INT64, "n/a", "category", "metrics", "session_count", false, ""),
            new FieldMeta(7004, "interface_name", FieldType.STRING, "ci", "category", "metrics", "interface_name", false, ""),
            new FieldMeta(7005, "stat_zone", FieldType.STRING, "ci", "category", "metrics", "unmapped.stat_zone", false, ""),
            new FieldMeta(7006, "stat_direction", FieldType.STRING, "ci", "category", "metrics", "unmapped.stat_direction", false, ""),
            new FieldMeta(7007, "outcome", FieldType.STRING, "ci", "category", "metrics", "unmapped.outcome", false, ""),
            new FieldMeta(7008, "interval_ms", FieldType.INT64, "n/a", "category", "metrics", "unmapped.interval_ms", false, ""),
            new FieldMeta(7009, "summary", FieldType.BOOL, "n/a", "category", "metrics", "unmapped.summary", false, ""),
            new FieldMeta(7010, "cpu_usage_max", FieldType.DOUBLE, "n/a", "category", "metrics", "unmapped.cpu_usage_max", false, ""),
            new FieldMeta(7011, "memory_usage_max", FieldType.DOUBLE, "n/a", "category", "metrics", "unmapped.memory_usage_max", false, ""),
            new FieldMeta(7012, "disk_usage_max", FieldType.DOUBLE, "n/a", "category", "metrics", "unmapped.disk_usage_max", false, ""),
            new FieldMeta(7013, "stat_ip_version", FieldType.STRING, "ci", "category", "metrics", "unmapped.stat_ip_version", false, ""),
            new FieldMeta(7014, "link_speed_mbps", FieldType.INT64, "n/a", "category", "metrics", "unmapped.link_speed_mbps", false, ""),
            new FieldMeta(7015, "filter_status", FieldType.STRING, "ci", "category", "metrics", "unmapped.filter_status", false, ""),
            new FieldMeta(7016, "uptime_s", FieldType.INT64, "n/a", "category", "metrics", "unmapped.uptime_s", false, ""),
            new FieldMeta(7017, "ha_state", FieldType.STRING, "ci", "category", "metrics", "unmapped.ha_state", false, ""),
            new FieldMeta(7018, "ha_link", FieldType.STRING, "ci", "category", "metrics", "unmapped.ha_link", false, ""),
            new FieldMeta(7019, "stat_policy", FieldType.STRING, "ci", "category", "metrics", "unmapped.stat_policy", false, ""),
            new FieldMeta(7020, "stat_policy_uid", FieldType.STRING, "cs", "category", "metrics", "unmapped.stat_policy_uid", false, ""),
            new FieldMeta(7021, "policy_hit_count", FieldType.INT64, "n/a", "category", "metrics", "unmapped.policy_hit_count", false, ""),
            new FieldMeta(7022, "alarm_uid", FieldType.STRING, "cs", "category", "metrics", "unmapped.alarm_uid", false, ""),
            new FieldMeta(7023, "alarm_message", FieldType.STRING, "ci", "category", "metrics", "unmapped.alarm_message", false, ""));

    /** 이름·별칭 → field_id. */
    private static final Map<String, Integer> BY_NAME = Map.ofEntries(
            Map.entry("event_time", 1),
            Map.entry("recv_time", 2),
            Map.entry("tenant_id", 3),
            Map.entry("site_id", 4),
            Map.entry("device_id", 5),
            Map.entry("device_type", 6),
            Map.entry("module_id", 7),
            Map.entry("category", 8),
            Map.entry("action", 9),
            Map.entry("severity", 10),
            Map.entry("src_ip", 11),
            Map.entry("src_port", 12),
            Map.entry("src_country", 13),
            Map.entry("dst_ip", 14),
            Map.entry("dst_port", 15),
            Map.entry("dst_country", 16),
            Map.entry("proto", 17),
            Map.entry("user", 18),
            Map.entry("rule", 19),
            Map.entry("bytes", 20),
            Map.entry("pkts", 21),
            Map.entry("session_id", 22),
            Map.entry("class_uid", 23),
            Map.entry("category_uid", 24),
            Map.entry("activity_id", 25),
            Map.entry("type_uid", 26),
            Map.entry("status_id", 27),
            Map.entry("action_id", 28),
            Map.entry("disposition_id", 29),
            Map.entry("src_mac", 30),
            Map.entry("dst_mac", 31),
            Map.entry("threat_intel_type", 32),
            Map.entry("policy", 1000),
            Map.entry("src_zone", 1001),
            Map.entry("dst_zone", 1002),
            Map.entry("src_iface", 1003),
            Map.entry("dst_iface", 1004),
            Map.entry("nat_type", 1005),
            Map.entry("nat_src_ip", 1006),
            Map.entry("nat_src_port", 1007),
            Map.entry("nat_dst_ip", 1008),
            Map.entry("nat_dst_port", 1009),
            Map.entry("app", 1010),
            Map.entry("service", 1011),
            Map.entry("session_state", 1012),
            Map.entry("duration_s", 1013),
            Map.entry("tx_bytes", 1014),
            Map.entry("rx_bytes", 1015),
            Map.entry("tx_pkts", 1016),
            Map.entry("rx_pkts", 1017),
            Map.entry("src_hostname", 1018),
            Map.entry("dst_hostname", 1019),
            Map.entry("tcp_flag_history", 1020),
            Map.entry("signature", 2000),
            Map.entry("signature_id", 2001),
            Map.entry("threat_category", 2002),
            Map.entry("direction", 2003),
            Map.entry("profile", 2004),
            Map.entry("detect_pkts", 2005),
            Map.entry("detect_bytes", 2006),
            Map.entry("url", 2007),
            Map.entry("threat_zone", 2008),
            Map.entry("threat_attack_id", 2009),
            Map.entry("threat_rate", 2010),
            Map.entry("cve_uid", 2011),
            Map.entry("finding_kill_chain_phase", 2012),
            Map.entry("threat_try_count", 2013),
            Map.entry("threat_vuln_id", 2014),
            Map.entry("src_os_name", 2015),
            Map.entry("dst_os_name", 2016),
            Map.entry("src_browser", 2017),
            Map.entry("dst_browser", 2018),
            Map.entry("src_user_full_name", 2019),
            Map.entry("src_user_ou_name", 2020),
            Map.entry("dst_user_uid", 2021),
            Map.entry("dst_user_full_name", 2022),
            Map.entry("dst_user_ou_name", 2023),
            Map.entry("query_hostname", 2024),
            Map.entry("attack_id", 3000),
            Map.entry("attack_phase", 3001),
            Map.entry("zone", 3002),
            Map.entry("rate", 3003),
            Map.entry("threshold_pkts", 3004),
            Map.entry("threshold_bytes", 3005),
            Map.entry("attack_duration_ms", 3006),
            Map.entry("attack_ip_version", 3007),
            Map.entry("user_name", 4000),
            Map.entry("user_uid", 4001),
            Map.entry("auth_protocol", 4002),
            Map.entry("logon_type", 4003),
            Map.entry("status_detail", 4004),
            Map.entry("virtual_ip", 4005),
            Map.entry("tunnel_name", 4006),
            Map.entry("target_file_name", 5000),
            Map.entry("target_file_type", 5001),
            Map.entry("target_file_size", 5002),
            Map.entry("target_file_md5", 5003),
            Map.entry("target_file_sha256", 5004),
            Map.entry("malware_name", 5005),
            Map.entry("entity_name", 6000),
            Map.entry("entity_type", 6001),
            Map.entry("entity_uid", 6002),
            Map.entry("event_message", 6004),
            Map.entry("cpu_usage", 7000),
            Map.entry("memory_usage", 7001),
            Map.entry("disk_usage", 7002),
            Map.entry("session_count", 7003),
            Map.entry("interface_name", 7004),
            Map.entry("stat_zone", 7005),
            Map.entry("stat_direction", 7006),
            Map.entry("outcome", 7007),
            Map.entry("interval_ms", 7008),
            Map.entry("summary", 7009),
            Map.entry("cpu_usage_max", 7010),
            Map.entry("memory_usage_max", 7011),
            Map.entry("disk_usage_max", 7012),
            Map.entry("stat_ip_version", 7013),
            Map.entry("link_speed_mbps", 7014),
            Map.entry("filter_status", 7015),
            Map.entry("uptime_s", 7016),
            Map.entry("ha_state", 7017),
            Map.entry("ha_link", 7018),
            Map.entry("stat_policy", 7019),
            Map.entry("stat_policy_uid", 7020),
            Map.entry("policy_hit_count", 7021),
            Map.entry("alarm_uid", 7022),
            Map.entry("alarm_message", 7023),
            Map.entry("source_ip_address", 11),
            Map.entry("sip", 11),
            Map.entry("source_port", 12),
            Map.entry("sport", 12),
            Map.entry("source_ip_country_code", 13),
            Map.entry("sip_cc", 13),
            Map.entry("sipcc", 13),
            Map.entry("destination_ip_address", 14),
            Map.entry("dip", 14),
            Map.entry("destination_port", 15),
            Map.entry("dport", 15),
            Map.entry("destination_ip_country_code", 16),
            Map.entry("dip_cc", 16),
            Map.entry("dipcc", 16),
            Map.entry("protocol", 17),
            Map.entry("user_id", 18),
            Map.entry("rule_id", 19),
            Map.entry("ruleid", 19),
            Map.entry("sessionid", 22),
            Map.entry("attackname", 2000),
            Map.entry("signatureid", 2001),
            Map.entry("policy_name", 1000),
            Map.entry("application_name", 1010),
            Map.entry("appname", 1010),
            Map.entry("source_zone", 1001),
            Map.entry("in_zone", 1001),
            Map.entry("inzone", 1001),
            Map.entry("destination_zone", 1002),
            Map.entry("out_zone", 1002),
            Map.entry("outzone", 1002),
            Map.entry("source_interface", 1003),
            Map.entry("in_nic", 1003),
            Map.entry("innic", 1003),
            Map.entry("destination_interface", 1004),
            Map.entry("out_nic", 1004),
            Map.entry("outnic", 1004),
            Map.entry("source_nat_ip_address", 1006),
            Map.entry("snat_ip", 1006),
            Map.entry("snatip", 1006),
            Map.entry("source_nat_port", 1007),
            Map.entry("snat_port", 1007),
            Map.entry("snatport", 1007),
            Map.entry("destination_nat_ip_address", 1008),
            Map.entry("dnat_ip", 1008),
            Map.entry("dnatip", 1008),
            Map.entry("destination_nat_port", 1009),
            Map.entry("dnat_port", 1009),
            Map.entry("dnatport", 1009),
            Map.entry("sent_data", 1014),
            Map.entry("txbyte", 1014),
            Map.entry("rcvd_data", 1015),
            Map.entry("rxbyte", 1015),
            Map.entry("sent_pk", 1016),
            Map.entry("txpacket", 1016),
            Map.entry("rcvd_pkt", 1017),
            Map.entry("rxpacket", 1017),
            Map.entry("priority", 10),
            Map.entry("category_name", 2002),
            Map.entry("cateid", 2002),
            Map.entry("detect_count", 2005),
            Map.entry("attackid", 3000),
            Map.entry("zonename", 3002),
            Map.entry("attackrate", 3003),
            Map.entry("thresholdpackets", 3004),
            Map.entry("httppath", 2007),
            Map.entry("time", 1),
            Map.entry("metadata.processed_time", 2),
            Map.entry("metadata.tenant_uid", 3),
            Map.entry("site_uid", 4),
            Map.entry("device.uid", 5),
            Map.entry("device.type_id", 6),
            Map.entry("metadata.event_code", 7),
            Map.entry("severity_id", 10),
            Map.entry("src_endpoint.ip", 11),
            Map.entry("src_endpoint.port", 12),
            Map.entry("src_endpoint.location.country", 13),
            Map.entry("dst_endpoint.ip", 14),
            Map.entry("dst_endpoint.port", 15),
            Map.entry("dst_endpoint.location.country", 16),
            Map.entry("connection_info.protocol_num", 17),
            Map.entry("actor.user.name", 18),
            Map.entry("firewall_rule.name", 19),
            Map.entry("traffic.bytes", 20),
            Map.entry("traffic.packets", 21),
            Map.entry("connection_info.session.uid", 22),
            Map.entry("src_endpoint.mac", 30),
            Map.entry("dst_endpoint.mac", 31),
            Map.entry("firewall_rule.uid", 1000),
            Map.entry("src_endpoint.zone", 1001),
            Map.entry("dst_endpoint.zone", 1002),
            Map.entry("src_endpoint.interface_name", 1003),
            Map.entry("dst_endpoint.interface_name", 1004),
            Map.entry("app_name", 1010),
            Map.entry("dst_endpoint.svc_name", 1011),
            Map.entry("traffic.bytes_out", 1014),
            Map.entry("traffic.bytes_in", 1015),
            Map.entry("traffic.packets_out", 1016),
            Map.entry("traffic.packets_in", 1017),
            Map.entry("src_endpoint.hostname", 1018),
            Map.entry("dst_endpoint.hostname", 1019),
            Map.entry("connection_info.flag_history", 1020),
            Map.entry("finding_info.title", 2000),
            Map.entry("user.name", 4000),
            Map.entry("user.uid", 4001),
            Map.entry("file.name", 5000),
            Map.entry("file.type", 5001),
            Map.entry("file.size", 5002),
            Map.entry("entity.name", 6000),
            Map.entry("entity.type", 6001),
            Map.entry("entity.uid", 6002),
            Map.entry("message", 6004));

    private FieldIds() {
    }

    /**
     * 공통·카테고리 필드 이름 또는 별칭으로 field_id를 찾는다.
     *
     * @return 빈 값이면 공통 모델에 없는 이름이다. 장비 고유 필드일 수 있으므로
     *         호출자는 {@link Parsers#columnsOf(int)}도 봐야 한다
     */
    public static Optional<Integer> idByName(String name) {
        return Optional.ofNullable(BY_NAME.get(name));
    }

    /** @return 빈 값이면 공통 모델 필드가 아니다(장비 고유 필드). */
    public static Optional<FieldMeta> metaById(int fieldId) {
        return MODEL_FIELDS.stream().filter(f -> f.id() == fieldId).findFirst();
    }
}
