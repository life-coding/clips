package dev.clipsplatform.data.ingest.parse;

import dev.clipsplatform.data.schema.Dicts;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.Mappings;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.Parsers;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * 스키마 생성물({@code :schema:model})을 파서가 바로 쓸 수 있는 모양으로 한 번 컴파일한 표.
 *
 * <p>파서 핫패스는 이름으로 찾지 않는다. 기동 시 사전 이름을 사전 객체로, 상수를 {@code byte[]}로, 모듈 토막을
 * 파서별 표로, 열거를 정수로 바꿔 두고 레코드마다 번호로만 접근한다 (AGENTS.md §5.6: 이벤트마다 객체·문자열을
 * 만들지 않는다). Go 구현의 {@code internal/catalog}와 같은 규칙이다.
 *
 * <p>쓰는 것은 생성물뿐이다 — 매핑 표, 칸 표, 원천 logId, 장비 종류 표, LEEF 헤더 칸 번호(작업 A4). 콘텐츠 JSON을
 * 기동 시 읽지 않는다(schema/README.md §11). 장비·모듈 이름으로 분기하는 코드는 여기에도 파서에도 없다. 장비별
 * 차이는 전부 이 표의 값이다 (ADR-0009).
 *
 * <p>스레드 안전: 만든 뒤에는 읽기만 하므로 여러 스레드가 함께 써도 안전하다.
 */
public final class Catalog {

    // 표준 타입 (FieldIds.FieldType을 핫패스에서 정수로 비교하려고 옮긴다).
    static final int T_STRING = 0;
    static final int T_INT32 = 1;
    static final int T_INT64 = 2;
    static final int T_DOUBLE = 3;
    static final int T_BOOL = 4;
    static final int T_IP = 5;
    static final int T_COUNTRY = 6;
    static final int T_TIMESTAMP = 7;
    static final int T_STRING_LIST = 8;
    static final int T_INT64_LIST = 9;

    // 변환 종류 (Mappings.Transform).
    static final int X_COPY = 0;
    static final int X_CONST = 1;
    static final int X_DICT = 2;
    static final int X_TIME = 3;
    static final int X_SUM = 4;

    // 시각 형식 (Mappings.TimeFormat).
    static final int TF_NONE = 0;
    static final int TF_EPOCH_S = 1;
    static final int TF_EPOCH_MS = 2;
    static final int TF_YYYYMMDD_HHMMSS = 3;
    static final int TF_BASIC_ISO_MS = 4;

    // 본문 종류·프레이밍 (Parsers.BodyKind, Parsers.Framing).
    static final int BODY_DELIMITED = 0;
    static final int BODY_LEEF2 = 1;
    static final int FRAMING_NONE = 0;
    static final int FRAMING_SYSLOG_RFC5424 = 1;

    // 거절 이유 (Parsers.RejectReason의 순서. 이름은 parse-rules.json의 reject_reasons).
    public static final int REJECT_EMPTY_LINE = 0;
    public static final int REJECT_LINE_TOO_LONG = 1;
    public static final int REJECT_TOO_FEW_FIELDS = 2;
    public static final int REJECT_TOO_MANY_FIELDS = 3;
    public static final int REJECT_FIELD_TOO_LONG = 4;
    public static final int REJECT_FRAMING_INVALID = 5;
    public static final int REJECT_UNKNOWN_MODULE = 6;
    /** 거절 이유 수. 지표 배열 크기다. */
    public static final int REJECT_REASONS = 7;

    private final int schemaVersion;
    private final List<ParserDef> parsers;
    private final List<ModuleDef> modules;
    private final Map<Integer, String> deviceNames;

    private Catalog(int schemaVersion, List<ParserDef> parsers, List<ModuleDef> modules,
                    Map<Integer, String> deviceNames) {
        this.schemaVersion = schemaVersion;
        this.parsers = List.copyOf(parsers);
        this.modules = List.copyOf(modules);
        this.deviceNames = Map.copyOf(deviceNames);
    }

