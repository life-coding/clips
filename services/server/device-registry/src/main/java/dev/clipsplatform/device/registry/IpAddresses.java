package dev.clipsplatform.device.registry;

// IP·CIDR 글자의 검사와 정규화 (spec/openapi/device-registry.yaml IpAddress·IpOrCidr).
//
// 왜 InetAddress.getByName을 쓰지 않는가: 점·콜론 없는 16진 글자("dead")를 받으면 호스트 이름으로 보고 DNS를 묻는다.
// 장비 등록 본문은 외부 입력이라 server가 임의 이름을 조회하게 두지 않는다(docs/coding-rules.md §3.1). 그래서 글자를
// 직접 바이트로 읽고, 표기는 RFC 5952(IPv6 소문자 축약)로 다시 쓴다.

import java.util.Optional;

/** IP 주소·CIDR 정규화. 상태가 없고 스레드 안전하다. */
public final class IpAddresses {

    private static final int IPV4_BYTES = 4;
    private static final int IPV6_BYTES = 16;
    private static final int IPV6_GROUPS = 8;

    /** 스펙 IpAddress.maxLength(39), IpOrCidr.maxLength(43). 넘는 글자는 읽기 전에 거절한다. */
    private static final int MAX_ADDRESS_CHARS = 39;
    private static final int MAX_CIDR_CHARS = 43;

    private IpAddresses() {
    }

    /**
     * IP 주소 하나를 정규화한다. IPv4-mapped IPv6({@code ::ffff:a.b.c.d})는 IPv4로 바꾼다. 존 ID({@code %eth0})는 받지 않는다.
     *
     * @return 정규화한 표기. 주소가 아니면 빈 값
     */
    public static Optional<String> normalizeAddress(String text) {
        if (text.isEmpty() || text.length() > MAX_ADDRESS_CHARS) {
            return Optional.empty();
        }
        return parse(text).map(IpAddresses::format);
    }

    /**
     * IP 또는 CIDR 하나를 정규화한다. 호스트 비트가 서 있으면 네트워크 주소로 맞춘다. 접두어 길이가 주소 전체와 같으면
     * 접두어를 뗀 주소 하나로 적는다(같은 뜻이 두 표기로 저장되지 않게).
     *
     * @return 정규화한 표기. 맞지 않으면 빈 값
     */
    public static Optional<String> normalizeAddressOrCidr(String text) {
        if (text.isEmpty() || text.length() > MAX_CIDR_CHARS) {
            return Optional.empty();
        }
        int slash = text.indexOf('/');
        if (slash < 0) {
            return normalizeAddress(text);
        }
        Optional<byte[]> address = parse(text.substring(0, slash));
        String prefixText = text.substring(slash + 1);
        if (address.isEmpty() || prefixText.isEmpty() || prefixText.length() > 3 || !digits(prefixText)) {
            return Optional.empty();
        }
        byte[] bytes = address.get();
        int prefix = Integer.parseInt(prefixText);
        if (prefix > bytes.length * 8) {
            return Optional.empty();
        }
        for (int bit = prefix; bit < bytes.length * 8; bit++) {
            bytes[bit / 8] &= (byte) ~(0x80 >>> (bit % 8));
        }
        String network = format(bytes);
        return Optional.of(prefix == bytes.length * 8 ? network : network + "/" + prefix);
    }

    /** 글자를 4·16바이트로 읽는다. IPv4-mapped IPv6는 4바이트가 된다. */
    private static Optional<byte[]> parse(String text) {
        if (text.indexOf(':') >= 0) {
            return parseV6(text).map(IpAddresses::unmapV4);
        }
        return parseV4(text);
    }

    private static Optional<byte[]> parseV4(String text) {
        String[] parts = text.split("\\.", -1);
        if (parts.length != IPV4_BYTES) {
            return Optional.empty();
        }
        byte[] out = new byte[IPV4_BYTES];
        for (int i = 0; i < IPV4_BYTES; i++) {
            String part = parts[i];
            // 앞자리 0("010")은 8진수로 읽는 구현이 있어 뜻이 갈린다. 받지 않는다.
            if (part.isEmpty() || part.length() > 3 || !digits(part) || (part.length() > 1 && part.charAt(0) == '0')) {
                return Optional.empty();
            }
            int value = Integer.parseInt(part);
            if (value > 255) {
                return Optional.empty();
            }
            out[i] = (byte) value;
        }
        return Optional.of(out);
    }

