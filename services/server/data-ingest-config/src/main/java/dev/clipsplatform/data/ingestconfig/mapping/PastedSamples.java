package dev.clipsplatform.data.ingestconfig.mapping;

// 붙여넣은 샘플 글 → 줄 → 샘플(LogSample) + 형식 판별 (POST /api/v1/ingest/sample-suggestion, 작업 J44, log-onboarding.yaml
// PastedSampleRequest·PasteSplit).
//
// 글은 적대적 입력이다(docs/coding-rules.md §3.1). 크기(256 KiB)는 호출자가 먼저 막고, 여기서는 줄 수(200)·줄 길이(8192자)에
// 상한을 두고 넘는 것은 센다. 줄은 **byte 단위**로 LF에서 가른다 — 줄마다 정규식·문자열 split을 쓰지 않는다(AGENTS.md §5-6의
// 습관을 지킨다, 데이터 경로는 아니다). 형식 판별은 한 줄이 아니라 여러 줄을 본다: CSV 구분자는 줄마다 칸 수가 같은 것을 고른다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 붙여넣기 분할. 상태가 없다. */
public final class PastedSamples {

    /** spec 상한 표: 붙여넣은 글 UTF-8 256 KiB. 넘으면 413(호출자가 검사한다). */
    public static final int MAX_TEXT_BYTES = 256 * 1024;
    /** spec 상한 표: 샘플로 쓰는 줄. 미리보기 상한(200)과 같아 응답의 samples를 그대로 미리보기에 보낼 수 있다. */
    public static final int MAX_LINES = LogSamples.MAX_PREVIEW_SAMPLES;
    /** 형식 판별에 보는 줄 수. 제안 상한(50)과 같다. */
    static final int SNIFF_LINES = LogSamples.MAX_SUGGEST_SAMPLES;
    /** CSV 구분자 후보(spec sample-suggestion 2). 앞이 우선이다(칸 수가 같으면 쉼표). */
    private static final char[] CSV_DELIMITERS = {',', '\t', '|', ';'};
    /** CSV로 볼 최소 칸 수. 두 칸짜리는 우연히 구분자가 하나 들어간 글과 구별이 안 된다. */
    private static final int MIN_CSV_COLUMNS = 3;
    /** 칸 이름 줄의 이름 하나 길이 상한(spec PasteSplit.column_names, 엔진 이름 상한 128자 안). */
    static final int MAX_COLUMN_NAME = 128;
    /** 자동 판별에서 "이름 모양"으로 보는 칸 길이 상한. 이보다 긴 칸은 값으로 본다. */
    private static final int AUTO_HEADER_NAME = 64;

    private PastedSamples() {
    }

    /** CSV 첫 줄을 칸 이름 줄로 볼지(spec PastedSampleRequest.csv_header). */
    public enum HeaderMode {
        AUTO, FIRST_LINE, NONE;

        /** spec 값({@code auto|first_line|none}). 모르는 값은 빈 값. */
        public static Optional<HeaderMode> ofWire(String value) {
            return switch (value) {
                case "auto" -> Optional.of(AUTO);
                case "first_line" -> Optional.of(FIRST_LINE);
                case "none" -> Optional.of(NONE);
                default -> Optional.empty();
            };
        }
    }

