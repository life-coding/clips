package dev.clipsplatform.data.query.ir;

import java.util.Arrays;

/**
 * IP 주소 리터럴.
 *
 * <p>직접 파싱하는 이유: 스키마 검증기가 {@code format: ipv4}·{@code ipv6} 단정을 켜므로
 * (spec/ir/README.md §8) 엔진도 같게 거절해야 하고, 이름 해석(DNS)은 절대 하지 않아야 한다.
 *
 * <p>같음의 기준은 <b>주소 완전 일치</b>다. IPv4와 IPv6는 서로 같지 않다(IPv4-mapped IPv6를 같다고
 * 보지 않는다, spec/ir/README.md §3.7). 바이트 길이가 다르므로 바이트 비교로 그 규칙이 지켜진다.
 */
public final class IpAddress implements Comparable<IpAddress> {

    private final String text;
    private final byte[] bytes;

    private IpAddress(String text, byte[] bytes) {
        this.text = text;
        this.bytes = bytes;
    }

    /**
     * 표기를 읽는다. CIDR 대역은 v0에 없다 (미결정 I1).
     *
     * @throws IllegalArgumentException IPv4도 IPv6도 아니다
     */
    public static IpAddress parse(String text) {
        byte[] v4 = parseIpv4(text);
        if (v4 != null) {
            return new IpAddress(text, v4);
        }
        byte[] v6 = parseIpv6(text);
        if (v6 != null) {
            return new IpAddress(text, v6);
        }
        throw new IllegalArgumentException("IPv4도 IPv6도 아니다: " + text);
    }

    /** 읽은 표기 그대로. */
    public String text() {
        return text;
    }

    /** 네트워크 바이트 순서. IPv4는 4바이트, IPv6는 16바이트. */
    public byte[] bytes() {
        return bytes.clone();
    }

    public boolean isIpv4() {
        return bytes.length == 4;
    }

    @Override
    public int compareTo(IpAddress other) {
        if (bytes.length != other.bytes.length) {
            // 주소군이 다르면 순서를 섞지 않고 IPv4를 앞에 둔다.
            return Integer.compare(bytes.length, other.bytes.length);
        }
        return Arrays.compareUnsigned(bytes, other.bytes);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof IpAddress address && Arrays.equals(bytes, address.bytes);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
        return text;
    }

    private static byte[] parseIpv4(String text) {
        byte[] out = new byte[4];
        int octet = 0;
        int digits = 0;
        int value = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '.') {
                if (digits == 0 || octet == 3) {
                    return null;
                }
                out[octet++] = (byte) value;
                digits = 0;
                value = 0;
            } else if (c >= '0' && c <= '9') {
                if (digits == 1 && value == 0) {
                    return null; // 앞에 0을 붙인 표기는 받지 않는다 (01.2.3.4)
                }
                value = value * 10 + (c - '0');
                digits++;
                if (digits > 3 || value > 255) {
                    return null;
                }
            } else {
                return null;
            }
        }
        if (octet != 3 || digits == 0) {
            return null;
        }
        out[3] = (byte) value;
        return out;
    }

    private static byte[] parseIpv6(String text) {
        byte[] out = new byte[16];
        int doubleColon = text.indexOf("::");
        if (doubleColon >= 0 && text.indexOf("::", doubleColon + 1) >= 0) {
            return null;
        }
        String head = doubleColon < 0 ? text : text.substring(0, doubleColon);
        String tail = doubleColon < 0 ? "" : text.substring(doubleColon + 2);
        int headLength = fillGroups(head, out, 0, doubleColon >= 0);
        if (headLength < 0) {
            return null;
        }
        if (doubleColon < 0) {
            return headLength == 16 ? out : null;
        }
        byte[] tailBytes = new byte[16];
        int tailLength = fillGroups(tail, tailBytes, 0, true);
        if (tailLength < 0 || headLength + tailLength > 14) {
            return null; // :: 는 최소 한 그룹을 줄여야 한다
        }
        System.arraycopy(tailBytes, 0, out, 16 - tailLength, tailLength);
        return out;
    }

    /**
     * {@code :}로 나뉜 16진수 그룹을 바이트로 채운다. 마지막 그룹은 IPv4 표기일 수 있다.
     *
     * @return 채운 바이트 수. 표기가 틀렸으면 -1
     */
    private static int fillGroups(String groups, byte[] out, int offset, boolean partial) {
        if (groups.isEmpty()) {
            return partial ? 0 : -1;
        }
        int written = offset;
        int start = 0;
        while (start <= groups.length()) {
            int end = groups.indexOf(':', start);
            String group = end < 0 ? groups.substring(start) : groups.substring(start, end);
            if (group.indexOf('.') >= 0) {
                byte[] embedded = parseIpv4(group);
                if (embedded == null || end >= 0 || written + 4 > 16) {
                    return -1;
                }
                System.arraycopy(embedded, 0, out, written, 4);
                return written + 4;
            }
            if (group.isEmpty() || group.length() > 4 || written + 2 > 16) {
                return -1;
            }
            int value = 0;
            for (int i = 0; i < group.length(); i++) {
                int digit = Character.digit(group.charAt(i), 16);
                if (digit < 0) {
                    return -1;
                }
                value = value * 16 + digit;
            }
            out[written++] = (byte) (value >>> 8);
            out[written++] = (byte) value;
            if (end < 0) {
                return written;
            }
            start = end + 1;
        }
        return -1;
    }
}
