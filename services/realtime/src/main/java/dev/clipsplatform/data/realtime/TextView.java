package dev.clipsplatform.data.realtime;

// 문자열 값을 비교 키로 보는 재사용 창 (spec/ir/README.md §3.13 비교 키 k(v), §3.47 무늬 연산의 ASCII 접기).
//
// 왜 이렇게까지 하나: 실시간 룰은 2만 eps에서 레코드마다 평가한다(AL-N7). 값마다 String을 만들어 toLowerCase를 부르면 레코드마다
// 객체가 두세 개 생긴다(AGENTS.md §5.6). 그래서 값이 ASCII면(보안 장비 로그의 거의 전부) 미리 잡아 둔 버퍼에 소문자로 옮기기만 한다.
// ASCII가 아닌 값만 String을 만들어 Locale.ROOT로 접는다 — 서버 기준 구현(toLowerCase(Locale.ROOT))과 같은 키를 내려고다(미결정 I10).

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/**
 * 값 하나의 바이트 구간. {@link #set}이 원본을 가리키거나 접은 사본을 내부 버퍼에 둔다. 다음 {@link #set}에서 덮어쓰인다.
 * 스레드 안전하지 않다 — 평가 스레드 하나가 소유한다.
 */
final class TextView {

    /**
     * 비교에 쓰는 값 길이 상한(바이트). IR 문자열 리터럴 상한 4,096자(IrSchema.STRING_LITERAL_MAX_LENGTH)의 UTF-8 최대 길이다.
     * 더 긴 값은 앞부분만 본다 — 적대적 입력이 평가 시간을 늘리지 못하게(docs/coding-rules.md §3.1).
     */
    static final int MAX_TEXT_BYTES = 4096 * 4;

    /** 접는 방식. */
    enum Fold {
        /** 그대로(cs, 또는 case_sensitive: true). */
        NONE,
        /** 비교 키(ci): ASCII는 바로, 그 밖은 Locale.ROOT 소문자. */
        LOWER,
        /** 무늬 연산(§3.47): ASCII 글자만 접고 나머지는 그대로. String을 만들지 않는다. */
        ASCII_ONLY
    }

    private byte[] scratch = new byte[256];
    byte[] array;
    int offset;
    int length;

    /**
     * 값을 {@code fold}대로 본다.
     *
     * @param source 원본 배열(레코드 버퍼 — 다음 레코드에서 바뀐다)
     */
    void set(byte[] source, int off, int len, Fold fold) {
        int capped = Math.min(len, MAX_TEXT_BYTES);
        if (fold == Fold.NONE) {
            array = source;
            offset = off;
            length = capped;
            return;
        }
        ensure(capped);
        boolean ascii = true;
        for (int i = 0; i < capped; i++) {
            byte b = source[off + i];
            if (b < 0) {
                ascii = false;
            }
            scratch[i] = b >= 'A' && b <= 'Z' ? (byte) (b + ('a' - 'A')) : b;
        }
        if (!ascii && fold == Fold.LOWER) {
            // 드문 길: ASCII가 아닌 값. String을 만든다(레코드마다가 아니라 그런 값마다). 잘린 끝의 깨진 글자는 U+FFFD가 된다.
            byte[] lowered = new String(source, off, capped, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT)
                    .getBytes(StandardCharsets.UTF_8);
            array = lowered;
            offset = 0;
            length = lowered.length;
            return;
        }
        array = scratch;
        offset = 0;
        length = capped;
    }

    private void ensure(int size) {
        if (scratch.length < size) {
            scratch = new byte[Math.max(size, scratch.length * 2)];
        }
    }

    /** 이 값이 {@code key}와 같은가. */
    boolean equalsKey(byte[] key) {
        return length == key.length && Arrays.equals(array, offset, offset + length, key, 0, key.length);
    }

    /** 코드 포인트 순서(= UTF-8 바이트 순서, §3.15)로 {@code key}와 비교한다. */
    int compareKey(byte[] key) {
        return Arrays.compareUnsigned(array, offset, offset + length, key, 0, key.length);
    }

    boolean startsWith(byte[] key) {
        return length >= key.length && Arrays.equals(array, offset, offset + key.length, key, 0, key.length);
    }

    boolean endsWith(byte[] key) {
        return length >= key.length
                && Arrays.equals(array, offset + length - key.length, offset + length, key, 0, key.length);
    }

    /** KMP로 찾는다 — 값 × 찾는 말 곱이 아니라 값 길이에 비례한다(적대적 입력, §6 "값 길이 상한 안에서"). */
    boolean contains(byte[] key, int[] failure) {
        if (key.length == 0) {
            return true;
        }
        int matched = 0;
        for (int i = 0; i < length; i++) {
            byte b = array[offset + i];
            while (matched > 0 && key[matched] != b) {
                matched = failure[matched - 1];
            }
            if (key[matched] == b) {
                matched++;
                if (matched == key.length) {
                    return true;
                }
            }
        }
        return false;
    }

    /** {@link #contains}의 실패 함수. 룰을 읽을 때 한 번 만든다. */
    static int[] failure(byte[] key) {
        int[] table = new int[key.length];
        int k = 0;
        for (int i = 1; i < key.length; i++) {
            while (k > 0 && key[k] != key[i]) {
                k = table[k - 1];
            }
            if (key[k] == key[i]) {
                k++;
            }
            table[i] = k;
        }
        return table;
    }

    /** 이 값의 해시(FNV-1a 64). {@code in}의 후보를 좁힌다. 같은 바이트면 같은 값을 낸다. */
    long hash() {
        return hash(array, offset, length);
    }

    static long hash(byte[] bytes, int off, int len) {
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < len; i++) {
            h ^= bytes[off + i] & 0xff;
            h *= 0x100000001b3L;
        }
        return h;
    }

    /** 리터럴의 비교 키(§3.13): 정규화(upper_ascii) → ci면 Locale.ROOT 소문자. 룰을 읽을 때만 부른다. */
    static byte[] literalKey(String literal, Fold fold, boolean upperAscii) {
        String value = literal;
        if (upperAscii) {
            StringBuilder upper = new StringBuilder(value.length());
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                upper.append(c >= 'a' && c <= 'z' ? (char) (c - ('a' - 'A')) : c);
            }
            value = upper.toString();
        }
        value = switch (fold) {
            case NONE -> value;
            case LOWER -> value.toLowerCase(Locale.ROOT);
            case ASCII_ONLY -> {
                StringBuilder lower = new StringBuilder(value.length());
                for (int i = 0; i < value.length(); i++) {
                    char c = value.charAt(i);
                    lower.append(c >= 'A' && c <= 'Z' ? (char) (c + ('a' - 'A')) : c);
                }
                yield lower.toString();
            }
        };
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