    /** JournalRecord.schema_version에 담을 값 (ADR-0009 §4). */
    public int schemaVersion() {
        return schemaVersion;
    }

    /** 파서 정의 전부(생성물 순서). */
    public List<ParserDef> parsers() {
        return parsers;
    }

    /** 모듈 전부. 리스트 인덱스가 {@link ModuleDef#index()}다. */
    public List<ModuleDef> modules() {
        return modules;
    }

    /** 장비 종류 이름(예: "NGFW")의 코드. 사전에 없으면 빈 값. */
    public OptionalInt deviceTypeCode(String name) {
        return Modules.deviceTypeCode(name);
    }

    /** 장비 종류 코드의 이름. 생성물의 파서·모듈 표에 나오지 않는 코드면 빈 값. */
    public Optional<String> deviceTypeName(int code) {
        return Optional.ofNullable(deviceNames.get(code));
    }

    /**
     * (장비 종류, 포맷 버전)으로 파서를 고른다. 선택 키의 세 번째 값 module_id는 줄 안에 있으므로 파싱 중에
     * 고른다 (docs/architecture.md §4.1).
     *
     * <p>{@code formatVersion}이 비어 있으면 그 장비 종류를 다루는 파서가 하나일 때만 그것을 고른다. 여럿이면
     * 어느 것인지 추측하지 않고 오류다.
     *
     * @throws IllegalArgumentException 다루는 파서가 없거나 둘 이상일 때
     */
    public ParserDef parserFor(int deviceType, String formatVersion) {
        ParserDef found = null;
        for (ParserDef p : parsers) {
            if (!formatVersion.isEmpty() && !p.formatVersion.equals(formatVersion)) {
                continue;
            }
            for (int code : p.deviceTypeCodes) {
                if (code != deviceType) {
                    continue;
                }
                if (found != null) {
                    throw new IllegalArgumentException("장비 종류 %d를 다루는 파서가 둘 이상이다(%s, %s). 포맷 버전을 지정한다"
                            .formatted(deviceType, found.id, p.id));
                }
                found = p;
            }
        }
        if (found == null) {
            throw new IllegalArgumentException(
                    "장비 종류 %d, 포맷 버전 \"%s\"를 다루는 파서가 없다".formatted(deviceType, formatVersion));
        }
        return found;
    }

    /**
     * 생성물로 표를 만든다.
     *
     * <p>생성물끼리 어긋나면(없는 칸 번호, 없는 사전, UTC가 아닌 타임존, 겹치는 logId) 실패한다. 기동 시점에 잡아야
     * 데이터 경로에서 조용히 필드가 빠지지 않는다.
     *
     * @throws IllegalStateException 생성물이 서로 어긋날 때. 메시지에 모듈·대상 이름이 들어간다
     */
    public static Catalog build() {
        Map<Integer, String> deviceNames = new HashMap<>();
        Map<String, ParserDef> byId = new HashMap<>();
        List<ParserDef> parsers = new ArrayList<>();
        for (int i = 0; i < Parsers.PARSERS.size(); i++) {
            Parsers.Parser gp = Parsers.PARSERS.get(i);
            int[] codes = new int[gp.deviceTypes().size()];
            for (int j = 0; j < codes.length; j++) {
                String name = gp.deviceTypes().get(j);
                codes[j] = Modules.deviceTypeCode(name).orElseThrow(() -> new IllegalStateException(
                        "파서 %s의 장비 종류 \"%s\"가 장비 종류 표에 없다".formatted(gp.id(), name)));
                deviceNames.put(codes[j], name);
            }
            if (gp.body() == Parsers.BodyKind.LEEF2
                    && (gp.leefModuleHeader() < 0 || gp.leefModuleHeader() >= gp.leefHeader().size())) {
                throw new IllegalStateException("파서 %s: LEEF 모듈 헤더 칸 %d가 헤더 밖이다"
                        .formatted(gp.id(), gp.leefModuleHeader()));
            }
            ParserDef p = new ParserDef(gp, i, codes);
            parsers.add(p);
            byId.put(p.id, p);
        }

        List<ModuleDef> modules = new ArrayList<>();
        for (Modules.Module gm : Modules.MODULES) {
            ParserDef p = byId.get(gm.parserId());
            if (p == null) {
                throw new IllegalStateException("모듈 %s의 파서 %s가 없다".formatted(gm.key(), gm.parserId()));
            }
            for (String name : gm.deviceTypes()) {
                Modules.deviceTypeCode(name).ifPresent(code -> deviceNames.put(code, name));
            }
            ModuleDef m;
            try {
                m = buildModule(gm, p, modules.size());
            } catch (IllegalStateException e) {
                throw new IllegalStateException("모듈 %s: %s".formatted(gm.key(), e.getMessage()), e);
            }
            ModuleDef prev = p.byToken.put(gm.sourceLogId(), m);
            if (prev != null) {
                throw new IllegalStateException("파서 %s에서 logId \"%s\"가 모듈 %s와 %s에 겹친다"
                        .formatted(p.id, gm.sourceLogId(), prev.key, gm.key()));
            }
            modules.add(m);
        }
        return new Catalog(FieldIds.SCHEMA_VERSION, parsers, modules, deviceNames);
    }

