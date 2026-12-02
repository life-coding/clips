package dev.clipsplatform.data.ingest.parse;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * 바이트 구간을 키로 찾는 읽기 전용 해시 표.
 *
 * <p>왜 {@code HashMap<String, V>}가 아닌가: 파서 핫패스는 줄 안의 토막(모듈 logId, LEEF 키, 사전 코드)으로
 * 표를 찾는다. {@code String} 키로 찾으려면 토막마다 문자열을 만들어야 한다 — 이벤트마다 객체를 만들지 않는다
 * (AGENTS.md §5.6). 이 표는 {@code (배열, 시작, 길이)}로 바로 찾고 할당하지 않는다.
 *
 * <p>기동 시 {@link #put}으로 채우고 그 뒤로는 읽기만 한다. 다 채운 뒤에는 여러 스레드가 함께 읽어도 안전하다
 * (생성한 스레드가 안전하게 공개했다는 전제 — {@link Catalog}가 final 필드로 공개한다).
 *
 * @param <V> 값 타입
 */
final class ByteKeyMap<V> {

    private byte[][] keys;
    private Object[] values;
    private int size;

    ByteKeyMap(int expected) {
        int cap = Integer.highestOneBit(Math.max(4, expected * 2 - 1)) << 1;
        keys = new byte[cap][];
        values = new Object[cap];
    }

    /** 키를 넣는다. 이미 있으면 값을 바꾸고 이전 값을 돌려준다(없었으면 {@code null}). */
    V put(String key, V value) {
        return put(key.getBytes(StandardCharsets.UTF_8), value);
    }

    @SuppressWarnings("unchecked")
    V put(byte[] key, V value) {
        if ((size + 1) * 2 > keys.length) {
            grow();
        }
        int mask = keys.length - 1;
        int i = hash(key, 0, key.length) & mask;
        while (keys[i] != null) {
            if (Arrays.equals(keys[i], key)) {
                V prev = (V) values[i];
                values[i] = value;
                return prev;
            }
            i = (i + 1) & mask;
        }
        keys[i] = key.clone();
        values[i] = value;
        size++;
        return null;
    }

    /**
     * {@code buf[off, off+len)}와 같은 키의 값. 없으면 {@code null}이다 — 핫패스라 {@code Optional}을 만들지 않는다
     * (docs/coding-rules.md §4 Java).
     */
    @SuppressWarnings("unchecked")
    V get(byte[] buf, int off, int len) {
        int mask = keys.length - 1;
        int i = hash(buf, off, len) & mask;
        byte[] k;
        while ((k = keys[i]) != null) {
            if (k.length == len && Arrays.equals(k, 0, len, buf, off, off + len)) {
                return (V) values[i];
            }
            i = (i + 1) & mask;
        }
        return null;
    }

    int size() {
        return size;
    }

    private void grow() {
        byte[][] oldKeys = keys;
        Object[] oldValues = values;
        keys = new byte[oldKeys.length * 2][];
        values = new Object[oldKeys.length * 2];
        int mask = keys.length - 1;
        for (int j = 0; j < oldKeys.length; j++) {
            if (oldKeys[j] == null) {
                continue;
            }
            int i = hash(oldKeys[j], 0, oldKeys[j].length) & mask;
            while (keys[i] != null) {
                i = (i + 1) & mask;
            }
            keys[i] = oldKeys[j];
            values[i] = oldValues[j];
        }
    }

    /** FNV-1a. 키가 짧고(수십 바이트) 공격자가 표를 고를 수 없어(기동 시 고정) 충분하다. */
    private static int hash(byte[] b, int off, int len) {
        int h = 0x811c9dc5;
        for (int i = off; i < off + len; i++) {
            h ^= b[i] & 0xff;
            h *= 0x01000193;
        }
        return h ^ (h >>> 16);
    }
}
