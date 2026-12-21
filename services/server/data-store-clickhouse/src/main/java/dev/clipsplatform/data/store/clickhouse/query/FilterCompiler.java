package dev.clipsplatform.data.store.clickhouse.query;

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.ir.CompareOp;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IpAddress;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.MatchOp;
import dev.clipsplatform.data.query.ir.TextPattern;
import dev.clipsplatform.data.query.ir.Literal;
import dev.clipsplatform.data.query.ir.LiteralType;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.query.FieldLocator.Location;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 필터 IR → ClickHouse 불 식. <b>의미는 {@code MemoryFilter}·{@code MemoryValue}(기준 구현)를 그대로 따른다</b>
 * (query-engine.md §6.1: 다르면 이쪽이 틀린 것이다).
 *
 * <ul>
 *   <li>값이 없는 필드의 모든 비교는 거짓(§3.1). 잎마다 {@code ifNull(…, 0)}으로 감싸 NULL이 위로 새지 않게 한다 —
 *       그래야 {@code not}이 2값 논리로 동작하고 {@code ne}와 {@code not}+{@code eq}가 갈린다(§3.2).</li>
 *   <li>리터럴과 값의 타입이 맞지 않으면 그 자리의 비교는 거짓이다. 그래서 {@code ne}는 "있고, 같지 않다"이고
 *       타입이 다른 값은 같지 않다.</li>
 *   <li>문자열 {@code eq}·{@code in}은 대소문자를 구분한다(기준 구현의 선택). 부분 일치는 기본이 구분 없음(§3.6).</li>
 *   <li>IP 순서: IPv4가 IPv6보다 앞이다(기준 구현). IPv4는 IPv4-mapped로 저장되므로 주소군을 따로 본다.</li>
 * </ul>
 *
 * <p>값은 모두 {@link SqlParams}로 간다. 식별자는 {@link FieldLocator}가 준 스키마 이름만 쓴다.
 */
final class FilterCompiler {

    /** IPv4-mapped 범위. 이 범위의 값이 IPv4로 저장된 것이다. */
    private static final String V4_LOW = "toIPv6('::ffff:0.0.0.0')";
    private static final String V4_HIGH = "toIPv6('::ffff:255.255.255.255')";

    private final Function<String, List<Location>> locator;
    private final SqlParams params;
    private boolean scannedMatch;

    /**
     * @param locator 이름 → 이 테이블(또는 롤업)의 자리
     */
    FilterCompiler(Function<String, List<Location>> locator, SqlParams params) {
        this.locator = locator;
        this.params = params;
    }

    /** 이 컴파일러가 값을 넣는 매개변수 묶음. WHERE의 다른 조건도 같은 묶음을 써야 자리표 번호가 겹치지 않는다. */
    SqlParams params() {
        return params;
    }

    /** 인덱스를 쓰지 못하는 부분 일치가 있었는가(경고용, §5.2). */
    boolean scannedMatch() {
        return scannedMatch;
    }

    String compile(FilterNode node) {
        return switch (node) {
            case FilterNode.And and -> join(and.nodes(), " AND ", "1");
            case FilterNode.Or or -> join(or.nodes(), " OR ", "0");
            case FilterNode.Not not -> "(NOT " + compile(not.node()) + ")";
            case FilterNode.Exists exists -> any(locator.apply(exists.field()), this::present);
            case FilterNode.Compare compare -> compare(compare);
            case FilterNode.In in -> any(locator.apply(in.field()), loc -> {
                Optional<String> set = membership(loc, in.values());
                if (set.isPresent()) {
                    return Optional.of(present(loc).orElseThrow() + " AND " + set.get());
                }
                List<String> parts = new ArrayList<>();
                for (Literal literal : in.values()) {
                    equality(loc, literal).ifPresent(parts::add);
                }
                return parts.isEmpty() ? Optional.empty()
                        : Optional.of(present(loc).orElseThrow() + " AND (" + String.join(" OR ", parts) + ")");
            });
            case FilterNode.Range range -> any(locator.apply(range.field()), loc -> range(loc, range));
            case FilterNode.Match match -> any(locator.apply(match.field()), loc -> match(loc, match));
            case FilterNode.Pattern pattern -> {
                // 검증기(4.18·4.19)를 거친 무늬만 온다. 컴파일은 위치마다가 아니라 노드마다 한 번.
                String re2 = re2(pattern);
                yield any(locator.apply(pattern.field()), loc -> pattern(loc, re2));
            }
        };
    }

