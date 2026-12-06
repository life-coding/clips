// 이 파일은 생성물이다. 손으로 고치지 않는다.
// 생성: ./gradlew :schema:generator:generate  (입력: schema/의 선언형 콘텐츠)
// 관련 문서: schema/README.md, ADR-0009(장비 중립성), spec/journal/record.proto
package dev.clipsplatform.data.schema;

import java.util.List;
import java.util.Map;

/**
 * 파서 정의와 모듈별 칸 표. 정의의 원천은 schema/parsers/*.json이다.
 *
 * <p>구현은 **적대적 입력**을 가정한다: 한 건이 깨져도 그 건만 거절하고 센다.
 * 거절 이유와 상한의 뜻은 schema/parsers/parse-rules.json에 있다
 * (docs/coding-rules.md §3.1).
 *
 * <p>스레드 안전: 전부 불변이다.
 */
public final class Parsers {

    /** 본문을 가르는 방법(작업 A10). */
    public enum BodyKind {
        /** 구분자 1바이트로 가른 칸 목록. 선택으로 RFC 4180 따옴표. */
        DELIMITED,
        /** LEEF 1.0·2.0 헤더 + key=value. */
        LEEF,
        /** CEF 헤더 7칸 + 확장 key=value. */
        CEF,
        /** key=value 나열. */
        KV,
        /** 한 줄에 JSON 객체 하나. */
        JSON
    }

    /** 줄에서 본문을 꺼내는 방법(봉투). */
    public enum Framing {
        /** 줄 전체가 본문이다. */
        NONE,
        /** RFC 5424 헤더를 벗긴 MSG가 본문이다. */
        SYSLOG_RFC5424,
        /** RFC 3164(BSD) 헤더를 벗긴 MSG가 본문이다. */
        SYSLOG_RFC3164,
        /** 자동: {@code <PRI>} 뒤가 '숫자 SP'면 5424, 아니면 3164. */
        SYSLOG
    }

    /** 로그 종류를 고르는 값의 자리. */
    public enum ModuleSource {
        /** delimited 칸 번호({@link Parser#moduleColumn()}). */
        COLUMN,
        /** 정적 이름 칸: 봉투({@link #ENVELOPE_FIELDS}) 또는 헤더({@link Parser#header()}). */
        HEADER,
        /** 본문 키(kv 키, CEF 확장 키, LEEF 속성, JSON 경로). */
        KEY,
        /** 로그 종류가 하나뿐이다. {@link Parser#moduleName()}이 원천 logId. */
        CONST
    }

    /** 이름 있는 칸에 같은 이름이 둘 이상일 때. */
    public enum DuplicateKey {
        /** 뒤의 값. */
        LAST,
        /** 앞의 값. */
        FIRST,
        /** duplicate_key로 거절. */
        REJECT
    }

    /** JSON 배열을 펴는 방법. */
    public enum ArrayMode {
        /** 원소를 번호 경로(a.0.b)로. */
        INDEX,
        /** 건너뛴다(문법은 검사한다). */
        SKIP
    }

    /**
     * 봉투가 내놓는 이름 있는 칸. 인덱스가 정적 번호이고 헤더 칸({@link Parser#header()})의 정적 번호는 그 뒤에
     * 이어진다. RFC 5424 구조화 데이터는 줄마다 이름이 달라 여기 없다({@code syslog.sd.<SD-ID>.<PARAM>}).
     */
    public static final List<String> ENVELOPE_FIELDS = List.of("syslog.pri", "syslog.facility", "syslog.severity", "syslog.version", "syslog.timestamp", "syslog.hostname", "syslog.app_name", "syslog.procid", "syslog.msgid");

    /** 한 건을 거절한 이유. 이유별로 세어 운영에서 본다. */
    public enum RejectReason {
        EMPTY_LINE,
        LINE_TOO_LONG,
        TOO_FEW_FIELDS,
        TOO_MANY_FIELDS,
        FIELD_TOO_LONG,
        FRAMING_INVALID,
        UNKNOWN_MODULE,
        SYNTAX_INVALID,
        NESTING_TOO_DEEP,
        DUPLICATE_KEY;
    }

    /** 줄·칸 상한. 넘으면 거절한다(자원 고갈 방지). */
    public record Limits(int maxLineBytes, int maxFields, int maxFieldBytes) {
    }

    /**
     * 파서 정의 하나. 본문 종류에 해당하지 않는 칸은 0값(번호는 -1)이다.
     *
     * @param framingRequired false면 봉투가 없거나 깨진 줄도 줄 전체를 본문으로 받는다
     * @param moduleColumn    {@link ModuleSource#COLUMN}의 칸 번호. 아니면 -1
     * @param moduleName      header·key의 칸 이름, const의 원천 logId
     * @param minFields       이 수보다 적으면 거절한다(delimited 칸, leef·cef 헤더 칸, kv·json 쌍)
     * @param delimiter       delimited: 칸 구분자
     * @param quote           delimited: RFC 4180 따옴표. 0이면 해석하지 않는다
     * @param header          leef·cef: 헤더 칸 이름
     * @param pairSepHeader   leef 2.0: 속성 구분자를 지정하는 헤더 칸 번호(마지막 칸). 없으면 -1
     * @param pairSep         leef·kv: 쌍 구분자(leef 2.0은 헤더가 정하면 그 값이 이긴다)
     * @param kvSep           leef·kv: 키·값 구분자
     * @param quoteChars      kv: 값을 감쌀 수 있는 따옴표(0~2바이트)
     * @param backslashEscape kv: 따옴표 값 안의 백슬래시 이스케이프를 푼다
     * @param maxDepth        json: 중첩 상한
     */
    public record Parser(
            String id,
            List<String> deviceTypes,
            String formatVersion,
            Framing framing,
            boolean framingRequired,
            BodyKind body,
            ModuleSource moduleSource,
            int moduleColumn,
            String moduleName,
            int minFields,
            Limits limits,
            String defaultTimezone,
            DuplicateKey duplicateKey,
            byte delimiter,
            byte quote,
            List<String> header,
            byte headerSep,
            int pairSepHeader,
            byte pairSep,
            byte kvSep,
            String quoteChars,
            boolean backslashEscape,
            ArrayMode arrays,
            int maxDepth) {

        // 표는 생성 시점에 정해지고 바뀌지 않는다. 방어적 복사로 불변을
        // 구조로 보장한다 (docs/coding-rules.md §4 Java).
        public Parser {
            deviceTypes = List.copyOf(deviceTypes);
            header = List.copyOf(header);
        }
    }

    public static final List<Parser> PARSERS = List.of(
            new Parser("aips-leef2-v1", List.of("IPS"), "2.0", Framing.SYSLOG_RFC5424, false, BodyKind.LEEF, ModuleSource.HEADER, -1, "eventid", 5, new Limits(65536, 512, 8192), "UTC", DuplicateKey.LAST, (byte) 0x00, (byte) 0x00, List.of("leefversion", "vendor", "product", "version", "eventid", "delimiter"), (byte) 0x7c, 5, (byte) 0x09, (byte) 0x3d, "", false, ArrayMode.INDEX, 0),
            new Parser("dpx-csv-v3", List.of("DDOS"), "3", Framing.NONE, false, BodyKind.DELIMITED, ModuleSource.COLUMN, 5, "", 8, new Limits(65536, 512, 8192), "UTC", DuplicateKey.LAST, (byte) 0x60, (byte) 0x00, List.of(), (byte) 0x00, -1, (byte) 0x00, (byte) 0x00, "", false, ArrayMode.INDEX, 0),
            new Parser("xtg-syslog-csv-v1", List.of("NGFW"), "1", Framing.SYSLOG_RFC5424, true, BodyKind.DELIMITED, ModuleSource.COLUMN, 5, "", 6, new Limits(65536, 512, 8192), "UTC", DuplicateKey.LAST, (byte) 0x60, (byte) 0x00, List.of(), (byte) 0x00, -1, (byte) 0x00, (byte) 0x00, "", false, ArrayMode.INDEX, 0));

    /**
     * 원천이 선언한 칸 하나.
     *
     * @param mapped     true면 정규화 매핑이 공통·카테고리 필드로 옮기므로 장비 고유 필드로 중복 저장하지 않는다
     * @param rawFieldId 변환에 실패했을 때 원래 문자열을 담을 필드. FLAG_PARSE_PARTIAL과 함께 쓴다
     * @param timeFormat type이 TIMESTAMP일 때 읽을 형식. 아니면 빈 문자열
     * @param queryName  장비 고유 필드로 저장·질의할 때의 이름. name이 공통·카테고리 필드나 Journal
     *                   헤더 이름과 겹치면 {@code dev.<name>}, 아니면 name과 같다. name은 파싱 키(LEEF)라서
     *                   바꾸지 않는다
     * @param collation  eq·in의 문자열 비교 규칙. "ci" | "cs" | "n/a". 타입의 기본값이다 (README §8 I3)
     * @param normalize  저장 전 정규화 이름(예: "upper_ascii"). 없으면 빈 문자열
     */
    public record Column(
            String name,
            int fieldId,
            int rawFieldId,
            FieldIds.FieldType type,
            boolean mapped,
            String timeFormat,
            String queryName,
            String collation,
            String normalize) {

        /**
         * A5 이전 모양. 질의 이름을 원래 이름과 같게, 비교 규칙은 타입의 기본값으로 둔다 —
         * 기존 호출을 깨지 않으려고 남긴다.
         */
        public Column(String name, int fieldId, int rawFieldId, FieldIds.FieldType type,
                      boolean mapped, String timeFormat) {
            this(name, fieldId, rawFieldId, type, mapped, timeFormat, name,
                    type.defaultCollation(), type.normalize());
        }
    }

