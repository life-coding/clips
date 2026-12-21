package dev.clipsplatform.data.realtime;

// 묶음 키 = 대상 값(scope가 site·device면 site_id·device_id) + group_by 필드 값들 (realtime-alerting.md §3 "대상·키").
// 세는 동안은 키를 바이트로만 다룬다(§6 "묶음 키 문자열은 발동할 때만 만든다"). 레코드 → 재사용 버퍼에 바이트를 쓰고,
// 발동할 때만 그 바이트를 GroupValue 문자열로 푼다.
//
// 바이트 모양(룰마다 필드 순서가 정해져 있어 이름은 담지 않는다):
//   [대상 8바이트(site·device일 때만)] + 필드마다 [꼬리표 1바이트][값]
//   꼬리표 0=값 없음, 1=정수(8), 2=실수(8, 비트), 3=참거짓(1), 4=IP(길이 1 + 4|16), 5=문자열(길이 2 + 바이트, 최대 MAX_TEXT_BYTES)

import dev.clipsplatform.data.journal.FieldView;
import dev.clipsplatform.data.journal.JournalRecordView;
import dev.clipsplatform.data.schema.FieldIds;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** 키 만들기·풀기. 상태가 없다. */
final class GroupKey {

    /**
     * 문자열 키 값의 바이트 상한. 화면·발동 값은 256자에서 자르므로(alerting.yaml GroupValue) 그 UTF-8 최대 길이까지만 본다 —
     * 더 긴 값은 앞 1,024바이트가 같으면 같은 키다(적대적 입력이 키 메모리를 늘리지 못하게).
     */
    static final int MAX_TEXT_BYTES = 1024;

    /** 키 하나의 최대 바이트: 대상 8 + 필드 2개 × (꼬리표 1 + 길이 2 + 1,024). */
    static final int MAX_KEY_BYTES = 8 + 2 * (3 + MAX_TEXT_BYTES);

    /** 발동의 묶음 키 값 글자 상한(alerting.yaml GroupValue.value.maxLength). */
    static final int MAX_VALUE_CHARS = 256;

    private static final byte MISSING = 0;
    private static final byte LONG = 1;
    private static final byte DOUBLE = 2;
    private static final byte BOOL = 3;
    private static final byte IP = 4;
    private static final byte TEXT = 5;

    /** 발동에 싣는 키 값 하나. */
    record Value(String field, String value) {
    }

    private GroupKey() {
    }

    /**
     * 레코드의 키를 {@code out}에 쓴다. 할당하지 않는다.
     *
     * @param out 길이가 {@link #MAX_KEY_BYTES} 이상인 버퍼
     * @return 쓴 바이트 수
     */
    static int write(CompiledRule rule, JournalRecordView record, byte[] out) {
        int at = 0;
        switch (rule.scope) {
            case SITE -> at = putLong(out, at, Integer.toUnsignedLong(record.siteId()));
            case DEVICE -> at = putLong(out, at, record.deviceId());
            case TENANT -> {
                // 테넌트는 룰이 이미 정했다(CompiledRule.appliesTo). 키에 넣지 않는다.
            }
        }
        for (int i = 0; i < rule.groupCount(); i++) {
            at = putField(rule.groupField(i), record, out, at);
        }
        return at;
    }

    private static int putField(FieldRef field, JournalRecordView record, byte[] out, int at) {
        if (field.header()) {
            out[at] = LONG;
            return putLong(out, at + 1, field.headerValue(record));
        }
        FieldView value = record.findField(field.id());
        if (value == null) {
            out[at] = MISSING;
            return at + 1;
        }
        switch (value.kind()) {
            case I64, TS_US -> {
                out[at] = LONG;
                return putLong(out, at + 1, value.longValue());
            }
            case F64 -> {
                out[at] = DOUBLE;
                return putLong(out, at + 1, Double.doubleToLongBits(value.doubleValue()));
            }
            case BOOL -> {
                out[at] = BOOL;
                out[at + 1] = (byte) (value.booleanValue() ? 1 : 0);
                return at + 2;
            }
            case IP -> {
                int length = Math.min(value.bytesLength(), 16);
                out[at] = IP;
                out[at + 1] = (byte) length;
                System.arraycopy(value.bytesArray(), value.bytesOffset(), out, at + 2, length);
                return at + 2 + length;
            }
            case STR -> {
                int length = Math.min(value.bytesLength(), MAX_TEXT_BYTES);
                out[at] = TEXT;
                out[at + 1] = (byte) (length >>> 8);
                out[at + 2] = (byte) length;
                System.arraycopy(value.bytesArray(), value.bytesOffset(), out, at + 3, length);
                return at + 3 + length;
            }
            default -> {
                // 목록 필드는 묶음 키가 될 수 없다(룰 적재가 막는다, IR §3.16). 깨진 레코드면 값이 없는 것으로 둔다.
                out[at] = MISSING;
                return at + 1;
            }
        }
    }

