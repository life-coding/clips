package dev.clipsplatform.data.journal;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.stream.Stream;

/**
 * "지금 얼마나 썼고 얼마까지 쓸 수 있나". spill과 강제 삭제의 판단 근거다 ({@code streams.md} §3.2).
 * Go {@code space.go}의 번역이다.
 *
 * <p>설정에 바이트 한도가 있으면 journal 자기 사용량을 세고(budget), 없으면 파일시스템 전체를 본다.
 * 전자는 공유 디스크와 테스트에서 결정적이고, 후자는 journal 전용 tmpfs 마운트에 맞다.
 */
interface SpaceSource {

    /** 사용량. {@code capacity}가 0이면 비율을 계산할 수 없다는 뜻이다(호출자는 판단하지 않는다). */
    record Usage(long used, long capacity) {
        double ratio(long reserve) {
            return capacity <= 0 ? 0 : (double) (used + reserve) / capacity;
        }
    }

    Usage usage() throws IOException;

    String describe();

    static SpaceSource of(long limit, Path dir) {
        return limit > 0 ? new Budget(dir, limit) : new Filesystem(dir);
    }

    /**
     * 경로가 속한 파일시스템의 사용률. tmpfs 사용률이 바로 이 값이다.
     *
     * <p><b>{@link FileStore}를 한 번만 찾는다.</b> writer는 블록을 쓸 때마다 공간을 본다. Linux에서
     * {@code Files.getFileStore}는 부를 때마다 {@code /proc/mounts}를 읽고 마운트 항목을 전부 객체로 만든다
     * (블록당 약 8.5KB 할당, CI에서 {@code WriterAllocationTest}가 잡았다). 마운트는 writer가 사는 동안 바뀌지
     * 않으므로 찾은 것을 재사용하고, 호출마다는 {@code statvfs}에 해당하는 용량 조회만 한다(Go {@code syscall.Statfs}와
     * 같은 일).
     */
    final class Filesystem implements SpaceSource {
        private final Path dir;
        private FileStore store;

        Filesystem(Path dir) {
            this.dir = dir;
        }

        @Override
        public synchronized Usage usage() throws IOException {
            if (store == null) {
                store = Files.getFileStore(dir);
            }
            long capacity = store.getTotalSpace();
            // 전체 - 비특권 사용자가 쓸 수 있는 여유(Go의 Bavail과 같다). 예약 블록까지 쓸 수 있다고 믿으면
            // 한도를 넘겨 쓰게 된다.
            long used = Math.max(0, capacity - store.getUsableSpace());
            return new Usage(used, capacity);
        }

        @Override
        public String describe() {
            return "파일시스템 " + dir;
        }
    }

    /**
     * 디렉터리 안 파일 크기 합을 한도와 비교한다. 사전 할당된 세그먼트는 <b>논리 크기</b>로 센다 — tmpfs는
     * 쓴 만큼 메모리를 먹고 디스크도 결국 그만큼 쓰므로 그쪽이 안전하다.
     */
    record Budget(Path dir, long limit) implements SpaceSource {
        @Override
        public Usage usage() throws IOException {
            if (!Files.isDirectory(dir)) {
                return new Usage(0, limit); // 스트림을 막 만든 경우
            }
            long used = 0;
            try (Stream<Path> paths = Files.walk(dir)) {
                for (Path p : (Iterable<Path>) paths::iterator) {
                    used += sizeOrZero(p);
                }
            } catch (UncheckedIOException e) {
                // walk가 순회 중 디렉터리가 사라진 경우 등. 보관과 경쟁해 지워진 것만 0으로 센다.
                if (!(e.getCause() instanceof NoSuchFileException)) {
                    throw new IOException("%s 사용량 계산 실패".formatted(dir), e.getCause());
                }
            }
            return new Usage(used, limit);
        }

        private static long sizeOrZero(Path p) throws IOException {
            // 세대 파일(32 B, §8.1)은 세지 않는다. 세그먼트보다 먼저 생기는 고정 크기 제어 파일이라, 세면 한도가 세그먼트 크기와
            // 딱 맞는 설정에서 첫 세그먼트를 못 만든다(Go space.go와 같다).
            Path name = p.getFileName();
            if (name != null && Generation.FILE_NAME.equals(name.toString())) {
                return 0;
            }
            try {
                return Files.isRegularFile(p) ? Files.size(p) : 0;
            } catch (NoSuchFileException e) {
                return 0; // 보관과 경쟁해 방금 지워졌다
            }
        }

        @Override
        public String describe() {
            return "바이트 한도 %d (%s)".formatted(limit, dir);
        }
    }
}