    private String join(List<FilterNode> nodes, String op, String empty) {
        if (nodes.isEmpty()) {
            return empty;
        }
        return nodes.stream().map(this::compile).collect(Collectors.joining(op, "(", ")"));
    }

    /** 자리마다 식을 만들고 OR로 잇는다. 잎마다 NULL을 0으로 막는다. */
    private static String any(List<Location> locations, Function<Location, Optional<String>> leaf) {
        List<String> parts = new ArrayList<>();
        for (Location loc : locations) {
            leaf.apply(loc).ifPresent(expr -> parts.add("ifNull(" + expr + ", 0)"));
        }
        return parts.isEmpty() ? "0" : "(" + String.join(" OR ", parts) + ")";
    }

    /** 값 식. Map이면 키 매개변수로 찾는다(키가 없을 때의 기본값은 present로 막는다). */
    String value(Location loc) {
        String column = "`" + loc.column() + "`";
        return loc.isMap() ? column + "[" + params.add("String", loc.key()) + "]" : column;
    }

    /** 값이 담겼는가. */
    Optional<String> present(Location loc) {
        String base;
        if (loc.isMap()) {
            base = "mapContains(`" + loc.column() + "`, " + params.add("String", loc.key()) + ")";
        } else if (loc.nullable()) {
            base = "isNotNull(`" + loc.column() + "`)";
        } else {
            base = "1";
        }
        if (!loc.modules().isEmpty()) {
            base = "(" + base + " AND `module_id` IN " + params.add("Array(UInt32)", loc.modules().toString()) + ")";
        }
        return Optional.of(base);
    }

    private String compare(FilterNode.Compare compare) {
        return any(locator.apply(compare.field()), loc -> switch (compare.compareOp()) {
            case EQ -> equality(loc, compare.value()).map(eq -> present(loc).orElseThrow() + " AND " + eq);
            // 있고 같지 않다. 타입이 맞지 않으면 같지 않으므로 있기만 하면 참이다(MemoryValue.equalsLiteral).
            case NE -> Optional.of(present(loc).orElseThrow() + equality(loc, compare.value())
                    .map(eq -> " AND NOT (" + eq + ")").orElse(""));
            case LT, LTE, GT, GTE -> ordered(loc, compare.compareOp(), compare.value())
                    .map(cmp -> present(loc).orElseThrow() + " AND " + cmp);
        });
    }

    /** 같은가. 타입 조합이 비교되지 않으면 빈 값(= 거짓). */
    private Optional<String> equality(Location loc, Literal literal) {
        FieldValueType type = loc.type();
        return switch (literal.type()) {
            case STRING -> switch (type) {
                case STRING -> Optional.of(keyed(loc) + " = " + literalKey(loc, literal));
                case STRING_LIST -> Optional.of("has(" + keyed(loc) + ", " + literalKey(loc, literal) + ")");
                default -> Optional.empty();
            };
            case COUNTRY -> type == FieldValueType.COUNTRY
                    ? Optional.of(keyed(loc) + " = " + literalKey(loc, literal))
                    : Optional.empty();
            default -> nonText(loc, literal);
        };
    }