    private static Optional<byte[]> parseV6(String text) {
        int gap = text.indexOf("::");
        if (gap >= 0 && text.indexOf("::", gap + 1) >= 0) {
            return Optional.empty();
        }
        String head = gap < 0 ? text : text.substring(0, gap);
        String tail = gap < 0 ? "" : text.substring(gap + 2);
        // 점 표기 IPv4는 주소의 마지막 32비트에만 올 수 있다: 축약이 있으면 뒤쪽 조각의 끝, 없으면 주소 전체의 끝.
        Optional<int[]> headGroups = groups(head, gap < 0);
        Optional<int[]> tailGroups = groups(tail, true);
        if (headGroups.isEmpty() || tailGroups.isEmpty()) {
            return Optional.empty();
        }
        int used = headGroups.get().length + tailGroups.get().length;
        if (gap < 0 ? used != IPV6_GROUPS : used > IPV6_GROUPS - 1) {
            return Optional.empty();
        }
        int[] all = new int[IPV6_GROUPS];
        System.arraycopy(headGroups.get(), 0, all, 0, headGroups.get().length);
        System.arraycopy(tailGroups.get(), 0, all, IPV6_GROUPS - tailGroups.get().length, tailGroups.get().length);
        byte[] out = new byte[IPV6_BYTES];
        for (int i = 0; i < IPV6_GROUPS; i++) {
            out[2 * i] = (byte) (all[i] >>> 8);
            out[2 * i + 1] = (byte) all[i];
        }
        return Optional.of(out);
    }

    /**
     * 콜론으로 가른 16비트 묶음. 맨 끝(뒤쪽 조각의 끝, 또는 축약이 없는 주소의 끝)에는 점 표기 IPv4가 올 수 있다.
     *
     * @param endsAddress 이 조각이 주소의 끝인가(점 표기를 받는 자리)
     */
    private static Optional<int[]> groups(String part, boolean endsAddress) {
        if (part.isEmpty()) {
            return Optional.of(new int[0]);
        }
        String[] pieces = part.split(":", -1);
        int[] out = new int[pieces.length + 1];
        int count = 0;
        for (int i = 0; i < pieces.length; i++) {
            String piece = pieces[i];
            if (piece.indexOf('.') >= 0) {
                Optional<byte[]> v4 = endsAddress && i == pieces.length - 1 ? parseV4(piece) : Optional.empty();
                if (v4.isEmpty()) {
                    return Optional.empty();
                }
                byte[] b = v4.get();
                out[count++] = ((b[0] & 0xff) << 8) | (b[1] & 0xff);
                out[count++] = ((b[2] & 0xff) << 8) | (b[3] & 0xff);
                continue;
            }
            if (piece.isEmpty() || piece.length() > 4 || !hex(piece)) {
                return Optional.empty();
            }
            out[count++] = Integer.parseInt(piece, 16);
        }
        int[] trimmed = new int[count];
        System.arraycopy(out, 0, trimmed, 0, count);
        return Optional.of(trimmed);
    }

    /** {@code ::ffff:a.b.c.d}(IPv4-mapped)이면 4바이트로. 나머지는 그대로. */
    private static byte[] unmapV4(byte[] v6) {
        for (int i = 0; i < 10; i++) {
            if (v6[i] != 0) {
                return v6;
            }
        }
        if (v6[10] != (byte) 0xff || v6[11] != (byte) 0xff) {
            return v6;
        }
        return new byte[] {v6[12], v6[13], v6[14], v6[15]};
    }

    /** IPv4는 점 표기, IPv6는 RFC 5952(소문자, 앞자리 0 생략, 가장 긴 0 묶음 둘 이상을 {@code ::}로, 같으면 앞쪽). */
    static String format(byte[] bytes) {
        if (bytes.length == IPV4_BYTES) {
            return (bytes[0] & 0xff) + "." + (bytes[1] & 0xff) + "." + (bytes[2] & 0xff) + "." + (bytes[3] & 0xff);
        }
        int[] groups = new int[IPV6_GROUPS];
        for (int i = 0; i < IPV6_GROUPS; i++) {
            groups[i] = ((bytes[2 * i] & 0xff) << 8) | (bytes[2 * i + 1] & 0xff);
        }
        int bestStart = -1;
        int bestLength = 1;
        for (int i = 0; i < IPV6_GROUPS; ) {
            if (groups[i] != 0) {
                i++;
                continue;
            }
            int start = i;
            while (i < IPV6_GROUPS && groups[i] == 0) {
                i++;
            }
            if (i - start > bestLength) {
                bestStart = start;
                bestLength = i - start;
            }
        }
        StringBuilder out = new StringBuilder(MAX_ADDRESS_CHARS);
        for (int i = 0; i < IPV6_GROUPS; i++) {
            if (i == bestStart) {
                out.append(i == 0 ? "::" : ":");
                i += bestLength - 1;
                continue;
            }
            out.append(Integer.toHexString(groups[i]));
            if (i < IPV6_GROUPS - 1) {
                out.append(':');
            }
        }
        return out.toString();
    }

    private static boolean digits(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean hex(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
