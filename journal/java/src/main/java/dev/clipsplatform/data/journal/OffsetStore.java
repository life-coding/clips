package dev.clipsplatform.data.journal;

import java.io.IOException;
import java.nio.file.Files;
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
        Path dir = layout.consumersDir();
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