    /**
     * 나눈 결과(spec PasteSplit + 판별한 형식).
     *
     * @param samples     줄마다 샘플 하나(칸 이름 줄은 빠진다). 많아야 {@link #MAX_LINES}건
     * @param total       글의 줄 수(빈 줄·칸 이름 줄 포함)
     * @param empty       비었거나 공백뿐이라 건너뛴 줄
     * @param dropped     줄 수 상한을 넘어 버린 줄
     * @param truncated   길이 상한을 넘어 자른 줄
     * @param headerLine  칸 이름 줄로 본 첫 줄
     * @param columnNames 칸 이름 줄에서 읽은 이름(col_1부터 순서대로)
     * @param envelope    첫 샘플의 syslog 봉투({@code none|syslog_rfc3164|syslog_rfc5424})
     * @param format      판별한(또는 받은) 형식
     * @param formatConfidence 판별 확신도
     * @param csvDelimiter CSV면 고른 구분자
     */
    public record Split(List<LogSamples.Sample> samples, int total, int empty, int dropped, int truncated,
            Optional<String> headerLine, List<String> columnNames, String envelope, String format,
            double formatConfidence, Optional<Character> csvDelimiter) {

        public Split {
            samples = List.copyOf(samples);
            columnNames = List.copyOf(columnNames);
        }

        /** 이 형식으로 샘플을 가를 때 쓰는 선택 사항(구분자만 판별값이고 나머지는 spec 기본값). */
        public MappingDocument.FormatOptions options() {
            return new MappingDocument.FormatOptions("auto", csvDelimiter.map(String::valueOf), false, "none",
                    Optional.empty(), Optional.empty(), true, "last", "index", 8);
        }

        /** spec PasteSplit. */
        public JsonObject json() {
            List<Json> names = new ArrayList<>();
            columnNames.forEach(name -> names.add(Json.of(name)));
            return JsonObject.builder().put("lines_total", total).put("lines_used", samples.size())
                    .put("lines_empty", empty).put("lines_dropped", dropped).put("lines_truncated", truncated)
                    .put("header_line", headerLine.map(Json::of).orElse(Json.ofNull()))
                    .put("column_names", new dev.clipsplatform.data.query.json.JsonArray(names))
                    .put("detected_envelope", envelope)
                    .put("csv_delimiter", csvDelimiter.map(c -> Json.of(String.valueOf(c))).orElse(Json.ofNull()))
                    .build();
        }
    }

    /** 자르기 전 줄 하나. */
    private record Line(String text, int sizeBytes, boolean truncated) {
    }

