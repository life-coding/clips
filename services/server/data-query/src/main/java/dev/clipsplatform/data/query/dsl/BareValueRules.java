package dev.clipsplatform.data.query.dsl;

// 맨 값(필드 없이 값만 넣기)의 모양 판정과 후보 필드 표 (spec/dsl/README.md §11, 작업 J42).
// 표의 원본은 spec/dsl/bare-values.json이다. 실행 중에 spec/을 읽지 않으려고 여기 옮겨 두고, 테스트가 원본·골든과 대조한다
// (BareValueRulesTest) — 같은 판정을 Go(spec/verify)·web 목 서버도 골든으로 검사한다.

import dev.clipsplatform.data.query.ir.IpAddress;
import java.util.List;

/**
 * 값 글 → 모양 → 후보 필드.
 *
 * <p>모양은 {@link Shape} 선언 순서대로 보고 처음 맞는 하나만 쓴다(§11.2 — 같은 입력이 늘 같은 IR이 된다). 정규식을 쓰지 않고 글자 단위로 본다 —
 * 입력 하나가 1,024자를 넘지 않아도 모양 판정이 입력 길이에 비례해 끝나야 해서다.
 *
 * <p>상태가 없고 스레드 안전하다.
 */
public final class BareValueRules {

    /** 맨 값 글 길이 상한(IR 문자열 리터럴 상한, bare-values.json {@code max_value_length}). */
    public static final int MAX_VALUE_LENGTH = 1024;

    /** 필드 하나에 거는 노드 모양 (bare-values.json {@code match}). */
    public enum Match {
        /** 필드 타입대로 읽은 같음. */
        EQ,
        /** 부분 일치(대소문자 무시). */
        CONTAINS,
        /** 대역의 첫 주소 ~ 끝 주소 {@code range}(양끝 포함). */
        CIDR_RANGE
    }

    /** 후보 필드 하나. */
    public record Candidate(String field, Match match) {
    }

    /** 값 모양. 선언 순서가 판정 순서다(spec/dsl/README.md §11.2 표). */
    public enum Shape {
        CIDR("cidr", "IP 대역", ipFields(Match.CIDR_RANGE), ""),
        IPV4("ipv4", "IP", ipFields(Match.EQ), ""),
        IPV6("ipv6", "IP", ipFields(Match.EQ), ""),
        MD5("md5", "MD5 해시", List.of(new Candidate("target_file_md5", Match.EQ)), ""),
        SHA256("sha256", "SHA-256 해시", List.of(new Candidate("target_file_sha256", Match.EQ)), ""),
        EMAIL("email", "메일 주소", userFields(), ""),
        DOMAIN("domain", "도메인", List.of(
                new Candidate("src_hostname", Match.EQ),
                new Candidate("dst_hostname", Match.EQ),
                new Candidate("query_hostname", Match.EQ),
                new Candidate("url", Match.CONTAINS)), ""),
        NUMBER("number", "숫자", List.of(), "숫자만으로는 필드를 고를 수 없다 — 'dst_port = 445'처럼 필드를 적는다"),
        WORD("word", "사용자", userFields(), "");

        private final String wire;
        private final String label;
        private final List<Candidate> candidates;
        private final String reason;

        Shape(String wire, String label, List<Candidate> candidates, String reason) {
            this.wire = wire;
            this.label = label;
            this.candidates = candidates;
            this.reason = reason;
        }

        /** 계약의 이름({@code BareValue.shape}). */
        public String wire() {
            return wire;
        }

        /** 화면 문구(알약·오류). */
        public String label() {
            return label;
        }

        /** 후보 필드(표 순서). 비었으면 이 모양은 거절한다. */
        public List<Candidate> candidates() {
            // List.of로 만든 불변 목록이라 copyOf는 같은 것을 돌려준다(복사 비용 없음). 정적 분석이 불변을 알게 한다.
            return List.copyOf(candidates);
        }

        /** 후보가 없는 모양의 거절 문구. 후보가 있으면 빈 글. */
        public String reason() {
            return reason;
        }
    }

    private BareValueRules() {
    }

    private static List<Candidate> ipFields(Match match) {
        return List.of(new Candidate("src_ip", match), new Candidate("dst_ip", match),
                new Candidate("nat_src_ip", match), new Candidate("nat_dst_ip", match),
                new Candidate("virtual_ip", match));
    }

    private static List<Candidate> userFields() {
        return List.of(new Candidate("user", Match.EQ), new Candidate("user_name", Match.EQ),
                new Candidate("user_uid", Match.EQ), new Candidate("dst_user_uid", Match.EQ));
    }

