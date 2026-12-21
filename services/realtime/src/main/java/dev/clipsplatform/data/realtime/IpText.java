package dev.clipsplatform.data.realtime;

// IP 바이트 → 표기. 묶음 키 값은 "IP 축약"으로 정규화한다(alerting.yaml GroupValue) — IPv6는 RFC 5952(가장 긴 0 묶음 하나를 ::,
// 소문자 16진수, 앞 0 생략). java.net.InetAddress.getHostAddress는 축약하지 않아(0:0:0:0:0:0:0:1) 직접 쓴다.

/** IP 표기. 상태가 없다. 발동할 때만 부른다. */
final class IpText {

    private IpText() {
    }

    /**
     * @param length 4 또는 16. 그 밖이면 16진수 바이트 그대로(깨진 레코드)
     */
    static String format(byte[] bytes, int offset, int length) {
        if (length == 4) {
            return (bytes[offset] & 0xff) + "." + (bytes[offset + 1] & 0xff) + "." + (bytes[offset + 2] & 0xff) + "."
                    + (bytes[offset + 3] & 0xff);
        }
        if (length != 16) {
            return java.util.HexFormat.of().formatHex(bytes, offset, offset + length);
        }
        int[] groups = new int[8];
        for (int i = 0; i < 8; i++) {
            groups[i] = ((bytes[offset + 2 * i] & 0xff) << 8) | (bytes[offset + 2 * i + 1] & 0xff);
        }
        int bestStart = -1;
        int bestLength = 0;
        for (int i = 0; i < 8;) {
            if (groups[i] != 0) {
                i++;
                continue;
            }
            int start = i;
            while (i < 8 && groups[i] == 0) {
                i++;
            }
            // RFC 5952 §4.2.2: 0 묶음 하나(16비트)는 ::로 줄이지 않는다. §4.2.3: 길이가 같으면 앞의 것.
            if (i - start > bestLength && i - start >= 2) {
                bestStart = start;
                bestLength = i - start;
            }
        }
        StringBuilder out = new StringBuilder(39);
        for (int i = 0; i < 8; i++) {
            if (i == bestStart) {
                out.append("::");
                i += bestLength - 1;
                continue;
            }
            if (out.length() > 0 && out.charAt(out.length() - 1) != ':') {
                out.append(':');
            }
            out.append(Integer.toHexString(groups[i]));
        }
        return out.toString();
    }
}