    /**
     * {@code in}을 배열 매개변수 하나로: {@code <값 또는 비교 키> IN {pN:Array(T)}}. 뜻은 값마다의 {@link #equality}를 OR로 이은 것과 같다
     * (같은 비교 키·같은 타입 변환).
     *
     * <p>왜 하나로 묶는가(H20): 값마다 매개변수를 하나씩 두면 값 수만큼 URL 칸({@code param_pN})이 생기고, ClickHouse HTTP 서버(Poco)가
     * 질의를 시작하기도 전에 "Too many form fields"로 거절했다 — IP 500개 남짓에서 500 오류(J25). 배열 매개변수 하나면 칸 수가 값 수와
     * 무관하고, SQL도 OR 항 수백 개가 아니라 한 줄이라 질의 크기 상한(max_query_size)에도 걸리지 않는다. 값은 여전히 매개변수로만
     * 간다(SQL에 이어 붙이지 않는다 — {@link #quote}가 따옴표·역슬래시를 이스케이프한다).
     *
     * <p>매개변수 하나의 값에도 상한이 있다(ClickHouse {@code http_max_field_value_size}, 기본 128 KiB) — IR 상한 4,096개의 IPv6면
     * 넘는다. 그래서 배열을 {@link #ARRAY_PARAM_ENCODED}씩 잘라 매개변수 몇 개로 나누고 OR로 잇는다(칸 수는 값 수가 아니라 크기에
     * 비례 — 수 개).
     *
     * @return 묶을 수 없는 조합(불리언·시각, 타입이 맞지 않는 칸, 타입이 섞인 목록)이면 빈 값 — 호출자가 값마다의 같음으로 푼다
     */
    private Optional<String> membership(Location loc, List<Literal> values) {
        FieldValueType type = loc.type();
        LiteralType literalType = values.get(0).type();
        for (Literal literal : values) {
            if (literal.type() != literalType) {
                return Optional.empty();
            }
        }
        List<String> items = new ArrayList<>(values.size());
        String arrayType;
        String left;
        switch (literalType) {
            case STRING, COUNTRY -> {
                boolean text = literalType == LiteralType.STRING
                        ? type == FieldValueType.STRING || type == FieldValueType.STRING_LIST
                        : type == FieldValueType.COUNTRY;
                if (!text) {
                    return Optional.empty();
                }
                for (Literal literal : values) {
                    items.add(quote(loc.rule().key(type, literal.stringValue())));
                }
                arrayType = "Array(String)";
                left = keyed(loc);
            }
            case INT64 -> {
                if (type != FieldValueType.INT32 && type != FieldValueType.INT64 && type != FieldValueType.INT64_LIST) {
                    return Optional.empty();
                }
                for (Literal literal : values) {
                    items.add(Long.toString(literal.longValue()));
                }
                arrayType = "Array(Int64)";
                left = value(loc);
            }
            case IP -> {
                if (type != FieldValueType.IP) {
                    return Optional.empty();
                }
                for (Literal literal : values) {
                    items.add(quote(ipv6Text(literal.ipValue())));
                }
                arrayType = "Array(IPv6)";
                left = value(loc);
            }
            default -> {
                // double(부동소수 같음 변환)·불리언·시각은 값이 적고 값마다의 식이 이미 맞다 — 묶지 않는다.
                return Optional.empty();
            }
        }
        boolean list = type == FieldValueType.STRING_LIST || type == FieldValueType.INT64_LIST;
        List<String> terms = new ArrayList<>();
        StringBuilder chunk = new StringBuilder();
        int encoded = 0;
        for (String item : items) {
            // 상한은 URL 인코딩한 길이에 걸린다(따옴표·콜론·한글이 3~9배로 는다) — 인코딩한 길이로 센다. 구분자 ","·"]"는 %2C·%5D.
            int cost = URLEncoder.encode(item, StandardCharsets.UTF_8).length() + 3;
            if (chunk.length() > 0 && encoded + cost + 3 > ARRAY_PARAM_ENCODED) {
                terms.add(member(list, left, params.add(arrayType, chunk.append(']').toString())));
                chunk.setLength(0);
                encoded = 0;
            }
            chunk.append(chunk.length() == 0 ? '[' : ',').append(item);
            encoded += cost;
        }
        terms.add(member(list, left, params.add(arrayType, chunk.append(']').toString())));
        return Optional.of(terms.size() == 1 ? terms.get(0) : "(" + String.join(" OR ", terms) + ")");
    }

    /**
     * 배열 매개변수 하나의 URL 인코딩한 길이 상한. ClickHouse HTTP가 칸 값 하나를 128 KiB로 막는데 인코딩한 길이로 잰다(실측:
     * 푼 길이 108 KB·인코딩 160 KB인 IPv6 3,000개가 "Field value too long"), 여유를 두어 절반. 값 하나가 이보다 길면 그 값만으로 한
     * 칸이 된다 — 그래도 넘으면 저장소가 거절하고 {@code ClickHouseEngine}이 4xx로 돌려준다.
     */
    static final int ARRAY_PARAM_ENCODED = 64 * 1024;

    /** 목록 칸은 원소 중 하나라도 목록에 있으면 참(3.14) — hasAny. 스칼라는 IN. */
    private static String member(boolean list, String left, String param) {
        return list ? "hasAny(" + left + ", " + param + ")" : left + " IN " + param;
    }

