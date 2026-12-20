package dev.clipsplatform.data.query.source;

// 원천 entities(개체 단위 행, S12)의 필드 목록과 날 단위 시간 뜻. 기계가 읽는 원본은 spec/ir/sources.json이고, 이 클래스는 그
// 목록을 코드로 옮긴 것이다 — 어긋나면 EntitySourceDriftTest가 실패한다. 뜻은 spec/ir/README.md §3.4, 저장은 F13
// (schema/ddl/clickhouse/README.md §8).

import dev.clipsplatform.data.query.fields.Collation;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.FieldType;
import dev.clipsplatform.data.query.ir.TimeRange;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 원천 {@code entities}의 이름 공간(spec/ir/README.md §3.4, §4 4.12)과 날 범위 계산.
 *
 * <p>레코드 필드·별칭·장비 칸은 이 원천에서 쓸 수 없다 — 이 목록이 닫힌 이름 공간이다.
 *
 * <p>이 클래스는 <b>장비 중립</b>이다(ADR-0009): 개체 종류는 레코드 필드 이름이고, 무엇을 모을지는 저장소 설정
 * ({@code entity.kinds})이 정한다. 기준 구현이 쓰는 기본 목록({@link #DEFAULT_KINDS})은 storage.properties 기본과 같아야 한다 —
 * {@code EntitySourceDriftTest}가 schema/ddl/clickhouse/columns.json {@code entity_seen.kinds}와 대조한다.
 *
 * <p>불변이므로 스레드 안전하다.
 */
public final class EntitySource {

    // 행의 필드(sources.json entities.fields).
    public static final String DEVICE_TYPE = "device_type";
    public static final String DEVICE_ID = "device_id";
    public static final String CATEGORY = "category";
    public static final String KIND = "entity_kind";
    public static final String VALUE = "entity_value";
    public static final String IP = "entity_ip";
    public static final String PORT = "entity_port";
    public static final String FIRST_SEEN = "entity_first_seen";
    public static final String LAST_SEEN = "entity_last_seen";
    public static final String EVENTS = "entity_events";
    public static final String DAYS = "entity_days";

    /** 개체 행을 만드는 조치 조건이 보는 레코드 필드(§3.4 "(카테고리, 필드[, action 값 목록])"). */
    public static final String ACTION_FIELD = "action";

    /** 이 원천이 받는 집계 kind(sources.json {@code aggregation_kinds}). {@code time_series}는 없다(4.13). */
    public static final List<String> AGGREGATION_KINDS = List.of("count", "distinct_count", "top_n", "group_by");

    /** "처음 본 것"의 지평(일) 기본값. storage.properties {@code entity.retention_days} 기본과 같다(F13). */
    public static final int DEFAULT_RETENTION_DAYS = 90;

    /** 값의 모양 — 무엇을 타입 칸({@code entity_ip}·{@code entity_port})에 넣고 값을 어떤 글자로 쓰는가. */
    public enum Shape {
        /** IP 필드. {@code entity_ip}에 값, 글자는 IPv4 점 십진·IPv6 RFC 5952 소문자. */
        IP,
        /** 이름이 {@code _port}로 끝나는 int32 필드. {@code entity_port}에 값, 글자는 10진. */
        PORT,
        /** 다른 정수 필드. 글자는 10진, 타입 칸 없음. */
        INTEGER,
        /** 문자열 필드. 글자는 레코드 값 그대로(ci 필드도 접지 않는다). */
        TEXT
    }

    /**
     * 모으는 종류 하나(storage.properties {@code entity.kinds}의 항목).
     *
     * @param category 원천 레코드의 카테고리(키 꼴 — 소문자)
     * @param field 값을 읽는 레코드 필드 이름 = {@code entity_kind}
     * @param shape 값의 모양
     * @param actions 비었으면 조건 없음. 아니면 {@code action} 비교 키가 이 가운데 하나인 레코드만
     */
    public record Kind(String category, String field, Shape shape, List<String> actions) {
        public Kind {
            Objects.requireNonNull(category, "category");
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(shape, "shape");
            actions = List.copyOf(actions);
        }
    }

    /**
     * 기본 종류(S12 결정 5, F13): threat {@code src_ip}·{@code dst_ip}·{@code signature}, traffic {@code src_ip}(막은 조치)·
     * {@code dst_port}(allow)·{@code app}. storage.properties 기본·columns.json {@code entity_seen.kinds}와 같은 순서·값이다.
     */
    public static final List<Kind> DEFAULT_KINDS = List.of(
            new Kind("threat", "src_ip", Shape.IP, List.of()),
            new Kind("threat", "dst_ip", Shape.IP, List.of()),
            new Kind("threat", "signature", Shape.TEXT, List.of()),
            new Kind("traffic", "src_ip", Shape.IP, List.of("deny", "reset", "rate_limit", "quarantine")),
            new Kind("traffic", "dst_port", Shape.PORT, List.of("allow")),
            new Kind("traffic", "app", Shape.TEXT, List.of()));

    /** 필드 정의(sources.json 순서). */
    private static final ClosedFieldRegistry FIELDS = new ClosedFieldRegistry.Builder()
            .add(DEVICE_TYPE, FieldType.INT32, Collation.NOT_APPLICABLE, "장비 유형 코드. 키의 일부")
            .add(DEVICE_ID, FieldType.INT64, Collation.NOT_APPLICABLE, "장비 ID. 키의 일부")
            .add(CATEGORY, FieldType.STRING, Collation.CASE_INSENSITIVE, "원천 레코드의 카테고리. 키의 일부")
            .add(KIND, FieldType.STRING, Collation.CASE_SENSITIVE, "개체 종류 = 레코드 필드 이름. 키의 일부")
            .add(VALUE, FieldType.STRING, Collation.CASE_SENSITIVE, "값의 정규 글자 표현. 키의 일부")
            .add(IP, FieldType.IP, Collation.NOT_APPLICABLE, "IP 종류면 그 IP")
            .add(PORT, FieldType.INT32, Collation.NOT_APPLICABLE, "포트 종류면 그 값")
            .add(FIRST_SEEN, FieldType.TIMESTAMP, Collation.NOT_APPLICABLE, "기간 끝 이전 보관된 모든 날의 처음 시각")
            .add(LAST_SEEN, FieldType.TIMESTAMP, Collation.NOT_APPLICABLE, "기간과 겹친 날들의 마지막 시각")
            .add(EVENTS, FieldType.INT64, Collation.NOT_APPLICABLE, "기간과 겹친 날들의 레코드 수")
            .add(DAYS, FieldType.INT32, Collation.NOT_APPLICABLE, "기간과 겹친 날 가운데 레코드가 있던 날 수")
            .build();

    /** 이 원천의 필드 레지스트리. 별칭이 없고 범위 필터를 모른다(모든 필드가 한 행에 있다). */
    public static final FieldRegistry REGISTRY = FIELDS;

    private EntitySource() {
    }

    /** sources.json 순서의 필드 이름. */
    public static List<String> fieldNames() {
        return FIELDS.names();
    }

    /** 넓힌 기간의 첫 날 = {@code from}의 UTC 날짜(§3.4 "⌊from⌋"). */
    public static LocalDate fromDay(Instant from) {
        return LocalDate.ofInstant(from, ZoneOffset.UTC);
    }

    /**
     * 넓힌 기간의 끝 날(포함하지 않음) = ⌈{@code to}⌉: {@code to}가 UTC 0시 정각이면 그날, 아니면 다음 날(F13 "H가 읽을 것").
     */
    public static LocalDate toDay(Instant to) {
        LocalDate day = LocalDate.ofInstant(to, ZoneOffset.UTC);
        return day.atStartOfDay(ZoneOffset.UTC).toInstant().equals(to) ? day : day.plusDays(1);
    }

    /**
     * 보관 지평의 첫 날 = 오늘(UTC) − 보관 일. 이보다 이른 날은 저장소 TTL이 아직 지우지 않았어도 읽지 않는다 — TTL은 날 파티션
     * 단위로 느슨하게 지워지므로(F13 "보관"), 읽는 쪽이 지평을 정확히 한다. 기준 구현·저장소 엔진이 같은 식을 쓴다.
     */
    public static LocalDate horizonDay(LocalDate todayUtc, int retentionDays) {
        return todayUtc.minusDays(retentionDays);
    }

    /**
     * 실제로 읽는 구간(응답 {@code meta.covered}, spec/ir/README.md §3.4): [max(⌊from⌋, 지평)날 0시, ⌈to⌉날 0시). 기간 전체가 지평
     * 앞이면 {@code from} = {@code to}인 빈 구간.
     *
     * @return 요청 범위와 같으면(날 경계에 맞고 지평 안) 빈 값 — 그때는 응답에 싣지 않는다
     */
    public static Optional<TimeRange> covered(TimeRange range, LocalDate todayUtc, int retentionDays) {
        LocalDate to = toDay(range.to());
        LocalDate from = fromDay(range.from());
        LocalDate horizon = horizonDay(todayUtc, retentionDays);
        if (from.isBefore(horizon)) {
            from = horizon;
        }
        if (from.isAfter(to)) {
            from = to;
        }
        Instant start = from.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant end = to.atStartOfDay(ZoneOffset.UTC).toInstant();
        if (start.equals(range.from()) && end.equals(range.to())) {
            return Optional.empty();
        }
        return Optional.of(new TimeRange(range.field(), start, end));
    }
}