    private static ModuleDef buildModule(Modules.Module gm, ParserDef p, int index) {
        List<Parsers.Column> cols = Parsers.columnsOf(gm.id());
        if (cols.isEmpty()) {
            throw new IllegalStateException("칸 표가 없다");
        }
        ModuleDef m = new ModuleDef(gm, p, index, cols.size());
        for (int i = 0; i < cols.size(); i++) {
            Parsers.Column c = cols.get(i);
            m.colName[i] = c.name();
            m.colFieldId[i] = c.fieldId();
            m.colRawFieldId[i] = c.rawFieldId();
            m.colType[i] = typeOf(c.type());
            m.colMapped[i] = c.mapped();
            try {
                m.colTime[i] = columnTimeFormat(c.timeFormat());
            } catch (IllegalStateException e) {
                throw new IllegalStateException("칸 %s: %s".formatted(c.name(), e.getMessage()), e);
            }
            m.byName.put(c.name(), i);
        }
        if (p.body == BODY_LEEF2) {
            for (int h = 0; h < p.leefHeader.length; h++) {
                Integer col = m.byName.get(p.leefHeaderNames[h], 0, p.leefHeaderNames[h].length);
                m.leefHeaderColumn[h] = col == null ? -1 : col;
            }
        }
        List<Rule> rules = new ArrayList<>();
        for (Mappings.Mapping g : Mappings.of(gm.id())) {
            try {
                rules.add(compileRule(m, g));
            } catch (IllegalStateException e) {
                throw new IllegalStateException("대상 %s: %s".formatted(g.targetName(), e.getMessage()), e);
            }
        }
        // field_id 오름차순으로 담으면 레코드를 만들 때 정렬할 일이 줄어든다(spec/journal/README.md §2 권고).
        // List.sort는 안정 정렬이라 같은 대상이 둘이면 표 순서를 지킨다.
        rules.sort(Comparator.comparingInt(r -> r.target));
        m.rules = rules.toArray(new Rule[0]);
        return m;
    }

    /** 칸 표의 시각 형식 이름. yyyymmdd_hhmmss는 칸이 둘 필요해서 장비 고유 칸에는 오지 않는다. */
    private static int columnTimeFormat(String s) {
        return switch (s) {
            case "" -> TF_NONE;
            case "epoch_s" -> TF_EPOCH_S;
            case "epoch_ms" -> TF_EPOCH_MS;
            case "basic_iso_ms" -> TF_BASIC_ISO_MS;
            default -> throw new IllegalStateException("칸에 쓸 수 없는 시각 형식 \"%s\"".formatted(s));
        };
    }