    /**
     * 배열 매개변수 안의 문자열 원소. ClickHouse는 매개변수 값을 그 타입의 글자 표기로 읽는다 — 원소는 작은따옴표 안에 두고
     * 역슬래시·작은따옴표·탭·줄바꿈을 이스케이프한다(값이 배열 경계를 깨고 다른 원소나 식이 되지 못하게). 시험이 확인한 표기다
     * (LargeInListTest·FilterCompilerTest).
     */
    static String quote(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2).append('\'');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '\'' -> out.append("\\'");
                case '\t' -> out.append("\\t");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\0' -> out.append("\\0");
                default -> out.append(c);
            }
        }
        return out.append('\'').toString();
    }

    /**
     * 문자열 같음의 왼쪽: 저장된 비교 키, 없으면 값(키가 값과 같아 저장하지 않았다). {@code EqualityKeys}·H5.
     * 키가 없는 필드(cs, 정규화 없음)는 값 그대로라 bloom 인덱스가 그대로 쓰인다.
     */
    String keyed(Location loc) {
        if (loc.keyColumn() == null) {
            return value(loc);
        }
        String key = "`" + loc.keyColumn() + "`";
        if (!loc.isMap()) {
            return "ifNull(" + key + ", `" + loc.column() + "`)";
        }
        String name = params.add("String", loc.key());
        return "if(mapContains(" + key + ", " + name + "), " + key + "[" + name + "], `" + loc.column() + "`["
                + name + "])";
    }

    /** 리터럴의 비교 키. 저장 쪽과 같은 함수(StringEquality)로 접는다. */
    private String literalKey(Location loc, Literal literal) {
        return params.add("String", loc.rule().key(loc.type(), literal.stringValue()));
    }

    private Optional<String> nonText(Location loc, Literal literal) {
        FieldValueType type = loc.type();
        String v = value(loc);
        return switch (literal.type()) {
            case STRING, COUNTRY -> throw new IllegalStateException("문자열은 equality가 다룬다");
            case INT64 -> switch (type) {
                case INT32, INT64 -> Optional.of(v + " = " + params.add("Int64", Long.toString(literal.longValue())));
                case DOUBLE -> Optional.of(v + " = " + params.add("Float64", Double.toString(literal.longValue())));
                case INT64_LIST -> Optional.of("has(" + v + ", " + params.add("Int64",
                        Long.toString(literal.longValue())) + ")");
                default -> Optional.empty();
            };
            case DOUBLE -> switch (type) {
                case DOUBLE, INT32, INT64 -> Optional.of("toFloat64(" + v + ") = "
                        + params.add("Float64", Double.toString(literal.doubleValue())));
                default -> Optional.empty();
            };
            case BOOL -> type == FieldValueType.BOOL
                    ? Optional.of(v + " = " + params.add("Bool", Boolean.toString(literal.boolValue())))
                    : Optional.empty();
            case IP -> type == FieldValueType.IP ? Optional.of(v + " = " + ip(literal.ipValue())) : Optional.empty();
            case TIMESTAMP -> type == FieldValueType.TIMESTAMP
                    ? Optional.of(v + " = " + timestamp(literal))
                    : Optional.empty();
            // IrReader가 cidr를 받지 않는다(아직 미지원). 만약 와도 거짓으로 둔다.
            case CIDR -> Optional.empty();
        };
    }

    /** 순서 비교. 비교되지 않는 조합이면 빈 값(= 거짓). */
    private Optional<String> ordered(Location loc, CompareOp op, Literal literal) {
        String sign = switch (op) {
            case LT -> "<";
            case LTE -> "<=";
            case GT -> ">";
            case GTE -> ">=";
            case EQ, NE -> throw new IllegalArgumentException("순서 비교가 아니다: " + op);
        };
        FieldValueType type = loc.type();
        String v = value(loc);
        return switch (literal.type()) {
            // spec/ir §3.15: 문자열 순서 비교도 비교 키(k)로 한다. 순서는 코드 포인트 순서 = UTF-8 바이트 순서이고
            // ClickHouse의 String 비교(memcmp)가 바로 그것이다. 키는 writer가 저장한 것(값과 같으면 값)이다.
            case STRING -> type == FieldValueType.STRING
                    ? Optional.of(keyed(loc) + " " + sign + " " + literalKey(loc, literal))
                    : Optional.empty();
            case COUNTRY -> type == FieldValueType.COUNTRY
                    ? Optional.of(keyed(loc) + " " + sign + " " + literalKey(loc, literal))
                    : Optional.empty();
            case INT64 -> switch (type) {
                case INT32, INT64 -> Optional.of(v + " " + sign + " "
                        + params.add("Int64", Long.toString(literal.longValue())));
                case DOUBLE -> Optional.of(v + " " + sign + " "
                        + params.add("Float64", Double.toString(literal.longValue())));
                default -> Optional.empty();
            };
            case DOUBLE -> switch (type) {
                case DOUBLE, INT32, INT64 -> Optional.of("toFloat64(" + v + ") " + sign + " "
                        + params.add("Float64", Double.toString(literal.doubleValue())));
                default -> Optional.empty();
            };
            case TIMESTAMP -> type == FieldValueType.TIMESTAMP
                    ? Optional.of(v + " " + sign + " " + timestamp(literal))
                    : Optional.empty();
            case IP -> type == FieldValueType.IP ? Optional.of(ipOrdered(v, sign, literal.ipValue())) : Optional.empty();
            case BOOL, CIDR -> Optional.empty();
        };
    }

    /**
     * IP 순서 비교. 기준 구현은 주소군이 다르면 IPv4를 앞에 둔다(IpAddress.compareTo). IPv4는 IPv4-mapped로
     * 저장되므로 값의 주소군을 범위로 가려 같은 순서를 만든다.
     */
    private String ipOrdered(String v, String sign, IpAddress literal) {
        String isV4 = "(" + v + " >= " + V4_LOW + " AND " + v + " <= " + V4_HIGH + ")";
        String same = v + " " + sign + " " + ip(literal);
        boolean less = sign.startsWith("<");
        if (literal.isIpv4()) {
            // IPv4 리터럴: IPv6 값은 언제나 더 크다.
            return less ? "(" + isV4 + " AND " + same + ")" : "(NOT " + isV4 + " OR " + same + ")";
        }
        // IPv6 리터럴: IPv4 값은 언제나 더 작다.
        return less ? "(" + isV4 + " OR " + same + ")" : "(NOT " + isV4 + " AND " + same + ")";
    }

    private Optional<String> range(Location loc, FilterNode.Range range) {
        List<String> parts = new ArrayList<>();
        if (range.from().isPresent()) {
            Optional<String> from = ordered(loc, range.includeFrom() ? CompareOp.GTE : CompareOp.GT, range.from().get());
            if (from.isEmpty()) {
                return Optional.empty();
            }
            parts.add(from.get());
        }
        if (range.to().isPresent()) {
            Optional<String> to = ordered(loc, range.includeTo() ? CompareOp.LTE : CompareOp.LT, range.to().get());
            if (to.isEmpty()) {
                return Optional.empty();
            }
            parts.add(to.get());
        }
        parts.add(0, present(loc).orElseThrow());
        return Optional.of(String.join(" AND ", parts));
    }

    /**
     * 부분 일치. 와일드카드를 해석하지 않는다(§3.5). 구분 없음은 기준 구현처럼 양쪽을 소문자로 만든다.
     *
     * <p>바늘이 ASCII이고 자리가 컬럼이면 보조 인덱스 식({@link StorageLayout#lowerExpression})과 LIKE로 쓴다 —
     * ngram·token 인덱스가 쓰인다. ASCII 바늘은 비ASCII 글자와 맞을 수 없으므로 {@code lower}(ASCII만 바꿈)와
     * 결과가 같다. 그 밖에는 {@code lowerUTF8}로 훑는다.
     */
    private Optional<String> match(Location loc, FilterNode.Match match) {
        FieldValueType type = loc.type();
        if (type != FieldValueType.STRING && type != FieldValueType.COUNTRY && type != FieldValueType.STRING_LIST) {
            return Optional.empty();
        }
        MatchOp op = match.matchOp();
        String needle = match.caseSensitive() ? match.value() : match.value().toLowerCase(Locale.ROOT);
        String present = present(loc).orElseThrow();
        if (type == FieldValueType.STRING_LIST) {
            scannedMatch = true;
            String x = match.caseSensitive() ? "x" : "lowerUTF8(x)";
            String p = params.add("String", needle);
            String test = textTest(op, x, p);
            return Optional.of(present + " AND arrayExists(x -> " + test + ", " + value(loc) + ")");
        }
        if (!match.caseSensitive() && !loc.isMap() && isAscii(needle)) {
            // ends_with는 앞에 %, 뒤에 없음. LIKE 안의 바늘은 ASCII라 % 뒤의 끝 고정이 바이트·코드 포인트 어느 쪽이든 같다.
            String pattern = switch (op) {
                case CONTAINS -> "%" + escapeLike(needle) + "%";
                case STARTS_WITH -> escapeLike(needle) + "%";
                case ENDS_WITH -> "%" + escapeLike(needle);
            };
            return Optional.of(present + " AND " + StorageLayout.lowerExpression(loc.column()) + " LIKE "
                    + params.add("String", pattern));
        }
        scannedMatch = true;
        String v = match.caseSensitive() ? value(loc) : "lowerUTF8(" + value(loc) + ")";
        String p = params.add("String", needle);
        return Optional.of(present + " AND " + textTest(op, v, p));
    }

    /** 부분 일치 식. UTF-8의 바이트 끝 비교는 코드 포인트 끝 비교와 같다(endsWith). */
    private static String textTest(MatchOp op, String value, String param) {
        return switch (op) {
            case CONTAINS -> "position(" + value + ", " + param + ") > 0";
            case STARTS_WITH -> "startsWith(" + value + ", " + param + ")";
            case ENDS_WITH -> "endsWith(" + value + ", " + param + ")";
        };
    }

    /**
     * 무늬(S15, §3.7)를 RE2로: {@code (?s)^(?:…)$}, 대소문자 무시는 ASCII 펼치기({@link TextPattern#toRe2}). 기준 구현과 같은 트리에서 만든다.
     * ClickHouse {@code match}는 RE2라 선형이고, UTF-8 코드 포인트로 맞춘다 — {@code .}·{@code ?}가 한글 한 글자에 맞는지는
     * 대조 시험(TextMatchParityTest)이 본다. {@code like}는 쓰지 않는다: {@code _}의 단위(바이트·코드 포인트)를 버전마다 믿을 수 없어서.
     */
    private static String re2(FilterNode.Pattern pattern) {
        try {
            return TextPattern.compile(pattern.patternOp(), pattern.pattern(), "/filter").toRe2(pattern.caseSensitive());
        } catch (IrException e) {
            throw new IllegalArgumentException("검증하지 않은 무늬: " + e.getMessage(), e);
        }
    }

    /** 무늬 일치 식. 목록 칸은 원소 하나라도. 색인을 쓰지 못한다(경고, §5.2). */
    private Optional<String> pattern(Location loc, String re2) {
        FieldValueType type = loc.type();
        if (type != FieldValueType.STRING && type != FieldValueType.COUNTRY && type != FieldValueType.STRING_LIST) {
            return Optional.empty();
        }
        scannedMatch = true;
        String present = present(loc).orElseThrow();
        String p = params.add("String", re2);
        if (type == FieldValueType.STRING_LIST) {
            return Optional.of(present + " AND arrayExists(x -> match(x, " + p + "), " + value(loc) + ")");
        }
        return Optional.of(present + " AND match(" + value(loc) + ", " + p + ")");
    }

    String ip(IpAddress address) {
        return params.add("IPv6", ipv6Text(address));
    }

    static String ipv6Text(IpAddress address) {
        byte[] bytes = address.bytes();
        if (bytes.length == 4) {
            return "::ffff:" + (bytes[0] & 0xFF) + "." + (bytes[1] & 0xFF) + "." + (bytes[2] & 0xFF) + "."
                    + (bytes[3] & 0xFF);
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < 16; i += 2) {
            if (i > 0) {
                out.append(':');
            }
            out.append(Integer.toHexString(((bytes[i] & 0xFF) << 8) | (bytes[i + 1] & 0xFF)));
        }
        return out.toString();
    }

    String timestamp(Literal literal) {
        java.time.Instant t = literal.timestampValue();
        long micros = t.getEpochSecond() * 1_000_000L + t.getNano() / 1_000L;
        return "fromUnixTimestamp64Micro(" + params.add("Int64", Long.toString(micros)) + ", 'UTC')";
    }

    private static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) >= 0x80) {
                return false;
            }
        }
        return true;
    }

    private static String escapeLike(String s) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' || c == '_' || c == '\\') {
                out.append('\\');
            }
            out.append(c);
        }
        return out.toString();
    }

    /** 리터럴 타입 이름(오류 메시지용). */
    static String name(LiteralType type) {
        return type.wireName();
    }
}