    /**
     * 값 글의 모양.
     *
     * @param value 따옴표를 푼 값 글. 길이 검사는 호출자가 먼저 한다
     * @return 처음 맞는 모양. 어느 것도 아니면 {@link Shape#WORD}
     */
    public static Shape classify(String value) {
        if (isCidr(value)) {
            return Shape.CIDR;
        }
        if (isIpv4(value)) {
            return Shape.IPV4;
        }
        if (isIpv6(value)) {
            return Shape.IPV6;
        }
        if (value.length() == 32 && isHex(value)) {
            return Shape.MD5;
        }
        if (value.length() == 64 && isHex(value)) {
            return Shape.SHA256;
        }
        if (isEmail(value)) {
            return Shape.EMAIL;
        }
        if (isDomain(value)) {
            return Shape.DOMAIN;
        }
        if (isNumber(value)) {
            return Shape.NUMBER;
        }
        return Shape.WORD;
    }

    /**
     * 대역의 첫 주소(호스트 비트 0)와 끝 주소(호스트 비트 1) — §11.3 {@code cidr_range}.
     *
     * @param cidr {@link #classify}가 {@link Shape#CIDR}로 판정한 글
     * @return 길이 2 배열 {첫, 끝}. IPv4는 점 표기, IPv6는 RFC 5952 §4 표기
     * @throws IllegalArgumentException 대역 모양이 아니다(호출자가 먼저 판정하므로 프로그래머 실수다)
     */
    static IpAddress[] cidrBounds(String cidr) {
        if (!isCidr(cidr)) {
            throw new IllegalArgumentException("대역 모양이 아니다");
        }
        int slash = cidr.indexOf('/');
        byte[] first = IpAddress.parse(cidr.substring(0, slash)).bytes();
        int bits = Integer.parseInt(cidr.substring(slash + 1));
        byte[] last = first.clone();
        for (int i = 0; i < first.length * 8; i++) {
            int mask = 1 << (7 - (i % 8));
            if (i < bits) {
                continue;
            }
            first[i / 8] = (byte) (first[i / 8] & ~mask);
            last[i / 8] = (byte) (last[i / 8] | mask);
        }
        return new IpAddress[] {IpAddress.parse(format(first)), IpAddress.parse(format(last))};
    }

    /** 주소 바이트 → 글. 4바이트는 점 표기, 16바이트는 RFC 5952 §4(IPv4-mapped도 16진 묶음 — §11.3). */
    static String format(byte[] address) {
        StringBuilder out = new StringBuilder(39);
        if (address.length == 4) {
            for (int i = 0; i < 4; i++) {
                if (i > 0) {
                    out.append('.');
                }
                out.append(address[i] & 0xff);
            }
            return out.toString();
        }
        int[] groups = new int[8];
        for (int i = 0; i < 8; i++) {
            groups[i] = ((address[2 * i] & 0xff) << 8) | (address[2 * i + 1] & 0xff);
        }
        // 가장 긴 0 묶음 연속(둘 이상)을 '::'로. 길이가 같으면 앞쪽(RFC 5952 §4.2.3).
        int bestStart = -1;
        int bestLength = 0;
        for (int i = 0; i < 8;) {
            if (groups[i] != 0) {
                i++;
                continue;
            }
            int j = i;
            while (j < 8 && groups[j] == 0) {
                j++;
            }
            if (j - i >= 2 && j - i > bestLength) {
                bestStart = i;
                bestLength = j - i;
            }
            i = j;
        }
        for (int i = 0; i < 8; i++) {
            if (i == bestStart) {
                out.append("::");
                i += bestLength - 1;
                continue;
            }
            if (i > 0 && i != bestStart + bestLength) {
                out.append(':');
            }
            out.append(Integer.toHexString(groups[i]));
        }
        return out.toString();
    }

    static boolean isIpv4(String value) {
        int parts = 0;
        int start = 0;
        while (true) {
            int dot = value.indexOf('.', start);
            int end = dot < 0 ? value.length() : dot;
            if (!isDecimal(value, start, end, 3, 255)) {
                return false;
            }
            parts++;
            if (dot < 0) {
                return parts == 4;
            }
            if (parts == 4) {
                return false;
            }
            start = dot + 1;
        }
    }