    private static Rule compileRule(ModuleDef m, Mappings.Mapping g) {
        if (g.inHeader() && g.target() != FieldIds.EVENT_TIME) {
            // 매핑이 채울 수 있는 헤더 칸은 event_time뿐이다. 나머지(tenant_id 등)는 ingest와 장비 계층이 채운다
            // — 로그 내용이 그 값을 정하게 두면 위조할 수 있다.
            throw new IllegalStateException("헤더 칸 %d는 매핑 대상이 될 수 없다".formatted(g.target()));
        }
        if (g.rawFieldIds().size() != g.from().size()) {
            throw new IllegalStateException("원천 칸 %d개와 raw field_id %d개가 다르다"
                    .formatted(g.from().size(), g.rawFieldIds().size()));
        }
        for (int col : g.from()) {
            if (col < 0 || col >= m.colCount) {
                throw new IllegalStateException("원천 칸 번호 %d가 칸 표 밖이다".formatted(col));
            }
        }
        int transform = switch (g.transform()) {
            case COPY -> X_COPY;
            case CONST -> X_CONST;
            case DICT -> X_DICT;
            case TIME -> X_TIME;
            case SUM -> X_SUM;
        };
        int time = switch (g.timeFormat()) {
            case NONE -> TF_NONE;
            case EPOCH_S -> TF_EPOCH_S;
            case EPOCH_MS -> TF_EPOCH_MS;
            case YYYYMMDD_HHMMSS -> TF_YYYYMMDD_HHMMSS;
            case BASIC_ISO_MS -> TF_BASIC_ISO_MS;
        };
        int need = 1;
        if (transform == X_CONST) {
            need = 0;
        } else if (transform == X_TIME && time == TF_YYYYMMDD_HHMMSS) {
            need = 2;
        }
        if (g.from().size() < need) {
            throw new IllegalStateException("원천 칸이 %d개 필요하다".formatted(need));
        }
        int type = typeOf(g.targetType());
        byte[] constStr = null;
        DictDef dict = null;
        switch (transform) {
            case X_CONST -> {
                if (type == T_STRING || type == T_COUNTRY) {
                    constStr = g.constString().getBytes(StandardCharsets.UTF_8);
                } else if (type != T_INT32 && type != T_INT64 && type != T_TIMESTAMP) {
                    throw new IllegalStateException("const가 지원하지 않는 타입 %s".formatted(g.targetType()));
                }
            }
            case X_DICT -> dict = compileDict(g.dict(), type);
            case X_TIME -> {
                if (!"UTC".equals(g.timezone())) {
                    // v0는 UTC만 쓴다. 장비별 타임존은 장비 레지스트리가 들어온 뒤에 붙인다
                    // (기준 구현 ReferenceMapper·Go 구현과 같은 제약).
                    throw new IllegalStateException("아직 지원하지 않는 타임존 \"%s\"".formatted(g.timezone()));
                }
                if (time == TF_NONE) {
                    throw new IllegalStateException("time 변환에 형식이 없다");
                }
            }
            default -> {
                // copy·sum은 미리 풀 것이 없다.
            }
        }
        int[] from = g.from().stream().mapToInt(Integer::intValue).toArray();
        int[] raw = g.rawFieldIds().stream().mapToInt(Integer::intValue).toArray();
        return new Rule(g.target(), type, g.inHeader(), transform, from, raw, constStr, g.constInt(), dict, time);
    }

    /** 사전을 찾는다. 정수 대상(int32·int64·timestamp)이면 값을 기동 시 정수로 바꿔 둔다(schema/README.md §11). */
    private static DictDef compileDict(String name, int target) {
        Dicts.Dict d = Dicts.byName(name).orElseThrow(
                () -> new IllegalStateException("사전 \"%s\"가 없다".formatted(name)));
        boolean ints = target == T_INT32 || target == T_INT64 || target == T_TIMESTAMP;
        ByteKeyMap<Object> values = new ByteKeyMap<>(d.values().size());
        for (Map.Entry<String, String> e : d.values().entrySet()) {
            Object v;
            if (ints) {
                try {
                    v = Long.parseLong(e.getValue());
                } catch (NumberFormatException ex) {
                    throw new IllegalStateException("정수 사전 \"%s\"의 값 \"%s\"가 정수가 아니다"
                            .formatted(name, e.getValue()), ex);
                }
            } else {
                v = e.getValue().getBytes(StandardCharsets.UTF_8);
            }
            values.put(e.getKey(), v);
        }
        return new DictDef(name, d.caseInsensitive(), ints, values);
    }

