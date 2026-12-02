package dev.clipsplatform.data.lucene;

// Lucene 필드 이름과 값 표현. 색인(DocumentBuilder)과 질의(FilterTranslator·정렬·집계)가 같은 규칙을 쓰도록
// 한 곳에 둔다. 이 규칙이 어긋나면 넣은 값을 찾지 못한다.

import dev.clipsplatform.data.query.FieldValueType;
import java.util.Locale;
import org.apache.lucene.util.BytesRef;

/**
 * 필드 이름 규칙.
 *
 * <p>질의 이름 하나가 타입마다 다른 Lucene 필드로 간다: {@code <타입 접두어>.<이름>}. 같은 이름이 모듈마다 다른
 * 타입이어도(FieldCatalog) 값 공간이 섞이지 않고, 리터럴 타입에 맞는 필드만 골라 질의할 수 있다.
 *
 * <p>INT32와 INT64는 같은 필드({@code i.})에 넣는다. 두 타입의 비교 규칙이 같기 때문이다(spec/ir/README.md §3,
 * 기준 구현 MemoryValue).
 */
final class LuceneFields {

    /** Journal offset. 정렬의 마지막 tiebreaker(§4.6)이자 멱등 판단의 근거(store-writer.md §4, W2). */
    static final String SEQ = "_offset";
    /** 테넌트. 모든 질의의 필수 조건(§3.1). 질의 이름 공간과 섞이지 않게 밑줄로 시작한다. */
    static final String TENANT = "_tenant";
    /** 사이트(§3.2). */
    static final String SITE = "_site";
    /** 행으로 돌려줄 필드 묶음(StoredDocument). */
    static final String SOURCE = "_src";
    /** 원본 바이트. */
    static final String RAW = "_raw";
    /** 값이 있는 이름들. {@code exists}가 쓴다. */
    static final String PRESENT = "_has";

    /** 부분 일치(대소문자 무시)용 소문자 값. 문자열·국가·문자열 목록이 들어간다. */
    private static final String LOWER_PREFIX = "lc.";

    /**
     * 같음({@code eq}·{@code ne}·{@code in})용 비교 키. {@code eq.<타입 접두어>.<이름>}. 키가 원래 값과 다를 수 있는
     * 규칙({@code ci}, 정규화)일 때만 넣는다 — {@link dev.clipsplatform.data.query.fields.StringEquality#identity}.
     * 타입별로 가르는 이유는 typed 필드와 같다: 같은 이름의 다른 타입 값이 섞이지 않게 한다.
     */
    private static final String EQUALITY_PREFIX = "eq.";

    /**
     * Lucene 용어 하나의 최대 바이트(IndexWriter.MAX_TERM_LENGTH). 넘는 값은 색인할 수 없으므로 그 레코드를
     * 거절한다(store-writer.md §5 "크기 초과").
     */
    static final int MAX_TERM_BYTES = 32766;

    /** IP 키 길이: 주소군 1바이트 + 주소 16바이트(IPv4는 뒤를 0으로 채운다). */
    static final int IP_KEY_BYTES = 17;

    private static final byte FAMILY_V4 = 4;
    private static final byte FAMILY_V6 = 6;

    private LuceneFields() {
    }

    /** 이름과 타입의 Lucene 필드 이름. */
    static String typed(FieldValueType type, String name) {
        return prefix(type) + name;
    }

    /** 같음용 비교 키 필드 이름. */
    static String equalityKey(FieldValueType type, String name) {
        return EQUALITY_PREFIX + prefix(type) + name;
    }

    /** 부분 일치(대소문자 무시)용 필드 이름. */
    static String lower(String name) {
        return LOWER_PREFIX + name;
    }

    private static String prefix(FieldValueType type) {
        return switch (type) {
            case STRING -> "s.";
            case COUNTRY -> "c.";
            case IP -> "p.";
            case INT32, INT64 -> "i.";
            case TIMESTAMP -> "t.";
            case BOOL -> "b.";
            case DOUBLE -> "d.";
            case STRING_LIST -> "sl.";
            case INT64_LIST -> "il.";
        };
    }

    /**
     * 부분 일치의 소문자화. 기준 구현(MemoryFilter)과 같은 함수다 — 로케일에 따라 결과가 달라지지 않게 고정한다.
     */
    static String lowerCase(String value) {
        return value.toLowerCase(Locale.ROOT);
    }

    /**
     * IP 주소 → 정렬 가능한 키. 순서가 기준 구현(IpAddress.compareTo)과 같다: IPv4가 IPv6보다 앞이고, 같은
     * 주소군 안에서는 바이트 부호 없는 비교다. IPv4와 IPv4-mapped IPv6는 다른 키다(spec/ir/README.md §3.7).
     *
     * @throws IllegalArgumentException 4·16바이트가 아니다
     */
    static BytesRef ipKey(byte[] address) {
        byte[] key = new byte[IP_KEY_BYTES];
        if (address.length == 4) {
            key[0] = FAMILY_V4;
        } else if (address.length == 16) {
            key[0] = FAMILY_V6;
        } else {
            throw new IllegalArgumentException("IP 주소는 4 또는 16바이트다: " + address.length);
        }
        System.arraycopy(address, 0, key, 1, address.length);
        return new BytesRef(key);
    }

    /**
     * 주소 → 텍스트. IPv4는 점 표기, IPv6는 RFC 5952(가장 긴 0 그룹 연속을 {@code ::}로, 소문자). 프로토콜의 값
     * 인코딩이고(remote-query.yaml) 집계 표의 표기다.
     */
    static String ipText(byte[] address) {
        if (address.length == 4) {
            return (address[0] & 0xff) + "." + (address[1] & 0xff) + "." + (address[2] & 0xff) + "."
                    + (address[3] & 0xff);
        }
        int[] groups = new int[8];
        for (int i = 0; i < 8; i++) {
            groups[i] = ((address[i * 2] & 0xff) << 8) | (address[i * 2 + 1] & 0xff);
        }
        // RFC 5952 §4.2: 가장 긴 0 연속(2개 이상)을 줄인다. 길이가 같으면 앞의 것.
        int bestStart = -1;
        int bestLength = 1;
        for (int i = 0; i < 8; ) {
            if (groups[i] != 0) {
                i++;
                continue;
            }
            int start = i;
            while (i < 8 && groups[i] == 0) {
                i++;
            }
            if (i - start > bestLength) {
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
