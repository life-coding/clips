// 이 파일은 생성물이다. 손으로 고치지 않는다.
// 생성: ./gradlew :schema:generator:generate  (입력: schema/의 선언형 콘텐츠)
// 관련 문서: schema/README.md, ADR-0009(장비 중립성), spec/journal/record.proto
package dev.clipsplatform.data.schema;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 펼치기 표 (작업 A11). 원천은 schema/model/mappings/&lt;모듈&gt;.json의 expand 블록이고, 실행 규칙(바탕 필드,
 * 낼 줄 고르기, 부분 실패, expand_index·expand_count, 원문은 머리 레코드만)은 spec/journal/expand.md가
 * 규범이다. 요약은 schema/README.md §14.
 *
 * <p>{@link Row#from()}의 칸은 {@link Parsers.Column#mapped()}가 true다 — 그 값은 펼친 레코드에 있으므로
 * 장비 고유 필드로 다시 담지 않는다(expand.md §2.3). 펼치기를 모르는 엔진은 그 칸의 값을 잃으므로, 펼치기
 * 모듈을 받는 엔진은 이 표를 구현해야 한다(Go ingest D5).
 *
 * <p>Go 생성물(schemagen.ModuleExpands)과 같은 내용이다.
 *
 * <p>스레드 안전: 전부 불변이다.
 */
public final class Expands {

    /** 줄 하나에서 나오는 레코드 수 상한 = rows 수 상한 (transforms.json expand.limits). */
    public static final int MAX_ROWS = 64;
    /** 차원 수 상한. */
    public static final int MAX_DIMENSIONS = 4;
    /** 값 수 상한. */
    public static final int MAX_VALUES = 4;

    /**
     * 차원·값 필드 하나.
     *
     * @param fieldId 대상 공통·카테고리 필드의 field_id
     * @param name    진단용 이름
     * @param type    대상의 표준 타입. 차원은 STRING·INT32·INT64·BOOL, 값은 INT64·DOUBLE
     */
    public record Field(int fieldId, String name, FieldIds.FieldType type) {
    }

    /**
     * 펼칠 줄 하나. setInt·setString은 {@link Expand#dimensions()}와, from·rawFieldIds는
     * {@link Expand#values()}와 같은 자리다.
     *
     * @param setInt      차원 대상이 INT32·INT64면 그 값, BOOL이면 1(true)·0(false). 문자열 차원은 0
     * @param setString   차원 대상이 STRING이면 그 값. 아니면 빈 문자열
     * @param from        값 칸 번호. {@link Parsers#columnsOf(int)}의 인덱스다
     * @param rawFieldIds from과 같은 자리. 값이 수가 아니거나 음수·NaN·무한대면 원문을 이 raw.&lt;칸&gt;에 담는다
     */
    public record Row(List<Long> setInt, List<String> setString, List<Integer> from, List<Integer> rawFieldIds) {

        // 표는 생성 시점에 정해지고 바뀌지 않는다. 방어적 복사로 불변을 구조로 보장한다 (docs/coding-rules.md §4 Java).
        public Row {
            setInt = List.copyOf(setInt);
            setString = List.copyOf(setString);
            from = List.copyOf(from);
            rawFieldIds = List.copyOf(rawFieldIds);
        }
    }

    /**
     * 모듈 하나의 펼치기 표.
     *
     * @param rows 콘텐츠의 rows 순서. 낸 줄에 이 순서대로 0부터 expand_index를 붙인다(expand.md §3.2)
     */
    public record Expand(List<Field> dimensions, List<Field> values, List<Row> rows) {

        public Expand {
            dimensions = List.copyOf(dimensions);
            values = List.copyOf(values);
            rows = List.copyOf(rows);
        }
    }

    private static final Map<Integer, Expand> EXPANDS_BY_MODULE = Map.ofEntries(
            Map.entry(Modules.MODULE_BRIDGEPORT, new Expand(
                    List.of(new Field(7006, "stat_direction", FieldIds.FieldType.STRING), new Field(7007, "outcome", FieldIds.FieldType.STRING), new Field(17, "proto", FieldIds.FieldType.INT32)),
                    List.of(new Field(20, "bytes", FieldIds.FieldType.INT64), new Field(21, "pkts", FieldIds.FieldType.INT64)),
                    List.of(
                            new Row(List.of(0L, 0L, 6L), List.of("inbound", "rx", ""), List.of(12, 18), List.of(110099, 110105)),
                            new Row(List.of(0L, 0L, 17L), List.of("inbound", "rx", ""), List.of(13, 19), List.of(110100, 110106)),
                            new Row(List.of(0L, 0L, 1L), List.of("inbound", "rx", ""), List.of(14, 20), List.of(110101, 110107)),
                            new Row(List.of(0L, 0L, 58L), List.of("inbound", "rx", ""), List.of(15, 21), List.of(110102, 110108)),
                            new Row(List.of(0L, 0L, -1L), List.of("inbound", "rx", ""), List.of(16, 22), List.of(110103, 110109)),
                            new Row(List.of(0L, 0L, 6L), List.of("inbound", "tx", ""), List.of(24, 30), List.of(110111, 110117)),
                            new Row(List.of(0L, 0L, 17L), List.of("inbound", "tx", ""), List.of(25, 31), List.of(110112, 110118)),
                            new Row(List.of(0L, 0L, 1L), List.of("inbound", "tx", ""), List.of(26, 32), List.of(110113, 110119)),
                            new Row(List.of(0L, 0L, 58L), List.of("inbound", "tx", ""), List.of(27, 33), List.of(110114, 110120)),
                            new Row(List.of(0L, 0L, -1L), List.of("inbound", "tx", ""), List.of(28, 34), List.of(110115, 110121)),
                            new Row(List.of(0L, 0L, 6L), List.of("inbound", "drop", ""), List.of(36, 42), List.of(110123, 110129)),
                            new Row(List.of(0L, 0L, 17L), List.of("inbound", "drop", ""), List.of(37, 43), List.of(110124, 110130)),
                            new Row(List.of(0L, 0L, 1L), List.of("inbound", "drop", ""), List.of(38, 44), List.of(110125, 110131)),
                            new Row(List.of(0L, 0L, 58L), List.of("inbound", "drop", ""), List.of(39, 45), List.of(110126, 110132)),
                            new Row(List.of(0L, 0L, -1L), List.of("inbound", "drop", ""), List.of(40, 46), List.of(110127, 110133)),
                            new Row(List.of(0L, 0L, 6L), List.of("outbound", "rx", ""), List.of(48, 54), List.of(110135, 110141)),
                            new Row(List.of(0L, 0L, 17L), List.of("outbound", "rx", ""), List.of(49, 55), List.of(110136, 110142)),
                            new Row(List.of(0L, 0L, 1L), List.of("outbound", "rx", ""), List.of(50, 56), List.of(110137, 110143)),
                            new Row(List.of(0L, 0L, 58L), List.of("outbound", "rx", ""), List.of(51, 57), List.of(110138, 110144)),
                            new Row(List.of(0L, 0L, -1L), List.of("outbound", "rx", ""), List.of(52, 58), List.of(110139, 110145)),
                            new Row(List.of(0L, 0L, 6L), List.of("outbound", "tx", ""), List.of(60, 66), List.of(110147, 110153)),
                            new Row(List.of(0L, 0L, 17L), List.of("outbound", "tx", ""), List.of(61, 67), List.of(110148, 110154)),
                            new Row(List.of(0L, 0L, 1L), List.of("outbound", "tx", ""), List.of(62, 68), List.of(110149, 110155)),
                            new Row(List.of(0L, 0L, 58L), List.of("outbound", "tx", ""), List.of(63, 69), List.of(110150, 110156)),
                            new Row(List.of(0L, 0L, -1L), List.of("outbound", "tx", ""), List.of(64, 70), List.of(110151, 110157)),
                            new Row(List.of(0L, 0L, 6L), List.of("outbound", "drop", ""), List.of(72, 78), List.of(110159, 110165)),
                            new Row(List.of(0L, 0L, 17L), List.of("outbound", "drop", ""), List.of(73, 79), List.of(110160, 110166)),
                            new Row(List.of(0L, 0L, 1L), List.of("outbound", "drop", ""), List.of(74, 80), List.of(110161, 110167)),
                            new Row(List.of(0L, 0L, 58L), List.of("outbound", "drop", ""), List.of(75, 81), List.of(110162, 110168)),
                            new Row(List.of(0L, 0L, -1L), List.of("outbound", "drop", ""), List.of(76, 82), List.of(110163, 110169))
                    ))),
            Map.entry(Modules.MODULE_PHYSICALPORT, new Expand(
                    List.of(new Field(7007, "outcome", FieldIds.FieldType.STRING)),
                    List.of(new Field(20, "bytes", FieldIds.FieldType.INT64), new Field(21, "pkts", FieldIds.FieldType.INT64)),
                    List.of(
                            new Row(List.of(0L), List.of("rx"), List.of(13, 14), List.of(111042, 111043)),
                            new Row(List.of(0L), List.of("tx"), List.of(18, 19), List.of(111047, 111048))
                    ))),
            Map.entry(Modules.MODULE_STAT_INTERFACE, new Expand(
                    List.of(new Field(7007, "outcome", FieldIds.FieldType.STRING), new Field(17, "proto", FieldIds.FieldType.INT32)),
                    List.of(new Field(20, "bytes", FieldIds.FieldType.INT64), new Field(21, "pkts", FieldIds.FieldType.INT64)),
                    List.of(
                            new Row(List.of(0L, 6L), List.of("rx", ""), List.of(15, 16), List.of(114070, 114071)),
                            new Row(List.of(0L, 17L), List.of("rx", ""), List.of(23, 24), List.of(114078, 114079)),
                            new Row(List.of(0L, 1L), List.of("rx", ""), List.of(31, 32), List.of(114086, 114087)),
                            new Row(List.of(0L, -1L), List.of("rx", ""), List.of(39, 40), List.of(114094, 114095)),
                            new Row(List.of(0L, 6L), List.of("tx", ""), List.of(17, 18), List.of(114072, 114073)),
                            new Row(List.of(0L, 17L), List.of("tx", ""), List.of(25, 26), List.of(114080, 114081)),
                            new Row(List.of(0L, 1L), List.of("tx", ""), List.of(33, 34), List.of(114088, 114089)),
                            new Row(List.of(0L, -1L), List.of("tx", ""), List.of(41, 42), List.of(114096, 114097))
                    ))),
            Map.entry(Modules.MODULE_STAT_ALLOW_DENY_TRAFFIC, new Expand(
                    List.of(new Field(7007, "outcome", FieldIds.FieldType.STRING)),
                    List.of(new Field(20, "bytes", FieldIds.FieldType.INT64), new Field(21, "pkts", FieldIds.FieldType.INT64)),
                    List.of(
                            new Row(List.of(0L), List.of("allow"), List.of(6, 7), List.of(115017, 115018)),
                            new Row(List.of(0L), List.of("drop"), List.of(8, 9), List.of(115019, 115020))
                    ))),
            Map.entry(Modules.MODULE_AIPS_INTERFACE, new Expand(
                    List.of(new Field(7007, "outcome", FieldIds.FieldType.STRING)),
                    List.of(new Field(20, "bytes", FieldIds.FieldType.INT64), new Field(21, "pkts", FieldIds.FieldType.INT64)),
                    List.of(
                            new Row(List.of(0L), List.of("rx"), List.of(20, 10), List.of(117057, 117047)),
                            new Row(List.of(0L), List.of("detect"), List.of(21, 11), List.of(117058, 117048)),
                            new Row(List.of(0L), List.of("drop"), List.of(22, 12), List.of(117059, 117049)),
                            new Row(List.of(0L), List.of("allow"), List.of(23, 13), List.of(117060, 117050)),
                            new Row(List.of(0L), List.of("tx"), List.of(24, 14), List.of(117061, 117051))
                    ))),
            Map.entry(Modules.MODULE_AIPS_SECURITYZONE, new Expand(
                    List.of(new Field(7007, "outcome", FieldIds.FieldType.STRING)),
                    List.of(new Field(20, "bytes", FieldIds.FieldType.INT64), new Field(21, "pkts", FieldIds.FieldType.INT64)),
                    List.of(
                            new Row(List.of(0L), List.of("rx"), List.of(20, 12), List.of(118050, 118042)),
                            new Row(List.of(0L), List.of("detect"), List.of(21, 13), List.of(118051, 118043)),
                            new Row(List.of(0L), List.of("drop"), List.of(22, 14), List.of(118052, 118044)),
                            new Row(List.of(0L), List.of("allow"), List.of(23, 15), List.of(118053, 118045))
                    ))),
            Map.entry(Modules.MODULE_STAT_HA_TRAFFIC, new Expand(
                    List.of(new Field(7018, "ha_link", FieldIds.FieldType.STRING), new Field(7007, "outcome", FieldIds.FieldType.STRING)),
                    List.of(new Field(20, "bytes", FieldIds.FieldType.INT64), new Field(21, "pkts", FieldIds.FieldType.INT64)),
                    List.of(
                            new Row(List.of(0L, 0L), List.of("ctsp", "rx"), List.of(8, 9), List.of(128032, 128033)),
                            new Row(List.of(0L, 0L), List.of("ctsp", "tx"), List.of(10, 11), List.of(128034, 128035)),
                            new Row(List.of(0L, 0L), List.of("divert", "rx"), List.of(12, 13), List.of(128036, 128037)),
                            new Row(List.of(0L, 0L), List.of("divert", "tx"), List.of(14, 15), List.of(128038, 128039))
                    ))),
            Map.entry(Modules.MODULE_GEOIP_FILTER_STATUS, new Expand(
                    List.of(new Field(7007, "outcome", FieldIds.FieldType.STRING), new Field(17, "proto", FieldIds.FieldType.INT32)),
                    List.of(new Field(20, "bytes", FieldIds.FieldType.INT64), new Field(21, "pkts", FieldIds.FieldType.INT64)),
                    List.of(
                            new Row(List.of(0L, 6L), List.of("drop", ""), List.of(10, 9), List.of(131049, 131048)),
                            new Row(List.of(0L, 17L), List.of("drop", ""), List.of(12, 11), List.of(131051, 131050)),
                            new Row(List.of(0L, 1L), List.of("drop", ""), List.of(14, 13), List.of(131053, 131052)),
                            new Row(List.of(0L, 58L), List.of("drop", ""), List.of(16, 15), List.of(131055, 131054)),
                            new Row(List.of(0L, -1L), List.of("drop", ""), List.of(18, 17), List.of(131057, 131056)),
                            new Row(List.of(0L, 6L), List.of("allow", ""), List.of(28, 27), List.of(131067, 131066)),
                            new Row(List.of(0L, 17L), List.of("allow", ""), List.of(30, 29), List.of(131069, 131068)),
                            new Row(List.of(0L, 1L), List.of("allow", ""), List.of(32, 31), List.of(131071, 131070)),
                            new Row(List.of(0L, 58L), List.of("allow", ""), List.of(34, 33), List.of(131073, 131072)),
                            new Row(List.of(0L, -1L), List.of("allow", ""), List.of(36, 35), List.of(131075, 131074))
                    ))),
            Map.entry(Modules.MODULE_ANTI_SPOOFING_PROTECTION_DNS_STATUS, new Expand(
                    List.of(new Field(7007, "outcome", FieldIds.FieldType.STRING), new Field(17, "proto", FieldIds.FieldType.INT32)),
                    List.of(new Field(21, "pkts", FieldIds.FieldType.INT64)),
                    List.of(
                            new Row(List.of(0L, 6L), List.of("drop", ""), List.of(9), List.of(132030)),
                            new Row(List.of(0L, 17L), List.of("drop", ""), List.of(11), List.of(132032)),
                            new Row(List.of(0L, 6L), List.of("allow", ""), List.of(10), List.of(132031)),
                            new Row(List.of(0L, 17L), List.of("allow", ""), List.of(12), List.of(132033))
                    ))),
            Map.entry(Modules.MODULE_ANTI_SPOOFING_PROTECTION_DNS_NXDOMAIN_STATUS, new Expand(
                    List.of(new Field(7007, "outcome", FieldIds.FieldType.STRING), new Field(17, "proto", FieldIds.FieldType.INT32)),
                    List.of(new Field(21, "pkts", FieldIds.FieldType.INT64)),
                    List.of(
                            new Row(List.of(0L, 6L), List.of("drop", ""), List.of(9), List.of(133030)),
                            new Row(List.of(0L, 17L), List.of("drop", ""), List.of(11), List.of(133032)),
                            new Row(List.of(0L, 6L), List.of("allow", ""), List.of(10), List.of(133031)),
                            new Row(List.of(0L, 17L), List.of("allow", ""), List.of(12), List.of(133033))
                    ))),
            Map.entry(Modules.MODULE_ANTI_SPOOFING_PROTECTION_UDP_STATUS, new Expand(
                    List.of(new Field(7007, "outcome", FieldIds.FieldType.STRING), new Field(17, "proto", FieldIds.FieldType.INT32)),
                    List.of(new Field(21, "pkts", FieldIds.FieldType.INT64)),
                    List.of(
                            new Row(List.of(0L, 17L), List.of("drop", ""), List.of(9), List.of(134026)),
                            new Row(List.of(0L, 17L), List.of("allow", ""), List.of(10), List.of(134027))
                    ))),
            Map.entry(Modules.MODULE_TCP_SESSION_LIMIT, new Expand(
                    List.of(new Field(7007, "outcome", FieldIds.FieldType.STRING), new Field(17, "proto", FieldIds.FieldType.INT32)),
                    List.of(new Field(20, "bytes", FieldIds.FieldType.INT64), new Field(21, "pkts", FieldIds.FieldType.INT64)),
                    List.of(
                            new Row(List.of(0L, 6L), List.of("drop", ""), List.of(10, 9), List.of(135029, 135028)),
                            new Row(List.of(0L, 6L), List.of("allow", ""), List.of(12, 11), List.of(135031, 135030))
                    ))),
            Map.entry(Modules.MODULE_THRESHOLD_BASED_PROTECTION_DDOS_STATUS, new Expand(
                    List.of(new Field(7007, "outcome", FieldIds.FieldType.STRING), new Field(17, "proto", FieldIds.FieldType.INT32)),
                    List.of(new Field(20, "bytes", FieldIds.FieldType.INT64), new Field(21, "pkts", FieldIds.FieldType.INT64)),
                    List.of(
                            new Row(List.of(0L, 6L), List.of("drop", ""), List.of(10, 9), List.of(136037, 136036)),
                            new Row(List.of(0L, 17L), List.of("drop", ""), List.of(12, 11), List.of(136039, 136038)),
                            new Row(List.of(0L, 1L), List.of("drop", ""), List.of(14, 13), List.of(136041, 136040)),
                            new Row(List.of(0L, 58L), List.of("drop", ""), List.of(16, 15), List.of(136043, 136042)),
                            new Row(List.of(0L, -1L), List.of("drop", ""), List.of(18, 17), List.of(136045, 136044))
                    ))),
            Map.entry(Modules.MODULE_THRESHOLD_BASED_PROTECTION_DOS_STATUS, new Expand(
                    List.of(new Field(7007, "outcome", FieldIds.FieldType.STRING), new Field(17, "proto", FieldIds.FieldType.INT32)),
                    List.of(new Field(20, "bytes", FieldIds.FieldType.INT64), new Field(21, "pkts", FieldIds.FieldType.INT64)),
                    List.of(
                            new Row(List.of(0L, 6L), List.of("drop", ""), List.of(10, 9), List.of(137049, 137048)),
                            new Row(List.of(0L, 17L), List.of("drop", ""), List.of(12, 11), List.of(137051, 137050)),
                            new Row(List.of(0L, 1L), List.of("drop", ""), List.of(14, 13), List.of(137053, 137052)),
                            new Row(List.of(0L, 58L), List.of("drop", ""), List.of(16, 15), List.of(137055, 137054)),
                            new Row(List.of(0L, -1L), List.of("drop", ""), List.of(18, 17), List.of(137057, 137056)),
                            new Row(List.of(0L, 6L), List.of("allow", ""), List.of(22, 21), List.of(137061, 137060)),
                            new Row(List.of(0L, 17L), List.of("allow", ""), List.of(24, 23), List.of(137063, 137062)),
                            new Row(List.of(0L, 1L), List.of("allow", ""), List.of(26, 25), List.of(137065, 137064)),
                            new Row(List.of(0L, 58L), List.of("allow", ""), List.of(28, 27), List.of(137067, 137066)),
                            new Row(List.of(0L, -1L), List.of("allow", ""), List.of(30, 29), List.of(137069, 137068))
                    ))),
            Map.entry(Modules.MODULE_THRESHOLD_BASED_PROTECTION_ANOMALY_STATUS, new Expand(
                    List.of(new Field(7007, "outcome", FieldIds.FieldType.STRING), new Field(17, "proto", FieldIds.FieldType.INT32)),
                    List.of(new Field(20, "bytes", FieldIds.FieldType.INT64), new Field(21, "pkts", FieldIds.FieldType.INT64)),
                    List.of(
                            new Row(List.of(0L, 6L), List.of("drop", ""), List.of(10, 9), List.of(138049, 138048)),
                            new Row(List.of(0L, 17L), List.of("drop", ""), List.of(12, 11), List.of(138051, 138050)),
                            new Row(List.of(0L, 1L), List.of("drop", ""), List.of(14, 13), List.of(138053, 138052)),
                            new Row(List.of(0L, 58L), List.of("drop", ""), List.of(16, 15), List.of(138055, 138054)),
                            new Row(List.of(0L, -1L), List.of("drop", ""), List.of(18, 17), List.of(138057, 138056)),
                            new Row(List.of(0L, 6L), List.of("allow", ""), List.of(22, 21), List.of(138061, 138060)),
                            new Row(List.of(0L, 17L), List.of("allow", ""), List.of(24, 23), List.of(138063, 138062)),
                            new Row(List.of(0L, 1L), List.of("allow", ""), List.of(26, 25), List.of(138065, 138064)),
                            new Row(List.of(0L, 58L), List.of("allow", ""), List.of(28, 27), List.of(138067, 138066)),
                            new Row(List.of(0L, -1L), List.of("allow", ""), List.of(30, 29), List.of(138069, 138068))
                    ))),
            Map.entry(Modules.MODULE_THRESHOLD_BASED_PROTECTION_SCAN_STATUS, new Expand(
                    List.of(new Field(7007, "outcome", FieldIds.FieldType.STRING), new Field(17, "proto", FieldIds.FieldType.INT32)),
                    List.of(new Field(20, "bytes", FieldIds.FieldType.INT64), new Field(21, "pkts", FieldIds.FieldType.INT64)),
                    List.of(
                            new Row(List.of(0L, 6L), List.of("drop", ""), List.of(10, 9), List.of(139049, 139048)),
                            new Row(List.of(0L, 17L), List.of("drop", ""), List.of(12, 11), List.of(139051, 139050)),
                            new Row(List.of(0L, 1L), List.of("drop", ""), List.of(14, 13), List.of(139053, 139052)),
                            new Row(List.of(0L, 58L), List.of("drop", ""), List.of(16, 15), List.of(139055, 139054)),
                            new Row(List.of(0L, -1L), List.of("drop", ""), List.of(18, 17), List.of(139057, 139056)),
                            new Row(List.of(0L, 6L), List.of("allow", ""), List.of(22, 21), List.of(139061, 139060)),
                            new Row(List.of(0L, 17L), List.of("allow", ""), List.of(24, 23), List.of(139063, 139062)),
                            new Row(List.of(0L, 1L), List.of("allow", ""), List.of(26, 25), List.of(139065, 139064)),
                            new Row(List.of(0L, 58L), List.of("allow", ""), List.of(28, 27), List.of(139067, 139066)),
                            new Row(List.of(0L, -1L), List.of("allow", ""), List.of(30, 29), List.of(139069, 139068))
                    ))),
            Map.entry(Modules.MODULE_SIGNATURE_BASED_PROTECTION_STATUS, new Expand(
                    List.of(new Field(7007, "outcome", FieldIds.FieldType.STRING), new Field(17, "proto", FieldIds.FieldType.INT32)),
                    List.of(new Field(20, "bytes", FieldIds.FieldType.INT64), new Field(21, "pkts", FieldIds.FieldType.INT64)),
                    List.of(
                            new Row(List.of(0L, 6L), List.of("drop", ""), List.of(10, 9), List.of(140037, 140036)),
                            new Row(List.of(0L, 17L), List.of("drop", ""), List.of(12, 11), List.of(140039, 140038)),
                            new Row(List.of(0L, 1L), List.of("drop", ""), List.of(14, 13), List.of(140041, 140040)),
                            new Row(List.of(0L, 58L), List.of("drop", ""), List.of(16, 15), List.of(140043, 140042)),
                            new Row(List.of(0L, -1L), List.of("drop", ""), List.of(18, 17), List.of(140045, 140044))
                    ))),
            Map.entry(Modules.MODULE_THRESHOLD_BASED_PROTECTION_DRDOS_STATUS, new Expand(
                    List.of(new Field(7007, "outcome", FieldIds.FieldType.STRING), new Field(17, "proto", FieldIds.FieldType.INT32)),
                    List.of(new Field(20, "bytes", FieldIds.FieldType.INT64), new Field(21, "pkts", FieldIds.FieldType.INT64)),
                    List.of(
                            new Row(List.of(0L, 6L), List.of("drop", ""), List.of(10, 9), List.of(141049, 141048)),
                            new Row(List.of(0L, 17L), List.of("drop", ""), List.of(12, 11), List.of(141051, 141050)),
                            new Row(List.of(0L, 1L), List.of("drop", ""), List.of(14, 13), List.of(141053, 141052)),
                            new Row(List.of(0L, 58L), List.of("drop", ""), List.of(16, 15), List.of(141055, 141054)),
                            new Row(List.of(0L, -1L), List.of("drop", ""), List.of(18, 17), List.of(141057, 141056)),
                            new Row(List.of(0L, 6L), List.of("allow", ""), List.of(22, 21), List.of(141061, 141060)),
                            new Row(List.of(0L, 17L), List.of("allow", ""), List.of(24, 23), List.of(141063, 141062)),
                            new Row(List.of(0L, 1L), List.of("allow", ""), List.of(26, 25), List.of(141065, 141064)),
                            new Row(List.of(0L, 58L), List.of("allow", ""), List.of(28, 27), List.of(141067, 141066)),
                            new Row(List.of(0L, -1L), List.of("allow", ""), List.of(30, 29), List.of(141069, 141068))
                    )))
    );

    private Expands() {
    }

    /**
     * 모듈의 펼치기 표.
     *
     * @return 펼치기가 없는 모듈이면 빈 값 — 줄 하나가 레코드 하나다
     */
    public static Optional<Expand> of(int moduleId) {
        return Optional.ofNullable(EXPANDS_BY_MODULE.get(moduleId));
    }
}
