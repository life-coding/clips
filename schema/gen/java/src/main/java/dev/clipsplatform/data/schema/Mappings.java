// 이 파일은 생성물이다. 손으로 고치지 않는다.
// 생성: ./gradlew :schema:generator:generate  (입력: schema/의 선언형 콘텐츠)
// 관련 문서: schema/README.md, ADR-0009(장비 중립성), spec/journal/record.proto
package dev.clipsplatform.data.schema;

import java.util.List;
import java.util.Map;

/**
 * 정규화 매핑 표 (작업 A4). 원천은 schema/model/mappings/&lt;모듈&gt;.json이고, 변환 종류와 실패 규칙은
 * schema/model/transforms.json이 소유한다. 엔진은 이 표만 보고 공통·카테고리 필드를 채운다 — 칸은 이름이
 * 아니라 칸 번호({@link Parsers#columnsOf(int)}의 인덱스)로, 대상은 field_id로 미리 풀어 두었다.
 *
 * <p>실패 규칙(on_invalid·on_unknown = keep_raw): 변환이 안 되거나 사전에 없는 코드면 대상 필드를 비우고,
 * 실패한 칸의 원래 문자열을 같은 자리의 {@link Mapping#rawFieldIds()}로 담고 FLAG_PARSE_PARTIAL을 세운다.
 * 칸이 비어 있으면 실패가 아니라 대상을 비울 뿐이다. 자세한 실행 규칙은 schema/README.md §11.
 *
 * <p>Go 생성물(schemagen.ModuleMappings)과 같은 내용이다.
 *
 * <p>스레드 안전: 전부 불변이다.
 */
public final class Mappings {

    /** 변환 종류. 닫힌 목록이다 — 장비가 늘어도 늘지 않는다 (ADR-0009 §1). */
    public enum Transform {
        /** from[0]을 대상 타입으로 바꿔 담는다. */
        COPY,
        /** constInt 또는 constString을 담는다. */
        CONST,
        /** from[0]을 사전 dict로 바꿔 담는다({@link Dicts#byName(String)}). */
        DICT,
        /** from을 timeFormat으로 읽어 epoch 마이크로초(UTC)로 담는다. */
        TIME,
        /** from의 정수 칸을 더한다. 빈 칸은 건너뛴다. */
        SUM
    }

    /** time 변환의 입력 형식. */
    public enum TimeFormat {
        /** time 변환이 아니다. */
        NONE,
        /** 10자리 epoch 초. */
        EPOCH_S,
        /** 13자리 epoch 밀리초. */
        EPOCH_MS,
        /** from[0] 'YYYYMMDD' + from[1] 'HH:MM:SS' (+ from[2] 밀리초). */
        YYYYMMDD_HHMMSS,
        /** 'YYYYMMDDThhmmss.SSS'. */
        BASIC_ISO_MS
    }

    /**
     * 매핑 한 줄.
     *
     * @param target      대상 공통·카테고리 필드의 field_id
     * @param targetName  진단용. 데이터 경로에서 쓰지 않는다
     * @param targetType  대상의 표준 타입. copy·dict 결과를 이 타입으로 바꾼다
     * @param inHeader    true면 JournalRecord 헤더 칸이다(event_time → event_time_us). Field로 담지 않는다
     * @param from        원천 칸 번호. {@link Parsers#columnsOf(int)}의 인덱스다
     * @param rawFieldIds from과 같은 자리. 그 칸에서 변환이 실패하면 원래 값을 담을 raw.&lt;칸&gt; field_id
     * @param constInt    CONST이고 대상이 정수·시각일 때의 값. bool이면 1(true)·0(false)
     * @param constString CONST이고 대상이 문자열일 때의 값
     * @param dict        DICT의 사전 이름
     * @param timezone    TIME의 타임존. 비어 있지 않다(파서 기본값으로 채웠다)
     */
    public record Mapping(
            int target,
            String targetName,
            FieldIds.FieldType targetType,
            boolean inHeader,
            Transform transform,
            List<Integer> from,
            List<Integer> rawFieldIds,
            long constInt,
            String constString,
            String dict,
            TimeFormat timeFormat,
            String timezone) {

        // 표는 생성 시점에 정해지고 바뀌지 않는다. 방어적 복사로 불변을
        // 구조로 보장한다 (docs/coding-rules.md §4 Java).
        public Mapping {
            from = List.copyOf(from);
            rawFieldIds = List.copyOf(rawFieldIds);
        }
    }