    /**
     * RFC 4291 표기(§11.2 #3). zone({@code %})·IPv4만의 글은 아니다. 16진 묶음 1~4자, {@code ::} 한 번, 끝 IPv4 점 표기.
     */
    static boolean isIpv6(String value) {
        if (value.indexOf(':') < 0 || value.indexOf('%') >= 0) {
            return false;
        }
        int doubleColon = value.indexOf("::");
        if (doubleColon < 0) {
            return countGroups(value, true) == 8;
        }
        if (value.indexOf("::", doubleColon + 1) >= 0) {
            return false;
        }
        // '::' 앞에는 점 표기가 올 수 없다(끝 자리가 아니다). '::'는 0 묶음 하나 이상이라 나머지는 7개 이하다.
        int head = countGroups(value.substring(0, doubleColon), false);
        int tail = countGroups(value.substring(doubleColon + 2), true);
        return head >= 0 && tail >= 0 && head + tail <= 7;
    }

    /**
     * {@code :}로 나눈 16진 묶음 수. 빈 글은 0. 틀리면 -1.
     *
     * @param ipv4Last 마지막 자리에 IPv4 점 표기가 와도 되는가(그때 2로 센다)
     */
    private static int countGroups(String groups, boolean ipv4Last) {
        if (groups.isEmpty()) {
            return 0;
        }
        int count = 0;
        int start = 0;
        while (true) {
            int colon = groups.indexOf(':', start);
            int end = colon < 0 ? groups.length() : colon;
            if (colon < 0 && ipv4Last && groups.indexOf('.', start) >= 0) {
                return isIpv4(groups.substring(start, end)) ? count + 2 : -1;
            }
            int width = end - start;
            if (width < 1 || width > 4 || !isHex(groups, start, end)) {
                return -1;
            }
            count++;
            if (colon < 0) {
                return count;
            }
            start = colon + 1;
        }
    }

    static boolean isCidr(String value) {
        int slash = value.indexOf('/');
        if (slash < 0 || value.indexOf('/', slash + 1) >= 0) {
            return false;
        }
        String address = value.substring(0, slash);
        if (isIpv4(address)) {
            return isDecimal(value, slash + 1, value.length(), 2, 32);
        }
        if (isIpv6(address)) {
            return isDecimal(value, slash + 1, value.length(), 3, 128);
        }
        return false;
    }

    static boolean isDomain(String value) {
        if (value.length() > 253) {
            return false;
        }
        int labels = 0;
        int start = 0;
        while (true) {
            int dot = value.indexOf('.', start);
            int end = dot < 0 ? value.length() : dot;
            if (!isLabel(value, start, end)) {
                return false;
            }
            labels++;
            if (dot < 0) {
                return labels >= 2 && isTopLabel(value, start, end);
            }
            start = dot + 1;
        }
    }

    private static boolean isLabel(String value, int start, int end) {
        int width = end - start;
        if (width < 1 || width > 63 || value.charAt(start) == '-' || value.charAt(end - 1) == '-') {
            return false;
        }
        for (int i = start; i < end; i++) {
            char c = value.charAt(i);
            if (!(isAsciiLetter(c) || isDigit(c) || c == '-')) {
                return false;
            }
        }
        return true;
    }

    private static boolean isTopLabel(String value, int start, int end) {
        if (end - start < 2) {
            return false;
        }
        for (int i = start; i < end; i++) {
            if (!isAsciiLetter(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    static boolean isEmail(String value) {
        int at = value.indexOf('@');
        if (at < 1 || at > 64 || value.indexOf('@', at + 1) >= 0) {
            return false;
        }
        for (int i = 0; i < at; i++) {
            char c = value.charAt(i);
            if (!(isAsciiLetter(c) || isDigit(c) || "._%+-".indexOf(c) >= 0)) {
                return false;
            }
        }
        return isDomain(value.substring(at + 1));
    }

    static boolean isNumber(String value) {
        int start = value.startsWith("-") ? 1 : 0;
        int digits = 0;
        for (int i = start; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '.') {
                if (digits == 0) {
                    return false;
                }
                digits = 0;
            } else if (isDigit(c)) {
                digits++;
            } else {
                return false;
            }
        }
        return digits > 0;
    }

    private static boolean isDecimal(String value, int start, int end, int maxDigits, int maxValue) {
        int width = end - start;
        if (width < 1 || width > maxDigits || (width > 1 && value.charAt(start) == '0')) {
            return false;
        }
        int number = 0;
        for (int i = start; i < end; i++) {
            char c = value.charAt(i);
            if (!isDigit(c)) {
                return false;
            }
            number = number * 10 + (c - '0');
        }
        return number <= maxValue;
    }

    private static boolean isHex(String value) {
        return isHex(value, 0, value.length());
    }

    private static boolean isHex(String value, int start, int end) {
        for (int i = start; i < end; i++) {
            char c = value.charAt(i);
            if (!(isDigit(c) || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }
}