    private static int putLong(byte[] out, int at, long value) {
        for (int i = 7; i >= 0; i--) {
            out[at + 7 - i] = (byte) (value >>> (i * 8));
        }
        return at + 8;
    }

    private static long getLong(byte[] in, int at) {
        long value = 0;
        for (int i = 0; i < 8; i++) {
            value = (value << 8) | (in[at + i] & 0xff);
        }
        return value;
    }

    /** 대상 값(scope_id)의 10진수. 테넌트 단위면 테넌트 ID. 발동할 때만 부른다. */
    static String scopeId(CompiledRule rule, byte[] key, int offset) {
        return switch (rule.scope) {
            case TENANT -> Long.toString(rule.tenantId);
            case SITE -> Long.toString(getLong(key, offset));
            case DEVICE -> Long.toUnsignedString(getLong(key, offset));
        };
    }

    /** 대상이 site·device면 키 앞의 site·device 값, 아니면 -1. */
    static long scopeValue(CompiledRule rule, byte[] key, int offset) {
        return rule.scope == CompiledRule.Scope.TENANT ? -1 : getLong(key, offset);
    }

    /** 키 바이트를 GroupValue로 푼다(정수 10진수, IP 축약, 문자열 256자 자름 — alerting.yaml GroupValue). 발동할 때만. */
    static List<Value> values(CompiledRule rule, byte[] key, int offset, int length) {
        int at = offset + (rule.scope == CompiledRule.Scope.TENANT ? 0 : 8);
        int end = offset + length;
        List<Value> values = new ArrayList<>(rule.groupCount());
        for (int i = 0; i < rule.groupCount() && at < end; i++) {
            FieldRef field = rule.groupField(i);
            byte tag = key[at];
            String text;
            switch (tag) {
                case LONG -> {
                    long value = getLong(key, at + 1);
                    text = field.type() == FieldIds.FieldType.TIMESTAMP ? micros(value) : Long.toString(value);
                    at += 9;
                }
                case DOUBLE -> {
                    text = Double.toString(Double.longBitsToDouble(getLong(key, at + 1)));
                    at += 9;
                }
                case BOOL -> {
                    text = key[at + 1] != 0 ? "true" : "false";
                    at += 2;
                }
                case IP -> {
                    int ipLength = key[at + 1];
                    text = IpText.format(key, at + 2, ipLength);
                    at += 2 + ipLength;
                }
                case TEXT -> {
                    int textLength = ((key[at + 1] & 0xff) << 8) | (key[at + 2] & 0xff);
                    text = clip(new String(key, at + 3, textLength, StandardCharsets.UTF_8));
                    at += 3 + textLength;
                }
                default -> {
                    text = "";
                    at += 1;
                }
            }
            values.add(new Value(field.name(), text));
        }
        return values;
    }

    private static String micros(long value) {
        return Instant.ofEpochSecond(Math.floorDiv(value, 1_000_000L), Math.floorMod(value, 1_000_000L) * 1_000L)
                .toString();
    }

    /** 256자에서 자른다. 대리 쌍을 반으로 가르지 않는다. */
    static String clip(String text) {
        if (text.length() <= MAX_VALUE_CHARS) {
            return text;
        }
        int end = MAX_VALUE_CHARS;
        if (Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }
}
