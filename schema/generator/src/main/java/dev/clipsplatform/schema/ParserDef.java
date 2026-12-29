package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 파서 정의 하나 ({@code schema/parsers/*.json}). 선언형이고, 코드로 장비를 분기하지 않는다 (ADR-0009).
 *
 * <p>봉투({@link Framing}) + 본문({@link BodyKind}) 두 층이다(작업 A10). 모든 분할은 byte 단위로 할 수 있는 형태다 —
 * 구분자 한 바이트, 칸 순서, 키=값, 따옴표·이스케이프 상태 기계. 정규식이 필요한 요소를 넣지 않는다 (AGENTS.md §5.6).
 *
 * @param deviceTypes     선택 키의 장비 종류 (device-type.json의 name)
 * @param formatVersion   선택 키의 포맷 버전
 * @param framing         줄에서 본문을 꺼내는 방법
 * @param framingRequired false면 봉투가 없거나 깨진 줄도 줄 전체를 본문으로 받는다
 * @param moduleSource    로그 종류(module)를 고르는 값의 자리
 * @param minFields       이 수보다 칸이 적으면 거절한다. delimited는 칸, leef·cef는 헤더 칸, kv·json은 쌍(잎) 수
 * @param limits          줄·칸 상한. 코드가 아니라 콘텐츠로 조정한다
 * @param duplicateKey    이름 있는 칸에 같은 이름이 둘 이상일 때
 * @param delimiter       delimited의 칸 구분자
 * @param quote           delimited의 따옴표 바이트(RFC 4180). 0이면 따옴표를 해석하지 않는다
 * @param header          leef·cef의 헤더. 다른 형식이면 null
 * @param pairDelimiter   leef·kv의 쌍 구분자(leef 2.0은 헤더가 정하면 그 값이 이긴다)
 * @param kvSeparator     leef·kv의 키·값 구분자
 * @param quoteChars      kv 값을 감쌀 수 있는 따옴표 바이트들(0~2개). 빈 문자열이면 따옴표를 해석하지 않는다
 * @param backslashEscape kv 따옴표 값 안의 백슬래시 이스케이프를 푼다
 * @param arrays          json 배열을 펴는 방법
 * @param maxDepth        json 중첩 상한
 * @param shape           형식 묶음(S16, docs/spec/ingest-config.md §4.3.1). 묶음에 들지 않으면 null
 */
public record ParserDef(
        String id,
        List<String> deviceTypes,
        String formatVersion,
        Framing framing,
        boolean framingRequired,
        BodyKind bodyKind,
        ModuleSource moduleSource,
        int minFields,
        Limits limits,
        String defaultTimezone,
        DuplicateKey duplicateKey,
        byte delimiter,
        byte quote,
        Header header,
        byte pairDelimiter,
        byte kvSeparator,
        String quoteChars,
        boolean backslashEscape,
        ArrayMode arrays,
        int maxDepth,
        Shape shape) {

    /** 형식 묶음 이름 모양(ingest-config.md §4.3.1). */
    static final java.util.regex.Pattern SHAPE_GROUP = java.util.regex.Pattern.compile("^[a-z][a-z0-9_-]{0,31}$");
    static final int SHAPE_ORDER_MAX = 1000;
    static final int SHAPE_WHEN_MAX = 4;
    static final int SHAPE_BYTES_MAX = 32;
    static final int SHAPE_WITHIN_MAX = 1024;
    static final int SHAPE_GROUP_MIN = 2;
    static final int SHAPE_GROUP_MAX = 8;

    /**
     * 형식 묶음의 멤버 정보(S16). 같은 {@code group}의 정의들이 한 묶음이고, ingest가 줄 머리 바이트 비교로 고른다.
     *
     * @param group 묶음 이름
     * @param order 묶음 안의 순서(작은 것부터)
     * @param when  모두 맞아야 이 정의다. 비었으면 묶음의 기본 정의(맨 마지막)
     */
    public record Shape(String group, int order, List<Check> when) {
        public Shape {
            when = List.copyOf(when);
        }

        /** 기본 정의인가(조건 없음). */
        public boolean isDefault() {
            return when.isEmpty();
        }
    }

    /**
     * 줄 머리 비교 하나(S16). 정규식이 아니라 정해진 바이트 비교다.
     *
     * @param bytes  비교할 바이트열(출력 가능한 ASCII 1~32바이트)
     * @param within 0이면 {@code starts_with}(0번째 바이트부터 같다), 양수면 {@code contains}(앞 within 바이트 안에서 시작해 끝난다)
     */
    public record Check(String bytes, int within) {
        /** starts_with인가. */
        public boolean prefix() {
            return within == 0;
        }
    }

    /**
     * 봉투가 내놓는 이름 있는 칸. 순서가 곧 정적 번호(0부터)다 — ingest Go·Java의 형식 스캐너가 같은 번호를 쓴다.
     * RFC 5424 구조화 데이터는 줄마다 이름이 달라 여기 없다({@code syslog.sd.<SD-ID>.<PARAM>}, 동적 이름).
     */
    public static final List<String> ENVELOPE_FIELDS = List.of(
            "syslog.pri", "syslog.facility", "syslog.severity", "syslog.version", "syslog.timestamp",
            "syslog.hostname", "syslog.app_name", "syslog.procid", "syslog.msgid");

    /** CEF 헤더 칸 수(Version·Vendor·Product·Version·SignatureID·Name·Severity). ArcSight CEF 문서. */
    static final int CEF_HEADER_COLUMNS = 7;

    /** JSON 중첩 상한의 기본값과 상한. 깊이 스택을 이 크기로 미리 잡는다(docs/coding-rules.md §3.1 역직렬화 폭탄). */
    static final int DEFAULT_MAX_DEPTH = 8;
    static final int MAX_MAX_DEPTH = 32;

    public ParserDef {
        // 콘텐츠는 읽은 뒤 바뀌지 않는다. 방어적 복사를 생성자에 두어 불변을
        // 구조로 보장한다 (docs/coding-rules.md §4 Java: 불변을 기본으로 한다).
        deviceTypes = List.copyOf(deviceTypes);
    }

    public enum Framing {
        /** 줄 전체가 본문이다. */
        NONE,
        /** RFC 5424 syslog 헤더를 벗겨낸 MSG가 본문이다. */
        SYSLOG_RFC5424,
        /** RFC 3164(BSD) syslog 헤더를 벗겨낸 MSG가 본문이다. */
        SYSLOG_RFC3164,
        /** 자동: {@code <PRI>} 뒤가 '숫자 SP'면 5424, 아니면 3164. */
        SYSLOG
    }

    public enum BodyKind {
        /** 구분자 한 바이트로 가른 칸 목록. 칸 순서가 원천 fields 순서다. 선택으로 RFC 4180 따옴표. */
        DELIMITED,
        /** LEEF 1.0·2.0: 파이프 헤더 + 구분자로 가른 key=value. */
        LEEF,
        /** CEF: 파이프 헤더 7칸 + 확장 key=value(값에 공백 허용, 다음 ' key='에서 끝난다). */
        CEF,
        /** key=value 나열. */
        KV,
        /** 한 줄에 JSON 객체 하나. 중첩은 점 경로. */
        JSON
    }

    public enum DuplicateKey {
        /** 뒤의 값이 이긴다(기본, 기존 LEEF 동작). */
        LAST,
        /** 앞의 값이 이긴다. */
        FIRST,
        /** 그 줄을 duplicate_key로 거절한다. */
        REJECT
    }

    public enum ArrayMode {
        /** 배열 원소를 번호 경로({@code a.0.b})로 편다. */
        INDEX,
        /** 배열을 건너뛴다(문법은 검사한다). */
        SKIP
    }

    /**
     * 로그 종류를 고르는 값의 자리.
     *
     * @param kind   자리 종류
     * @param column {@link Kind#COLUMN}의 칸 번호. 아니면 -1
     * @param name   {@link Kind#HEADER}·{@link Kind#KEY}의 칸 이름, {@link Kind#CONST}의 원천 logId. COLUMN이면 빈 문자열
     */
    public record ModuleSource(Kind kind, int column, String name) {

        public enum Kind {
            /** delimited의 칸 번호. */
            COLUMN,
            /** 정적 이름 칸: 봉투({@link #ENVELOPE_FIELDS}) 또는 leef·cef 헤더. */
            HEADER,
            /** 본문 키: kv 키, CEF 확장 키, LEEF 속성, JSON 경로. */
            KEY,
            /** 정의가 다루는 로그 종류가 하나뿐이다. 줄에서 읽지 않는다. */
            CONST
        }
    }

    /**
     * @param maxLineBytes  줄 하나의 상한
     * @param maxFields     칸 수 상한(이름 칸은 봉투·헤더·쌍·잎·SD 파라미터를 모두 합친 수)
     * @param maxFieldBytes 칸 하나의 상한
     */
    public record Limits(int maxLineBytes, int maxFields, int maxFieldBytes) {
    }

    /**
     * leef·cef의 헤더.
     *
     * @param columns            헤더 칸 이름(정적 이름. 봉투 이름 뒤에 번호가 이어진다)
     * @param delimiter          헤더 구분자
     * @param pairDelimiterIndex leef 2.0에서 속성 구분자를 지정하는 헤더 칸 번호. 없으면 -1. 있으면 마지막 칸이어야 한다
     *                           (LEEF 1.0에는 그 칸이 없으므로 빼고 읽는다)
     */
    public record Header(List<String> columns, byte delimiter, int pairDelimiterIndex) {

        public Header {
            columns = List.copyOf(columns);
        }
    }

    /** delimited의 module 칸 번호. COLUMN이 아니면 -1. */
    public int moduleIdColumn() {
        return moduleSource.kind() == ModuleSource.Kind.COLUMN ? moduleSource.column() : -1;
    }

    /** 이 정의가 내놓는 정적 이름: 봉투 이름 + 헤더 칸 이름. 순서가 정적 번호다. */
    public List<String> staticNames() {
        if (header == null) {
            return ENVELOPE_FIELDS;
        }
        List<String> names = new java.util.ArrayList<>(ENVELOPE_FIELDS);
        names.addAll(header.columns());
        return List.copyOf(names);
    }

    public static Map<String, ParserDef> loadAll(Path parsersDir) {
        Map<String, ParserDef> loaded = new LinkedHashMap<>();
        try (Stream<Path> files = Files.list(parsersDir)) {
            files.filter(p -> Content.fileNameOf(p).endsWith(".json"))
                    .filter(p -> !Content.fileNameOf(p).equals("parse-rules.json"))
                    .sorted()
                    .forEach(file -> {
                        ParserDef def = read(Content.read(file), Content.fileNameOf(file));
                        loaded.put(def.id(), def);
                    });
        } catch (IOException e) {
            throw new UncheckedIOException("파서 정의 디렉터리 읽기 실패: " + parsersDir, e);
        }
        checkShapeGroups(loaded.values());
        checkDeviceTypeUnits(loaded.values());
        return Content.ordered(loaded);
    }

    /**
     * 한 장비 유형을 다루는 콘텐츠 정의가 둘 이상이면 모두 **같은 형식 묶음**이어야 한다(ingest-config.md §4.11 "기본 제공 묶음 정하기",
     * IC-D31). 기본 제공 묶음 = 그 장비 유형의 콘텐츠 정의 전부라서, 묶음 밖의 정의 둘은 줄마다 고를 수 없다(조건 없는 형식 칸 둘 —
     * §4.12 R5-a). ingest(confsync)와 server(ContentPack)가 이 전제로 장비 유형 기본을 푼다.
     *
     * @throws IllegalStateException 규칙 위반
     */
    static void checkDeviceTypeUnits(java.util.Collection<ParserDef> defs) {
        Map<String, java.util.Set<String>> units = new java.util.TreeMap<>();
        Map<String, List<String>> owners = new java.util.TreeMap<>();
        for (ParserDef d : defs) {
            String unit = d.shape() != null ? "형식 묶음 '" + d.shape().group() + "'" : "정의 '" + d.id() + "'";
            for (String type : d.deviceTypes()) {
                units.computeIfAbsent(type, t -> new java.util.TreeSet<>()).add(unit);
                owners.computeIfAbsent(type, t -> new java.util.ArrayList<>()).add(d.id());
            }
        }
        units.forEach((type, u) -> {
            if (u.size() > 1) {
                throw new IllegalStateException("장비 유형 '" + type + "'을 다루는 콘텐츠 정의 " + owners.get(type)
                        + "가 한 형식 묶음이 아니다(" + String.join(", ", u) + ") — 둘 이상이면 같은 select.shape.group으로 묶는다"
                        + "(ingest-config.md §4.11)");
            }
        });
    }

    /**
     * 형식 묶음끼리의 규칙(ingest-config.md §4.3.1 "검증"): 묶음 크기 2~8, 묶음 안 {@code device_types} 같음, {@code order} 유일,
     * 기본 정의 0~1개. ingest의 사용자 묶음 컴파일(mapcompile)이 같은 규칙을 지킨다.
     *
     * @throws IllegalStateException 규칙 위반
     */
    static void checkShapeGroups(java.util.Collection<ParserDef> defs) {
        Map<String, List<ParserDef>> groups = new java.util.TreeMap<>();
        for (ParserDef d : defs) {
            if (d.shape() != null) {
                groups.computeIfAbsent(d.shape().group(), g -> new java.util.ArrayList<>()).add(d);
            }
        }
        groups.forEach((group, members) -> {
            String where = "형식 묶음 '" + group + "'";
            if (members.size() < SHAPE_GROUP_MIN || members.size() > SHAPE_GROUP_MAX) {
                throw new IllegalStateException(where + ": 정의가 " + members.size() + "개다 — "
                        + SHAPE_GROUP_MIN + "~" + SHAPE_GROUP_MAX + "개여야 한다(하나뿐이면 묶음이 필요 없다)");
            }
            java.util.Set<String> types = new java.util.TreeSet<>(members.get(0).deviceTypes());
            java.util.Set<Integer> orders = new java.util.HashSet<>();
            int defaults = 0;
            for (ParserDef m : members) {
                if (!types.equals(new java.util.TreeSet<>(m.deviceTypes()))) {
                    throw new IllegalStateException(where + ": 정의 '" + m.id() + "'의 device_types가 묶음의 다른 정의와 다르다");
                }
                if (!orders.add(m.shape().order())) {
                    throw new IllegalStateException(where + ": order " + m.shape().order() + "가 두 번 나온다");
                }
                if (m.shape().isDefault()) {
                    defaults++;
                }
            }
            if (defaults > 1) {
                throw new IllegalStateException(where + ": 기본 정의(when 없음)가 " + defaults + "개다 — 0~1개");
            }
        });
    }

    /** {@code select.shape}를 읽고 정의 하나 안의 규칙을 본다. 없으면 null. */
    static Shape readShape(JsonNode select, String where) {
        JsonNode node = select.get("shape");
        if (node == null || node.isNull()) {
            return null;
        }
        String w = where + " / select.shape";
        String group = Content.requireText(node, "group", w);
        if (!SHAPE_GROUP.matcher(group).matches()) {
            throw new IllegalStateException(w + ": group '" + group + "'은 ^[a-z][a-z0-9_-]{0,31}$ 꼴이어야 한다");
        }
        JsonNode orderNode = Content.requireNode(node, "order", w);
        if (!orderNode.isIntegralNumber() || orderNode.asInt() < 0 || orderNode.asInt() > SHAPE_ORDER_MAX) {
            throw new IllegalStateException(w + ": order는 0~" + SHAPE_ORDER_MAX + " 정수다");
        }
        List<Check> checks = new java.util.ArrayList<>();
        JsonNode when = node.get("when");
        if (when != null && !when.isNull()) {
            if (!when.isArray() || when.isEmpty() || when.size() > SHAPE_WHEN_MAX) {
                throw new IllegalStateException(w + ": when은 1~" + SHAPE_WHEN_MAX + "개 배열이다(기본 정의면 when을 빼낸다)");
            }
            int i = 0;
            for (JsonNode c : when) {
                String cw = w + " / when[" + i++ + "]";
                boolean prefix = c.has("starts_with");
                boolean contains = c.has("contains");
                if (prefix == contains) {
                    throw new IllegalStateException(cw + ": starts_with와 contains 중 하나만 적는다");
                }
                String bytes = c.path(prefix ? "starts_with" : "contains").asText("");
                checkShapeBytes(bytes, cw);
                int within = 0;
                if (contains) {
                    JsonNode wn = c.get("within");
                    if (wn == null || !wn.isIntegralNumber() || wn.asInt() < 1 || wn.asInt() > SHAPE_WITHIN_MAX) {
                        throw new IllegalStateException(cw + ": contains에는 within 1~" + SHAPE_WITHIN_MAX + "이 있어야 한다");
                    }
                    within = wn.asInt();
                    if (within < bytes.length()) {
                        throw new IllegalStateException(cw + ": within(" + within + ")이 contains 길이보다 짧다 — 늘 거짓이다");
                    }
                } else if (c.has("within")) {
                    throw new IllegalStateException(cw + ": within은 contains에만 쓴다");
                }
                java.util.Iterator<String> names = c.fieldNames();
                while (names.hasNext()) {
                    String n = names.next();
                    if (!n.equals("starts_with") && !n.equals("contains") && !n.equals("within") && !Content.isComment(n)) {
                        throw new IllegalStateException(cw + ": 모르는 칸 '" + n + "'");
                    }
                }
                checks.add(new Check(bytes, within));
            }
        }
        return new Shape(group, orderNode.asInt(), checks);
    }

    /** 비교 바이트: 출력 가능한 ASCII(0x20~0x7E) 1~32바이트. 바이트 단위 비교만 하므로 다중 바이트 글자를 받지 않는다. */
    private static void checkShapeBytes(String bytes, String where) {
        if (bytes.isEmpty() || bytes.length() > SHAPE_BYTES_MAX) {
            throw new IllegalStateException(where + ": 비교 바이트는 1~" + SHAPE_BYTES_MAX + "바이트다");
        }
        for (int i = 0; i < bytes.length(); i++) {
            char c = bytes.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                throw new IllegalStateException(where + ": 비교 바이트는 출력 가능한 ASCII만 쓴다(0x20~0x7E)");
            }
        }
    }

    /**
     * 파서 정의 JSON 하나를 읽고 검사한다. 형식과 맞지 않는 키 조합은 여기서 막는다 — 엔진이 실행 중에 추측하지 않게 한다.
     *
     * @param where 오류 메시지에 붙일 위치(파일 이름)
     * @throws IllegalStateException 정의가 틀렸다
     */
    static ParserDef read(JsonNode root, String where) {
        String id = Content.requireText(root, "id", where);
        JsonNode select = Content.requireNode(root, "select", where);
        JsonNode body = Content.requireNode(root, "body", where);
        JsonNode limitsNode = Content.requireNode(root, "limits", where);

        JsonNode framingNode = Content.requireNode(root, "framing", where);
        Framing framing = enumOf(Framing.class, Content.requireText(framingNode, "kind", where), where + " / framing.kind");
        boolean framingRequired = framingNode.path("required").asBoolean(false);
        BodyKind bodyKind = enumOf(BodyKind.class, Content.requireText(body, "kind", where), where + " / body.kind");

        Limits limits = new Limits(
                limitsNode.path("max_line_bytes").asInt(),
                limitsNode.path("max_fields").asInt(),
                limitsNode.path("max_field_bytes").asInt());
        if (limits.maxLineBytes() <= 0 || limits.maxFields() <= 0 || limits.maxFieldBytes() <= 0) {
            throw new IllegalStateException(where + ": limits의 세 값은 모두 양수여야 한다");
        }
        int minFields = Content.requireNode(body, "min_fields", where).asInt();
        if (minFields < 0 || minFields > limits.maxFields()) {
            throw new IllegalStateException(where + ": min_fields는 0 이상 max_fields 이하여야 한다");
        }
        DuplicateKey duplicateKey = body.has("duplicate_key")
                ? enumOf(DuplicateKey.class, body.path("duplicate_key").asText(), where + " / duplicate_key")
                : DuplicateKey.LAST;

        byte delimiter = 0;
        byte quote = 0;
        Header header = null;
        byte pairDelimiter = 0;
        byte kvSeparator = 0;
        String quoteChars = "";
        boolean backslash = false;
        ArrayMode arrays = ArrayMode.INDEX;
        int maxDepth = 0;
        switch (bodyKind) {
            case DELIMITED -> {
                delimiter = singleByte(Content.requireText(body, "delimiter", where), where + " / delimiter");
                String q = body.path("quote").asText("none");
                if (!q.equals("none")) {
                    quote = singleByte(q, where + " / quote");
                    if (quote != '"') {
                        throw new IllegalStateException(where + ": delimited의 quote는 none 또는 '\"'(RFC 4180)다. 값='" + q + "'");
                    }
                    distinct(where, "delimiter", delimiter, "quote", quote);
                }
            }
            case LEEF -> {
                header = readHeader(body, where);
                pairDelimiter = singleByte(Content.requireText(body, "pair_delimiter", where), where + " / pair_delimiter");
                kvSeparator = singleByte(Content.requireText(body, "kv_separator", where), where + " / kv_separator");
                distinct(where, "pair_delimiter", pairDelimiter, "kv_separator", kvSeparator);
            }
            case CEF -> {
                header = readHeader(body, where);
                if (header.columns().size() != CEF_HEADER_COLUMNS || header.delimiter() != '|' || header.pairDelimiterIndex() >= 0) {
                    throw new IllegalStateException(where + ": CEF 헤더는 '|'로 가른 " + CEF_HEADER_COLUMNS
                            + "칸이고 pair_delimiter_source가 없다");
                }
            }
            case KV -> {
                pairDelimiter = singleByte(body.path("pair_delimiter").asText(" "), where + " / pair_delimiter");
                kvSeparator = singleByte(body.path("kv_separator").asText("="), where + " / kv_separator");
                distinct(where, "pair_delimiter", pairDelimiter, "kv_separator", kvSeparator);
                quoteChars = body.path("quote").asText("\"'");
                if (quoteChars.equals("none")) {
                    quoteChars = "";
                }
                for (char c : quoteChars.toCharArray()) {
                    if (c != '"' && c != '\'') {
                        throw new IllegalStateException(where + ": kv의 quote는 '\"'·'''의 조합 또는 none이다. 값='" + quoteChars + "'");
                    }
                }
                String escape = body.path("escape").asText("backslash");
                if (!escape.equals("backslash") && !escape.equals("none")) {
                    throw new IllegalStateException(where + ": kv의 escape는 backslash 또는 none이다. 값='" + escape + "'");
                }
                backslash = escape.equals("backslash");
            }
            case JSON -> {
                arrays = enumOf(ArrayMode.class, body.path("arrays").asText("index"), where + " / arrays");
                maxDepth = body.path("max_depth").asInt(DEFAULT_MAX_DEPTH);
                if (maxDepth < 1 || maxDepth > MAX_MAX_DEPTH) {
                    throw new IllegalStateException(where + ": max_depth는 1~" + MAX_MAX_DEPTH + "다. 값=" + maxDepth);
                }
            }
            default -> throw new IllegalStateException(where + ": 모르는 본문 종류 " + bodyKind);
        }

        ModuleSource moduleSource = readModuleSource(Content.requireText(body, "module_id_source", where), bodyKind, header,
                minFields, where);
        return new ParserDef(
                id,
                Content.textList(select, "device_types"),
                Content.requireText(select, "format_version", where),
                framing,
                framingRequired,
                bodyKind,
                moduleSource,
                minFields,
                limits,
                root.path("default_timezone").asText("UTC"),
                duplicateKey,
                delimiter,
                quote,
                header,
                pairDelimiter,
                kvSeparator,
                quoteChars,
                backslash,
                arrays,
                maxDepth,
                readShape(select, where));
    }

    private static Header readHeader(JsonNode body, String where) {
        List<String> columns = Content.textList(body, "header_columns");
        if (columns.isEmpty() || columns.stream().distinct().count() != columns.size()) {
            throw new IllegalStateException(where + ": header_columns는 비어 있지 않고 이름이 겹치지 않아야 한다");
        }
        for (String c : columns) {
            if (ENVELOPE_FIELDS.contains(c)) {
                throw new IllegalStateException(where + ": header_columns의 '" + c + "'는 봉투 칸 이름과 겹친다");
            }
        }
        byte delimiter = singleByte(Content.requireText(body, "header_delimiter", where), where + " / header_delimiter");
        String source = Content.textOrEmpty(body, "pair_delimiter_source");
        int pairIndex = -1;
        if (!source.isEmpty()) {
            String name = headerColumnOf(source, where);
            pairIndex = columns.indexOf(name);
            // LEEF 1.0에는 이 칸이 없다. 마지막 칸이어야 1.0 줄을 "그 칸만 빼고" 읽을 수 있다.
            if (pairIndex != columns.size() - 1) {
                throw new IllegalStateException(where + ": pair_delimiter_source 헤더 칸 '" + name
                        + "'은 header_columns의 마지막 칸이어야 한다");
            }
        }
        return new Header(columns, delimiter, pairIndex);
    }

    private static ModuleSource readModuleSource(String source, BodyKind bodyKind, Header header, int minFields,
                                                 String where) {
        int colon = source.indexOf(':');
        if (colon <= 0 || colon == source.length() - 1) {
            throw new IllegalStateException(where + ": module_id_source는 'column:N'·'header:<이름>'·'key:<이름>'·'const:<logId>' 꼴이다. 값='"
                    + source + "'");
        }
        String kind = source.substring(0, colon);
        String value = source.substring(colon + 1);
        switch (kind) {
            case "column" -> {
                if (bodyKind != BodyKind.DELIMITED) {
                    throw new IllegalStateException(where + ": module_id_source column:은 delimited만 쓴다");
                }
                int column;
                try {
                    column = Integer.parseInt(value);
                } catch (NumberFormatException e) {
                    throw new IllegalStateException(where + ": module_id_source의 칸 번호가 숫자가 아니다: '" + value + "'", e);
                }
                if (column < 0 || column >= minFields) {
                    throw new IllegalStateException(where + ": module_id_source 칸 번호(" + column + ")는 min_fields("
                            + minFields + ") 안에 있어야 한다. 그 칸을 읽어야 로그 종류를 안다");
                }
                return new ModuleSource(ModuleSource.Kind.COLUMN, column, "");
            }
            case "header" -> {
                boolean inHeader = header != null && header.columns().contains(value);
                if (!inHeader && !ENVELOPE_FIELDS.contains(value)) {
                    throw new IllegalStateException(where + ": module_id_source 헤더 칸 '" + value
                            + "'이 header_columns에도 봉투 칸에도 없다");
                }
                return new ModuleSource(ModuleSource.Kind.HEADER, -1, value);
            }
            case "key" -> {
                if (bodyKind == BodyKind.DELIMITED) {
                    throw new IllegalStateException(where + ": delimited에는 키가 없다. column:N을 쓴다");
                }
                return new ModuleSource(ModuleSource.Kind.KEY, -1, value);
            }
            case "const" -> {
                return new ModuleSource(ModuleSource.Kind.CONST, -1, value);
            }
            default -> throw new IllegalStateException(where + ": module_id_source의 종류 '" + kind + "'를 모른다");
        }
    }

    private static <E extends Enum<E>> E enumOf(Class<E> type, String text, String where) {
        try {
            return Enum.valueOf(type, text.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(where + ": 모르는 값 '" + text + "'", e);
        }
    }

    private static void distinct(String where, String aName, byte a, String bName, byte b) {
        if (a == b) {
            throw new IllegalStateException(where + ": " + aName + "와 " + bName + "가 같은 바이트다");
        }
    }

    /** 구분자는 byte 단위 분할에 쓰이므로 1바이트여야 한다. */
    private static byte singleByte(String text, String where) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length != 1) {
            throw new IllegalStateException(where + ": 구분자는 1바이트여야 한다. byte 단위로 가르기 때문이다. 값='" + text + "'");
        }
        return bytes[0];
    }

    private static String headerColumnOf(String source, String where) {
        String prefix = "header:";
        if (!source.startsWith(prefix)) {
            throw new IllegalStateException(where + ": *_source는 'header:<칸 이름>' 꼴이어야 한다. 값='" + source + "'");
        }
        return source.substring(prefix.length());
    }
}