    private static final Map<Integer, List<Mapping>> MAPPINGS_BY_MODULE = Map.ofEntries(
            Map.entry(Modules.MODULE_TRAFFIC_ALLOW, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(100117), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(9, "action", FieldIds.FieldType.STRING, false, Transform.CONST, List.of(), List.of(), 0L, "allow", "", TimeFormat.NONE, ""),
                    new Mapping(11, "src_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(22), List.of(100139), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(12, "src_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(27), List.of(100144), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(13, "src_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(21), List.of(100138), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(14, "dst_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(35), List.of(100152), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(15, "dst_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(39), List.of(100156), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(16, "dst_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(34), List.of(100151), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(17, "proto", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(43), List.of(100160), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(18, "user", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(25), List.of(100142), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(19, "rule", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(13), List.of(100130), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(20, "bytes", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(48), List.of(100165), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(21, "pkts", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(47), List.of(100164), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(22, "session_id", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(14), List.of(100131), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(30, "src_mac", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(20), List.of(100137), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(31, "dst_mac", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(33), List.of(100150), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 4001L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 4L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 6L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 400106L, "", "", TimeFormat.NONE, ""),
                    new Mapping(28, "action_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(29, "disposition_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1000, "policy", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(13), List.of(100130), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1001, "src_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(18), List.of(100135), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1002, "dst_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(31), List.of(100148), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1003, "src_iface", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(19), List.of(100136), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1004, "dst_iface", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(32), List.of(100149), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1005, "nat_type", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(17), List.of(100134), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1006, "nat_src_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(29), List.of(100146), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1007, "nat_src_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(30), List.of(100147), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1008, "nat_dst_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(41), List.of(100158), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1009, "nat_dst_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(42), List.of(100159), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1010, "app", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(45), List.of(100162), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1011, "service", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(44), List.of(100161), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1012, "session_state", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(10), List.of(100127), 0L, "", "xtg_fw_session", TimeFormat.NONE, ""),
                    new Mapping(1013, "duration_s", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(8), List.of(100125), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1014, "tx_bytes", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(59), List.of(100176), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1015, "rx_bytes", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(60), List.of(100177), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1016, "tx_pkts", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(57), List.of(100174), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1017, "rx_pkts", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(58), List.of(100175), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1018, "src_hostname", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(26), List.of(100143), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1019, "dst_hostname", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(38), List.of(100155), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1020, "tcp_flag_history", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(69), List.of(100186), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_TRAFFIC_DENY, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(101108), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(9, "action", FieldIds.FieldType.STRING, false, Transform.CONST, List.of(), List.of(), 0L, "deny", "", TimeFormat.NONE, ""),
                    new Mapping(11, "src_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(21), List.of(101129), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(12, "src_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(26), List.of(101134), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(13, "src_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(20), List.of(101128), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(14, "dst_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(34), List.of(101142), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(15, "dst_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(38), List.of(101146), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(16, "dst_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(33), List.of(101141), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(17, "proto", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(42), List.of(101150), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(18, "user", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(24), List.of(101132), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(19, "rule", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(12), List.of(101120), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(20, "bytes", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(47), List.of(101155), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(21, "pkts", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(46), List.of(101154), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(22, "session_id", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(13), List.of(101121), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(30, "src_mac", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(19), List.of(101127), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(31, "dst_mac", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(32), List.of(101140), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 4001L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 4L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 6L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 400106L, "", "", TimeFormat.NONE, ""),
                    new Mapping(28, "action_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2L, "", "", TimeFormat.NONE, ""),
                    new Mapping(29, "disposition_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1000, "policy", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(12), List.of(101120), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1001, "src_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(17), List.of(101125), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1002, "dst_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(30), List.of(101138), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1003, "src_iface", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(18), List.of(101126), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1004, "dst_iface", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(31), List.of(101139), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1005, "nat_type", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(16), List.of(101124), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1006, "nat_src_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(28), List.of(101136), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1007, "nat_src_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(29), List.of(101137), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1008, "nat_dst_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(40), List.of(101148), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1009, "nat_dst_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(41), List.of(101149), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1010, "app", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(44), List.of(101152), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1011, "service", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(43), List.of(101151), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1012, "session_state", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(9), List.of(101117), 0L, "", "xtg_fw_session", TimeFormat.NONE, ""),
                    new Mapping(1013, "duration_s", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(8), List.of(101116), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1014, "tx_bytes", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(58), List.of(101166), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1015, "rx_bytes", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(59), List.of(101167), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1016, "tx_pkts", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(56), List.of(101164), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1017, "rx_pkts", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(57), List.of(101165), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1018, "src_hostname", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(25), List.of(101133), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1019, "dst_hostname", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(37), List.of(101145), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1020, "tcp_flag_history", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(68), List.of(101176), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_SECURITY_IPS, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(102050), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(9, "action", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(9), List.of(102059), 0L, "", "xtg_ips_action", TimeFormat.NONE, ""),
                    new Mapping(10, "severity", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(33), List.of(102083), 0L, "", "sev_desc5", TimeFormat.NONE, ""),
                    new Mapping(11, "src_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(14), List.of(102064), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(12, "src_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(15), List.of(102065), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(13, "src_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(13), List.of(102063), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(14, "dst_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(17), List.of(102067), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(15, "dst_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(18), List.of(102068), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(16, "dst_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(16), List.of(102066), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(17, "proto", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(19), List.of(102069), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(19, "rule", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(37), List.of(102087), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(22, "session_id", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(11), List.of(102061), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(30, "src_mac", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(12), List.of(102062), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2004L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 200401L, "", "", TimeFormat.NONE, ""),
                    new Mapping(28, "action_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(9), List.of(102059), 0L, "", "xtg_ips_action.action_id", TimeFormat.NONE, ""),
                    new Mapping(29, "disposition_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(9), List.of(102059), 0L, "", "xtg_ips_action.disposition_id", TimeFormat.NONE, ""),
                    new Mapping(2000, "signature", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(37), List.of(102087), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2001, "signature_id", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(36), List.of(102086), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2002, "threat_category", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(39), List.of(102089), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2004, "profile", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(35), List.of(102085), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2005, "detect_pkts", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(24), List.of(102074), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2006, "detect_bytes", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(25), List.of(102075), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_DPXIPS, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7, 50), List.of(103060, 103061, 103104), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(9, "action", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(15), List.of(103069), 0L, "", "dpx_action", TimeFormat.NONE, ""),
                    new Mapping(10, "severity", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(8), List.of(103062), 0L, "", "sev_desc5", TimeFormat.NONE, ""),
                    new Mapping(11, "src_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(10), List.of(103064), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(12, "src_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(11), List.of(103065), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(13, "src_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(51), List.of(103105), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(14, "dst_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(12), List.of(103066), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(15, "dst_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(13), List.of(103067), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(16, "dst_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(52), List.of(103106), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(17, "proto", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(9), List.of(103063), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(18, "user", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(16), List.of(103070), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(19, "rule", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(22), List.of(103076), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(30, "src_mac", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(21), List.of(103075), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2004L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 200401L, "", "", TimeFormat.NONE, ""),
                    new Mapping(28, "action_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(15), List.of(103069), 0L, "", "dpx_action.action_id", TimeFormat.NONE, ""),
                    new Mapping(29, "disposition_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(15), List.of(103069), 0L, "", "dpx_action.disposition_id", TimeFormat.NONE, ""),
                    new Mapping(2000, "signature", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(26), List.of(103080), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2003, "direction", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(33), List.of(103087), 0L, "", "dpx_direction", TimeFormat.NONE, ""),
                    new Mapping(2007, "url", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(45), List.of(103099), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2008, "threat_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(31), List.of(103085), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2009, "threat_attack_id", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(32), List.of(103086), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2010, "threat_rate", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(30), List.of(103084), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_ATTACK_START, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7), List.of(104020, 104021), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2004L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 200401L, "", "", TimeFormat.NONE, ""),
                    new Mapping(3000, "attack_id", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(10), List.of(104024), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(3001, "attack_phase", FieldIds.FieldType.STRING, false, Transform.CONST, List.of(), List.of(), 0L, "start", "", TimeFormat.NONE, ""),
                    new Mapping(3002, "zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(9), List.of(104023), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(3006, "attack_duration_ms", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(8), List.of(104022), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(3007, "attack_ip_version", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(11), List.of(104025), 0L, "", "dpx_attack_zone_type", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_ATTACK_END, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7), List.of(105020, 105021), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2004L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 3L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 200403L, "", "", TimeFormat.NONE, ""),
                    new Mapping(3000, "attack_id", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(10), List.of(105024), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(3001, "attack_phase", FieldIds.FieldType.STRING, false, Transform.CONST, List.of(), List.of(), 0L, "end", "", TimeFormat.NONE, ""),
                    new Mapping(3002, "zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(9), List.of(105023), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(3006, "attack_duration_ms", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(8), List.of(105022), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(3007, "attack_ip_version", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(11), List.of(105025), 0L, "", "dpx_attack_zone_type", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_AIPS_EVENT, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(7), List.of(109100), 0L, "", "", TimeFormat.BASIC_ISO_MS, "UTC"),
                    new Mapping(9, "action", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(30), List.of(109123), 0L, "", "aips_block", TimeFormat.NONE, ""),
                    new Mapping(10, "severity", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(15), List.of(109108), 0L, "", "aips_priority", TimeFormat.NONE, ""),
                    new Mapping(11, "src_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(17), List.of(109110), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(12, "src_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(24), List.of(109117), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(13, "src_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(18), List.of(109111), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(14, "dst_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(20), List.of(109113), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(15, "dst_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(25), List.of(109118), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(16, "dst_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(21), List.of(109114), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(17, "proto", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(26), List.of(109119), 0L, "", "proto_labels", TimeFormat.NONE, ""),
                    new Mapping(18, "user", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(61), List.of(109154), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(19, "rule", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(11), List.of(109104), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(22, "session_id", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(39), List.of(109132), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(30, "src_mac", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(19), List.of(109112), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2004L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 200401L, "", "", TimeFormat.NONE, ""),
                    new Mapping(28, "action_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(30), List.of(109123), 0L, "", "aips_block.action_id", TimeFormat.NONE, ""),
                    new Mapping(29, "disposition_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(30), List.of(109123), 0L, "", "aips_block.disposition_id", TimeFormat.NONE, ""),
                    new Mapping(2000, "signature", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(11), List.of(109104), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2001, "signature_id", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(9), List.of(109102), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2002, "threat_category", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(12), List.of(109105), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2003, "direction", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(43), List.of(109136), 0L, "", "aips_pkt_dir", TimeFormat.NONE, ""),
                    new Mapping(2005, "detect_pkts", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(28), List.of(109121), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2006, "detect_bytes", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(29), List.of(109122), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2008, "threat_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(34), List.of(109127), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2011, "cve_uid", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(77), List.of(109170), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2012, "finding_kill_chain_phase", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(92), List.of(109185), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2013, "threat_try_count", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(27), List.of(109120), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2014, "threat_vuln_id", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(60), List.of(109153), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2015, "src_os_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(67), List.of(109160), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2016, "dst_os_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(69), List.of(109162), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2017, "src_browser", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(68), List.of(109161), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2018, "dst_browser", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(70), List.of(109163), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2019, "src_user_full_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(62), List.of(109155), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2020, "src_user_ou_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(63), List.of(109156), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2021, "dst_user_uid", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(64), List.of(109157), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2022, "dst_user_full_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(65), List.of(109158), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2023, "dst_user_ou_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(66), List.of(109159), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_BRIDGEPORT, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7), List.of(110093, 110094), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7004, "interface_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(9), List.of(110096), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7005, "stat_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(8), List.of(110095), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7008, "interval_ms", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(11), List.of(110098), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.DICT, List.of(85), List.of(110172), 0L, "", "summary_flag", TimeFormat.NONE, ""),
                    new Mapping(7013, "stat_ip_version", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(84), List.of(110171), 0L, "", "dpx_zone_type", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_PHYSICALPORT, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7), List.of(111035, 111036), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7004, "interface_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(9), List.of(111038), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7005, "stat_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(8), List.of(111037), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7008, "interval_ms", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(12), List.of(111041), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.DICT, List.of(24), List.of(111053), 0L, "", "summary_flag", TimeFormat.NONE, ""),
                    new Mapping(7013, "stat_ip_version", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(23), List.of(111052), 0L, "", "dpx_zone_type", TimeFormat.NONE, ""),
                    new Mapping(7014, "link_speed_mbps", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(26), List.of(111055), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_DPXSTATUS, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7), List.of(112044, 112045), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7000, "cpu_usage", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(9), List.of(112047), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7001, "memory_usage", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(10), List.of(112048), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7002, "disk_usage", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(11), List.of(112049), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7003, "session_count", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(12), List.of(112050), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.CONST, List.of(), List.of(), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_NMS_PERFORMANCE_DATA, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7), List.of(113023, 113024), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7000, "cpu_usage", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(12), List.of(113029), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7001, "memory_usage", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(14), List.of(113031), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7002, "disk_usage", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(16), List.of(113033), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.CONST, List.of(), List.of(), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7010, "cpu_usage_max", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(11), List.of(113028), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7011, "memory_usage_max", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(13), List.of(113030), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7012, "disk_usage_max", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(15), List.of(113032), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_STAT_INTERFACE, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(114055), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7004, "interface_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(6), List.of(114061), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.CONST, List.of(), List.of(), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7005, "stat_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(7), List.of(114062), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_STAT_ALLOW_DENY_TRAFFIC, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(115011), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7003, "session_count", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(10), List.of(115021), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.CONST, List.of(), List.of(), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_STAT_SYSTEM, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(116015), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7000, "cpu_usage", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(6), List.of(116021), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7001, "memory_usage", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(7), List.of(116022), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7002, "disk_usage", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(8), List.of(116023), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7003, "session_count", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(9), List.of(116024), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.CONST, List.of(), List.of(), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_AIPS_INTERFACE, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(7), List.of(117044), 0L, "", "", TimeFormat.BASIC_ISO_MS, "UTC"),
                    new Mapping(17, "proto", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(9), List.of(117046), 0L, "", "proto_labels", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7004, "interface_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(8), List.of(117045), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.CONST, List.of(), List.of(), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_AIPS_SECURITYZONE, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(7), List.of(118037), 0L, "", "", TimeFormat.BASIC_ISO_MS, "UTC"),
                    new Mapping(17, "proto", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(11), List.of(118041), 0L, "", "proto_labels", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7005, "stat_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(9), List.of(118039), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7006, "stat_direction", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(8), List.of(118038), 0L, "", "aips_szone_pkt_dir", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.CONST, List.of(), List.of(), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_AIPS_SYSTEM_RESOURCE, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(7), List.of(119086), 0L, "", "", TimeFormat.BASIC_ISO_MS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7000, "cpu_usage", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(19), List.of(119098), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7001, "memory_usage", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(22), List.of(119101), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7002, "disk_usage", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(25), List.of(119104), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.CONST, List.of(), List.of(), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_TRAFFIC_BLACKLIST, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(120077), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(9, "action", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(54), List.of(120131), 0L, "", "xtg_blacklist_action", TimeFormat.NONE, ""),
                    new Mapping(11, "src_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(17), List.of(120094), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(12, "src_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(21), List.of(120098), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(13, "src_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(16), List.of(120093), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(14, "dst_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(26), List.of(120103), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(15, "dst_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(29), List.of(120106), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(16, "dst_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(25), List.of(120102), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(17, "proto", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(30), List.of(120107), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(18, "user", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(20), List.of(120097), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(20, "bytes", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(33), List.of(120110), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(21, "pkts", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(32), List.of(120109), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(19, "rule", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(57), List.of(120134), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(22, "session_id", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(11), List.of(120088), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(30, "src_mac", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(15), List.of(120092), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(31, "dst_mac", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(24), List.of(120101), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(32, "threat_intel_type", FieldIds.FieldType.STRING, false, Transform.CONST, List.of(), List.of(), 0L, "blacklist", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 4001L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 4L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 6L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 400106L, "", "", TimeFormat.NONE, ""),
                    new Mapping(28, "action_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(54), List.of(120131), 0L, "", "xtg_blacklist_action.action_id", TimeFormat.NONE, ""),
                    new Mapping(29, "disposition_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(54), List.of(120131), 0L, "", "xtg_blacklist_action.disposition_id", TimeFormat.NONE, ""),
                    new Mapping(1001, "src_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(13), List.of(120090), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1002, "dst_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(22), List.of(120099), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1003, "src_iface", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(14), List.of(120091), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1004, "dst_iface", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(23), List.of(120100), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1005, "nat_type", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(64), List.of(120141), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1006, "nat_src_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(66), List.of(120143), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1007, "nat_src_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(67), List.of(120144), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1008, "nat_dst_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(69), List.of(120146), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1009, "nat_dst_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(70), List.of(120147), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1011, "service", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(31), List.of(120108), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1012, "session_state", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(9), List.of(120086), 0L, "", "xtg_fw_session", TimeFormat.NONE, ""),
                    new Mapping(1013, "duration_s", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(8), List.of(120085), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1014, "tx_bytes", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(44), List.of(120121), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1015, "rx_bytes", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(45), List.of(120122), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1016, "tx_pkts", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(42), List.of(120119), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1017, "rx_pkts", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(43), List.of(120120), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(1020, "tcp_flag_history", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(48), List.of(120125), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_SECURITY_CNC, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(121044), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(9, "action", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(9), List.of(121053), 0L, "", "xtg_content_action", TimeFormat.NONE, ""),
                    new Mapping(10, "severity", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(23), List.of(121067), 0L, "", "sev_desc5", TimeFormat.NONE, ""),
                    new Mapping(11, "src_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(16), List.of(121060), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(12, "src_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(17), List.of(121061), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(13, "src_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(15), List.of(121059), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(14, "dst_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(19), List.of(121063), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(15, "dst_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(20), List.of(121064), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(16, "dst_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(18), List.of(121062), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(17, "proto", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(21), List.of(121065), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(19, "rule", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(12), List.of(121056), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(22, "session_id", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(13), List.of(121057), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(32, "threat_intel_type", FieldIds.FieldType.STRING, false, Transform.CONST, List.of(), List.of(), 0L, "cnc", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2004L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 200401L, "", "", TimeFormat.NONE, ""),
                    new Mapping(28, "action_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(9), List.of(121053), 0L, "", "xtg_content_action.action_id", TimeFormat.NONE, ""),
                    new Mapping(29, "disposition_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(9), List.of(121053), 0L, "", "xtg_content_action.disposition_id", TimeFormat.NONE, ""),
                    new Mapping(2000, "signature", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(26), List.of(121070), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2002, "threat_category", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(39), List.of(121083), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2004, "profile", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(25), List.of(121069), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_SECURITY_SITEGUARD, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(122033), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(9, "action", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(9), List.of(122042), 0L, "", "xtg_content_action", TimeFormat.NONE, ""),
                    new Mapping(10, "severity", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(25), List.of(122058), 0L, "", "sev_desc5", TimeFormat.NONE, ""),
                    new Mapping(11, "src_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(16), List.of(122049), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(12, "src_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(17), List.of(122050), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(13, "src_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(15), List.of(122048), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(14, "dst_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(19), List.of(122052), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(15, "dst_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(20), List.of(122053), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(16, "dst_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(18), List.of(122051), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(17, "proto", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(21), List.of(122054), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(19, "rule", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(12), List.of(122045), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(22, "session_id", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(13), List.of(122046), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(32, "threat_intel_type", FieldIds.FieldType.STRING, false, Transform.CONST, List.of(), List.of(), 0L, "malicious_site", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2004L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 200401L, "", "", TimeFormat.NONE, ""),
                    new Mapping(28, "action_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(9), List.of(122042), 0L, "", "xtg_content_action.action_id", TimeFormat.NONE, ""),
                    new Mapping(29, "disposition_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(9), List.of(122042), 0L, "", "xtg_content_action.disposition_id", TimeFormat.NONE, ""),
                    new Mapping(2000, "signature", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(30), List.of(122063), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2007, "url", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(28), List.of(122061), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2004, "profile", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(26), List.of(122059), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_SECURITY_DNS, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(123032), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(9, "action", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(9), List.of(123041), 0L, "", "xtg_content_action", TimeFormat.NONE, ""),
                    new Mapping(10, "severity", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(25), List.of(123057), 0L, "", "sev_desc5", TimeFormat.NONE, ""),
                    new Mapping(11, "src_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(16), List.of(123048), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(12, "src_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(17), List.of(123049), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(13, "src_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(15), List.of(123047), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(14, "dst_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(19), List.of(123051), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(15, "dst_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(20), List.of(123052), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(16, "dst_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(18), List.of(123050), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(17, "proto", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(21), List.of(123053), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(19, "rule", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(12), List.of(123044), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(22, "session_id", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(13), List.of(123045), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(32, "threat_intel_type", FieldIds.FieldType.STRING, false, Transform.CONST, List.of(), List.of(), 0L, "dns", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2004L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 200401L, "", "", TimeFormat.NONE, ""),
                    new Mapping(28, "action_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(9), List.of(123041), 0L, "", "xtg_content_action.action_id", TimeFormat.NONE, ""),
                    new Mapping(29, "disposition_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(9), List.of(123041), 0L, "", "xtg_content_action.disposition_id", TimeFormat.NONE, ""),
                    new Mapping(2024, "query_hostname", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(31), List.of(123063), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_SECURITY_WEBFILTER, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(124034), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(9, "action", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(9), List.of(124043), 0L, "", "xtg_content_action", TimeFormat.NONE, ""),
                    new Mapping(10, "severity", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(26), List.of(124060), 0L, "", "sev_desc5", TimeFormat.NONE, ""),
                    new Mapping(11, "src_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(16), List.of(124050), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(12, "src_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(17), List.of(124051), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(13, "src_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(15), List.of(124049), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(14, "dst_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(19), List.of(124053), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(15, "dst_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(20), List.of(124054), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(16, "dst_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(18), List.of(124052), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(17, "proto", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(21), List.of(124055), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(19, "rule", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(12), List.of(124046), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(22, "session_id", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(13), List.of(124047), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(32, "threat_intel_type", FieldIds.FieldType.STRING, false, Transform.CONST, List.of(), List.of(), 0L, "web_category", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2004L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 200401L, "", "", TimeFormat.NONE, ""),
                    new Mapping(28, "action_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(9), List.of(124043), 0L, "", "xtg_content_action.action_id", TimeFormat.NONE, ""),
                    new Mapping(29, "disposition_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(9), List.of(124043), 0L, "", "xtg_content_action.disposition_id", TimeFormat.NONE, ""),
                    new Mapping(2000, "signature", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(24), List.of(124058), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2007, "url", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(29), List.of(124063), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2004, "profile", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(27), List.of(124061), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_AIPS_BLACKLIST, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(7), List.of(125071), 0L, "", "", TimeFormat.BASIC_ISO_MS, "UTC"),
                    new Mapping(9, "action", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(29), List.of(125093), 0L, "", "aips_block", TimeFormat.NONE, ""),
                    new Mapping(10, "severity", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(14), List.of(125078), 0L, "", "aips_priority", TimeFormat.NONE, ""),
                    new Mapping(11, "src_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(16), List.of(125080), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(12, "src_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(23), List.of(125087), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(13, "src_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(17), List.of(125081), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(14, "dst_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(19), List.of(125083), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(15, "dst_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(24), List.of(125088), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(16, "dst_country", FieldIds.FieldType.COUNTRY, false, Transform.COPY, List.of(20), List.of(125084), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(17, "proto", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(25), List.of(125089), 0L, "", "proto_labels", TimeFormat.NONE, ""),
                    new Mapping(18, "user", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(48), List.of(125112), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(19, "rule", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(10), List.of(125074), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(22, "session_id", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(38), List.of(125102), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(30, "src_mac", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(18), List.of(125082), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(32, "threat_intel_type", FieldIds.FieldType.STRING, false, Transform.CONST, List.of(), List.of(), 0L, "blacklist", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2004L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 200401L, "", "", TimeFormat.NONE, ""),
                    new Mapping(28, "action_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(29), List.of(125093), 0L, "", "aips_block.action_id", TimeFormat.NONE, ""),
                    new Mapping(29, "disposition_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(29), List.of(125093), 0L, "", "aips_block.disposition_id", TimeFormat.NONE, ""),
                    new Mapping(2000, "signature", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(10), List.of(125074), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2001, "signature_id", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(9), List.of(125073), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2002, "threat_category", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(11), List.of(125075), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2003, "direction", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(42), List.of(125106), 0L, "", "aips_pkt_dir", TimeFormat.NONE, ""),
                    new Mapping(2005, "detect_pkts", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(27), List.of(125091), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2006, "detect_bytes", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(28), List.of(125092), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2008, "threat_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(33), List.of(125097), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2011, "cve_uid", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(60), List.of(125124), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2013, "threat_try_count", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(26), List.of(125090), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2014, "threat_vuln_id", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(47), List.of(125111), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2015, "src_os_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(54), List.of(125118), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2016, "dst_os_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(56), List.of(125120), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2017, "src_browser", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(55), List.of(125119), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2018, "dst_browser", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(57), List.of(125121), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2019, "src_user_full_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(49), List.of(125113), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2020, "src_user_ou_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(50), List.of(125114), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2021, "dst_user_uid", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(51), List.of(125115), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2022, "dst_user_full_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(52), List.of(125116), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2023, "dst_user_ou_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(53), List.of(125117), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_STAT_MONITOR, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(126064), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7000, "cpu_usage", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(6), List.of(126070), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7001, "memory_usage", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(7), List.of(126071), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7002, "disk_usage", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(8), List.of(126072), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7003, "session_count", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(17), List.of(126081), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7016, "uptime_s", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(10), List.of(126074), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7017, "ha_state", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(11), List.of(126075), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.CONST, List.of(), List.of(), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_AIPS_SYSTEM_MONITOR, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6), List.of(127043), 0L, "", "", TimeFormat.BASIC_ISO_MS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7000, "cpu_usage", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(7), List.of(127044), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7001, "memory_usage", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(8), List.of(127045), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7002, "disk_usage", FieldIds.FieldType.DOUBLE, false, Transform.COPY, List.of(9), List.of(127046), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7003, "session_count", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(18), List.of(127055), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7016, "uptime_s", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(11), List.of(127048), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7017, "ha_state", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(12), List.of(127049), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.CONST, List.of(), List.of(), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_STAT_HA_TRAFFIC, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(128024), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.CONST, List.of(), List.of(), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_NMS_ALARM, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7), List.of(129021, 129022), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7022, "alarm_uid", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(12), List.of(129027), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7023, "alarm_message", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(13), List.of(129028), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.CONST, List.of(), List.of(), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_STAT_POLICY_TRAFFIC, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(130014), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(20, "bytes", FieldIds.FieldType.INT64, false, Transform.SUM, List.of(10, 12), List.of(130024, 130026), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(21, "pkts", FieldIds.FieldType.INT64, false, Transform.SUM, List.of(11, 13), List.of(130025, 130027), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7019, "stat_policy", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(7), List.of(130021), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7020, "stat_policy_uid", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(6), List.of(130020), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7021, "policy_hit_count", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(9), List.of(130023), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.CONST, List.of(), List.of(), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_GEOIP_FILTER_STATUS, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7), List.of(131045, 131046), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7005, "stat_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(23), List.of(131062), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.DICT, List.of(25), List.of(131064), 0L, "", "summary_flag", TimeFormat.NONE, ""),
                    new Mapping(7013, "stat_ip_version", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(24), List.of(131063), 0L, "", "dpx_zone_type", TimeFormat.NONE, ""),
                    new Mapping(7015, "filter_status", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(22), List.of(131061), 0L, "", "dpx_filter_status", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_ANTI_SPOOFING_PROTECTION_DNS_STATUS, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7), List.of(132027, 132028), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7005, "stat_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(17), List.of(132038), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.DICT, List.of(19), List.of(132040), 0L, "", "summary_flag", TimeFormat.NONE, ""),
                    new Mapping(7013, "stat_ip_version", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(18), List.of(132039), 0L, "", "dpx_zone_type", TimeFormat.NONE, ""),
                    new Mapping(7015, "filter_status", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(16), List.of(132037), 0L, "", "dpx_filter_status", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_ANTI_SPOOFING_PROTECTION_DNS_NXDOMAIN_STATUS, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7), List.of(133027, 133028), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7005, "stat_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(17), List.of(133038), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.DICT, List.of(19), List.of(133040), 0L, "", "summary_flag", TimeFormat.NONE, ""),
                    new Mapping(7013, "stat_ip_version", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(18), List.of(133039), 0L, "", "dpx_zone_type", TimeFormat.NONE, ""),
                    new Mapping(7015, "filter_status", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(16), List.of(133037), 0L, "", "dpx_filter_status", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_ANTI_SPOOFING_PROTECTION_UDP_STATUS, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7), List.of(134023, 134024), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7005, "stat_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(13), List.of(134030), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.DICT, List.of(15), List.of(134032), 0L, "", "summary_flag", TimeFormat.NONE, ""),
                    new Mapping(7013, "stat_ip_version", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(14), List.of(134031), 0L, "", "dpx_zone_type", TimeFormat.NONE, ""),
                    new Mapping(7015, "filter_status", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(12), List.of(134029), 0L, "", "dpx_filter_status", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_TCP_SESSION_LIMIT, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7), List.of(135025, 135026), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7005, "stat_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(15), List.of(135034), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.DICT, List.of(17), List.of(135036), 0L, "", "summary_flag", TimeFormat.NONE, ""),
                    new Mapping(7013, "stat_ip_version", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(16), List.of(135035), 0L, "", "dpx_zone_type", TimeFormat.NONE, ""),
                    new Mapping(7015, "filter_status", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(14), List.of(135033), 0L, "", "dpx_filter_status", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_THRESHOLD_BASED_PROTECTION_DDOS_STATUS, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7), List.of(136033, 136034), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7005, "stat_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(23), List.of(136050), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.DICT, List.of(25), List.of(136052), 0L, "", "summary_flag", TimeFormat.NONE, ""),
                    new Mapping(7013, "stat_ip_version", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(24), List.of(136051), 0L, "", "dpx_zone_type", TimeFormat.NONE, ""),
                    new Mapping(7015, "filter_status", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(22), List.of(136049), 0L, "", "dpx_filter_status", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_THRESHOLD_BASED_PROTECTION_DOS_STATUS, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7), List.of(137045, 137046), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7005, "stat_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(35), List.of(137074), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.DICT, List.of(37), List.of(137076), 0L, "", "summary_flag", TimeFormat.NONE, ""),
                    new Mapping(7013, "stat_ip_version", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(36), List.of(137075), 0L, "", "dpx_zone_type", TimeFormat.NONE, ""),
                    new Mapping(7015, "filter_status", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(34), List.of(137073), 0L, "", "dpx_filter_status", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_THRESHOLD_BASED_PROTECTION_ANOMALY_STATUS, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7), List.of(138045, 138046), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7005, "stat_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(35), List.of(138074), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.DICT, List.of(37), List.of(138076), 0L, "", "summary_flag", TimeFormat.NONE, ""),
                    new Mapping(7013, "stat_ip_version", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(36), List.of(138075), 0L, "", "dpx_zone_type", TimeFormat.NONE, ""),
                    new Mapping(7015, "filter_status", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(34), List.of(138073), 0L, "", "dpx_filter_status", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_THRESHOLD_BASED_PROTECTION_SCAN_STATUS, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7), List.of(139045, 139046), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7005, "stat_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(35), List.of(139074), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.DICT, List.of(37), List.of(139076), 0L, "", "summary_flag", TimeFormat.NONE, ""),
                    new Mapping(7013, "stat_ip_version", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(36), List.of(139075), 0L, "", "dpx_zone_type", TimeFormat.NONE, ""),
                    new Mapping(7015, "filter_status", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(34), List.of(139073), 0L, "", "dpx_filter_status", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_SIGNATURE_BASED_PROTECTION_STATUS, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7), List.of(140033, 140034), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7005, "stat_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(23), List.of(140050), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.DICT, List.of(25), List.of(140052), 0L, "", "summary_flag", TimeFormat.NONE, ""),
                    new Mapping(7013, "stat_ip_version", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(24), List.of(140051), 0L, "", "dpx_zone_type", TimeFormat.NONE, ""),
                    new Mapping(7015, "filter_status", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(22), List.of(140049), 0L, "", "dpx_filter_status", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_THRESHOLD_BASED_PROTECTION_DRDOS_STATUS, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7), List.of(141045, 141046), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5999L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 5L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 599901L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7005, "stat_zone", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(35), List.of(141074), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(7009, "summary", FieldIds.FieldType.BOOL, false, Transform.DICT, List.of(37), List.of(141076), 0L, "", "summary_flag", TimeFormat.NONE, ""),
                    new Mapping(7013, "stat_ip_version", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(36), List.of(141075), 0L, "", "dpx_zone_type", TimeFormat.NONE, ""),
                    new Mapping(7015, "filter_status", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(34), List.of(141073), 0L, "", "dpx_filter_status", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_SSL_VPN_AUTHENTICATION, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(142028), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(18, "user", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(6), List.of(142034), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(11, "src_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(9), List.of(142037), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(19, "rule", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(16), List.of(142044), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 3002L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 3L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(13), List.of(142041), 0L, "", "xtg_vpn_login_activity", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.DICT, List.of(13), List.of(142041), 0L, "", "xtg_vpn_login_activity.type_uid", TimeFormat.NONE, ""),
                    new Mapping(27, "status_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(13), List.of(142041), 0L, "", "xtg_vpn_login_status", TimeFormat.NONE, ""),
                    new Mapping(4001, "user_uid", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(6), List.of(142034), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(4000, "user_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(7), List.of(142035), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(4005, "virtual_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(8), List.of(142036), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(4004, "status_detail", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(15), List.of(142043), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_SSL_VPN_CONNECTION, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(143019), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(18, "user", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(6), List.of(143025), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(11, "src_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(9), List.of(143028), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 3002L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 3L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(16), List.of(143035), 0L, "", "xtg_vpn_login_activity", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.DICT, List.of(16), List.of(143035), 0L, "", "xtg_vpn_login_activity.type_uid", TimeFormat.NONE, ""),
                    new Mapping(27, "status_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(16), List.of(143035), 0L, "", "xtg_vpn_login_status", TimeFormat.NONE, ""),
                    new Mapping(4001, "user_uid", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(6), List.of(143025), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(4000, "user_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(7), List.of(143026), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(4005, "virtual_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(8), List.of(143027), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(4004, "status_detail", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(18), List.of(143037), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(4006, "tunnel_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(14), List.of(143033), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_IPSEC_VPN_STATE, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(144011), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(14, "dst_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(9), List.of(144020), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 3002L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 3L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 99L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 300299L, "", "", TimeFormat.NONE, ""),
                    new Mapping(27, "status_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(7), List.of(144018), 0L, "", "xtg_vpn_tunnel_result", TimeFormat.NONE, ""),
                    new Mapping(4004, "status_detail", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(10), List.of(144021), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_LW_VPN_STATE, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(145012), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(14, "dst_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(10), List.of(145022), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 3002L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 3L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 99L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 300299L, "", "", TimeFormat.NONE, ""),
                    new Mapping(27, "status_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(7), List.of(145019), 0L, "", "xtg_vpn_tunnel_result", TimeFormat.NONE, ""),
                    new Mapping(4004, "status_detail", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(11), List.of(145023), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_SYSTEM_ADMIN, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(146019), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(10, "severity", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(7), List.of(146026), 0L, "", "xtg_event_log_level", TimeFormat.NONE, ""),
                    new Mapping(18, "user", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(8), List.of(146027), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(11, "src_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(9), List.of(146028), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 3002L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 3L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 99L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 300299L, "", "", TimeFormat.NONE, ""),
                    new Mapping(6000, "entity_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(12), List.of(146031), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(6004, "event_message", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(16), List.of(146035), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_SYSTEM_INFO, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(0), List.of(147019), 0L, "", "", TimeFormat.EPOCH_S, "UTC"),
                    new Mapping(10, "severity", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(7), List.of(147026), 0L, "", "xtg_event_log_level", TimeFormat.NONE, ""),
                    new Mapping(18, "user", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(8), List.of(147027), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(11, "src_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(9), List.of(147028), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 3004L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 3L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 99L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 300499L, "", "", TimeFormat.NONE, ""),
                    new Mapping(6000, "entity_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(12), List.of(147031), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(6001, "entity_type", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(14), List.of(147033), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(6002, "entity_uid", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(13), List.of(147032), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(6004, "event_message", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(16), List.of(147035), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_1001, List.of(
                    new Mapping(1, "event_time", FieldIds.FieldType.TIMESTAMP, true, Transform.TIME, List.of(6, 7), List.of(148070, 148071), 0L, "", "", TimeFormat.YYYYMMDD_HHMMSS, "UTC"),
                    new Mapping(9, "action", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(33), List.of(148097), 0L, "", "mds_action", TimeFormat.NONE, ""),
                    new Mapping(10, "severity", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(11), List.of(148075), 0L, "", "mds_severity", TimeFormat.NONE, ""),
                    new Mapping(11, "src_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(9), List.of(148073), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(15, "dst_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(36), List.of(148100), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2004L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 200401L, "", "", TimeFormat.NONE, ""),
                    new Mapping(28, "action_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(33), List.of(148097), 0L, "", "mds_action.action_id", TimeFormat.NONE, ""),
                    new Mapping(29, "disposition_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(33), List.of(148097), 0L, "", "mds_action.disposition_id", TimeFormat.NONE, ""),
                    new Mapping(5000, "target_file_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(19), List.of(148083), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(5001, "target_file_type", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(21), List.of(148085), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(5002, "target_file_size", FieldIds.FieldType.INT64, false, Transform.COPY, List.of(39), List.of(148103), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(5003, "target_file_md5", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(20), List.of(148084), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(5005, "malware_name", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(24), List.of(148088), 0L, "", "", TimeFormat.NONE, "")
            )),
            Map.entry(Modules.MODULE_VMCALLBACK, List.of(
                    new Mapping(9, "action", FieldIds.FieldType.STRING, false, Transform.DICT, List.of(21), List.of(149044), 0L, "", "mds_callback_action", TimeFormat.NONE, ""),
                    new Mapping(10, "severity", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(14), List.of(149037), 0L, "", "mds_severity_level", TimeFormat.NONE, ""),
                    new Mapping(14, "dst_ip", FieldIds.FieldType.IP, false, Transform.COPY, List.of(11), List.of(149034), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(15, "dst_port", FieldIds.FieldType.INT32, false, Transform.COPY, List.of(12), List.of(149035), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(23, "class_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2004L, "", "", TimeFormat.NONE, ""),
                    new Mapping(24, "category_uid", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 2L, "", "", TimeFormat.NONE, ""),
                    new Mapping(25, "activity_id", FieldIds.FieldType.INT32, false, Transform.CONST, List.of(), List.of(), 1L, "", "", TimeFormat.NONE, ""),
                    new Mapping(26, "type_uid", FieldIds.FieldType.INT64, false, Transform.CONST, List.of(), List.of(), 200401L, "", "", TimeFormat.NONE, ""),
                    new Mapping(28, "action_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(21), List.of(149044), 0L, "", "mds_callback_action.action_id", TimeFormat.NONE, ""),
                    new Mapping(29, "disposition_id", FieldIds.FieldType.INT32, false, Transform.DICT, List.of(21), List.of(149044), 0L, "", "mds_callback_action.disposition_id", TimeFormat.NONE, ""),
                    new Mapping(2000, "signature", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(16), List.of(149039), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2002, "threat_category", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(17), List.of(149040), 0L, "", "", TimeFormat.NONE, ""),
                    new Mapping(2007, "url", FieldIds.FieldType.STRING, false, Transform.COPY, List.of(9), List.of(149032), 0L, "", "", TimeFormat.NONE, "")
            ))
    );

    private Mappings() {
    }

    /**
     * 모듈의 매핑 표. 순서는 매핑 파일의 common → category_fields 순서다.
     * 표에 없는 칸({@link Parsers.Column#mapped()}이 false)은 장비 고유 필드가 된다.
     *
     * @return PoC 범위 밖의 module_id면 빈 목록
     */
    public static List<Mapping> of(int moduleId) {
        return MAPPINGS_BY_MODULE.getOrDefault(moduleId, List.of());
    }
}
