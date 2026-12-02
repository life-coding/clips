// FieldCursor 구현: 배치 레코드의 필드를 field_id 오름차순으로, 객체를 만들지 않고 훑는다.
package dev.clipsplatform.data.store;

import dev.clipsplatform.data.journal.FieldView;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.util.Arrays;

/**
 * {@link FieldCursor} 구현. 슬롯({@link BatchRecord}) 하나에 하나이고 재사용한다.
 *
 * <p>필드 값은 들고 있지 않다. 접근할 때마다 {@link BatchBuffer#field(int, int)}로 배치의 공유 뷰에서
 * 읽는다 — 다른 레코드의 커서가 그 뷰를 바꿔 놓았으면 배치가 이 레코드를 다시 푼다(C6).
 *
 * <p>할당: {@link #stringValue()}는 커서가 가진 {@link CharBuffer}에 UTF-8을 풀어 그것을 돌려주고,
 * {@link #ipValue()}는 커서가 가진 4·16바이트 배열에 복사해 돌려준다. 둘 다 <b>다음 같은 호출이나
 * {@link #next()}까지만 유효하다.</b> 보관하려면 복사한다. 이벤트마다 문자열·배열을 만들지 않기 위한
 * 것이다 (AGENTS.md §5.6). 버퍼는 처음 필요할 때 만든다.
 *
 * <p>스레드 안전하지 않다.
 */
final class ViewFieldCursor implements FieldCursor {

    private static final int IPV4_BYTES = 4;
    private static final int IPV6_BYTES = 16;

    /** 시작 문자 버퍼 크기. 대부분의 필드 값이 이 안에 든다. */
    private static final int INITIAL_CHARS = 64;

    /**
     * 배치가 끝난 뒤에도 들고 있을 문자 버퍼의 최대 크기(문자). 넘으면 다음 배치 시작에서 놓는다.
     * 커서는 슬롯마다 하나라 버퍼를 계속 들면 슬롯 수 × 가장 긴 값만큼 힙이 붙잡힌다.
     */
    static final int MAX_RETAINED_CHARS = 1024;

    private final BatchBuffer owner;

    /** 가리키는 레코드의 배치 안 인덱스. -1은 아직 없음. */
    private int record = -1;

    /** 정렬된 필드 목록에서의 위치. -1은 {@link #next()}를 아직 안 불렀다는 뜻이다. */
    private int position = -1;

    /** 이 레코드의 값 있는 필드 수. {@link #rewind}에서 정한다. */
    private int count;

    private CharBuffer chars;

    /** {@code str_list} 원소 자리별 재사용 버퍼. 원소마다 따로 두어 다음 {@code next()}까지 함께 유효하다. */
    private CharBuffer[] listChars;

    private byte[] ipv4;
    private byte[] ipv6;

    ViewFieldCursor(BatchBuffer owner) {
        this.owner = owner;
    }

    /** {@code recordIndex} 레코드의 처음으로 되돌린다. */
    void rewind(int recordIndex) {
        this.record = recordIndex;
        this.position = -1;
        this.count = owner.fieldCount(recordIndex);
    }

    /** {@link #MAX_RETAINED_CHARS}를 넘게 자란 문자 버퍼를 놓는다. 다음에 필요하면 다시 만든다. */
    void releaseLargeBuffers() {
        if (chars != null && chars.capacity() > MAX_RETAINED_CHARS) {
            chars = null;
        }
        if (listChars != null) {
            for (int i = 0; i < listChars.length; i++) {
                if (listChars[i] != null && listChars[i].capacity() > MAX_RETAINED_CHARS) {
                    listChars[i] = null;
                }
            }
        }
    }

    @Override
    public boolean next() {
        if (record < 0 || position + 1 >= count) {
            position = count;
            return false;
        }
        position++;
        return true;
    }

    @Override
    public int fieldId() {
        return current().fieldId();
    }

    @Override
    public FieldType type() {
        return switch (current().kind()) {
            case STR -> FieldType.STRING;
            case I64 -> FieldType.INT64;
            case F64 -> FieldType.DOUBLE;
            case BOOL -> FieldType.BOOL;
            case IP -> FieldType.IP;
            case TS_US -> FieldType.TIMESTAMP;
            case STR_LIST -> FieldType.STRING_LIST;
            case I64_LIST -> FieldType.INT64_LIST;
            // BatchBuffer.sortFields가 NONE을 빼므로 오지 않는다.
            case NONE -> throw new IllegalStateException("값이 없는 필드가 커서에 들어왔다");
        };
    }

    /**
     * UTF-8을 커서의 {@link CharBuffer}에 풀어 돌려준다. 깨진 바이트는 U+FFFD로 바뀐다.
     *
     * <p>돌려준 버퍼는 다음 {@code stringValue()}·{@code next()}에서 덮어쓰인다.
     */
    @Override
    @SuppressFBWarnings(
            value = "EI_EXPOSE_REP",
            justification =
                    "재사용 버퍼를 돌려주는 것이 FieldCursor의 목적이다(객체를 만들지 않고 훑는다, "
                            + "store-writer.md §2). 유효 기간은 메서드 주석이 계약으로 적어 두었다")
    public CharSequence stringValue() {
        FieldView field = requireKind(FieldView.Kind.STR);
        chars = decode(chars, field.bytesOffset(), field.bytesLength());
        return chars;
    }

