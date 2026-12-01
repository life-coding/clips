package dev.clipsplatform.data.journal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code spec/journal/record.proto}를 필드 번호 대조에 필요한 만큼만 읽는 최소 파서 (C2).
 *
 * <p>왜 직접 쓰는가: protobuf 컴파일러나 파서 라이브러리를 테스트 의존성으로 들이지 않기 위해서다
 * (C2 산출물: "새 외부 의존성 없이"). 읽는 범위는 {@code syntax}, {@code package},
 * {@code option}, {@code enum}(값은 이름만 확인하고 버린다), {@code message} 안의 스칼라·메시지·
 * {@code repeated}·{@code oneof} 필드 선언뿐이다.
 *
 * <p><b>모르는 구문을 만나면 {@link IllegalArgumentException}으로 실패한다.</b> 조용히 넘기면
 * 대조 테스트가 그 선언을 못 본 채 통과한다. 특히 필드 옵션({@code [packed = false]} 등)은
 * 와이어 타입을 바꿀 수 있으므로 받지 않는다. 지원 범위를 넓혀야 하면 이 파서를 고친다.
 */
final class MinimalProtoParser {

    /** proto 와이어 타입. 값은 와이어 포맷의 태그 하위 3비트와 같다. */
    static final int VARINT = 0;

    static final int FIXED64 = 1;
    static final int LENGTH_DELIMITED = 2;
    static final int FIXED32 = 5;

    /** 필드 선언 하나. {@code type}은 proto에 적힌 그대로다(스칼라 이름 또는 메시지·열거 이름). */
    record ProtoField(String name, int number, String type, boolean repeated, String oneof) {}

    /** 파싱 결과. 메시지 이름 → (필드 이름 → 필드), 선언 순서 유지. */
    record ProtoFile(Map<String, Map<String, ProtoField>> messages, Set<String> enums) {

        /**
         * 필드가 와이어에 실리는 와이어 타입을 돌려준다.
         *
         * <p>proto3의 {@code repeated} 숫자 스칼라는 기본이 packed이므로 길이 구분이다.
         * 필드 옵션을 받지 않으므로({@link MinimalProtoParser} 클래스 주석) 예외가 없다.
         */
        int wireType(ProtoField field) {
            int element = elementWireType(field.type());
            if (field.repeated() && element != LENGTH_DELIMITED) {
                return LENGTH_DELIMITED;
            }
            return element;
        }

        /** 필드 타입이 이 파일에 정의된 메시지인가. */
        boolean isMessage(ProtoField field) {
            return messages.containsKey(field.type());
        }

        private int elementWireType(String type) {
            switch (type) {
                case "int32", "int64", "uint32", "uint64", "sint32", "sint64", "bool" -> {
                    return VARINT;
                }
                case "fixed64", "sfixed64", "double" -> {
                    return FIXED64;
                }
                case "fixed32", "sfixed32", "float" -> {
                    return FIXED32;
                }
                case "string", "bytes" -> {
                    return LENGTH_DELIMITED;
                }
                default -> {
                    if (messages.containsKey(type)) {
                        return LENGTH_DELIMITED;
                    }
                    if (enums.contains(type)) {
                        return VARINT;
                    }
                    throw new IllegalArgumentException("모르는 필드 타입: " + type);
                }
            }
        }
    }

    private final List<String> tokens;
    private int pos;

    private MinimalProtoParser(String source) {
        this.tokens = tokenize(source);
    }

    /**
     * proto 소스를 읽는다.
     *
     * @throws IllegalArgumentException 지원 범위 밖의 구문, 잘못된 번호, 중복 이름·번호
     */
    static ProtoFile parse(String source) {
        return new MinimalProtoParser(source).parseFile();
    }

    private ProtoFile parseFile() {
        Map<String, Map<String, ProtoField>> messages = new LinkedHashMap<>();
        Set<String> enums = new LinkedHashSet<>();
        while (pos < tokens.size()) {
            String keyword = next();
            switch (keyword) {
                case "syntax" -> {
                    expect("=");
                    String value = next();
                    if (!value.equals("\"proto3\"")) {
                        throw error("proto3만 지원한다: " + value);
                    }
                    expect(";");
                }
                case "package" -> {
                    identifier();
                    expect(";");
                }
                case "option" -> {
                    identifier();
                    expect("=");
                    next();
                    expect(";");
                }
                case "enum" -> {
                    String name = identifier();
                    parseEnumBody();
                    if (!enums.add(name) || messages.containsKey(name)) {
                        throw error("이름 중복: " + name);
                    }
                }
                case "message" -> {
                    String name = identifier();
                    Map<String, ProtoField> fields = parseMessageBody(name);
                    if (messages.put(name, fields) != null || enums.contains(name)) {
                        throw error("이름 중복: " + name);
                    }
                }
                default -> throw error("지원하지 않는 최상위 구문: " + keyword);
            }
        }
        return new ProtoFile(messages, enums);
    }

    private void parseEnumBody() {
        expect("{");
        while (!peek().equals("}")) {
            identifier();
            expect("=");
            number();
            expect(";");
        }
        expect("}");
    }

