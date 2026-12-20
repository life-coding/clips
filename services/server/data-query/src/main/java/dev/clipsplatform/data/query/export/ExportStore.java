package dev.clipsplatform.data.query.export;

// 내보내기 결과 파일을 두는 곳 (SS-D18).

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * 결과 파일의 자리와 수명.
 *
 * <h2>왜 ClickHouse·Journal과 다른 경로인가</h2>
 *
 * 내보내기 파일은 최대 1 GiB가 동시 실행 수만큼 쌓인다. 로그 저장 경로와 섞으면 저장소가 쓸 디스크를
 * 먹고, 디스크 계획(결정 D5)에서 따로 잡을 수 없다.
 *
 * <h2>왜 작업 ID를 파일 이름에 쓰나</h2>
 *
 * 작업 ID는 난수다({@code JobService.newId}). 사람이 고른 이름을 쓰면 경로 조작(`../`)이나 충돌을 걱정해야
 * 하는데, 난수 ID면 검사 한 번으로 끝난다. 사용자가 보는 이름은 내려받을 때 {@code Content-Disposition}으로 준다.
 */
public final class ExportStore {

    private static final Logger LOG = Logger.getLogger(ExportStore.class.getName());

    /** 작업 ID에 허용하는 글자. 경로 조작을 막는 1차 방어선이다. */
    private static final java.util.regex.Pattern SAFE_ID = java.util.regex.Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private final Path root;

    /**
     * @param root 내보내기 영역. 없으면 만든다
     */
    public ExportStore(Path root) {
        this.root = java.util.Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
        try {
            Files.createDirectories(this.root);
        } catch (IOException e) {
            throw new UncheckedIOException("내보내기 영역을 만들 수 없다: " + this.root, e);
        }
    }

    /**
     * 작업 하나의 결과 파일 경로.
     *
     * @throws IllegalArgumentException 작업 ID가 안전한 모양이 아니다. <b>경로 조작을 여기서 막는다</b> —
     *         ID가 어디서 왔든(HTTP 경로, DB) 이 검사를 거친다
     */
    public Path fileOf(String jobId, ExportFormat format) {
        if (jobId == null || !SAFE_ID.matcher(jobId).matches()) {
            throw new IllegalArgumentException("작업 ID가 안전하지 않다: " + jobId);
        }
        Path file = root.resolve(jobId + '.' + format.extension()).normalize();
        if (!file.startsWith(root)) {
            // SAFE_ID를 통과했으면 여기 올 수 없다. 그래도 둔다 — 두 방어선 중 하나가 깨져도 막힌다.
            throw new IllegalArgumentException("내보내기 영역 밖을 가리킨다: " + file);
        }
        return file;
    }

    /** 끝난 파일을 찾는다. 보관 기간이 지나 지워졌으면 빈 값. */
    public Optional<Path> find(String jobId, ExportFormat format) {
        Path file = fileOf(jobId, format);
        return Files.isRegularFile(file) ? Optional.of(file) : Optional.empty();
    }

    /**
     * 형식을 모를 때 작업의 결과 파일을 찾는다.
     *
     * <p>왜 필요한가: 받기({@code /download})는 작업 ID만 안다. 형식을 추측하면 ndjson으로 내보낸 파일을
     * {@code .log}로 찾다가 "보관 기간이 지났다"는 엉뚱한 오류를 준다. 작업 ID가 유일하므로 알려진 확장자를
     * 훑으면 정확히 하나가 나온다.
     */
    public Optional<Found> findAny(String jobId) {
        for (ExportFormat format : ExportFormat.values()) {
            Optional<Path> found = find(jobId, format);
            if (found.isPresent()) {
                return Optional.of(new Found(found.get(), format));
            }
        }
        return Optional.empty();
    }

    /**
     * 찾은 파일과 그 형식.
     *
     * <p>형식을 함께 주는 이유: 받는 쪽이 파일 이름을 문자열로 파싱해 확장자를 뽑지 않아도 된다.
     * 파싱은 경로에 파일 이름이 없는 경우(루트)를 늘 걱정해야 한다.
     *
     * @param file 결과 파일
     * @param format 그 파일의 형식
     */
    public record Found(Path file, ExportFormat format) {
    }

    /** 작업 하나의 파일을 지운다(취소·실패 뒤 정리). */
    public void delete(String jobId, ExportFormat format) {
        try {
            Files.deleteIfExists(fileOf(jobId, format));
        } catch (IOException e) {
            // 못 지워도 보관 기간 청소가 나중에 가져간다. 작업을 실패시킬 일은 아니다.
            LOG.log(Level.FINE, e, () -> "내보내기 파일 삭제 실패: " + jobId);
        }
    }

    /**
     * 보관 기간이 지난 파일을 지운다 (SS-D18).
     *
     * <p>작업 기록(PostgreSQL)과 파일(디스크)은 따로 지워진다. 작업 기록이 먼저 사라져도 이 청소가 파일을
     * 가져가므로 <b>고아 파일이 남지 않는다.</b>
     *
     * @return 지운 개수
     */
    public int purgeOlderThan(Duration keep) {
        Instant cutoff = Instant.now().minus(keep);
        int deleted = 0;
        try (Stream<Path> files = Files.list(root)) {
            List<Path> stale = files.filter(Files::isRegularFile)
                    .filter(file -> olderThan(file, cutoff))
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
            for (Path file : stale) {
                try {
                    Files.deleteIfExists(file);
                    deleted++;
                } catch (IOException e) {
                    LOG.log(Level.FINE, e, () -> "오래된 내보내기 삭제 실패: " + file);
                }
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, e, () -> "내보내기 영역을 훑지 못했다: " + root);
        }
        return deleted;
    }

    /** 지금 영역이 쓰고 있는 바이트. 디스크 감시용이다. */
    public long usedBytes() {
        try (Stream<Path> files = Files.list(root)) {
            return files.filter(Files::isRegularFile).mapToLong(ExportStore::sizeOf).sum();
        } catch (IOException e) {
            LOG.log(Level.FINE, e, () -> "내보내기 영역 크기를 재지 못했다");
            return 0L;
        }
    }

    public Path root() {
        return root;
    }

    private static boolean olderThan(Path file, Instant cutoff) {
        try {
            return Files.getLastModifiedTime(file).toInstant().isBefore(cutoff);
        } catch (IOException e) {
            return false;
        }
    }

    private static long sizeOf(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return 0L;
        }
    }
}
