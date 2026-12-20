package dev.clipsplatform.data.journal;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Locale;
import java.util.Set;

/**
 * 지속성 원시 연산: 데이터 sync, 디렉터리 sync, 원자적 교체, 원자적 복사.
 * Go 쪽 {@code journal/go/fsync.go}·{@code retention.go copyFileAtomic}의 Java 번역이다.
 *
 * <p>운영 대상은 Linux 어플라이언스다. 다른 OS(Windows 개발 PC)에서는 디렉터리를 채널로 열 수
 * 없어 디렉터리 sync를 건너뛴다 — 그 환경은 전원 장애 내구성이 요구사항이 아니다.
 *
 * <p>상태가 없고 스레드 안전하다.
 */
final class DurableFiles {

    private static final boolean POSIX =
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix");

    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    /** Windows에서 열린 파일 때문에 rename을 다시 하는 최대 시간. reader가 파일을 여는 시간보다 훨씬 길다. */
    private static final long WINDOWS_REPLACE_DEADLINE_NANOS = 2_000_000_000L;

    /** 다시 하기 사이 최대 대기. 1ms부터 두 배씩 늘린다. */
    private static final long WINDOWS_REPLACE_MAX_SLEEP_MILLIS = 50;

    private DurableFiles() {}

    /**
     * 새 파일의 권한 속성. Go writer와 같은 {@code 0640}이다(POSIX가 아니면 없음).
     *
     * <p>호출마다 새 배열을 준다. 배열을 공유하면 호출자가 바꿀 수 있다.
     */
    static FileAttribute<?>[] fileAttrs() {
        if (!POSIX) {
            return new FileAttribute<?>[0];
        }
        return new FileAttribute<?>[] {
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-r-----"))
        };
    }

    /** 새 디렉터리의 권한 속성. Go writer와 같은 {@code 0750}이다. */
    static FileAttribute<?>[] dirAttrs() {
        if (!POSIX) {
            return new FileAttribute<?>[0];
        }
        return new FileAttribute<?>[] {
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-x---"))
        };
    }

    /** 채널을 연다. 새로 만들 때 {@link #fileAttrs()} 권한을 준다. */
    static FileChannel open(Path path, Set<? extends OpenOption> options) throws IOException {
        return FileChannel.open(path, options, fileAttrs());
    }

    /**
     * {@code fdatasync}. 세그먼트는 사전 할당되어 블록을 더해도 크기가 바뀌지 않으므로
     * 메타데이터까지 내릴 필요가 없다 (docs/architecture.md §4.3).
     */
    static void datasync(FileChannel channel) throws IOException {
        channel.force(false);
    }

    /**
     * {@code buf}의 position부터 limit까지를 {@code position}에 전부 쓴다.
     *
     * <p>{@link FileChannel#write(ByteBuffer, long)}는 짧게 쓸 수 있으므로 끝까지 돈다.
     */
    static void writeFully(FileChannel channel, ByteBuffer buf, long position) throws IOException {
        long at = position;
        while (buf.hasRemaining()) {
            at += channel.write(buf, at);
        }
    }

