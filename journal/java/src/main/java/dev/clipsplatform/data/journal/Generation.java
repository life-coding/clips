package dev.clipsplatform.data.journal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 스트림의 세대 ID ({@code spec/journal/segment-format.md} §8.1, 작업 C7).
 *
 * <p>offset은 한 Journal 안에서만 유일하다. Journal을 다시 만들면 0부터 다시 시작하므로 저장소는 멱등 키
 * {@code (stream, generation, offset)}로 "어느 Journal의 레코드인가"를 가른다. 세대는 스트림을 만들 때 한 번 정해
 * {@code <root>/<stream>/generation}(32 B)에 두고 바꾸지 않는다. Go 구현({@code journal/go/generation.go})과 바이트가 같다.
 *
 * <p>불변이고 스레드 안전하다.
 */
public final class Generation {

    /** 파일 이름. */
    static final String FILE_NAME = "generation";
    /** 파일 크기. */
    public static final int LEN = 32;
    /** magic {@code JRNLGEN1}. */
    static final long MAGIC = SegmentFormat.magic8("JRNLGEN1");

    private static final SecureRandom RANDOM = new SecureRandom();

    private final byte[] id;

    private Generation(byte[] id) {
        this.id = id;
    }

    /** 새 무작위 세대. */
    static Generation random(Supplier<byte[]> source) {
        byte[] id = source == null ? null : source.get();
        if (id == null) {
            id = new byte[16];
            RANDOM.nextBytes(id);
        }
        if (id.length != 16) {
            throw new IllegalArgumentException("세대 ID는 16바이트다");
        }
        return new Generation(id.clone());
    }

    /** 텍스트 표기: 소문자 16진수 32자(바이트 순서 그대로). {@code RecordBatch.generation()}의 값이다. */
    @Override
    public String toString() {
        return HexFormat.of().formatHex(id);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Generation g && Arrays.equals(id, g.id);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(id);
    }

    /** 파일 바이트(§8.1). */
    byte[] toBytes() {
        byte[] raw = new byte[LEN];
        ByteBuffer buf = SegmentFormat.littleEndian(ByteBuffer.wrap(raw));
        buf.putLong(0, MAGIC);
        buf.putShort(8, (short) SegmentFormat.FORMAT_VERSION);
        System.arraycopy(id, 0, raw, 12, 16);
        buf.putInt(28, SegmentFormat.crc32c(raw, 0, 28));
        return raw;
    }

    /** 파일 바이트를 읽는다. magic·CRC·version·길이 중 하나라도 틀리면 예외다. */
    static Generation read(byte[] raw) throws JournalFormatException {
        if (raw.length != LEN) {
            throw new JournalFormatException("generation이 %d바이트다. %d바이트여야 한다".formatted(raw.length, LEN));
        }
        ByteBuffer buf = SegmentFormat.littleEndian(ByteBuffer.wrap(raw));
        if (buf.getLong(0) != MAGIC) {
            throw new JournalFormatException("generation magic이 JRNLGEN1이 아니다");
        }
        if (buf.getInt(28) != SegmentFormat.crc32c(raw, 0, 28)) {
            throw new JournalFormatException("generation crc32c 불일치");
        }
        int version = SegmentFormat.u16(buf.getShort(8));
        if (version != SegmentFormat.FORMAT_VERSION) {
            throw new JournalFormatException("지원하지 않는 generation format_version=%d".formatted(version));
        }
        return new Generation(Arrays.copyOfRange(raw, 12, 28));
    }

    /** 세대 파일 자리. spill(디스크)이 먼저다 — 두 자리가 다르면 디스크 값을 쓴다(§8.1). */
    static List<Path> paths(StreamLayout layout) {
        List<Path> out = new ArrayList<>();
        Path spill = layout.streamDir(StreamLayout.Location.SPILL);
        if (spill != null) {
            out.add(spill.resolve(FILE_NAME));
        }
        out.add(layout.streamDir(StreamLayout.Location.PRIMARY).resolve(FILE_NAME));
        return out;
    }

