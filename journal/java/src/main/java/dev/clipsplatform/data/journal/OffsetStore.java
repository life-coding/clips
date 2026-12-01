package dev.clipsplatform.data.journal;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Optional;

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
        Files.createDirectories(parentOf(path));
        writeAtomic(path, offset.toBytes());
    }

    /**
     * {@code bytes}를 {@code path}에 원자적으로 쓴다.
     *
     * <p>절차: 임시 파일 쓰기 → {@code force(false)}(= fdatasync) → rename →
     * 디렉터리 fsync. 마지막 디렉터리 fsync까지 해야 rename 자체가 지속된다.
     */
    private static void writeAtomic(Path path, byte[] bytes) throws IOException {
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        // try-with-resources로 닫는다. **쓰기 경로이므로 close 오류도 올라와야 한다** —
        // 삼키면 디스크에 안 내려간 것을 성공으로 보고하게 된다
        // (docs/coding-rules.md §4 Java).
        try (FileChannel channel =
                FileChannel.open(
                        tmp,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING)) {
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(bytes);
            while (buf.hasRemaining()) {
                channel.write(buf);
            }
            // metaData=false는 fdatasync에 대응한다. 크기가 고정이므로 메타데이터를
            // 따로 내릴 필요가 없다.
            channel.force(false);
        } catch (IOException e) {
            // 실패하면 임시 파일을 남기지 않는다. 치우다 난 오류로 원인을 덮지 않으려고
            // 억제 예외로 붙인다.
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException cleanupFailure) {
                e.addSuppressed(cleanupFailure);
            }
            throw e;
        }
        Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        syncDir(parentOf(path));
    }

    /**
     * {@code path}의 부모 디렉터리.
     *
     * <p>{@link Path#getParent()}는 루트나 한 조각 상대 경로에서 {@code null}이다. offset
     * 경로는 {@code <root>/<stream>/consumers/<name>.offset}이므로 정상 설정에서는 부모가
     * 있지만, 설정이 이상할 때 {@code NullPointerException}으로 터지는 것보다 무엇이
     * 잘못됐는지 말해 주는 쪽이 낫다.
     */
    private static Path parentOf(Path path) throws IOException {
        Path parent = path.getParent();
        if (parent == null) {
            throw new IOException("부모 디렉터리가 없는 경로다: " + path);
        }
        return parent;
    }

    /**
     * 디렉터리 엔트리를 지속시킨다.
     *
     * <p>파일 내용이 fsync되어도 디렉터리 엔트리가 지속되지 않으면 재시작 후 파일이 보이지
     * 않을 수 있다 (§9 "디렉터리 fsync까지 하면 더 안전하다").
     */
    private static void syncDir(Path dir) throws IOException {
        // 일부 플랫폼(Windows)은 디렉터리를 채널로 열 수 없다. 운영 대상은 Linux
        // 어플라이언스이고, 열 수 없는 환경에서는 디렉터리 sync를 건너뛴다 —
        // 그 환경은 개발용이라 전원 장애 내구성이 요구사항이 아니다.
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")) {
                throw e;
            }
        }
    }
}
