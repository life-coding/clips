package dev.clipsplatform.schema;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 원천 {@code log-schema.json}의 {@code example}에 실제 주소가 다시 들어오지 않게 막는다 (작업 A2).
 *
 * <p>example은 장비 문서에서 온 값이라 공인 IP와 실제 도메인이 섞여 있었다. 골든 샘플·loggen이
 * 이 값으로 로그를 만들므로, 그대로 두면 저장소와 생성 데이터가 실제 조직을 가리킨다
 * (AGENTS.md §8, docs/coding-rules.md §3.5). 허용하는 값:
 * <ul>
 *   <li>IPv4: 문서용 RFC 5737, 사설 RFC 1918, 미지정 {@code 0.0.0.0/8}</li>
 *   <li>IPv6: 문서용 RFC 3849({@code 2001:db8::/32}), 그리고 사설 대역에 해당하는
 *       루프백·미지정·링크 로컬·ULA</li>
 *   <li>도메인: RFC 2606 {@code example.com/net/org}와 그 하위 이름</li>
 * </ul>
 *
 * <p>검사는 휴리스틱이다. 특히 도메인은 실제 TLD 전체가 아니라 {@link #REAL_TLDS}에 적은 것만 본다.
 * 원천에 파일 이름({@code credit.zip})과 시그니처 이름({@code Chulsoo.Kim})이 많고 그 꼬리가
 * 실제 TLD({@code .zip}, {@code .kim})와 겹치기 때문이다. 새 꼬리의 도메인이 들어오면 목록에 더한다.
 *
 * <p>이 검사는 DNS를 조회하지 않는다. {@code InetAddress.getByName}은 리터럴이 아니면 이름
 * 해석을 시도하므로 쓰지 않고 직접 판정한다 (단위 테스트는 네트워크에 의존하지 않는다, AGENTS.md §6).
 */
class SourceExampleAddressTest {

    /**
     * 도메인으로 볼 꼬리. 원천 example에 실제로 나타났던 것(.com .net .org .kr .jp .local)과
     * 흔한 gTLD·ccTLD다. {@code .local}은 RFC 6762의 특수 용도 이름이지만 RFC 2606 예약 이름이
     * 아니고, 원천에서는 실제 회사의 내부 도메인 모양으로 쓰였다.
     */
    private static final Set<String> REAL_TLDS = Set.of(
            "com", "net", "org", "edu", "gov", "mil", "int", "info", "biz", "io", "co", "me",
            "kr", "jp", "cn", "ru", "de", "uk", "us", "fr", "tv", "cc", "local");

    /** RFC 2606의 두 번째 수준 예약 이름. 이 이름이나 그 하위 이름만 허용한다. */
    private static final Set<String> RESERVED_DOMAINS = Set.of("example.com", "example.net", "example.org");

    /** {@code co.kr}·{@code co.jp}처럼 국가 코드 아래 두 번째 수준이 등록 단위인 경우. */
    private static final Set<String> COUNTRY_SECOND_LEVELS = Set.of("co", "ac", "go", "or", "ne", "re", "pe");

    @Test
    @DisplayName("원천 example에 문서용·사설 대역 밖의 IP와 예약 이름 밖의 도메인이 없다")
    void sourceExamplesUseDocumentationAddresses() {
        JsonNode root = Content.read(TestSchema.schemaDir().resolve("log-schema.json"));
        List<String> violations = new ArrayList<>();
        int examples = collect(root, "", violations);

        // 걷기가 example을 하나도 못 찾으면 이 테스트는 아무것도 지키지 않고 통과한다.
        assertTrue(examples > 1000, "example을 거의 찾지 못했다: " + examples + "개 — 원천 구조가 바뀌었나?");
        assertTrue(violations.isEmpty(), "원천 example에 실제 주소가 있다. 문서용 값으로 바꾼다 "
                + "(IPv4 RFC 5737, IPv6 RFC 3849, 도메인 RFC 2606): " + violations);
    }

    @Test
    @DisplayName("검사기가 실제 주소를 잡고 문서용 주소는 통과시킨다")
    void checkerCatchesRealAddresses() {
        // 위반이어야 하는 값
        for (String value : List.of("8.8.8.8", "TCP/222.108.25.77:19914->10.0.0.1:25",
                "naver.com", "http: / www.naver.com", "a@b.co.kr", "01.cafe.ahnlab.com/x",
                "2400:cb00:2048::1", "(30.0.0.22:51822)", "messi@ahnlab.local")) {
            List<String> violations = new ArrayList<>();
            checkValue("t", "f", value, violations);
            assertEquals(1, violations.size(), "잡지 못했다: " + value + " → " + violations);
        }
        // 통과해야 하는 값
        for (String value : List.of("192.0.2.1", "198.51.100.7", "203.0.113.254", "10.10.10.10",
                "172.16.32.34", "192.168.0.1", "0.0.0.0", "912.168.10.0", "1.0.2.6a090c(Build 34)",
                "01.cafe.example.com", "sender@example.net", "http: / www.example.org/a.zip",
                "2001:db8::1", "fe80::1", "09:34:12", "00:0C:29:5C:2F:48", "credit.zip",
                "file_db/data/11/ee/1.info", "Chulsoo.Kim", "Malware/Win32.Test")) {
            List<String> violations = new ArrayList<>();
            checkValue("t", "f", value, violations);
            assertTrue(violations.isEmpty(), "잘못 잡았다: " + value + " → " + violations);
        }
    }

    /** 트리 전체에서 {@code example} 키를 찾아 검사하고, 찾은 수를 돌려준다. 위치는 가리지 않는다. */
    private static int collect(JsonNode node, String path, List<String> violations) {
        int found = 0;
        if (node.isObject()) {
            JsonNode example = node.get("example");
            if (example != null && example.isTextual()) {
                found++;
                String fieldName = node.path("fieldName").asText("");
                // 버전 칸의 1.0.0.15·3.6.0.1은 점 네 개짜리 숫자일 뿐 주소가 아니다.
                if (!fieldName.toLowerCase(Locale.ROOT).contains("version")) {
                    checkValue(path, fieldName, example.asText(), violations);
                }
            }
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                found += collect(entry.getValue(), path + "/" + entry.getKey(), violations);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                found += collect(node.get(i), path + "/" + i, violations);
            }
        }
        return found;
    }

    private static void checkValue(String path, String fieldName, String value, List<String> violations) {
        for (Token token : tokens(value, SourceExampleAddressTest::isHostChar)) {
            String text = trimDots(token.text());
            if (isPublicIpv4(text)) {
                violations.add(path + " (" + fieldName + "): IPv4 " + text);
            } else if (isRealDomain(text) && !isPathSegment(value, token.start())) {
                violations.add(path + " (" + fieldName + "): 도메인 " + text);
            }
        }
        for (Token token : tokens(value, SourceExampleAddressTest::isIpv6Char)) {
            if (isPublicIpv6(token.text())) {
                violations.add(path + " (" + fieldName + "): IPv6 " + token.text());
            }
        }
    }

    private record Token(String text, int start) {
    }

    private interface CharClass {
        boolean contains(char c);
    }

    /** 문자 종류가 이어진 구간을 토큰으로 자른다. */
    private static List<Token> tokens(String value, CharClass charClass) {
        List<Token> tokens = new ArrayList<>();
        int i = 0;
        while (i < value.length()) {
            if (!charClass.contains(value.charAt(i))) {
                i++;
                continue;
            }
            int start = i;
            while (i < value.length() && charClass.contains(value.charAt(i))) {
                i++;
            }
            tokens.add(new Token(value.substring(start, i), start));
        }
        return tokens;
    }

    private static boolean isHostChar(char c) {
        return c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '.' || c == '-';
    }

    private static boolean isIpv6Char(char c) {
        return c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F' || c == ':';
    }

    /** 문장 끝 마침표 같은 앞뒤 점을 뗀다. */
    private static String trimDots(String text) {
        int from = 0;
        int to = text.length();
        while (from < to && text.charAt(from) == '.') {
            from++;
        }
        while (to > from && text.charAt(to - 1) == '.') {
            to--;
        }
        return text.substring(from, to);
    }

    /**
     * 토큰이 경로 조각인가. {@code a/b/1.info}의 {@code 1.info}는 파일 이름이지 호스트가 아니다.
     * {@code //} 뒤({@code http://host})와 {@code "http: / host"}처럼 공백 뒤는 호스트로 본다.
     */
    private static boolean isPathSegment(String value, int start) {
        return start > 0 && value.charAt(start - 1) == '/' && !(start > 1 && value.charAt(start - 2) == '/');
    }

    /** 점 네 개짜리 IPv4이고 허용 대역 밖이면 참. {@code 912.168.10.0}처럼 범위 밖 숫자는 IP가 아니다. */
    static boolean isPublicIpv4(String text) {
        String[] parts = text.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        int[] octets = new int[4];
        for (int i = 0; i < 4; i++) {
            if (parts[i].isEmpty() || parts[i].length() > 3 || !parts[i].chars().allMatch(Character::isDigit)) {
                return false;
            }
            octets[i] = Integer.parseInt(parts[i]);
            if (octets[i] > 255) {
                return false;
            }
        }
        int a = octets[0];
        int b = octets[1];
        int c = octets[2];
        boolean allowed = a == 0                                   // 0.0.0.0/8 미지정
                || a == 10                                         // RFC 1918
                || a == 172 && b >= 16 && b < 32                   // RFC 1918
                || a == 192 && b == 168                            // RFC 1918
                || a == 192 && b == 0 && c == 2                    // RFC 5737 TEST-NET-1
                || a == 198 && b == 51 && c == 100                 // RFC 5737 TEST-NET-2
                || a == 203 && b == 0 && c == 113;                 // RFC 5737 TEST-NET-3
        return !allowed;
    }

    /**
     * 실제 TLD로 끝나는 이름이고 RFC 2606 예약 이름이 아니면 참.
     * 등록 단위(예: {@code ahnlab.com}, {@code sbs.co.kr})를 떼어 예약 이름과 비교한다.
     */
    static boolean isRealDomain(String text) {
        String[] labels = text.toLowerCase(Locale.ROOT).split("\\.", -1);
        if (labels.length < 2 || !REAL_TLDS.contains(labels[labels.length - 1])) {
            return false;
        }
        for (String label : labels) {
            if (label.isEmpty()) {
                return false;
            }
        }
        int n = labels.length;
        boolean countrySecondLevel = n >= 3 && labels[n - 1].length() == 2
                && COUNTRY_SECOND_LEVELS.contains(labels[n - 2]);
        String registrable = countrySecondLevel
                ? labels[n - 3] + "." + labels[n - 2] + "." + labels[n - 1]
                : labels[n - 2] + "." + labels[n - 1];
        return !RESERVED_DOMAINS.contains(registrable);
    }

    /**
     * 올바른 IPv6 텍스트이고 허용 대역 밖이면 참. 시각({@code 09:34:12})과 MAC 주소는 IPv6가
     * 아니라서 거짓이다. 점 표기 IPv4가 섞인 형식은 원천에 없어 다루지 않는다.
     */
    static boolean isPublicIpv6(String text) {
        int[] groups = parseIpv6(text);
        if (groups.length == 0) {
            return false;
        }
        int first = groups[0];
        boolean allowed = first == 0x2001 && groups[1] == 0x0db8       // RFC 3849 문서용
                || (first & 0xffc0) == 0xfe80                            // 링크 로컬
                || (first & 0xfe00) == 0xfc00                            // ULA (RFC 4193)
                || isAllZeroExceptLast(groups);                          // :: 와 ::1
        return !allowed;
    }

    private static boolean isAllZeroExceptLast(int[] groups) {
        for (int i = 0; i < 7; i++) {
            if (groups[i] != 0) {
                return false;
            }
        }
        return groups[7] <= 1;
    }

    /** IPv6 텍스트를 16비트 그룹 8개로 푼다. 올바르지 않으면 빈 배열. */
    private static int[] parseIpv6(String text) {
        int doubleColon = text.indexOf("::");
        if (doubleColon >= 0 && text.indexOf("::", doubleColon + 1) >= 0) {
            return new int[0];
        }
        Optional<List<Integer>> headGroups = parseGroups(doubleColon >= 0 ? text.substring(0, doubleColon) : text);
        Optional<List<Integer>> tailGroups = doubleColon >= 0
                ? parseGroups(text.substring(doubleColon + 2)) : Optional.of(List.of());
        if (headGroups.isEmpty() || tailGroups.isEmpty()) {
            return new int[0];
        }
        List<Integer> head = headGroups.get();
        List<Integer> tail = tailGroups.get();
        int total = head.size() + tail.size();
        if (doubleColon < 0 ? total != 8 : total > 7) {
            return new int[0];
        }
        int[] groups = new int[8];
        for (int i = 0; i < head.size(); i++) {
            groups[i] = head.get(i);
        }
        for (int i = 0; i < tail.size(); i++) {
            groups[8 - tail.size() + i] = tail.get(i);
        }
        return groups;
    }

    /** {@code :}로 이은 16진 그룹들. 빈 문자열은 그룹 0개다. 올바르지 않으면 빈 Optional. */
    private static Optional<List<Integer>> parseGroups(String part) {
        List<Integer> groups = new ArrayList<>();
        if (part.isEmpty()) {
            return Optional.of(groups);
        }
        for (String group : part.split(":", -1)) {
            if (group.isEmpty() || group.length() > 4) {
                return Optional.empty();
            }
            groups.add(Integer.parseInt(group, 16));
        }
        return Optional.of(groups);
    }
}