    /**
     * 배치 arena의 UTF-8 구간을 {@code target}에 풀어 돌려준다. 없거나 모자라면 더 큰 버퍼를 만들어
     * 돌려준다(그때만 할당한다). 깨진 바이트는 U+FFFD로 바뀐다.
     */
    private CharBuffer decode(CharBuffer target, int offset, int length) {
        CharBuffer out = target;
        // UTF-8 바이트 n개는 UTF-16 단위 n개를 넘지 않는다.
        if (out == null || out.capacity() < length) {
            int base = out == null ? INITIAL_CHARS : out.capacity() * 2;
            out = CharBuffer.allocate(Math.max(length, base));
        }
        ByteBuffer in = owner.arenaBuffer();
        in.clear();
        in.position(offset);
        in.limit(offset + length);
        out.clear();
        CharsetDecoder decoder = owner.utf8;
        decoder.reset();
        // 출력이 모자랄 수 없고(위 용량) 깨진 입력은 REPLACE이므로 결과는 언제나 UNDERFLOW다.
        decoder.decode(in, out, true);
        decoder.flush(out);
        out.flip();
        return out;
    }

    @Override
    public int stringListSize() {
        return requireKind(FieldView.Kind.STR_LIST).stringListSize();
    }

    /**
     * {@code index}번째 원소를 원소 자리별 재사용 버퍼에 풀어 돌려준다. 그래서 {@code stringListValue(0)}과
     * {@code stringListValue(1)}을 함께 들고 있어도 된다 — 둘 다 <b>다음 {@link #next()}까지</b> 유효하다
     * (store-writer.md §2 계약). 버퍼는 가장 긴 목록만큼만 늘고 레코드마다 만들지 않는다.
     */
    @Override
    public CharSequence stringListValue(int index) {
        FieldView field = requireKind(FieldView.Kind.STR_LIST);
        int offset = field.stringListOffset(index); // 범위 밖이면 IndexOutOfBoundsException
        int length = field.stringListLength(index);
        if (listChars == null) {
            listChars = new CharBuffer[Math.max(4, index + 1)];
        } else if (index >= listChars.length) {
            listChars = Arrays.copyOf(listChars, Math.max(index + 1, listChars.length * 2));
        }
        CharBuffer target = decode(listChars[index], offset, length);
        listChars[index] = target;
        return target;
    }

    @Override
    public int int64ListSize() {
        return requireKind(FieldView.Kind.I64_LIST).int64ListSize();
    }

    @Override
    public long int64ListValue(int index) {
        return requireKind(FieldView.Kind.I64_LIST).int64ListValue(index);
    }

    @Override
    public long longValue() {
        return requireKind(FieldView.Kind.I64).longValue();
    }

    @Override
    public double doubleValue() {
        return requireKind(FieldView.Kind.F64).doubleValue();
    }

    @Override
    public boolean boolValue() {
        return requireKind(FieldView.Kind.BOOL).booleanValue();
    }

    /**
     * IP 바이트. 4·16바이트면 커서가 가진 배열에 복사해 돌려주고(다음 {@code ipValue()}까지 유효),
     * 다른 길이(형식 위반)면 새 배열에 복사한다 — 길이를 그대로 보여 저장소가 판단하게 한다.
     */
    @Override
    public byte[] ipValue() {
        FieldView field = requireKind(FieldView.Kind.IP);
        int length = field.bytesLength();
        byte[] target;
        if (length == IPV4_BYTES) {
            if (ipv4 == null) {
                ipv4 = new byte[IPV4_BYTES];
            }
            target = ipv4;
        } else if (length == IPV6_BYTES) {
            if (ipv6 == null) {
                ipv6 = new byte[IPV6_BYTES];
            }
            target = ipv6;
        } else {
            target = new byte[length];
        }
        System.arraycopy(field.bytesArray(), field.bytesOffset(), target, 0, length);
        return target;
    }

    @Override
    public long timestampMicrosValue() {
        return requireKind(FieldView.Kind.TS_US).longValue();
    }

    private FieldView current() {
        if (record < 0 || position < 0 || position >= count) {
            throw new IllegalStateException("현재 필드가 없다. next()가 true를 돌려준 뒤에 부른다");
        }
        return owner.field(record, position);
    }

    private FieldView requireKind(FieldView.Kind kind) {
        FieldView field = current();
        if (field.kind() != kind) {
            throw new IllegalStateException(
                    "field %d의 값 종류가 %s다. %s로 읽으려 했다".formatted(field.fieldId(), field.kind(), kind));
        }
        return field;
    }

    @Override
    public String toString() {
        // 디버그 출력에 필드 값(개인정보일 수 있다)을 넣지 않는다 (docs/coding-rules.md §3.5).
        return "ViewFieldCursor[record=%d, position=%d]".formatted(record, position);
    }
}