    /**
     * 디렉터리 엔트리를 지속시킨다. 파일을 만들거나 rename한 뒤에 필요하다 — 내용이 fsync되어도
     * 디렉터리 엔트리가 지속되지 않으면 재시작 후 파일이 안 보일 수 있다 (§9).
     */
    static void syncDir(Path dir) throws IOException {
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            if (!WINDOWS) {
                throw new IOException("디렉터리 %s fsync 실패".formatted(dir), e);
            }
            // Windows는 디렉터리를 채널로 열 수 없다. 개발용 환경이라 건너뛴다(클래스 주석).
        }
    }

    /**
     * {@code bytes}를 {@code path}에 원자적으로 쓴다: 임시 파일 → fdatasync → rename →
     * 디렉터리 fsync. 다른 쪽은 <b>부분 갱신을 보지 않는다</b> (§8, §9).
     */
    static void writeAtomic(Path path, byte[] bytes) throws IOException {
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        // 쓰기 경로이므로 close 오류도 올라와야 한다 — 삼키면 디스크에 안 내려간 것을
        // 성공으로 보고하게 된다 (docs/coding-rules.md §4 Java).
        try (FileChannel channel =
                open(
                        tmp,
                        Set.of(
                                StandardOpenOption.CREATE,
                                StandardOpenOption.WRITE,
                                StandardOpenOption.TRUNCATE_EXISTING))) {
            writeFully(channel, ByteBuffer.wrap(bytes), 0);
            datasync(channel);
        } catch (IOException e) {
            deleteQuietly(tmp, e);
            throw e;
        }
        try {
            replace(tmp, path);
        } catch (IOException e) {
            deleteQuietly(tmp, e);
            throw e;
        }
        syncDir(parentOf(path));
    }

    /**
     * {@code src}를 {@code dst}로 복사한다: 임시 이름 → fdatasync → rename → 디렉터리 fsync.
     * {@code dst}가 보이는 순간 그 파일은 완전하다. 그래서 spill 중의 반쪽 파일을 reader가
     * 읽을 수 없다 ({@code segment-format.md} §2.1 이동 절차).
     *
     * @return 복사한 바이트 수
     */
    static long copyAtomic(Path src, Path dst) throws IOException {
        Path tmp = dst.resolveSibling(dst.getFileName() + ".tmp");
        long written = 0;
        try (FileChannel in = FileChannel.open(src, StandardOpenOption.READ);
                FileChannel out =
                        open(
                                tmp,
                                Set.of(
                                        StandardOpenOption.CREATE,
                                        StandardOpenOption.WRITE,
                                        StandardOpenOption.TRUNCATE_EXISTING))) {
            long size = in.size();
            while (written < size) {
                long n = in.transferTo(written, size - written, out);
                if (n <= 0) {
                    throw new IOException("%s -> %s 복사가 %d/%d바이트에서 멈췄다".formatted(src, tmp, written, size));
                }
                written += n;
            }
            datasync(out);
        } catch (IOException e) {
            // 원본은 아직 primary에 있다. rename하지 않고 임시 파일만 치운다.
            deleteQuietly(tmp, e);
            throw e;
        }
        try {
            replace(tmp, dst);
        } catch (IOException e) {
            deleteQuietly(tmp, e);
            throw e;
        }
        syncDir(parentOf(dst));
        return written;
    }

    /**
     * {@code tmp}를 {@code dst} 자리로 원자적으로 옮긴다(rename, 있으면 덮어쓴다).
     *
     * <p><b>Windows에서만</b> {@link AccessDeniedException}이면 짧게 기다렸다 다시 한다. Windows는 다른 핸들이
     * 열고 있는 파일을 rename으로 덮어쓰지 못하는데, reader는 {@code head}·offset 파일을 읽는 아주 짧은 동안
     * ({@code Files.readAllBytes}) 그것을 연다. 런너가 함께 돌면 writer commit이 그 순간에 걸려 실패했다
     * (E1 #66, C6). 잠깐 뒤에는 reader가 닫았으므로 다시 하면 된다. 교체는 여전히 rename 한 번이라
     * 원자성은 그대로다. 파일을 오래 여는 다른 프로세스(백신·탐색기 등)가 있으면
     * {@link #WINDOWS_REPLACE_DEADLINE_NANOS} 뒤에 원래 예외를 올린다 — 무한정 막히는 것보다 commit 실패를
     * 알리는 쪽이 낫다.
     *
     * <p>Linux에서는 열린 파일을 rename으로 바꿔도 되므로 다시 하지 않는다(동작이 예전과 같다).
     */
    private static void replace(Path tmp, Path dst) throws IOException {
        long deadline = System.nanoTime() + WINDOWS_REPLACE_DEADLINE_NANOS;
        long sleepMillis = 1;
        while (true) {
            try {
                Files.move(tmp, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (AccessDeniedException e) {
                if (!WINDOWS || System.nanoTime() - deadline >= 0) {
                    throw e;
                }
                try {
                    Thread.sleep(sleepMillis);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    InterruptedIOException stop =
                            new InterruptedIOException("%s 교체를 기다리다 인터럽트됐다".formatted(dst));
                    stop.addSuppressed(e);
                    throw stop;
                }
                sleepMillis = Math.min(sleepMillis * 2, WINDOWS_REPLACE_MAX_SLEEP_MILLIS);
            }
        }
    }

    /** {@code path}의 부모. 루트 같은 이상한 경로에서 NPE 대신 무엇이 잘못됐는지 말한다. */
    static Path parentOf(Path path) throws IOException {
        Path parent = path.getParent();
        if (parent == null) {
            throw new IOException("부모 디렉터리가 없는 경로다: " + path);
        }
        return parent;
    }

    /** 실패 정리. 치우다 난 오류로 원인을 덮지 않으려고 억제 예외로 붙인다. */
    private static void deleteQuietly(Path path, IOException cause) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException cleanupFailure) {
            cause.addSuppressed(cleanupFailure);
        }
    }
}