    private Map<String, ProtoField> parseMessageBody(String message) {
        Map<String, ProtoField> fields = new LinkedHashMap<>();
        Set<Integer> numbers = new LinkedHashSet<>();
        expect("{");
        while (!peek().equals("}")) {
            if (peek().equals("oneof")) {
                next();
                String oneof = identifier();
                expect("{");
                while (!peek().equals("}")) {
                    String type = identifier();
                    if (type.equals("repeated") || type.equals("optional")) {
                        // protobuf 문법상 oneof 안에는 레이블이 올 수 없다.
                        throw error("oneof 안의 레이블: " + type);
                    }
                    addField(message, fields, numbers, parseFieldRest(type, false, oneof));
                }
                expect("}");
                continue;
            }
            String first = identifier();
            boolean repeated = false;
            switch (first) {
                case "repeated" -> repeated = true;
                case "message", "enum", "map", "reserved", "extensions", "extend", "option",
                        "optional", "group" ->
                    // optional은 proto3에서 필드 존재(presence)를 바꾼다. 와이어는 같지만
                    // 지금 계약에 없으므로 보이면 사람이 이 파서와 디코더를 함께 본다.
                    throw error("지원하지 않는 메시지 안 구문: " + first);
                default -> {
                    addField(message, fields, numbers, parseFieldRest(first, false, null));
                    continue;
                }
            }
            String type = identifier();
            addField(message, fields, numbers, parseFieldRest(type, repeated, null));
        }
        expect("}");
        return fields;
    }

    private ProtoField parseFieldRest(String type, boolean repeated, String oneof) {
        if (type.contains(".")) {
            // 다른 패키지·중첩 타입 참조. 이 파서는 같은 파일의 최상위 이름만 푼다.
            throw error("한정된 타입 이름은 지원하지 않는다: " + type);
        }
        String name = identifier();
        expect("=");
        int number = number();
        if (number < 1 || number > 536_870_911 || (number >= 19_000 && number <= 19_999)) {
            throw error("올바르지 않은 필드 번호: " + name + " = " + number);
        }
        if (peek().equals("[")) {
            throw error("필드 옵션은 지원하지 않는다(와이어 타입을 바꿀 수 있다): " + name);
        }
        expect(";");
        return new ProtoField(name, number, type, repeated, oneof);
    }

    private void addField(
            String message, Map<String, ProtoField> fields, Set<Integer> numbers, ProtoField f) {
        if (fields.put(f.name(), f) != null) {
            throw error(message + ": 필드 이름 중복: " + f.name());
        }
        if (!numbers.add(f.number())) {
            throw error(message + ": 필드 번호 중복: " + f.number());
        }
    }

    // --- 토큰 ---------------------------------------------------------------

    private String peek() {
        if (pos >= tokens.size()) {
            throw error("파일이 예상보다 일찍 끝났다");
        }
        return tokens.get(pos);
    }

    private String next() {
        String t = peek();
        pos++;
        return t;
    }

    private void expect(String want) {
        String got = next();
        if (!got.equals(want)) {
            throw error("'" + want + "'를 기대했는데 '" + got + "'");
        }
    }

    private String identifier() {
        String t = next();
        if (!isIdentStart(t.charAt(0))) {
            throw error("식별자를 기대했는데 '" + t + "'");
        }
        return t;
    }

    private int number() {
        String t = next();
        try {
            return Integer.parseInt(t);
        } catch (NumberFormatException e) {
            throw error("10진 정수를 기대했는데 '" + t + "'");
        }
    }

    private IllegalArgumentException error(String message) {
        return new IllegalArgumentException("record.proto 파싱 실패 (토큰 " + pos + "): " + message);
    }

    private static boolean isIdentStart(char c) {
        return Character.isLetter(c) || c == '_';
    }

    private static boolean isIdentPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '.';
    }

    /** 주석과 공백을 버리고 식별자, 10진 정수, 문자열, 한 글자 기호로 나눈다. */
    private static List<String> tokenize(String s) {
        List<String> out = new ArrayList<>();
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (s.startsWith("//", i)) {
                int end = s.indexOf('\n', i);
                i = end < 0 ? n : end + 1;
            } else if (s.startsWith("/*", i)) {
                int end = s.indexOf("*/", i + 2);
                if (end < 0) {
                    throw new IllegalArgumentException("닫히지 않은 블록 주석");
                }
                i = end + 2;
            } else if (c == '"') {
                int end = s.indexOf('"', i + 1);
                if (end < 0) {
                    throw new IllegalArgumentException("닫히지 않은 문자열");
                }
                out.add(s.substring(i, end + 1));
                i = end + 1;
            } else if (isIdentStart(c)) {
                int start = i;
                while (i < n && isIdentPart(s.charAt(i))) {
                    i++;
                }
                out.add(s.substring(start, i));
            } else if (c >= '0' && c <= '9' || c == '-') {
                int start = i++;
                while (i < n && Character.isLetterOrDigit(s.charAt(i))) {
                    i++;
                }
                out.add(s.substring(start, i));
            } else if ("{}=;[]<>(),".indexOf(c) >= 0) {
                out.add(String.valueOf(c));
                i++;
            } else {
                throw new IllegalArgumentException("모르는 문자: '" + c + "' (위치 " + i + ")");
            }
        }
        return out;
    }
}