    /**
     * 나눈다.
     *
     * @param utf8       붙여넣은 글(UTF-8). 크기는 호출자가 {@link #MAX_TEXT_BYTES}로 막았다
     * @param protocol   샘플의 리스너 프로토콜(검사한 값)
     * @param port       샘플의 리스너 포트(검사한 값)
     * @param now        샘플의 {@code received_at}
     * @param formatHint 관리자가 정한 형식. 비면 판별한다
     * @param headerMode CSV 칸 이름 줄
     */
    public static Split split(byte[] utf8, String protocol, long port, Instant now, Optional<String> formatHint,
            HeaderMode headerMode) {
        int total = 0;
        int empty = 0;
        int dropped = 0;
        int truncated = 0;
        // 칸 이름 줄이 하나 빠질 수 있어 한 줄 더 받아 둔다.
        List<Line> lines = new ArrayList<>();
        int start = startsWithBom(utf8) ? 3 : 0;
        int at = start;
        while (at <= utf8.length) {
            int end = at;
            while (end < utf8.length && utf8[end] != '\n') {
                end++;
            }
            boolean lastWithoutNewline = end == utf8.length;
            if (!(lastWithoutNewline && end == at && total > 0)) {
                // 글이 LF로 끝나면 그 뒤의 빈 조각은 줄이 아니다.
                total++;
                int stop = end > at && utf8[end - 1] == '\r' ? end - 1 : end;
                if (blank(utf8, at, stop)) {
                    empty++;
                } else if (lines.size() > MAX_LINES) {
                    dropped++;
                } else {
                    Line line = line(utf8, at, stop);
                    truncated += line.truncated() ? 1 : 0;
                    lines.add(line);
                }
            }
            at = end + 1;
        }

        List<String> bodies = new ArrayList<>();
        for (int i = 0; i < Math.min(lines.size(), SNIFF_LINES); i++) {
            bodies.add(SampleParser.syslogBody(lines.get(i).text()).stripLeading());
        }
        String envelope = lines.isEmpty() ? "none" : envelope(lines.get(0).text());
        Sniffed sniffed = formatHint.map(f -> new Sniffed(f, 1.0, f.equals("csv") ? delimiter(bodies) : Optional.empty()))
                .orElseGet(() -> sniff(bodies));

        Optional<String> headerLine = Optional.empty();
        List<String> columnNames = List.of();
        if ("csv".equals(sniffed.format()) && !lines.isEmpty() && headerMode != HeaderMode.NONE) {
            char delimiter = sniffed.delimiter().orElse(',');
            List<String> first = SampleParser.csv(bodies.get(0), delimiter);
            boolean header = headerMode == HeaderMode.FIRST_LINE
                    || bodies.size() >= 2 && looksLikeHeader(first, SampleParser.csv(bodies.get(1), delimiter));
            if (header) {
                headerLine = Optional.of(lines.get(0).text());
                columnNames = names(first);
                lines.remove(0);
            }
        }
        while (lines.size() > MAX_LINES) {
            lines.remove(lines.size() - 1);
            dropped++;
        }
        List<LogSamples.Sample> samples = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            samples.add(sample("paste-" + (i + 1), lines.get(i), protocol, port, now));
        }
        return new Split(samples, total, empty, dropped, truncated, headerLine, columnNames, envelope,
                sniffed.format(), sniffed.confidence(), sniffed.delimiter());
    }

    private static boolean startsWithBom(byte[] utf8) {
        return utf8.length >= 3 && (utf8[0] & 0xFF) == 0xEF && (utf8[1] & 0xFF) == 0xBB && (utf8[2] & 0xFF) == 0xBF;
    }

    private static boolean blank(byte[] utf8, int from, int to) {
        for (int i = from; i < to; i++) {
            if (utf8[i] != ' ' && utf8[i] != '\t' && utf8[i] != '\r') {
                return false;
            }
        }
        return true;
    }

    /** 줄 하나를 글자로. 깨진 UTF-8은 대체 문자로 바뀐다(화면에 글자로만 보인다). 8192자를 넘으면 자른다. */
    private static Line line(byte[] utf8, int from, int to) {
        String text = new String(utf8, from, to - from, StandardCharsets.UTF_8);
        if (text.length() <= LogSamples.MAX_RAW_CHARS) {
            return new Line(text, to - from, false);
        }
        int cut = LogSamples.MAX_RAW_CHARS;
        if (Character.isHighSurrogate(text.charAt(cut - 1))) {
            cut--;
        }
        return new Line(text.substring(0, cut), to - from, true);
    }

    private static LogSamples.Sample sample(String id, Line line, String protocol, long port, Instant now) {
        JsonObject json = JsonObject.builder().put("id", id).put("candidate_id", Json.ofNull())
                .put("received_at", now.toString()).put("sender_ip", "")
                .put("listener", JsonObject.builder().put("protocol", protocol).put("port", port).build())
                .put("raw", line.text()).put("raw_truncated", line.truncated()).put("size_bytes", line.sizeBytes())
                .build();
        return new LogSamples.Sample(json, id, "", protocol, port, line.text());
    }

    /** 봉투: {@code <PRI>} 뒤가 "숫자 SP"면 RFC 5424, 그 밖의 {@code <PRI>}는 RFC 3164. */
    static String envelope(String raw) {
        if (raw.isEmpty() || raw.charAt(0) != '<') {
            return "none";
        }
        int close = raw.indexOf('>');
        if (close < 2 || close > 4) {
            return "none";
        }
        for (int i = 1; i < close; i++) {
            if (raw.charAt(i) < '0' || raw.charAt(i) > '9') {
                return "none";
            }
        }
        boolean versioned = close + 2 < raw.length() && raw.charAt(close + 1) >= '1' && raw.charAt(close + 1) <= '9'
                && raw.charAt(close + 2) == ' ';
        return versioned ? "syslog_rfc5424" : "syslog_rfc3164";
    }

    /** 판별 결과. */
    private record Sniffed(String format, double confidence, Optional<Character> delimiter) {
    }

    /**
     * 여러 줄을 보고 형식을 고른다. CEF·LEEF·JSON은 첫 줄 머리로 확실히 안다(SampleParser.detect). 그 밖에는 줄마다
     * key=value가 셋 이상이면 kv, 아니면 칸 수가 줄마다 같은 CSV 구분자, 그것도 없으면 첫 줄 판별을 따른다.
     */
    private static Sniffed sniff(List<String> bodies) {
        if (bodies.isEmpty()) {
            return new Sniffed("unknown", 0.2, Optional.empty());
        }
        SampleParser.Detection first = SampleParser.detect(bodies.get(0));
        if (List.of("cef", "leef", "json").contains(first.format())) {
            return new Sniffed(first.format(), first.confidence(), Optional.empty());
        }
        int kvLines = 0;
        for (String body : bodies) {
            kvLines += SampleParser.kv(body, " ", "=").size() >= 3 ? 1 : 0;
        }
        if (kvLines * 2 > bodies.size()) {
            return new Sniffed("kv", kvLines == bodies.size() ? 0.85 : 0.7, Optional.empty());
        }
        Optional<Character> delimiter = delimiter(bodies);
        if (delimiter.isPresent()) {
            return new Sniffed("csv", bodies.size() >= 2 ? 0.85 : 0.6, delimiter);
        }
        return new Sniffed(first.format(), first.confidence(),
                "csv".equals(first.format()) ? Optional.of(',') : Optional.empty());
    }

    /** 줄마다 칸 수가 같고 {@link #MIN_CSV_COLUMNS} 이상인 구분자 중 칸이 가장 많은 것. 없으면 빈 값. */
    static Optional<Character> delimiter(List<String> bodies) {
        Optional<Character> best = Optional.empty();
        int bestColumns = 0;
        for (char candidate : CSV_DELIMITERS) {
            int columns = -1;
            boolean consistent = !bodies.isEmpty();
            for (String body : bodies) {
                int count = SampleParser.csv(body, candidate).size();
                if (columns < 0) {
                    columns = count;
                } else if (count != columns) {
                    consistent = false;
                    break;
                }
            }
            if (consistent && columns >= MIN_CSV_COLUMNS && columns > bestColumns) {
                best = Optional.of(candidate);
                bestColumns = columns;
            }
        }
        return best;
    }

    /**
     * 칸 이름 줄인가(자동 판별). 칸 수가 둘째 줄과 같고, 모든 칸이 이름 모양이고, 둘째 줄에는 이름 모양이 아닌 칸이 있다
     * (값 줄은 숫자·IP·시각처럼 이름이 될 수 없는 글자를 갖는다). 둘 다 이름 모양이면 값 줄로 본다 — 머리를 잘못 빼면
     * 샘플 한 건을 잃지만, 값 줄을 머리로 보면 제안 근거가 틀어진다.
     */
    static boolean looksLikeHeader(List<String> first, List<String> second) {
        if (first.size() != second.size() || first.size() < MIN_CSV_COLUMNS) {
            return false;
        }
        for (String column : first) {
            if (!nameLike(column.strip())) {
                return false;
            }
        }
        for (String column : second) {
            if (!nameLike(column.strip())) {
                return true;
            }
        }
        return false;
    }

    /** 이름 모양: 글자나 밑줄로 시작하고 영숫자·{@code _ . -}만, 64자 이하. */
    private static boolean nameLike(String text) {
        if (text.isEmpty() || text.length() > AUTO_HEADER_NAME) {
            return false;
        }
        char head = text.charAt(0);
        if (!(Character.isLetter(head) || head == '_')) {
            return false;
        }
        for (int i = 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '_' || c == '.' || c == '-')) {
                return false;
            }
        }
        return true;
    }

    /** 칸 이름 줄의 이름. 앞뒤 공백을 떼고 128자에서 자른다. 512개를 넘는 칸은 SampleParser가 이미 버린다. */
    private static List<String> names(List<String> columns) {
        List<String> out = new ArrayList<>();
        for (String column : columns) {
            String name = column.strip();
            out.add(name.length() <= MAX_COLUMN_NAME ? name : name.substring(0, MAX_COLUMN_NAME));
        }
        return out;
    }
}
