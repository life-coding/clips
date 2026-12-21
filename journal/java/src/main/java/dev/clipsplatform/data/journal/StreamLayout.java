package dev.clipsplatform.data.journal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * 스트림 디렉터리 구조와 세그먼트 찾기 ({@code spec/journal/segment-format.md} §2, §2.1).
 *
 * <p>{@code performance} 모드에서는 세그먼트가 tmpfs({@code primary})에 있다가 sealed된 뒤
 * 디스크({@code spill})로 옮겨진다. <b>reader는 {@code primary} → {@code spill} 순서로
 * 찾으므로 소비자는 세그먼트가 지금 어디 있는지 신경 쓰지 않는다</b> (§2.1).
 *
 * <p>{@code head}·{@code written}·{@code consumers/}는 {@code primary}에 있다 (§2.1). performance 모드는 커밋 때
 * {@code spill}에도 소비자 위치 사본을 남긴다 (§9.1).
 *
 * <p>불변이고 스레드 안전하다.
 */
public final class StreamLayout {

    private final Path primaryRoot;
    private final Path spillRoot;
    private final String stream;

    /**
     * @param primaryRoot {@code <stream>/}을 담는 디렉터리. performance 모드에서는 tmpfs
     * @param spillRoot sealed 세그먼트가 옮겨 가는 디스크 디렉터리. 없으면 {@code null}
     * @param stream 스트림 이름. {@code streams.md} §1의 문자 규칙을 통과해야 한다
     * @throws IllegalArgumentException 스트림 이름이 규칙을 어겼을 때
     */
    public StreamLayout(Path primaryRoot, Path spillRoot, String stream) {
        JournalNames.validateStreamName(stream);
        this.primaryRoot = primaryRoot.resolve(stream);
        this.spillRoot = spillRoot == null ? null : spillRoot.resolve(stream);
        this.stream = stream;
    }

    /** 스트림 이름. */
    public String stream() {
        return stream;
    }

    /** {@code head} 파일. 항상 {@code primary}에 있다. */
    Path headPath() {
        return primaryRoot.resolve("head");
    }

    /** {@code written} 파일 ({@code segment-format.md} §8.2). {@code head}처럼 항상 {@code primary}에 있다. */
    Path writtenPath() {
        return primaryRoot.resolve("written");
    }

    /**
     * spill 쪽 소비자 위치 사본 ({@code segment-format.md} §9.1). spill이 없으면(durable 모드) {@code null}이다 — 원본이 이미
     * 디스크라 사본이 없다.
     *
     * @param consumer 소비자 이름. {@link #offsetPath}와 같이 여기서 검사한다(경로 조작 방지)
     */
    Path spillOffsetPath(String consumer) {
        JournalNames.validateConsumerName(consumer);
        if (spillRoot == null) {
            return null;
        }
        return spillRoot.resolve("consumers").resolve(consumer + ".offset");
    }

    /** {@code consumers/} 디렉터리. 항상 {@code primary}에 있다. */
    Path consumersDir() {
        return primaryRoot.resolve("consumers");
    }

    /**
     * 소비자 offset 파일 경로.
     *
     * @param consumer 소비자 이름. 호출 전에 {@link JournalNames#validateConsumerName}을
     *     통과해야 한다 — 이 이름이 그대로 파일 이름이 되므로 경로 조작을 막는 지점이다
     */
    Path offsetPath(String consumer) {
        JournalNames.validateConsumerName(consumer);
        return consumersDir().resolve(consumer + ".offset");
    }

    /**
     * 현존하는 세그먼트를 <b>오래된 것부터</b> 돌려준다.
     *
     * <p>같은 {@code base_offset}이 두 위치에 모두 있으면(spill 이동 중) {@code primary}
     * 것을 쓴다. 이동 절차가 "복사 → rename → 원본 삭제"이므로 어느 시점에도 최소 한 곳에
     * 온전한 파일이 있다 (§2.1).
     *
     * @return 세그먼트 목록. 없으면 빈 목록
     * @throws IOException 디렉터리를 읽을 수 없을 때
     */
    public List<SegmentRef> listSegments() throws IOException {
        List<SegmentRef> found = new ArrayList<>();
        collectSegments(segmentsDir(primaryRoot), Location.PRIMARY, found);
        if (spillRoot != null) {
            collectSegments(segmentsDir(spillRoot), Location.SPILL, found);
        }
        found.sort(Comparator.comparingLong(SegmentRef::baseOffset));

        // 같은 base_offset이 둘 있으면 primary를 남긴다(정렬이 안정적이고 primary를
        // 먼저 모았으므로 앞의 것이 primary다).
        List<SegmentRef> unique = new ArrayList<>(found.size());
        long previous = -1;
        for (SegmentRef ref : found) {
            if (ref.baseOffset() != previous) {
                unique.add(ref);
                previous = ref.baseOffset();
            }
        }
        return unique;
    }

