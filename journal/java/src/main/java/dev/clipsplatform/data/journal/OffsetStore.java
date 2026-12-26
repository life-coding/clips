package dev.clipsplatform.data.journal;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * {@code head}와 소비자 offset 파일 읽기·쓰기
 * ({@code spec/journal/segment-format.md} §8, §9).
 *
 * <p>쓰기는 <b>임시 파일 → fdatasync → rename</b>이다. rename이 원자적이므로 다른 쪽이
 * <b>부분 갱신을 절대 보지 않는다</b>. 디렉터리 fsync까지 해서 rename 자체를 지속시킨다.
 *
 * <p>Go 구현과 <b>같은 형식을 읽고 쓴다.</b> 그래서 Go 소비자와 Java 소비자가 같은
 * 스트림에서 번갈아 돌 수 있다 (C1 §2).
 */
final class OffsetStore {

    private final StreamLayout layout;

    OffsetStore(StreamLayout layout) {
        this.layout = layout;
    }

    /**
     * {@code head}를 읽는다.
     *
     * @return 읽은 head. 파일이 없으면 빈 {@link Optional}
     * @throws IOException 파일을 읽을 수 없을 때
     * @throws JournalFormatException magic·CRC·version이 맞지 않을 때
     */
    Optional<Head> readHead() throws IOException {
        Path path = layout.headPath();
        if (!Files.isRegularFile(path)) {
            return Optional.empty();
        }
        return Optional.of(Head.read(Files.readAllBytes(path)));
    }

    /**
     * {@code written}을 읽는다 ({@code segment-format.md} §8.2).
     *
     * <p>56바이트 고정 파일이라 그보다 하나 더만 읽는다 — 누가 큰 파일을 놓아도 그만큼 메모리를 잡지 않는다.
     *
     * @return 읽은 위치. 파일이 없으면 빈 {@link Optional}
     * @throws IOException 파일을 읽을 수 없을 때
     * @throws JournalFormatException 길이·magic·CRC·version이 맞지 않을 때(제자리 덮어쓰기 중의 찢어진 읽기 포함)
     */
    Optional<Head> readWritten() throws IOException {
        Path path = layout.writtenPath();
        byte[] raw;
        try (InputStream in = Files.newInputStream(path)) {
            raw = in.readNBytes(SegmentFormat.HEAD_LEN + 1);
        } catch (NoSuchFileException e) {
            return Optional.empty();
        }
        return Optional.of(Head.readWritten(raw));
    }

    /**
     * 소비자 offset을 읽는다.
     *
     * <p>파일이 없으면 <b>새 소비자</b>다. 시작 위치는 소비자 설정이 정한다 (§9).
     *
     * @param consumer 소비자 이름
     * @return 읽은 offset. 파일이 없으면 빈 {@link Optional}
     * @throws IOException 파일을 읽을 수 없을 때
     */
    Optional<ConsumerOffset> readConsumer(String consumer) throws IOException {
        Path path = layout.offsetPath(consumer);
        if (!Files.isRegularFile(path)) {
            return Optional.empty();
        }
        return Optional.of(ConsumerOffset.read(Files.readAllBytes(path)));
    }

    /**
     * 소비자 offset을 커밋한다. 임시 파일 → sync → rename이다 (§9).
     *
     * @param consumer 소비자 이름
     * @param offset 커밋할 값
     * @throws IOException 쓸 수 없을 때
     */
    void writeConsumer(String consumer, ConsumerOffset offset) throws IOException {
        Path path = layout.offsetPath(consumer);
        Files.createDirectories(DurableFiles.parentOf(path), DurableFiles.dirAttrs());
        DurableFiles.writeAtomic(path, offset.toBytes());
    }

    /**
     * spill 쪽 소비자 위치 사본을 쓴다 ({@code segment-format.md} §9.1). 원본({@link #writeConsumer})을 교체한 <b>뒤에만</b>
     * 부른다 — 그래야 사본이 원본과 같거나 뒤처지고, 뒤처진 사본으로 되살리면 중복이지 빠짐이 아니다.
     *
     * <p>방법은 원본과 같다: 임시 파일 → fdatasync → rename → 디렉터리 fsync. spill이 없으면 아무것도 하지 않는다.
     *
     * @param consumer 소비자 이름
     * @param offset 원본에 쓴 것과 같은 값
     * @throws IOException 사본을 쓸 수 없을 때. 어느 파일인지 문구에 담는다
     */
    void writeConsumerCopy(String consumer, ConsumerOffset offset) throws IOException {
        Path path = layout.spillOffsetPath(consumer);
        if (path == null) {
            return;
        }
        try {
            Files.createDirectories(DurableFiles.parentOf(path), DurableFiles.dirAttrs());
            DurableFiles.writeAtomic(path, offset.toBytes());
        } catch (IOException e) {
            // 원본은 이미 바뀌었다. 조용히 넘기면 장애 뒤 어디까지 되돌아갈지 아무도 모르므로 커밋 실패로 올린다(§9.1).
            throw new IOException("소비자 %s 위치 사본을 쓸 수 없다: %s".formatted(consumer, path), e);
        }
    }

    /**
     * {@code head}를 원자적으로 교체한다 (§8). writer만 부른다.
     *
     * <p><b>블록을 fdatasync로 지속시킨 뒤에만</b> 부른다. 순서를 뒤집으면 reader가 아직
     * 디스크에 없는 레코드를 읽으러 간다 (§8 갱신 시점).
     */
    void writeHead(Head head) throws IOException {
        DurableFiles.writeAtomic(layout.headPath(), head.toBytes());
    }

    /**
     * offset 파일이 있는 소비자 이름들.
     *
     * <p>이름 규칙을 어긴 파일과 교체 중의 {@code .offset.tmp}는 우리가 만든 것이 아니거나
     * 아직 완성되지 않은 것이므로 무시한다.
     */
    List<String> listConsumers() throws IOException {
        return listOffsetNames(layout.consumersDir());
    }

    /**
     * spill 쪽 소비자 위치 사본(§9.1)이 있는 소비자 이름들. spill이 없으면(durable 모드) 비어 있다. 이름 규칙은
     * {@link #listConsumers}와 같다.
     */
    List<String> listConsumerCopies() throws IOException {
        Path any = layout.spillOffsetPath(JournalNames.CONSUMER_STORE);
        if (any == null) {
            return new ArrayList<>();
        }
        return listOffsetNames(DurableFiles.parentOf(any));
    }

    /** spill 쪽 소비자 위치 사본을 읽는다. 없거나 spill이 없으면 빈 값이다. */
    Optional<ConsumerOffset> readConsumerCopy(String consumer) throws IOException {
        Path path = layout.spillOffsetPath(consumer);
        if (path == null || !Files.isRegularFile(path)) {
            return Optional.empty();
        }
        return Optional.of(ConsumerOffset.read(Files.readAllBytes(path)));
    }

    private static List<String> listOffsetNames(Path dir) throws IOException {
        List<String> names = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return names;
        }
        try (Stream<Path> entries = Files.list(dir)) {
            for (Path entry : (Iterable<Path>) entries::iterator) {
                Path fileName = entry.getFileName();
                if (fileName == null || !Files.isRegularFile(entry)) {
                    continue;
                }
                String name = fileName.toString();
                if (!name.endsWith(".offset")) {
                    continue;
                }
                String consumer = name.substring(0, name.length() - ".offset".length());
                try {
                    JournalNames.validateConsumerName(consumer);
                } catch (IllegalArgumentException e) {
                    continue; // 우리가 만든 파일이 아니다
                }
                names.add(consumer);
            }
        }
        names.sort(null);
        return names;
    }
}