    private static int typeOf(FieldIds.FieldType t) {
        return switch (t) {
            case STRING -> T_STRING;
            case INT32 -> T_INT32;
            case INT64 -> T_INT64;
            case DOUBLE -> T_DOUBLE;
            case BOOL -> T_BOOL;
            case IP -> T_IP;
            case COUNTRY -> T_COUNTRY;
            case TIMESTAMP -> T_TIMESTAMP;
            case STRING_LIST -> T_STRING_LIST;
            case INT64_LIST -> T_INT64_LIST;
        };
    }

    /** 파서 정의 하나와 그 파서가 다루는 모듈 표. 불변이다. */
    public static final class ParserDef {
        final String id;
        final int index;
        final String formatVersion;
        final int[] deviceTypeCodes;
        final int body;
        final int framing;
        final boolean framingRequired;
        final byte delimiter;
        final int moduleIdColumn;
        final int minFields;
        final int maxLineBytes;
        final int maxFields;
        final int maxFieldBytes;
        final String[] leefHeader;
        final byte[][] leefHeaderNames;
        final byte leefHeaderSep;
        final byte leefPairSep;
        final int leefModuleHeader;
        final int leefPairDelimHeader;
        final ByteKeyMap<ModuleDef> byToken = new ByteKeyMap<>(8);

        ParserDef(Parsers.Parser g, int index, int[] deviceTypeCodes) {
            this.id = g.id();
            this.index = index;
            this.formatVersion = g.formatVersion();
            this.deviceTypeCodes = deviceTypeCodes;
            this.body = g.body() == Parsers.BodyKind.LEEF2 ? BODY_LEEF2 : BODY_DELIMITED;
            this.framing = g.framing() == Parsers.Framing.SYSLOG_RFC5424 ? FRAMING_SYSLOG_RFC5424 : FRAMING_NONE;
            this.framingRequired = g.framingRequired();
            this.delimiter = g.delimiter();
            this.moduleIdColumn = g.moduleIdColumn();
            this.minFields = g.minFields();
            this.maxLineBytes = g.limits().maxLineBytes();
            this.maxFields = g.limits().maxFields();
            this.maxFieldBytes = g.limits().maxFieldBytes();
            this.leefHeader = g.leefHeader().toArray(new String[0]);
            this.leefHeaderNames = new byte[leefHeader.length][];
            for (int i = 0; i < leefHeader.length; i++) {
                leefHeaderNames[i] = leefHeader[i].getBytes(StandardCharsets.UTF_8);
            }
            this.leefHeaderSep = g.leefHeaderSeparator();
            this.leefPairSep = g.leefPairSeparator();
            this.leefModuleHeader = g.leefModuleHeader();
            this.leefPairDelimHeader = g.leefPairDelimiterHeader();
        }

        /** 파서 id (예: "xtg-syslog-csv-v1"). */
        public String id() {
            return id;
        }

        /** 이 파서가 다루는 장비 종류 코드 중 첫 번째. 골든과 같은 맥락을 만들 때 쓴다. */
        public int firstDeviceTypeCode() {
            return deviceTypeCodes[0];
        }

        /** 이 파서가 다루는 장비 종류 코드인가. */
        public boolean handlesDeviceType(int code) {
            for (int c : deviceTypeCodes) {
                if (c == code) {
                    return true;
                }
            }
            return false;
        }
    }

    /** 로그 종류 하나. 칸 표는 칸 번호(CSV 자리)가 배열 인덱스다. 만든 뒤 바꾸지 않는다. */
    public static final class ModuleDef {
        final int id;
        final String key;
        final byte[] category;
        final ParserDef parser;
        final int index;
        final int colCount;
        final String[] colName;
        final int[] colFieldId;
        final int[] colRawFieldId;
        final int[] colType;
        final boolean[] colMapped;
        final int[] colTime;
        /** LEEF 헤더 칸 번호 → 모듈 칸 번호. 그 이름의 칸이 없으면 -1. */
        final int[] leefHeaderColumn;
        final ByteKeyMap<Integer> byName;
        Rule[] rules;