    /**
     * {@code baseOffset}의 세그먼트를 {@code primary} → {@code spill} 순서로 찾는다.
     *
     * <p>읽던 세그먼트가 사라지면({@code ENOENT}) 이 메서드로 다시 찾는다 (§2.1).
     *
     * @param baseOffset 찾을 세그먼트의 첫 레코드 offset
     * @return 찾은 세그먼트, 없으면 {@code null}
     */
    public SegmentRef findSegment(long baseOffset) {
        String name = JournalNames.segmentFileName(baseOffset);
        Path primary = segmentsDir(primaryRoot).resolve(name);
        if (Files.isRegularFile(primary)) {
            return new SegmentRef(baseOffset, primary, indexPath(primaryRoot, baseOffset), Location.PRIMARY);
        }
        if (spillRoot != null) {
            Path spill = segmentsDir(spillRoot).resolve(name);
            if (Files.isRegularFile(spill)) {
                return new SegmentRef(baseOffset, spill, indexPath(spillRoot, baseOffset), Location.SPILL);
            }
        }
        return null;
    }

    /** {@code performance} 모드라 spill 위치가 있는지. */
    boolean hasSpill() {
        return spillRoot != null;
    }

    /**
     * 위치의 스트림 디렉터리({@code <root>/<stream>}). spill이 없는데 {@link Location#SPILL}을
     * 물으면 {@code null}이다.
     */
    Path streamDir(Location location) {
        return location == Location.SPILL ? spillRoot : primaryRoot;
    }

    /** 위치의 {@code segments/} 디렉터리. spill이 없으면 {@code SPILL}에 대해 {@code null}. */
    Path segmentsDir(Location location) {
        Path root = streamDir(location);
        return root == null ? null : segmentsDir(root);
    }

    /** 위치의 {@code .seg} 경로. 이름은 숫자({@code base_offset})에서만 만든다 (§2). */
    Path segmentPath(Location location, long baseOffset) {
        return segmentsDir(streamDir(location)).resolve(JournalNames.segmentFileName(baseOffset));
    }

    /** 위치의 {@code .idx} 경로. */
    Path indexPath(Location location, long baseOffset) {
        return indexPath(streamDir(location), baseOffset);
    }

    /**
     * writer 잠금 파일({@code <primary>/<stream>/writer.lock}).
     *
     * <p>스트림 디렉터리 하나에 writer는 하나뿐이어야 한다 ({@code streams.md} §1). Java writer는
     * 이 파일에 OS 잠금을 걸어 두 번째 writer를 막는다({@link JournalWriter} 참고). {@code head}처럼
     * primary에만 둔다.
     */
    Path writerLockPath() {
        return primaryRoot.resolve("writer.lock");
    }

    private void collectSegments(Path dir, Location location, List<SegmentRef> into)
            throws IOException {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> entries = Files.list(dir)) {
            entries.forEach(path -> {
                Path fileName = path.getFileName();
                if (fileName == null) {
                    // Files.list가 돌려준 항목에는 이름이 있다. 방어적으로 둔다 —
                    // 이름을 모르는 항목을 세그먼트로 다루면 엉뚱한 곳을 읽는다.
                    return;
                }
                String name = fileName.toString();
                // 세그먼트 이름 규칙에 **정확히** 맞는 것만 받는다. 임시 파일이나
                // 남은 파일이 유령 세그먼트로 잡히면 엉뚱한 곳을 읽는다 (§2).
                if (!JournalNames.isSegmentFileName(name)) {
                    return;
                }
                long baseOffset = JournalNames.parseSegmentName(name);
                Path root = location == Location.PRIMARY ? primaryRoot : spillRoot;
                into.add(new SegmentRef(baseOffset, path, indexPath(root, baseOffset), location));
            });
        }
    }

    private static Path segmentsDir(Path streamRoot) {
        return streamRoot.resolve("segments");
    }

    private static Path indexPath(Path streamRoot, long baseOffset) {
        return segmentsDir(streamRoot).resolve(JournalNames.indexFileName(baseOffset));
    }

    /** 세그먼트가 있는 위치. 소비자는 신경 쓰지 않지만 도구와 로그가 보여준다. */
    public enum Location {
        /** tmpfs(performance 모드) 또는 디스크(durable 모드). */
        PRIMARY,
        /** performance 모드에서 sealed 세그먼트가 옮겨 간 디스크. */
        SPILL;

        @Override
        public String toString() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /**
     * 세그먼트 파일 하나의 위치.
     *
     * @param baseOffset 첫 레코드 offset(= 파일 이름)
     * @param segmentPath {@code .seg} 경로
     * @param indexPath {@code .idx} 경로. 파일이 없을 수 있다(파생 파일이다)
     * @param location 지금 어디에 있는지
     */
    public record SegmentRef(long baseOffset, Path segmentPath, Path indexPath, Location location) {}
}