    private static final Map<Integer, List<Column>> COLUMNS_BY_MODULE = Map.ofEntries(
            Map.entry(Modules.MODULE_TRAFFIC_ALLOW, List.of(
                    new Column("timestamp", 100000, 100117, FieldIds.FieldType.INT64, true, "", "timestamp", "n/a", ""),
                    new Column("host_id", 100001, 100118, FieldIds.FieldType.STRING, false, "", "host_id", "ci", ""),
                    new Column("host_name", 100002, 100119, FieldIds.FieldType.STRING, false, "", "host_name", "ci", ""),
                    new Column("vs_uid", 100003, 100120, FieldIds.FieldType.INT64, false, "", "vs_uid", "n/a", ""),
                    new Column("vs_name", 100004, 100121, FieldIds.FieldType.STRING, false, "", "vs_name", "ci", ""),
                    new Column("module_flag", 100005, 100122, FieldIds.FieldType.INT64, true, "", "module_flag", "n/a", ""),
                    new Column("start_time", 100006, 100123, FieldIds.FieldType.INT64, false, "", "start_time", "n/a", ""),
                    new Column("end_time", 100007, 100124, FieldIds.FieldType.INT64, false, "", "end_time", "n/a", ""),
                    new Column("duration", 100008, 100125, FieldIds.FieldType.INT64, true, "", "duration", "n/a", ""),
                    new Column("session_action", 100009, 100126, FieldIds.FieldType.INT64, false, "", "session_action", "n/a", ""),
                    new Column("action", 100010, 100127, FieldIds.FieldType.INT64, true, "", "dev.action", "n/a", ""),
                    new Column("ip_address_version", 100011, 100128, FieldIds.FieldType.INT64, false, "", "ip_address_version", "n/a", ""),
                    new Column("policy_id", 100012, 100129, FieldIds.FieldType.INT64, false, "", "policy_id", "n/a", ""),
                    new Column("policy_name", 100013, 100130, FieldIds.FieldType.STRING, true, "", "policy_name", "ci", ""),
                    new Column("session_id", 100014, 100131, FieldIds.FieldType.INT64, true, "", "dev.session_id", "n/a", ""),
                    new Column("association_session_id", 100015, 100132, FieldIds.FieldType.INT64, false, "", "association_session_id", "n/a", ""),
                    new Column("nat_id", 100016, 100133, FieldIds.FieldType.INT64, false, "", "nat_id", "n/a", ""),
                    new Column("nat_type", 100017, 100134, FieldIds.FieldType.STRING, true, "", "dev.nat_type", "ci", ""),
                    new Column("source_zone", 100018, 100135, FieldIds.FieldType.STRING, true, "", "source_zone", "ci", ""),
                    new Column("source_interface", 100019, 100136, FieldIds.FieldType.STRING, true, "", "source_interface", "ci", ""),
                    new Column("source_mac", 100020, 100137, FieldIds.FieldType.STRING, false, "", "source_mac", "ci", ""),
                    new Column("source_ip_country_code", 100021, 100138, FieldIds.FieldType.STRING, true, "", "source_ip_country_code", "ci", ""),
                    new Column("source_ip_address", 100022, 100139, FieldIds.FieldType.IP, true, "", "source_ip_address", "n/a", ""),
                    new Column("source_floating_ip_address", 100023, 100140, FieldIds.FieldType.IP, false, "", "source_floating_ip_address", "n/a", ""),
                    new Column("source_cloud_name", 100024, 100141, FieldIds.FieldType.STRING, false, "", "source_cloud_name", "ci", ""),
                    new Column("user_id", 100025, 100142, FieldIds.FieldType.STRING, true, "", "user_id", "ci", ""),
                    new Column("source_domain_name", 100026, 100143, FieldIds.FieldType.STRING, false, "", "source_domain_name", "ci", ""),
                    new Column("source_port", 100027, 100144, FieldIds.FieldType.INT64, true, "", "source_port", "n/a", ""),
                    new Column("source_nat_country_code", 100028, 100145, FieldIds.FieldType.STRING, false, "", "source_nat_country_code", "ci", ""),
                    new Column("source_nat_ip_address", 100029, 100146, FieldIds.FieldType.IP, true, "", "source_nat_ip_address", "n/a", ""),
                    new Column("source_nat_port", 100030, 100147, FieldIds.FieldType.INT64, true, "", "source_nat_port", "n/a", ""),
                    new Column("destination_zone", 100031, 100148, FieldIds.FieldType.STRING, true, "", "destination_zone", "ci", ""),
                    new Column("destination_interface", 100032, 100149, FieldIds.FieldType.STRING, true, "", "destination_interface", "ci", ""),
                    new Column("destination_mac", 100033, 100150, FieldIds.FieldType.STRING, false, "", "destination_mac", "ci", ""),
                    new Column("destination_ip_country_code", 100034, 100151, FieldIds.FieldType.STRING, true, "", "destination_ip_country_code", "ci", ""),
                    new Column("destination_ip_address", 100035, 100152, FieldIds.FieldType.IP, true, "", "destination_ip_address", "n/a", ""),
                    new Column("destination_floating_ip_address", 100036, 100153, FieldIds.FieldType.IP, false, "", "destination_floating_ip_address", "n/a", ""),
                    new Column("destination_cloud_name", 100037, 100154, FieldIds.FieldType.STRING, false, "", "destination_cloud_name", "ci", ""),
                    new Column("destination_domain_name", 100038, 100155, FieldIds.FieldType.STRING, false, "", "destination_domain_name", "ci", ""),
                    new Column("destination_port", 100039, 100156, FieldIds.FieldType.INT64, true, "", "destination_port", "n/a", ""),
                    new Column("destination_nat_country_code", 100040, 100157, FieldIds.FieldType.STRING, false, "", "destination_nat_country_code", "ci", ""),
                    new Column("destination_nat_ip_address", 100041, 100158, FieldIds.FieldType.IP, true, "", "destination_nat_ip_address", "n/a", ""),
                    new Column("destination_nat_port", 100042, 100159, FieldIds.FieldType.INT64, true, "", "destination_nat_port", "n/a", ""),
                    new Column("protocol", 100043, 100160, FieldIds.FieldType.INT64, true, "", "protocol", "n/a", ""),
                    new Column("service", 100044, 100161, FieldIds.FieldType.STRING, true, "", "dev.service", "ci", ""),
                    new Column("application_name", 100045, 100162, FieldIds.FieldType.STRING, true, "", "application_name", "ci", ""),
                    new Column("vlan_id", 100046, 100163, FieldIds.FieldType.INT64, false, "", "vlan_id", "n/a", ""),
                    new Column("pkts", 100047, 100164, FieldIds.FieldType.INT64, true, "", "dev.pkts", "n/a", ""),
                    new Column("bytes", 100048, 100165, FieldIds.FieldType.INT64, true, "", "dev.bytes", "n/a", ""),
                    new Column("tx_pkts", 100049, 100166, FieldIds.FieldType.INT64, false, "", "dev.tx_pkts", "n/a", ""),
                    new Column("rx_pkts", 100050, 100167, FieldIds.FieldType.INT64, false, "", "dev.rx_pkts", "n/a", ""),
                    new Column("peer_tx_pkts", 100051, 100168, FieldIds.FieldType.INT64, false, "", "peer_tx_pkts", "n/a", ""),
                    new Column("peer_rx_pkts", 100052, 100169, FieldIds.FieldType.INT64, false, "", "peer_rx_pkts", "n/a", ""),
                    new Column("tx_bytes", 100053, 100170, FieldIds.FieldType.INT64, false, "", "dev.tx_bytes", "n/a", ""),
                    new Column("rx_bytes", 100054, 100171, FieldIds.FieldType.INT64, false, "", "dev.rx_bytes", "n/a", ""),
                    new Column("peer_tx_bytes", 100055, 100172, FieldIds.FieldType.INT64, false, "", "peer_tx_bytes", "n/a", ""),
                    new Column("peer_rx_bytes", 100056, 100173, FieldIds.FieldType.INT64, false, "", "peer_rx_bytes", "n/a", ""),
                    new Column("total_tx_pkts", 100057, 100174, FieldIds.FieldType.INT64, true, "", "total_tx_pkts", "n/a", ""),
                    new Column("total_rx_pkts", 100058, 100175, FieldIds.FieldType.INT64, true, "", "total_rx_pkts", "n/a", ""),
                    new Column("total_tx_bytes", 100059, 100176, FieldIds.FieldType.INT64, true, "", "total_tx_bytes", "n/a", ""),
                    new Column("total_rx_bytes", 100060, 100177, FieldIds.FieldType.INT64, true, "", "total_rx_bytes", "n/a", ""),
                    new Column("application_pkts", 100061, 100178, FieldIds.FieldType.INT64, false, "", "application_pkts", "n/a", ""),
                    new Column("application_bytes", 100062, 100179, FieldIds.FieldType.INT64, false, "", "application_bytes", "n/a", ""),
                    new Column("application_tx_pkts", 100063, 100180, FieldIds.FieldType.INT64, false, "", "application_tx_pkts", "n/a", ""),
                    new Column("application_rx_pkts", 100064, 100181, FieldIds.FieldType.INT64, false, "", "application_rx_pkts", "n/a", ""),
                    new Column("application_tx_bytes", 100065, 100182, FieldIds.FieldType.INT64, false, "", "application_tx_bytes", "n/a", ""),
                    new Column("application_rx_bytes", 100066, 100183, FieldIds.FieldType.INT64, false, "", "application_rx_bytes", "n/a", ""),
                    new Column("direction", 100067, 100184, FieldIds.FieldType.INT64, false, "", "dev.direction", "n/a", ""),
                    new Column("tcp_flag_id", 100068, 100185, FieldIds.FieldType.INT64, false, "", "tcp_flag_id", "n/a", ""),
                    new Column("tcp_flag", 100069, 100186, FieldIds.FieldType.STRING, false, "", "tcp_flag", "ci", ""),
                    new Column("state_id", 100070, 100187, FieldIds.FieldType.INT64, false, "", "state_id", "n/a", ""),
                    new Column("state", 100071, 100188, FieldIds.FieldType.STRING, false, "", "state", "ci", ""),
                    new Column("inbound_spi", 100072, 100189, FieldIds.FieldType.STRING, false, "", "inbound_spi", "ci", ""),
                    new Column("outbound_spi", 100073, 100190, FieldIds.FieldType.STRING, false, "", "outbound_spi", "ci", ""),
                    new Column("proxy_session_type", 100074, 100191, FieldIds.FieldType.INT64, false, "", "proxy_session_type", "n/a", ""),
                    new Column("ssl_vpn_status", 100075, 100192, FieldIds.FieldType.INT64, false, "", "ssl_vpn_status", "n/a", ""),
                    new Column("csc_institution_code", 100076, 100193, FieldIds.FieldType.STRING, false, "", "csc_institution_code", "ci", ""),
                    new Column("sdwan_policy_id", 100077, 100194, FieldIds.FieldType.INT64, false, "", "sdwan_policy_id", "n/a", ""),
                    new Column("sdwan_policy_interface", 100078, 100195, FieldIds.FieldType.STRING, false, "", "sdwan_policy_interface", "ci", ""),
                    new Column("ztna_device_name", 100079, 100196, FieldIds.FieldType.STRING, false, "", "ztna_device_name", "ci", ""),
                    new Column("ztna_device_serial_number", 100080, 100197, FieldIds.FieldType.STRING, false, "", "ztna_device_serial_number", "ci", ""),
                    new Column("ztna_manager_name", 100081, 100198, FieldIds.FieldType.STRING, false, "", "ztna_manager_name", "ci", ""),
                    new Column("ztna_server_name", 100082, 100199, FieldIds.FieldType.STRING, false, "", "ztna_server_name", "ci", ""),
                    new Column("ztna_obj", 100083, 100200, FieldIds.FieldType.STRING, false, "", "ztna_obj", "ci", ""),
                    new Column("ztna_os_type", 100084, 100201, FieldIds.FieldType.INT64, false, "", "ztna_os_type", "n/a", ""),
                    new Column("detect_information", 100085, 100202, FieldIds.FieldType.INT64, false, "", "detect_information", "n/a", ""),
                    new Column("ddos_policy_id", 100086, 100203, FieldIds.FieldType.INT64, false, "", "ddos_policy_id", "n/a", ""),
                    new Column("ddos_policy_name", 100087, 100204, FieldIds.FieldType.STRING, false, "", "ddos_policy_name", "ci", ""),
                    new Column("ddos_filter_name", 100088, 100205, FieldIds.FieldType.STRING, false, "", "ddos_filter_name", "ci", ""),
                    new Column("profile_name", 100089, 100206, FieldIds.FieldType.STRING, false, "", "profile_name", "ci", ""),
                    new Column("signature_id", 100090, 100207, FieldIds.FieldType.INT64, false, "", "dev.signature_id", "n/a", ""),
                    new Column("signature_name", 100091, 100208, FieldIds.FieldType.STRING, false, "", "signature_name", "ci", ""),
                    new Column("description", 100092, 100209, FieldIds.FieldType.STRING, false, "", "description", "ci", ""),
                    new Column("reason", 100093, 100210, FieldIds.FieldType.INT64, false, "", "reason", "n/a", ""),
                    new Column("sub_reason", 100094, 100211, FieldIds.FieldType.INT64, false, "", "sub_reason", "n/a", ""),
                    new Column("profile_id", 100095, 100212, FieldIds.FieldType.INT64, false, "", "profile_id", "n/a", ""),
                    new Column("application_id", 100096, 100213, FieldIds.FieldType.INT64, false, "", "application_id", "n/a", ""),
                    new Column("user_obj_id", 100097, 100214, FieldIds.FieldType.INT64, false, "", "user_obj_id", "n/a", ""),
                    new Column("source_domain_id", 100098, 100215, FieldIds.FieldType.INT64, false, "", "source_domain_id", "n/a", ""),
                    new Column("destination_domain_id", 100099, 100216, FieldIds.FieldType.INT64, false, "", "destination_domain_id", "n/a", ""),
                    new Column("source_geo_ip_id", 100100, 100217, FieldIds.FieldType.INT64, false, "", "source_geo_ip_id", "n/a", ""),
                    new Column("destination_geo_ip_id", 100101, 100218, FieldIds.FieldType.INT64, false, "", "destination_geo_ip_id", "n/a", ""),
                    new Column("ztna_obj_id", 100102, 100219, FieldIds.FieldType.INT64, false, "", "ztna_obj_id", "n/a", ""),
                    new Column("ztna_server_id", 100103, 100220, FieldIds.FieldType.INT64, false, "", "ztna_server_id", "n/a", ""),
                    new Column("ddos_filter_id", 100104, 100221, FieldIds.FieldType.INT64, false, "", "ddos_filter_id", "n/a", ""),
                    new Column("source_cloud_id", 100105, 100222, FieldIds.FieldType.INT64, false, "", "source_cloud_id", "n/a", ""),
                    new Column("destination_cloud_id", 100106, 100223, FieldIds.FieldType.INT64, false, "", "destination_cloud_id", "n/a", ""),
                    new Column("pol_reverse", 100107, 100224, FieldIds.FieldType.INT64, false, "", "pol_reverse", "n/a", ""),
                    new Column("applog_id", 100108, 100225, FieldIds.FieldType.INT64, false, "", "applog_id", "n/a", ""),
                    new Column("ssl_pol_id", 100109, 100226, FieldIds.FieldType.INT64, false, "", "ssl_pol_id", "n/a", ""),
                    new Column("institution_code", 100110, 100227, FieldIds.FieldType.STRING, false, "", "institution_code", "ci", ""),
                    new Column("source_country_type", 100111, 100228, FieldIds.FieldType.INT64, false, "", "source_country_type", "n/a", ""),
                    new Column("destination_country_type", 100112, 100229, FieldIds.FieldType.INT64, false, "", "destination_country_type", "n/a", ""),
                    new Column("source_external_feed", 100113, 100230, FieldIds.FieldType.STRING, false, "", "source_external_feed", "ci", ""),
                    new Column("destination_external_feed", 100114, 100231, FieldIds.FieldType.STRING, false, "", "destination_external_feed", "ci", ""),
                    new Column("source_external_feed_id", 100115, 100232, FieldIds.FieldType.INT64, false, "", "source_external_feed_id", "n/a", ""),
                    new Column("destination_external_feed_id", 100116, 100233, FieldIds.FieldType.INT64, false, "", "destination_external_feed_id", "n/a", "")
            )),
            Map.entry(Modules.MODULE_TRAFFIC_DENY, List.of(
                    new Column("timestamp", 101000, 101108, FieldIds.FieldType.INT64, true, "", "timestamp", "n/a", ""),
                    new Column("host_id", 101001, 101109, FieldIds.FieldType.STRING, false, "", "host_id", "ci", ""),
                    new Column("host_name", 101002, 101110, FieldIds.FieldType.STRING, false, "", "host_name", "ci", ""),
                    new Column("vs_uid", 101003, 101111, FieldIds.FieldType.INT64, false, "", "vs_uid", "n/a", ""),
                    new Column("vs_name", 101004, 101112, FieldIds.FieldType.STRING, false, "", "vs_name", "ci", ""),
                    new Column("module_flag", 101005, 101113, FieldIds.FieldType.INT64, true, "", "module_flag", "n/a", ""),
                    new Column("start_time", 101006, 101114, FieldIds.FieldType.INT64, false, "", "start_time", "n/a", ""),
                    new Column("end_time", 101007, 101115, FieldIds.FieldType.INT64, false, "", "end_time", "n/a", ""),
                    new Column("duration", 101008, 101116, FieldIds.FieldType.INT64, true, "", "duration", "n/a", ""),
                    new Column("action", 101009, 101117, FieldIds.FieldType.INT64, true, "", "dev.action", "n/a", ""),
                    new Column("ip_address_version", 101010, 101118, FieldIds.FieldType.INT64, false, "", "ip_address_version", "n/a", ""),
                    new Column("policy_id", 101011, 101119, FieldIds.FieldType.INT64, false, "", "policy_id", "n/a", ""),
                    new Column("policy_name", 101012, 101120, FieldIds.FieldType.STRING, true, "", "policy_name", "ci", ""),
                    new Column("session_id", 101013, 101121, FieldIds.FieldType.INT64, true, "", "dev.session_id", "n/a", ""),
                    new Column("association_session_id", 101014, 101122, FieldIds.FieldType.INT64, false, "", "association_session_id", "n/a", ""),
                    new Column("nat_id", 101015, 101123, FieldIds.FieldType.INT64, false, "", "nat_id", "n/a", ""),
                    new Column("nat_type", 101016, 101124, FieldIds.FieldType.STRING, true, "", "dev.nat_type", "ci", ""),
                    new Column("source_zone", 101017, 101125, FieldIds.FieldType.STRING, true, "", "source_zone", "ci", ""),
                    new Column("source_interface", 101018, 101126, FieldIds.FieldType.STRING, true, "", "source_interface", "ci", ""),
                    new Column("source_mac", 101019, 101127, FieldIds.FieldType.STRING, false, "", "source_mac", "ci", ""),
                    new Column("source_ip_country_code", 101020, 101128, FieldIds.FieldType.STRING, true, "", "source_ip_country_code", "ci", ""),
                    new Column("source_ip_address", 101021, 101129, FieldIds.FieldType.IP, true, "", "source_ip_address", "n/a", ""),
                    new Column("source_floating_ip_address", 101022, 101130, FieldIds.FieldType.IP, false, "", "source_floating_ip_address", "n/a", ""),
                    new Column("source_cloud_name", 101023, 101131, FieldIds.FieldType.STRING, false, "", "source_cloud_name", "ci", ""),
                    new Column("user_id", 101024, 101132, FieldIds.FieldType.STRING, true, "", "user_id", "ci", ""),
                    new Column("source_domain_name", 101025, 101133, FieldIds.FieldType.STRING, false, "", "source_domain_name", "ci", ""),
                    new Column("source_port", 101026, 101134, FieldIds.FieldType.INT64, true, "", "source_port", "n/a", ""),
                    new Column("source_nat_country_code", 101027, 101135, FieldIds.FieldType.STRING, false, "", "source_nat_country_code", "ci", ""),
                    new Column("source_nat_ip_address", 101028, 101136, FieldIds.FieldType.IP, true, "", "source_nat_ip_address", "n/a", ""),
                    new Column("source_nat_port", 101029, 101137, FieldIds.FieldType.INT64, true, "", "source_nat_port", "n/a", ""),
                    new Column("destination_zone", 101030, 101138, FieldIds.FieldType.STRING, true, "", "destination_zone", "ci", ""),
                    new Column("destination_interface", 101031, 101139, FieldIds.FieldType.STRING, true, "", "destination_interface", "ci", ""),
                    new Column("destination_mac", 101032, 101140, FieldIds.FieldType.STRING, false, "", "destination_mac", "ci", ""),
                    new Column("destination_ip_country_code", 101033, 101141, FieldIds.FieldType.STRING, true, "", "destination_ip_country_code", "ci", ""),
                    new Column("destination_ip_address", 101034, 101142, FieldIds.FieldType.IP, true, "", "destination_ip_address", "n/a", ""),
                    new Column("destination_floating_ip_address", 101035, 101143, FieldIds.FieldType.IP, false, "", "destination_floating_ip_address", "n/a", ""),
                    new Column("destination_cloud_name", 101036, 101144, FieldIds.FieldType.STRING, false, "", "destination_cloud_name", "ci", ""),
                    new Column("destination_domain_name", 101037, 101145, FieldIds.FieldType.STRING, false, "", "destination_domain_name", "ci", ""),
                    new Column("destination_port", 101038, 101146, FieldIds.FieldType.INT64, true, "", "destination_port", "n/a", ""),
                    new Column("destination_nat_country_code", 101039, 101147, FieldIds.FieldType.STRING, false, "", "destination_nat_country_code", "ci", ""),
                    new Column("destination_nat_ip_address", 101040, 101148, FieldIds.FieldType.IP, true, "", "destination_nat_ip_address", "n/a", ""),
                    new Column("destination_nat_port", 101041, 101149, FieldIds.FieldType.INT64, true, "", "destination_nat_port", "n/a", ""),
                    new Column("protocol", 101042, 101150, FieldIds.FieldType.INT64, true, "", "protocol", "n/a", ""),
                    new Column("service", 101043, 101151, FieldIds.FieldType.STRING, true, "", "dev.service", "ci", ""),
                    new Column("application_name", 101044, 101152, FieldIds.FieldType.STRING, true, "", "application_name", "ci", ""),
                    new Column("vlan_id", 101045, 101153, FieldIds.FieldType.INT64, false, "", "vlan_id", "n/a", ""),
                    new Column("pkts", 101046, 101154, FieldIds.FieldType.INT64, true, "", "dev.pkts", "n/a", ""),
                    new Column("bytes", 101047, 101155, FieldIds.FieldType.INT64, true, "", "dev.bytes", "n/a", ""),
                    new Column("tx_pkts", 101048, 101156, FieldIds.FieldType.INT64, false, "", "dev.tx_pkts", "n/a", ""),
                    new Column("rx_pkts", 101049, 101157, FieldIds.FieldType.INT64, false, "", "dev.rx_pkts", "n/a", ""),
                    new Column("peer_tx_pkts", 101050, 101158, FieldIds.FieldType.INT64, false, "", "peer_tx_pkts", "n/a", ""),
                    new Column("peer_rx_pkts", 101051, 101159, FieldIds.FieldType.INT64, false, "", "peer_rx_pkts", "n/a", ""),
                    new Column("tx_bytes", 101052, 101160, FieldIds.FieldType.INT64, false, "", "dev.tx_bytes", "n/a", ""),
                    new Column("rx_bytes", 101053, 101161, FieldIds.FieldType.INT64, false, "", "dev.rx_bytes", "n/a", ""),
                    new Column("peer_tx_bytes", 101054, 101162, FieldIds.FieldType.INT64, false, "", "peer_tx_bytes", "n/a", ""),
                    new Column("peer_rx_bytes", 101055, 101163, FieldIds.FieldType.INT64, false, "", "peer_rx_bytes", "n/a", ""),
                    new Column("total_tx_pkts", 101056, 101164, FieldIds.FieldType.INT64, true, "", "total_tx_pkts", "n/a", ""),
                    new Column("total_rx_pkts", 101057, 101165, FieldIds.FieldType.INT64, true, "", "total_rx_pkts", "n/a", ""),
                    new Column("total_tx_bytes", 101058, 101166, FieldIds.FieldType.INT64, true, "", "total_tx_bytes", "n/a", ""),
                    new Column("total_rx_bytes", 101059, 101167, FieldIds.FieldType.INT64, true, "", "total_rx_bytes", "n/a", ""),
                    new Column("application_pkts", 101060, 101168, FieldIds.FieldType.INT64, false, "", "application_pkts", "n/a", ""),
                    new Column("application_bytes", 101061, 101169, FieldIds.FieldType.INT64, false, "", "application_bytes", "n/a", ""),
                    new Column("application_tx_pkts", 101062, 101170, FieldIds.FieldType.INT64, false, "", "application_tx_pkts", "n/a", ""),
                    new Column("application_rx_pkts", 101063, 101171, FieldIds.FieldType.INT64, false, "", "application_rx_pkts", "n/a", ""),
                    new Column("application_tx_bytes", 101064, 101172, FieldIds.FieldType.INT64, false, "", "application_tx_bytes", "n/a", ""),
                    new Column("application_rx_bytes", 101065, 101173, FieldIds.FieldType.INT64, false, "", "application_rx_bytes", "n/a", ""),
                    new Column("direction", 101066, 101174, FieldIds.FieldType.INT64, false, "", "dev.direction", "n/a", ""),
                    new Column("tcp_flag_id", 101067, 101175, FieldIds.FieldType.INT64, false, "", "tcp_flag_id", "n/a", ""),
                    new Column("tcp_flag", 101068, 101176, FieldIds.FieldType.STRING, false, "", "tcp_flag", "ci", ""),
                    new Column("state_id", 101069, 101177, FieldIds.FieldType.INT64, false, "", "state_id", "n/a", ""),
                    new Column("state", 101070, 101178, FieldIds.FieldType.STRING, false, "", "state", "ci", ""),
                    new Column("inbound_spi", 101071, 101179, FieldIds.FieldType.STRING, false, "", "inbound_spi", "ci", ""),
                    new Column("outbound_spi", 101072, 101180, FieldIds.FieldType.STRING, false, "", "outbound_spi", "ci", ""),
                    new Column("ssl_vpn_status", 101073, 101181, FieldIds.FieldType.INT64, false, "", "ssl_vpn_status", "n/a", ""),
                    new Column("csc_institution_code", 101074, 101182, FieldIds.FieldType.STRING, false, "", "csc_institution_code", "ci", ""),
                    new Column("sdwan_policy_id", 101075, 101183, FieldIds.FieldType.INT64, false, "", "sdwan_policy_id", "n/a", ""),
                    new Column("sdwan_policy_interface", 101076, 101184, FieldIds.FieldType.STRING, false, "", "sdwan_policy_interface", "ci", ""),
                    new Column("detect_information", 101077, 101185, FieldIds.FieldType.INT64, false, "", "detect_information", "n/a", ""),
                    new Column("ddos_policy_id", 101078, 101186, FieldIds.FieldType.INT64, false, "", "ddos_policy_id", "n/a", ""),
                    new Column("ddos_policy_name", 101079, 101187, FieldIds.FieldType.STRING, false, "", "ddos_policy_name", "ci", ""),
                    new Column("ddos_filter_name", 101080, 101188, FieldIds.FieldType.STRING, false, "", "ddos_filter_name", "ci", ""),
                    new Column("profile_name", 101081, 101189, FieldIds.FieldType.STRING, false, "", "profile_name", "ci", ""),
                    new Column("signature_id", 101082, 101190, FieldIds.FieldType.INT64, false, "", "dev.signature_id", "n/a", ""),
                    new Column("signature_name", 101083, 101191, FieldIds.FieldType.STRING, false, "", "signature_name", "ci", ""),
                    new Column("description", 101084, 101192, FieldIds.FieldType.STRING, false, "", "description", "ci", ""),
                    new Column("reason", 101085, 101193, FieldIds.FieldType.INT64, false, "", "reason", "n/a", ""),
                    new Column("sub_reason", 101086, 101194, FieldIds.FieldType.INT64, false, "", "sub_reason", "n/a", ""),
                    new Column("block_reason", 101087, 101195, FieldIds.FieldType.INT64, false, "", "block_reason", "n/a", ""),
                    new Column("profile_id", 101088, 101196, FieldIds.FieldType.INT64, false, "", "profile_id", "n/a", ""),
                    new Column("application_id", 101089, 101197, FieldIds.FieldType.INT64, false, "", "application_id", "n/a", ""),
                    new Column("user_obj_id", 101090, 101198, FieldIds.FieldType.INT64, false, "", "user_obj_id", "n/a", ""),
                    new Column("source_domain_id", 101091, 101199, FieldIds.FieldType.INT64, false, "", "source_domain_id", "n/a", ""),
                    new Column("destination_domain_id", 101092, 101200, FieldIds.FieldType.INT64, false, "", "destination_domain_id", "n/a", ""),
                    new Column("source_geo_ip_id", 101093, 101201, FieldIds.FieldType.INT64, false, "", "source_geo_ip_id", "n/a", ""),
                    new Column("destination_geo_ip_id", 101094, 101202, FieldIds.FieldType.INT64, false, "", "destination_geo_ip_id", "n/a", ""),
                    new Column("ddos_filter_id", 101095, 101203, FieldIds.FieldType.INT64, false, "", "ddos_filter_id", "n/a", ""),
                    new Column("source_cloud_id", 101096, 101204, FieldIds.FieldType.INT64, false, "", "source_cloud_id", "n/a", ""),
                    new Column("destination_cloud_id", 101097, 101205, FieldIds.FieldType.INT64, false, "", "destination_cloud_id", "n/a", ""),
                    new Column("pol_reverse", 101098, 101206, FieldIds.FieldType.INT64, false, "", "pol_reverse", "n/a", ""),
                    new Column("applog_id", 101099, 101207, FieldIds.FieldType.INT64, false, "", "applog_id", "n/a", ""),
                    new Column("ssl_pol_id", 101100, 101208, FieldIds.FieldType.INT64, false, "", "ssl_pol_id", "n/a", ""),
                    new Column("institution_code", 101101, 101209, FieldIds.FieldType.STRING, false, "", "institution_code", "ci", ""),
                    new Column("source_country_type", 101102, 101210, FieldIds.FieldType.INT64, false, "", "source_country_type", "n/a", ""),
                    new Column("destination_country_type", 101103, 101211, FieldIds.FieldType.INT64, false, "", "destination_country_type", "n/a", ""),
                    new Column("source_external_feed", 101104, 101212, FieldIds.FieldType.STRING, false, "", "source_external_feed", "ci", ""),
                    new Column("destination_external_feed", 101105, 101213, FieldIds.FieldType.STRING, false, "", "destination_external_feed", "ci", ""),
                    new Column("source_external_feed_id", 101106, 101214, FieldIds.FieldType.INT64, false, "", "source_external_feed_id", "n/a", ""),
                    new Column("destination_external_feed_id", 101107, 101215, FieldIds.FieldType.INT64, false, "", "destination_external_feed_id", "n/a", "")
            )),
            Map.entry(Modules.MODULE_SECURITY_IPS, List.of(
                    new Column("timestamp", 102000, 102050, FieldIds.FieldType.INT64, true, "", "timestamp", "n/a", ""),
                    new Column("host_id", 102001, 102051, FieldIds.FieldType.STRING, false, "", "host_id", "ci", ""),
                    new Column("host_name", 102002, 102052, FieldIds.FieldType.STRING, false, "", "host_name", "ci", ""),
                    new Column("vs_uid", 102003, 102053, FieldIds.FieldType.INT64, false, "", "vs_uid", "n/a", ""),
                    new Column("vs_name", 102004, 102054, FieldIds.FieldType.STRING, false, "", "vs_name", "ci", ""),
                    new Column("module_flag", 102005, 102055, FieldIds.FieldType.INT64, true, "", "module_flag", "n/a", ""),
                    new Column("start_time", 102006, 102056, FieldIds.FieldType.INT64, false, "", "start_time", "n/a", ""),
                    new Column("end_time", 102007, 102057, FieldIds.FieldType.INT64, false, "", "end_time", "n/a", ""),
                    new Column("duration", 102008, 102058, FieldIds.FieldType.INT64, false, "", "duration", "n/a", ""),
                    new Column("action", 102009, 102059, FieldIds.FieldType.INT64, true, "", "dev.action", "n/a", ""),
                    new Column("policy_id", 102010, 102060, FieldIds.FieldType.INT64, false, "", "policy_id", "n/a", ""),
                    new Column("session_id", 102011, 102061, FieldIds.FieldType.INT64, true, "", "dev.session_id", "n/a", ""),
                    new Column("source_mac", 102012, 102062, FieldIds.FieldType.STRING, false, "", "source_mac", "ci", ""),
                    new Column("source_ip_country_code", 102013, 102063, FieldIds.FieldType.STRING, true, "", "source_ip_country_code", "ci", ""),
                    new Column("source_ip_address", 102014, 102064, FieldIds.FieldType.IP, true, "", "source_ip_address", "n/a", ""),
                    new Column("source_port", 102015, 102065, FieldIds.FieldType.INT64, true, "", "source_port", "n/a", ""),
                    new Column("destination_ip_country_code", 102016, 102066, FieldIds.FieldType.STRING, true, "", "destination_ip_country_code", "ci", ""),
                    new Column("destination_ip_address", 102017, 102067, FieldIds.FieldType.IP, true, "", "destination_ip_address", "n/a", ""),
                    new Column("destination_port", 102018, 102068, FieldIds.FieldType.INT64, true, "", "destination_port", "n/a", ""),
                    new Column("protocol", 102019, 102069, FieldIds.FieldType.INT64, true, "", "protocol", "n/a", ""),
                    new Column("service", 102020, 102070, FieldIds.FieldType.STRING, false, "", "dev.service", "ci", ""),
                    new Column("vlan_id", 102021, 102071, FieldIds.FieldType.INT64, false, "", "vlan_id", "n/a", ""),
                    new Column("tx_interface", 102022, 102072, FieldIds.FieldType.STRING, false, "", "tx_interface", "ci", ""),
                    new Column("rx_interface", 102023, 102073, FieldIds.FieldType.STRING, false, "", "rx_interface", "ci", ""),
                    new Column("detect_count", 102024, 102074, FieldIds.FieldType.INT64, true, "", "detect_count", "n/a", ""),
                    new Column("detect_bytes", 102025, 102075, FieldIds.FieldType.INT64, true, "", "dev.detect_bytes", "n/a", ""),
                    new Column("ethernet_protocol", 102026, 102076, FieldIds.FieldType.INT64, false, "", "ethernet_protocol", "n/a", ""),
                    new Column("packet_ownership", 102027, 102077, FieldIds.FieldType.INT64, false, "", "packet_ownership", "n/a", ""),
                    new Column("offset", 102028, 102078, FieldIds.FieldType.INT64, false, "", "offset", "n/a", ""),
                    new Column("pattern_size", 102029, 102079, FieldIds.FieldType.INT64, false, "", "pattern_size", "n/a", ""),
                    new Column("payload", 102030, 102080, FieldIds.FieldType.STRING, false, "", "payload", "ci", ""),
                    new Column("packet_frame_size", 102031, 102081, FieldIds.FieldType.INT64, false, "", "packet_frame_size", "n/a", ""),
                    new Column("header_size", 102032, 102082, FieldIds.FieldType.INT64, false, "", "header_size", "n/a", ""),
                    new Column("severity", 102033, 102083, FieldIds.FieldType.INT64, true, "", "dev.severity", "n/a", ""),
                    new Column("profile_id", 102034, 102084, FieldIds.FieldType.INT64, false, "", "profile_id", "n/a", ""),
                    new Column("profile_name", 102035, 102085, FieldIds.FieldType.STRING, true, "", "profile_name", "ci", ""),
                    new Column("signature_id", 102036, 102086, FieldIds.FieldType.INT64, true, "", "dev.signature_id", "n/a", ""),
                    new Column("signature_name", 102037, 102087, FieldIds.FieldType.STRING, true, "", "signature_name", "ci", ""),
                    new Column("category_id", 102038, 102088, FieldIds.FieldType.INT64, false, "", "category_id", "n/a", ""),
                    new Column("category_name", 102039, 102089, FieldIds.FieldType.STRING, true, "", "category_name", "ci", ""),
                    new Column("csc_institution_code", 102040, 102090, FieldIds.FieldType.STRING, false, "", "csc_institution_code", "ci", ""),
                    new Column("log_id", 102041, 102091, FieldIds.FieldType.INT64, false, "", "log_id", "n/a", ""),
                    new Column("ips_threat_id", 102042, 102092, FieldIds.FieldType.INT64, false, "", "ips_threat_id", "n/a", ""),
                    new Column("description", 102043, 102093, FieldIds.FieldType.STRING, false, "", "description", "ci", ""),
                    new Column("reason", 102044, 102094, FieldIds.FieldType.INT64, false, "", "reason", "n/a", ""),
                    new Column("sub_reason", 102045, 102095, FieldIds.FieldType.INT64, false, "", "sub_reason", "n/a", ""),
                    new Column("institution_code", 102046, 102096, FieldIds.FieldType.STRING, false, "", "institution_code", "ci", ""),
                    new Column("csc_institution_name", 102047, 102097, FieldIds.FieldType.STRING, false, "", "csc_institution_name", "ci", ""),
                    new Column("csc_equipment_code", 102048, 102098, FieldIds.FieldType.STRING, false, "", "csc_equipment_code", "ci", ""),
                    new Column("csc_equipment_ip", 102049, 102099, FieldIds.FieldType.IP, false, "", "csc_equipment_ip", "n/a", "")
            )),
            Map.entry(Modules.MODULE_DPXIPS, List.of(
                    new Column("version", 103000, 103054, FieldIds.FieldType.STRING, false, "", "version", "ci", ""),
                    new Column("encrypt", 103001, 103055, FieldIds.FieldType.STRING, false, "", "encrypt", "ci", ""),
                    new Column("type", 103002, 103056, FieldIds.FieldType.STRING, false, "", "type", "ci", ""),
                    new Column("count", 103003, 103057, FieldIds.FieldType.STRING, false, "", "count", "ci", ""),
                    new Column("id", 103004, 103058, FieldIds.FieldType.STRING, false, "", "id", "ci", ""),
                    new Column("module_id", 103005, 103059, FieldIds.FieldType.STRING, true, "", "dev.module_id", "ci", ""),
                    new Column("date", 103006, 103060, FieldIds.FieldType.STRING, true, "", "date", "ci", ""),
                    new Column("time", 103007, 103061, FieldIds.FieldType.STRING, true, "", "time", "ci", ""),
                    new Column("severity", 103008, 103062, FieldIds.FieldType.STRING, true, "", "dev.severity", "ci", ""),
                    new Column("proto", 103009, 103063, FieldIds.FieldType.STRING, true, "", "dev.proto", "ci", ""),
                    new Column("sip", 103010, 103064, FieldIds.FieldType.IP, true, "", "sip", "n/a", ""),
                    new Column("sport", 103011, 103065, FieldIds.FieldType.STRING, true, "", "sport", "ci", ""),
                    new Column("dip", 103012, 103066, FieldIds.FieldType.IP, true, "", "dip", "n/a", ""),
                    new Column("dport", 103013, 103067, FieldIds.FieldType.STRING, true, "", "dport", "ci", ""),
                    new Column("pkt_len", 103014, 103068, FieldIds.FieldType.STRING, false, "", "pkt_len", "ci", ""),
                    new Column("action", 103015, 103069, FieldIds.FieldType.STRING, true, "", "dev.action", "ci", ""),
                    new Column("user", 103016, 103070, FieldIds.FieldType.STRING, true, "", "dev.user", "ci", ""),
                    new Column("module_name", 103017, 103071, FieldIds.FieldType.STRING, false, "", "module_name", "ci", ""),
                    new Column("reason", 103018, 103072, FieldIds.FieldType.STRING, false, "", "reason", "ci", ""),
                    new Column("nif", 103019, 103073, FieldIds.FieldType.STRING, false, "", "nif", "ci", ""),
                    new Column("eth_proto", 103020, 103074, FieldIds.FieldType.STRING, false, "", "eth_proto", "ci", ""),
                    new Column("smac", 103021, 103075, FieldIds.FieldType.STRING, false, "", "smac", "ci", ""),
                    new Column("ruleid", 103022, 103076, FieldIds.FieldType.STRING, true, "", "ruleid", "ci", ""),
                    new Column("vlanid", 103023, 103077, FieldIds.FieldType.STRING, false, "", "vlanid", "ci", ""),
                    new Column("status", 103024, 103078, FieldIds.FieldType.STRING, false, "", "status", "ci", ""),
                    new Column("duration", 103025, 103079, FieldIds.FieldType.STRING, false, "", "duration", "ci", ""),
                    new Column("msg", 103026, 103080, FieldIds.FieldType.STRING, true, "", "msg", "ci", ""),
                    new Column("slice_seconds", 103027, 103081, FieldIds.FieldType.INT64, false, "", "slice_seconds", "n/a", ""),
                    new Column("threshold_packets", 103028, 103082, FieldIds.FieldType.INT64, false, "", "threshold_packets", "n/a", ""),
                    new Column("threshold_bytes", 103029, 103083, FieldIds.FieldType.STRING, false, "", "dev.threshold_bytes", "ci", ""),
                    new Column("attack_rate", 103030, 103084, FieldIds.FieldType.INT64, false, "", "attack_rate", "n/a", ""),
                    new Column("zone_name", 103031, 103085, FieldIds.FieldType.STRING, false, "", "zone_name", "ci", ""),
                    new Column("attack_id", 103032, 103086, FieldIds.FieldType.STRING, false, "", "dev.attack_id", "ci", ""),
                    new Column("direction", 103033, 103087, FieldIds.FieldType.STRING, true, "", "dev.direction", "ci", ""),
                    new Column("zone_type", 103034, 103088, FieldIds.FieldType.STRING, false, "", "zone_type", "ci", ""),
                    new Column("summary_type", 103035, 103089, FieldIds.FieldType.STRING, false, "", "summary_type", "ci", ""),
                    new Column("real_sip", 103036, 103090, FieldIds.FieldType.IP, false, "", "real_sip", "n/a", ""),
                    new Column("threshold_requests", 103037, 103091, FieldIds.FieldType.STRING, false, "", "threshold_requests", "ci", ""),
                    new Column("rx_traffic_info", 103038, 103092, FieldIds.FieldType.INT64, false, "", "rx_traffic_info", "n/a", ""),
                    new Column("parent_ruleid", 103039, 103093, FieldIds.FieldType.STRING, false, "", "parent_ruleid", "ci", ""),
                    new Column("offset", 103040, 103094, FieldIds.FieldType.STRING, false, "", "offset", "ci", ""),
                    new Column("pattern_size", 103041, 103095, FieldIds.FieldType.STRING, false, "", "pattern_size", "ci", ""),
                    new Column("payload", 103042, 103096, FieldIds.FieldType.STRING, false, "", "payload", "ci", ""),
                    new Column("method", 103043, 103097, FieldIds.FieldType.STRING, false, "", "method", "ci", ""),
                    new Column("host", 103044, 103098, FieldIds.FieldType.STRING, false, "", "host", "ci", ""),
                    new Column("path", 103045, 103099, FieldIds.FieldType.STRING, true, "", "path", "ci", ""),
                    new Column("user_agent", 103046, 103100, FieldIds.FieldType.STRING, false, "", "user_agent", "ci", ""),
                    new Column("referer", 103047, 103101, FieldIds.FieldType.STRING, false, "", "referer", "ci", ""),
                    new Column("hostname", 103048, 103102, FieldIds.FieldType.STRING, false, "", "hostname", "ci", ""),
                    new Column("log_seq", 103049, 103103, FieldIds.FieldType.STRING, false, "", "log_seq", "ci", ""),
                    new Column("millisec", 103050, 103104, FieldIds.FieldType.STRING, true, "", "millisec", "ci", ""),
                    new Column("src_country", 103051, 103105, FieldIds.FieldType.COUNTRY, true, "", "dev.src_country", "cs", "upper_ascii"),
                    new Column("dst_country", 103052, 103106, FieldIds.FieldType.COUNTRY, true, "", "dev.dst_country", "cs", "upper_ascii"),
                    new Column("filter_type", 103053, 103107, FieldIds.FieldType.STRING, false, "", "filter_type", "ci", "")
            )),
            Map.entry(Modules.MODULE_ATTACK_START, List.of(
                    new Column("version", 104000, 104014, FieldIds.FieldType.STRING, false, "", "version", "ci", ""),
                    new Column("encrypt", 104001, 104015, FieldIds.FieldType.STRING, false, "", "encrypt", "ci", ""),
                    new Column("type", 104002, 104016, FieldIds.FieldType.STRING, false, "", "type", "ci", ""),
                    new Column("count", 104003, 104017, FieldIds.FieldType.STRING, false, "", "count", "ci", ""),
                    new Column("id", 104004, 104018, FieldIds.FieldType.STRING, false, "", "id", "ci", ""),
                    new Column("module_id", 104005, 104019, FieldIds.FieldType.STRING, true, "", "dev.module_id", "ci", ""),
                    new Column("date", 104006, 104020, FieldIds.FieldType.STRING, true, "", "date", "ci", ""),
                    new Column("time", 104007, 104021, FieldIds.FieldType.STRING, true, "", "time", "ci", ""),
                    new Column("duration", 104008, 104022, FieldIds.FieldType.STRING, false, "", "duration", "ci", ""),
                    new Column("zone_name", 104009, 104023, FieldIds.FieldType.STRING, true, "", "zone_name", "ci", ""),
                    new Column("attack_id", 104010, 104024, FieldIds.FieldType.STRING, true, "", "dev.attack_id", "ci", ""),
                    new Column("zone_type", 104011, 104025, FieldIds.FieldType.STRING, false, "", "zone_type", "ci", ""),
                    new Column("summary_type", 104012, 104026, FieldIds.FieldType.STRING, false, "", "summary_type", "ci", ""),
                    new Column("hostname", 104013, 104027, FieldIds.FieldType.STRING, false, "", "hostname", "ci", "")
            )),
            Map.entry(Modules.MODULE_ATTACK_END, List.of(
                    new Column("version", 105000, 105014, FieldIds.FieldType.STRING, false, "", "version", "ci", ""),
                    new Column("encrypt", 105001, 105015, FieldIds.FieldType.STRING, false, "", "encrypt", "ci", ""),
                    new Column("type", 105002, 105016, FieldIds.FieldType.STRING, false, "", "type", "ci", ""),
                    new Column("count", 105003, 105017, FieldIds.FieldType.STRING, false, "", "count", "ci", ""),
                    new Column("id", 105004, 105018, FieldIds.FieldType.STRING, false, "", "id", "ci", ""),
                    new Column("module_id", 105005, 105019, FieldIds.FieldType.STRING, true, "", "dev.module_id", "ci", ""),
                    new Column("date", 105006, 105020, FieldIds.FieldType.STRING, true, "", "date", "ci", ""),
                    new Column("time", 105007, 105021, FieldIds.FieldType.STRING, true, "", "time", "ci", ""),
                    new Column("duration", 105008, 105022, FieldIds.FieldType.STRING, false, "", "duration", "ci", ""),
                    new Column("zone_name", 105009, 105023, FieldIds.FieldType.STRING, true, "", "zone_name", "ci", ""),
                    new Column("attack_id", 105010, 105024, FieldIds.FieldType.STRING, true, "", "dev.attack_id", "ci", ""),
                    new Column("zone_type", 105011, 105025, FieldIds.FieldType.STRING, false, "", "zone_type", "ci", ""),
                    new Column("summary_type", 105012, 105026, FieldIds.FieldType.STRING, false, "", "summary_type", "ci", ""),
                    new Column("hostname", 105013, 105027, FieldIds.FieldType.STRING, false, "", "hostname", "ci", "")
            )),
            Map.entry(Modules.MODULE_AIPS_EVENT, List.of(
                    new Column("leefversion", 109000, 109093, FieldIds.FieldType.STRING, false, "", "leefversion", "ci", ""),
                    new Column("vendor", 109001, 109094, FieldIds.FieldType.STRING, false, "", "vendor", "ci", ""),
                    new Column("product", 109002, 109095, FieldIds.FieldType.STRING, false, "", "product", "ci", ""),
                    new Column("version", 109003, 109096, FieldIds.FieldType.STRING, false, "", "version", "ci", ""),
                    new Column("eventid", 109004, 109097, FieldIds.FieldType.STRING, true, "", "eventid", "ci", ""),
                    new Column("delimiter", 109005, 109098, FieldIds.FieldType.STRING, false, "", "delimiter", "ci", ""),
                    new Column("device_id", 109006, 109099, FieldIds.FieldType.STRING, false, "", "dev.device_id", "ci", ""),
                    new Column("stime", 109007, 109100, FieldIds.FieldType.TIMESTAMP, true, "basic_iso_ms", "stime", "n/a", ""),
                    new Column("etime", 109008, 109101, FieldIds.FieldType.TIMESTAMP, false, "basic_iso_ms", "etime", "n/a", ""),
                    new Column("sid", 109009, 109102, FieldIds.FieldType.STRING, true, "", "sid", "ci", ""),
                    new Column("user_sid", 109010, 109103, FieldIds.FieldType.STRING, false, "", "user_sid", "ci", ""),
                    new Column("attackname", 109011, 109104, FieldIds.FieldType.STRING, true, "", "attackname", "ci", ""),
                    new Column("cateid", 109012, 109105, FieldIds.FieldType.STRING, true, "", "cateid", "ci", ""),
                    new Column("scateid", 109013, 109106, FieldIds.FieldType.STRING, false, "", "scateid", "ci", ""),
                    new Column("module", 109014, 109107, FieldIds.FieldType.STRING, false, "", "module", "ci", ""),
                    new Column("priority", 109015, 109108, FieldIds.FieldType.STRING, true, "", "priority", "ci", ""),
                    new Column("ether_type", 109016, 109109, FieldIds.FieldType.STRING, false, "", "ether_type", "ci", ""),
                    new Column("src_ip", 109017, 109110, FieldIds.FieldType.IP, true, "", "dev.src_ip", "n/a", ""),
                    new Column("src_country", 109018, 109111, FieldIds.FieldType.COUNTRY, true, "", "dev.src_country", "cs", "upper_ascii"),
                    new Column("src_mac", 109019, 109112, FieldIds.FieldType.STRING, false, "", "src_mac", "ci", ""),
                    new Column("dst_ip", 109020, 109113, FieldIds.FieldType.IP, true, "", "dev.dst_ip", "n/a", ""),
                    new Column("dst_country", 109021, 109114, FieldIds.FieldType.COUNTRY, true, "", "dev.dst_country", "cs", "upper_ascii"),
                    new Column("src_service", 109022, 109115, FieldIds.FieldType.STRING, false, "", "src_service", "ci", ""),
                    new Column("dst_service", 109023, 109116, FieldIds.FieldType.STRING, false, "", "dst_service", "ci", ""),
                    new Column("src_port", 109024, 109117, FieldIds.FieldType.STRING, true, "", "dev.src_port", "ci", ""),
                    new Column("dst_port", 109025, 109118, FieldIds.FieldType.STRING, true, "", "dev.dst_port", "ci", ""),
                    new Column("proto", 109026, 109119, FieldIds.FieldType.STRING, true, "", "dev.proto", "ci", ""),
                    new Column("attack_try_cnt", 109027, 109120, FieldIds.FieldType.INT64, false, "", "attack_try_cnt", "n/a", ""),
                    new Column("detect_pkts", 109028, 109121, FieldIds.FieldType.INT64, true, "", "dev.detect_pkts", "n/a", ""),
                    new Column("detect_bytes", 109029, 109122, FieldIds.FieldType.INT64, true, "", "dev.detect_bytes", "n/a", ""),
                    new Column("block", 109030, 109123, FieldIds.FieldType.STRING, true, "", "block", "ci", ""),
                    new Column("block_action", 109031, 109124, FieldIds.FieldType.STRING, false, "", "block_action", "ci", ""),
                    new Column("block_time", 109032, 109125, FieldIds.FieldType.INT64, false, "", "block_time", "n/a", ""),
                    new Column("reaction", 109033, 109126, FieldIds.FieldType.STRING, false, "", "reaction", "ci", ""),
                    new Column("szone", 109034, 109127, FieldIds.FieldType.STRING, false, "", "szone", "ci", ""),
                    new Column("szone_group", 109035, 109128, FieldIds.FieldType.STRING, false, "", "szone_group", "ci", ""),
                    new Column("szone_id", 109036, 109129, FieldIds.FieldType.STRING, false, "", "szone_id", "ci", ""),
                    new Column("interface", 109037, 109130, FieldIds.FieldType.STRING, false, "", "interface", "ci", ""),
                    new Column("segment", 109038, 109131, FieldIds.FieldType.STRING, false, "", "segment", "ci", ""),
                    new Column("sessionid", 109039, 109132, FieldIds.FieldType.STRING, true, "", "sessionid", "ci", ""),
                    new Column("pktid", 109040, 109133, FieldIds.FieldType.STRING, false, "", "pktid", "ci", ""),
                    new Column("detour", 109041, 109134, FieldIds.FieldType.STRING, false, "", "detour", "ci", ""),
                    new Column("ssl_decrypt", 109042, 109135, FieldIds.FieldType.STRING, false, "", "ssl_decrypt", "ci", ""),
                    new Column("pkt_dir", 109043, 109136, FieldIds.FieldType.STRING, false, "", "pkt_dir", "ci", ""),
                    new Column("session_dir", 109044, 109137, FieldIds.FieldType.STRING, false, "", "session_dir", "ci", ""),
                    new Column("logcompress", 109045, 109138, FieldIds.FieldType.STRING, false, "", "logcompress", "ci", ""),
                    new Column("payload", 109046, 109139, FieldIds.FieldType.STRING, false, "", "payload", "ci", ""),
                    new Column("v_data", 109047, 109140, FieldIds.FieldType.STRING, false, "", "v_data", "ci", ""),
                    new Column("max_latency", 109048, 109141, FieldIds.FieldType.DOUBLE, false, "", "max_latency", "n/a", ""),
                    new Column("avg_latency", 109049, 109142, FieldIds.FieldType.DOUBLE, false, "", "avg_latency", "n/a", ""),
                    new Column("oversig_hits", 109050, 109143, FieldIds.FieldType.INT64, false, "", "oversig_hits", "n/a", ""),
                    new Column("oversig_detects", 109051, 109144, FieldIds.FieldType.INT64, false, "", "oversig_detects", "n/a", ""),
                    new Column("oversig_rate", 109052, 109145, FieldIds.FieldType.DOUBLE, false, "", "oversig_rate", "n/a", ""),
                    new Column("offset", 109053, 109146, FieldIds.FieldType.STRING, false, "", "offset", "ci", ""),
                    new Column("patternsize", 109054, 109147, FieldIds.FieldType.STRING, false, "", "patternsize", "ci", ""),
                    new Column("host_name", 109055, 109148, FieldIds.FieldType.STRING, false, "", "host_name", "ci", ""),
                    new Column("host_alias", 109056, 109149, FieldIds.FieldType.STRING, false, "", "host_alias", "ci", ""),
                    new Column("file_name", 109057, 109150, FieldIds.FieldType.STRING, false, "", "file_name", "ci", ""),
                    new Column("file_size", 109058, 109151, FieldIds.FieldType.STRING, false, "", "file_size", "ci", ""),
                    new Column("file_content", 109059, 109152, FieldIds.FieldType.STRING, false, "", "file_content", "ci", ""),
                    new Column("vulnerability_id", 109060, 109153, FieldIds.FieldType.STRING, false, "", "vulnerability_id", "ci", ""),
                    new Column("suser_id", 109061, 109154, FieldIds.FieldType.STRING, true, "", "suser_id", "ci", ""),
                    new Column("suser_name", 109062, 109155, FieldIds.FieldType.STRING, false, "", "suser_name", "ci", ""),
                    new Column("suser_team", 109063, 109156, FieldIds.FieldType.STRING, false, "", "suser_team", "ci", ""),
                    new Column("duser_id", 109064, 109157, FieldIds.FieldType.STRING, false, "", "duser_id", "ci", ""),
                    new Column("duser_name", 109065, 109158, FieldIds.FieldType.STRING, false, "", "duser_name", "ci", ""),
                    new Column("duser_team", 109066, 109159, FieldIds.FieldType.STRING, false, "", "duser_team", "ci", ""),
                    new Column("src_asset_os", 109067, 109160, FieldIds.FieldType.STRING, false, "", "src_asset_os", "ci", ""),
                    new Column("src_asset_app", 109068, 109161, FieldIds.FieldType.STRING, false, "", "src_asset_app", "ci", ""),
                    new Column("dst_asset_os", 109069, 109162, FieldIds.FieldType.STRING, false, "", "dst_asset_os", "ci", ""),
                    new Column("dst_asset_app", 109070, 109163, FieldIds.FieldType.STRING, false, "", "dst_asset_app", "ci", ""),
                    new Column("icmp_type", 109071, 109164, FieldIds.FieldType.STRING, false, "", "icmp_type", "ci", ""),
                    new Column("icmp_code", 109072, 109165, FieldIds.FieldType.STRING, false, "", "icmp_code", "ci", ""),
                    new Column("origin_filename", 109073, 109166, FieldIds.FieldType.STRING, false, "", "origin_filename", "ci", ""),
                    new Column("file_reference", 109074, 109167, FieldIds.FieldType.STRING, false, "", "file_reference", "ci", ""),
                    new Column("src_tep", 109075, 109168, FieldIds.FieldType.STRING, false, "", "src_tep", "ci", ""),
                    new Column("dst_tep", 109076, 109169, FieldIds.FieldType.STRING, false, "", "dst_tep", "ci", ""),
                    new Column("cve", 109077, 109170, FieldIds.FieldType.STRING, false, "", "cve", "ci", ""),
                    new Column("http_code", 109078, 109171, FieldIds.FieldType.STRING, false, "", "http_code", "ci", ""),
                    new Column("virtual_id", 109079, 109172, FieldIds.FieldType.STRING, false, "", "virtual_id", "ci", ""),
                    new Column("localstime", 109080, 109173, FieldIds.FieldType.TIMESTAMP, false, "basic_iso_ms", "localstime", "n/a", ""),
                    new Column("localetime", 109081, 109174, FieldIds.FieldType.TIMESTAMP, false, "basic_iso_ms", "localetime", "n/a", ""),
                    new Column("http_ver", 109082, 109175, FieldIds.FieldType.STRING, false, "", "http_ver", "ci", ""),
                    new Column("inner_sport", 109083, 109176, FieldIds.FieldType.STRING, false, "", "inner_sport", "ci", ""),
                    new Column("inner_dport", 109084, 109177, FieldIds.FieldType.STRING, false, "", "inner_dport", "ci", ""),
                    new Column("inner_proto", 109085, 109178, FieldIds.FieldType.STRING, false, "", "inner_proto", "ci", ""),
                    new Column("reassembled", 109086, 109179, FieldIds.FieldType.STRING, false, "", "reassembled", "ci", ""),
                    new Column("reassembled_offset", 109087, 109180, FieldIds.FieldType.STRING, false, "", "reassembled_offset", "ci", ""),
                    new Column("reassembled_patternsize", 109088, 109181, FieldIds.FieldType.STRING, false, "", "reassembled_patternsize", "ci", ""),
                    new Column("cwe", 109089, 109182, FieldIds.FieldType.INT64_LIST, false, "", "cwe", "n/a", ""),
                    new Column("capec", 109090, 109183, FieldIds.FieldType.INT64_LIST, false, "", "capec", "n/a", ""),
                    new Column("mitre_attack", 109091, 109184, FieldIds.FieldType.STRING_LIST, false, "", "mitre_attack", "ci", ""),
                    new Column("kill_chain", 109092, 109185, FieldIds.FieldType.STRING, false, "", "kill_chain", "ci", "")
            ))
    );

    private Parsers() {
    }

    /**
     * 모듈의 칸 표. 칸 번호(CSV 자리)가 리스트 인덱스다.
     *
     * @return PoC 범위 밖의 module_id면 빈 목록
     */
    public static List<Column> columnsOf(int moduleId) {
        return COLUMNS_BY_MODULE.getOrDefault(moduleId, List.of());
    }
}