        ModuleDef(Modules.Module g, ParserDef parser, int index, int columns) {
            this.id = g.id();
            this.key = g.key();
            this.category = g.category().getBytes(StandardCharsets.UTF_8);
            this.parser = parser;
            this.index = index;
            this.colCount = columns;
            this.colName = new String[columns];
            this.colFieldId = new int[columns];
            this.colRawFieldId = new int[columns];
            this.colType = new int[columns];
            this.colMapped = new boolean[columns];
            this.colTime = new int[columns];
            this.leefHeaderColumn = new int[parser.leefHeader.length];
            this.byName = new ByteKeyMap<>(columns);
        }

        /** module_id. */
        public int id() {
            return id;
        }

        /** 원천 moduleId (예: "traffic_allow"). 지표 라벨·진단용. */
        public String key() {
            return key;
        }

        /** {@link Catalog#modules()} 안의 자리. 모듈별 카운터 배열의 인덱스다. */
        public int index() {
            return index;
        }

        /** 이 모듈을 가르는 파서. */
        public ParserDef parser() {
            return parser;
        }

        /** 칸 수. */
        public int columnCount() {
            return colCount;
        }

        /** 칸 이름. */
        public String columnName(int col) {
            return colName[col];
        }

        /** 칸의 장비 고유 field_id. */
        public int columnFieldId(int col) {
            return colFieldId[col];
        }

        /** 칸의 raw.&lt;칸&gt; field_id(변환 실패 시 원래 값을 담는 자리). */
        public int columnRawFieldId(int col) {
            return colRawFieldId[col];
        }

        /** 칸 이름으로 칸 번호를 찾는다. 없으면 빈 값. 진단·테스트용(핫패스는 바이트로 찾는다). */
        public OptionalInt columnIndex(String name) {
            byte[] b = name.getBytes(StandardCharsets.UTF_8);
            Integer i = byName.get(b, 0, b.length);
            return i == null ? OptionalInt.empty() : OptionalInt.of(i);
        }
    }

    /** 컴파일된 매핑 한 줄({@link Mappings.Mapping}). 불변이다. */
    static final class Rule {
        final int target;
        final int type;
        /** 대상이 헤더의 event_time_us다. Field로 담지 않는다. */
        final boolean eventTime;
        final int transform;
        final int[] from;
        final int[] rawFieldIds;
        /** 문자열 상수. {@code null}이면 {@link #constInt}. */
        final byte[] constStr;
        final long constInt;
        final DictDef dict;
        final int time;

        Rule(int target, int type, boolean eventTime, int transform, int[] from, int[] rawFieldIds, byte[] constStr,
             long constInt, DictDef dict, int time) {
            this.target = target;
            this.type = type;
            this.eventTime = eventTime;
            this.transform = transform;
            this.from = from;
            this.rawFieldIds = rawFieldIds;
            this.constStr = constStr;
            this.constInt = constInt;
            this.dict = dict;
            this.time = time;
        }
    }

    /**
     * 컴파일된 코드값 사전. 값은 정수 사전이면 {@link Long}, 문자열 사전이면 UTF-8 {@code byte[]}다 — 레코드마다
     * 변환하지 않으려고 미리 바꿔 둔다.
     */
    static final class DictDef {
        final String name;
        /** true면 키를 ASCII 대문자로 올려 찾는다. */
        final boolean caseInsensitive;
        final boolean ints;
        final ByteKeyMap<Object> values;

        DictDef(String name, boolean caseInsensitive, boolean ints, ByteKeyMap<Object> values) {
            this.name = name;
            this.caseInsensitive = caseInsensitive;
            this.ints = ints;
            this.values = values;
        }
    }
}
