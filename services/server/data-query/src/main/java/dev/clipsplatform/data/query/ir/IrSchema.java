package dev.clipsplatform.data.query.ir;

/**
 * IR 스키마가 정한 상수. spec/ir/*.schema.json을 한 곳에 옮긴 것이다.
 *
 * <p>스키마와 이 값이 어긋나면 {@code IrSchemaDriftTest}가 실패한다. 그래서 값을 코드 여기저기에
 * 적지 않고 여기만 본다.
 */
public final class IrSchema {

    /** 질의 문서의 IR 메이저 버전. 생략할 수 없다. */
    public static final String VERSION = "v0";

    /** {@code $comment} 길이 상한. */
    public static final int COMMENT_MAX_LENGTH = 1024;

    /** 필드 이름 문자 규칙. 어떤 이름이 유효한지는 스키마 레지스트리(A1)가 정한다. */
    public static final String FIELD_NAME_PATTERN = "^[A-Za-z_][A-Za-z0-9_.-]*$";
    public static final int FIELD_NAME_MAX_LENGTH = 128;

    /** 문자열 리터럴 길이 상한. */
    public static final int STRING_LITERAL_MAX_LENGTH = 4096;

    /** 국가 코드: ISO 3166-1 alpha-2 대문자. */
    public static final String COUNTRY_PATTERN = "^[A-Z]{2}$";

    /** 시계열 간격 표기. */
    public static final String INTERVAL_PATTERN = "^[1-9][0-9]{0,4}[smhd]$";

    /** 지표 별칭 표기. */
    public static final String METRIC_ALIAS_PATTERN = "^[a-z][a-z0-9_]{0,63}$";

    /** {@code and}·{@code or}의 자식 수. */
    public static final int NODE_LIST_MIN_ITEMS = 1;
    public static final int NODE_LIST_MAX_ITEMS = 256;

    /** {@code in.values} 개수. */
    public static final int IN_VALUES_MAX_ITEMS = 4096;

    /** 부분 일치 값 길이. */
    public static final int MATCH_VALUE_MAX_LENGTH = 1024;

    /** 검색 정렬 키 개수. */
    public static final int SORT_MAX_ITEMS = 4;

    /** 투영 필드 개수. */
    public static final int FIELDS_MAX_ITEMS = 256;

    /** 커서 길이. */
    public static final int CURSOR_MAX_LENGTH = 4096;

    /** 검색 {@code limit}. 생략하면 {@link #DEFAULT_LIMIT}. */
    public static final int LIMIT_MIN = 1;
    public static final int LIMIT_MAX = 1_000_000;
    public static final int DEFAULT_LIMIT = 100;

    /** {@code top_n.limit}. */
    public static final int TOP_N_LIMIT_MAX = 10_000;

    /** {@code time_series.group_by} 차원 수와 계열 수 상한. */
    public static final int TIME_SERIES_GROUP_BY_MAX_ITEMS = 2;
    public static final int TIME_SERIES_LIMIT_MAX = 1_000;

    /** {@code group_by.fields} 차원 수. */
    public static final int GROUP_BY_FIELDS_MAX_ITEMS = 4;

    /** {@code group_by.limit}. */
    public static final int GROUP_BY_LIMIT_MAX = 100_000;

    /** 지표 개수. */
    public static final int METRICS_MAX_ITEMS = 8;

    /** 집계 정렬 키 개수. */
    public static final int AGG_SORT_MAX_ITEMS = 4;

    /** aggregation.schema.json {@code GroupBy.having.maxItems} (S13). */
    public static final int HAVING_MAX_ITEMS = 4;

    /** 시계열 버킷 컬럼 이름 (spec/ir/README.md §5). */
    public static final String BUCKET_COLUMN = "bucket_start";

    private IrSchema() {
    }
}
