package dev.clipsplatform.data.lucene;

// 행으로 돌려줄 값 묶음(_src)의 바이트 형식. 색인 필드(질의용)와 따로 두는 이유: 결과 행은 값의 원래 타입
// (INT32와 INT64, STRING과 COUNTRY)을 지켜야 하는데 질의용 필드는 비교 규칙이 같은 타입을 한 필드에 모은다.

import dev.clipsplatform.data.query.FieldValueType;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.apache.lucene.store.ByteArrayDataInput;
import org.apache.lucene.store.ByteBuffersDataOutput;
import org.apache.lucene.util.BytesRef;

/**
 * {@code _src} 묶음 쓰기·읽기.
 *
 * <p>형식(버전 1): {@code [버전 1B][필드 수 vint]} 다음 필드마다
 * {@code [이름 string][타입 서수 1B][값]}. 값: 문자열은 string, 정수·시각은 zlong, double은 비트 그대로 long,
 * bool은 1B, ip는 {@code [길이 1B][바이트]}, 목록은 {@code [수 vint]} 뒤 원소. Lucene이 저장 필드를 블록 단위로
 * 압축하므로 이름을 반복해 적는 비용은 크지 않다.
 */
final class StoredDocument {

    private static final byte FORMAT_VERSION = 1;

    private StoredDocument() {
    }

    /** 한 문서의 값을 쌓는다. 스레드 안전하지 않다. 문서마다 {@link #reset()}하고 재사용한다. */
    static final class Writer {

        private final ByteBuffersDataOutput fields = new ByteBuffersDataOutput();
        private int count;

        void reset() {
            fields.reset();
            count = 0;
        }

        void putString(String name, FieldValueType type, String value) throws IOException {
            header(name, type);
            fields.writeString(value);
        }

        void putLong(String name, FieldValueType type, long value) throws IOException {
            header(name, type);
            fields.writeZLong(value);
        }

        void putDouble(String name, double value) throws IOException {
            header(name, FieldValueType.DOUBLE);
            fields.writeLong(Double.doubleToRawLongBits(value));
        }

        void putBool(String name, boolean value) throws IOException {
            header(name, FieldValueType.BOOL);
            fields.writeByte(value ? (byte) 1 : (byte) 0);
        }

        void putIp(String name, byte[] address) throws IOException {
            header(name, FieldValueType.IP);
            fields.writeByte((byte) address.length);
            fields.writeBytes(address, address.length);
        }

        void putStringList(String name, List<String> values) throws IOException {
            header(name, FieldValueType.STRING_LIST);
            fields.writeVInt(values.size());
            for (String value : values) {
                fields.writeString(value);
            }
        }

        void putLongList(String name, long[] values) throws IOException {
            header(name, FieldValueType.INT64_LIST);
            fields.writeVInt(values.length);
            for (long value : values) {
                fields.writeZLong(value);
            }
        }

        private void header(String name, FieldValueType type) throws IOException {
            fields.writeString(name);
            fields.writeByte((byte) type.ordinal());
            count++;
        }

        /** 지금까지 쌓은 값을 {@code _src} 바이트로 만든다. */
        byte[] toBytes() throws IOException {
            ByteBuffersDataOutput out = new ByteBuffersDataOutput();
            out.writeByte(FORMAT_VERSION);
            out.writeVInt(count);
            fields.copyTo(out);
            return out.toArrayCopy();
        }
    }

    /**
     * 읽은 값. 한 검색 안에서 재사용한다. 값 객체는 타입별로 {@link String}, {@link Long}, {@link Double},
     * {@link Boolean}, {@code byte[]}(ip), {@code List<String>}, {@code long[]}이다.
     */
    static final class Values {

        final List<String> names = new ArrayList<>();
        final List<FieldValueType> types = new ArrayList<>();
        final List<Object> values = new ArrayList<>();

        /**
         * 바이트를 읽어 채운다.
         *
         * @throws IOException 형식이 깨졌다(색인 손상)
         */
        void read(BytesRef bytes) throws IOException {
            names.clear();
            types.clear();
            values.clear();
            ByteArrayDataInput in = new ByteArrayDataInput(bytes.bytes, bytes.offset, bytes.length);
            byte version = in.readByte();
            if (version != FORMAT_VERSION) {
                throw new IOException("_src 형식 버전을 모른다: " + version);
            }
            int count = in.readVInt();
            FieldValueType[] all = FieldValueType.values();
            for (int i = 0; i < count; i++) {
                String name = in.readString();
                int ordinal = in.readByte();
                if (ordinal < 0 || ordinal >= all.length) {
                    throw new IOException("_src의 타입 서수가 잘못되었다: " + ordinal);
                }
                FieldValueType type = all[ordinal];
                names.add(name);
                types.add(type);
                values.add(readValue(in, type));
            }
        }

        private static Object readValue(ByteArrayDataInput in, FieldValueType type) throws IOException {
            return switch (type) {
                case STRING, COUNTRY -> in.readString();
                case INT32, INT64, TIMESTAMP -> in.readZLong();
                case DOUBLE -> Double.longBitsToDouble(in.readLong());
                case BOOL -> in.readByte() != 0;
                case IP -> {
                    int length = in.readByte();
                    if (length != 4 && length != 16) {
                        throw new IOException("_src의 IP 길이가 잘못되었다: " + length);
                    }
                    byte[] address = new byte[length];
                    in.readBytes(address, 0, length);
                    yield address;
                }
                case STRING_LIST -> {
                    int size = in.readVInt();
                    List<String> out = new ArrayList<>(Math.min(size, 1024));
                    for (int i = 0; i < size; i++) {
                        out.add(in.readString());
                    }
                    yield List.copyOf(out);
                }
                case INT64_LIST -> {
                    int size = in.readVInt();
                    if (size < 0 || size > in.length()) {
                        throw new IOException("_src의 목록 길이가 잘못되었다: " + size);
                    }
                    long[] out = new long[size];
                    for (int i = 0; i < size; i++) {
                        out[i] = in.readZLong();
                    }
                    yield out;
                }
            };
        }
    }
}
