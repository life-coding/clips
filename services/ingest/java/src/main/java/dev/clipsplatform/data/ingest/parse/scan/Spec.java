package dev.clipsplatform.data.ingest.parse.scan;

import dev.clipsplatform.data.schema.Parsers;

/**
 * 형식 정의를 스캐너가 바로 쓰는 모양으로 푼 것(작업 A10). Go {@code internal/parse/scan.Spec}과 같다.
 *
 * <p>스레드 안전: 불변이다. 여러 스캐너가 함께 쓴다.
 */
public final class Spec {

    // 봉투 종류 (Parsers.Framing 순서).
    public static final int FRAMING_NONE = 0;
    public static final int FRAMING_SYSLOG_RFC5424 = 1;
    public static final int FRAMING_SYSLOG_RFC3164 = 2;
    public static final int FRAMING_SYSLOG = 3;

    // 본문 종류 (Parsers.BodyKind 순서).
    public static final int BODY_DELIMITED = 0;
    public static final int BODY_LEEF = 1;
    public static final int BODY_CEF = 2;
    public static final int BODY_KV = 3;
    public static final int BODY_JSON = 4;

    final int framing;
    final boolean framingRequired;
    final int body;
    final int minFields;
    final int maxLineBytes;
    final int maxFields;
    final int maxFieldBytes;
    final byte delimiter;
    /** delimited 따옴표. 0이면 해석하지 않는다. */
    final byte quote;
    final int headerCount;
    final byte headerSep;
    /** leef 2.0 속성 구분자 헤더 칸 번호. 없으면 -1. */
    final int pairSepHeader;
    final byte pairSep;
    final byte kvSep;
    /** kv 따옴표. 0이면 없다. */
    final byte quote1;
    final byte quote2;
    final boolean backslash;
    final boolean arraysSkip;
    final int maxDepth;

    /**
     * @param minFields 칸 수 하한(delimited 칸, leef·cef 헤더 칸, kv·json 쌍)
     * @param quoteChars kv 따옴표 바이트들(0~2개)
     */
    public Spec(int framing, boolean framingRequired, int body, int minFields, int maxLineBytes, int maxFields,
                int maxFieldBytes, byte delimiter, byte quote, int headerCount, byte headerSep, int pairSepHeader,
                byte pairSep, byte kvSep, byte[] quoteChars, boolean backslash, boolean arraysSkip, int maxDepth) {
        this.framing = framing;
        this.framingRequired = framingRequired;
        this.body = body;
        this.minFields = minFields;
        this.maxLineBytes = maxLineBytes;
        this.maxFields = maxFields;
        this.maxFieldBytes = maxFieldBytes;
        this.delimiter = delimiter;
        this.quote = quote;
        this.headerCount = headerCount;
        this.headerSep = headerSep;
        this.pairSepHeader = pairSepHeader;
        this.pairSep = pairSep;
        this.kvSep = kvSep;
        this.quote1 = quoteChars.length > 0 ? quoteChars[0] : 0;
        this.quote2 = quoteChars.length > 1 ? quoteChars[1] : (quoteChars.length > 0 ? quoteChars[0] : 0);
        this.backslash = backslash;
        this.arraysSkip = arraysSkip;
        this.maxDepth = maxDepth;
    }

    /** 생성된 파서 정의에서 만든다. */
    public static Spec of(Parsers.Parser p) {
        return new Spec(p.framing().ordinal(), p.framingRequired(), p.body().ordinal(), p.minFields(),
                p.limits().maxLineBytes(), p.limits().maxFields(), p.limits().maxFieldBytes(), p.delimiter(), p.quote(),
                p.header().size(), p.headerSep(), p.pairSepHeader(), p.pairSep(), p.kvSep(),
                p.quoteChars().getBytes(java.nio.charset.StandardCharsets.US_ASCII), p.backslashEscape(),
                p.arrays() == Parsers.ArrayMode.SKIP, p.maxDepth());
    }

    /** 본문 종류({@code BODY_*}). */
    public int body() {
        return body;
    }
}