    /**
     * 세대를 읽는다(reader·런너). 앞 자리(디스크)부터 처음 온전한 값. 없거나 모두 깨졌으면 빈 값이다 — 런너는 세대를 모르는
     * 채로 저장소에 넘기지 않는다(§8.1).
     */
    public static Optional<Generation> read(StreamLayout layout) {
        for (Path p : paths(layout)) {
            try {
                return Optional.of(read(Files.readAllBytes(p)));
            } catch (IOException e) { // JournalFormatException도 IOException이다
                // 없거나 깨졌다. 다음 자리를 본다.
            }
        }
        return Optional.empty();
    }

    /**
     * writer가 스트림을 열 때 세대를 정한다(§8.1). 세그먼트를 쓰기 전에 부른다.
     *
     * <p>온전한 값이 있으면 그것(두 자리가 다르면 디스크 값, 빠진·다른 자리는 맞춰 쓴다). 없거나 모두 깨졌으면 새 무작위 값을
     * 모든 자리에 쓴다 — 세그먼트가 이미 있으면 경고한다(새 세대로 다시 소비된 레코드가 두 번 들어갈 수는 있어도 빠지지 않는다).
     *
     * @param warn 경고를 받는다(메시지)
     */
    static Generation ensure(StreamLayout layout, boolean hasSegments, Supplier<byte[]> source,
            java.util.function.Consumer<String> warn) throws IOException {
        return ensure(layout, hasSegments, false, source, warn);
    }

    /**
     * {@link #ensure(StreamLayout, boolean, Supplier, java.util.function.Consumer)}와 같되, {@code forceNew}면 있는 값을 버리고
     * 새 값을 모든 자리에 쓴다. 복구가 {@code head}보다 앞에서 잘라 지속된 레코드의 offset을 새 레코드에 다시 붙일 때다
     * ({@code segment-format.md} §6 9번). 같은 세대면 저장소가 새 레코드를 이미 저장한 것으로 거른다.
     */
    static Generation ensure(StreamLayout layout, boolean hasSegments, boolean forceNew, Supplier<byte[]> source,
            java.util.function.Consumer<String> warn) throws IOException {
        List<Path> paths = paths(layout);
        Generation chosen = null;
        List<Generation> values = new ArrayList<>();
        for (Path p : paths) {
            Generation g = null;
            try {
                g = read(Files.readAllBytes(p));
            } catch (NoSuchFileException e) {
                // 없다
            } catch (JournalFormatException e) {
                warn.accept("세대 파일이 깨졌다: " + p + ": " + e.getMessage());
            }
            values.add(g);
            if (chosen == null && g != null && !forceNew) {
                chosen = g;
            }
        }
        if (chosen == null) {
            chosen = random(source);
            if (forceNew) {
                warn.accept("지속된 레코드를 잃은 스트림이라 새 세대로 연다(복구가 head보다 앞에서 잘랐다, segment-format.md §6 9번). "
                        + "잃은 구간의 offset이 새 레코드에 다시 붙는다: " + chosen);
            } else if (hasSegments) {
                warn.accept("세대 파일이 없거나 깨져 새 세대를 만들었다. 이미 소비한 구간이 저장소에 다시 들어갈 수 있다"
                        + "(빠지지는 않는다): " + chosen);
            }
        }
        byte[] raw = chosen.toBytes();
        for (int i = 0; i < paths.size(); i++) {
            Generation had = values.get(i);
            if (chosen.equals(had)) {
                continue;
            }
            if (had != null && !forceNew) {
                warn.accept("세대 파일 두 자리가 다르다. 디스크(spill) 값으로 맞춘다: " + paths.get(i));
            }
            DurableFiles.writeAtomic(paths.get(i), raw);
        }
        return chosen;
    }
}
