package dev.clipsplatform.app.visibility.report;

// 보고서 결과 파일 영역 (report.md §4.7, RP-N5·RP-N6·RP-D7): <dir>/<tenant>/<run id>.<pdf|xlsx>.
//
// 경로는 server가 만든 값(테넌트 수·실행 ID 16진수·고정 확장자)로만 만든다 — 사용자·장비 문자열을 경로에 넣지 않는다(RP-N5).
// 쓸 때는 임시 이름(*.part)으로 쓰고 끝나면 이름을 바꾼다 — 반쯤 쓴 파일을 받지 않게(§4.2 #5). 같은 실행이 다시 돌면 임시 파일을 덮어쓴다(RP-N8).
// 정리: 보관 기간이 지난 파일, 영역 상한을 넘으면 오래된 것부터, 기록 없는 고아 파일. 이력 줄은 남긴다(파일 없음 표시만).

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** 파일 영역. 스레드 안전하다(실행마다 다른 파일이고, 정리는 한 스레드가 한다). */
final class ReportFiles {

    /** 만들 수 있는 형식(reports.yaml ReportFormat). 확장자 = 형식 이름이다. */
    static final Set<String> FORMATS = Set.of("pdf", "xlsx");

    private static final Pattern RUN_ID = Pattern.compile("^[a-f0-9]{32}$");
    private static final Pattern FILE_NAME = Pattern.compile("^([a-f0-9]{32})\\.(pdf|xlsx)(\\.part)?$");
    private static final System.Logger LOG = System.getLogger(ReportFiles.class.getName());

    private final Path root;

    ReportFiles(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    Path root() {
        return root;
    }

    /** 실행 하나의 파일 경로. ID·형식을 다시 검사한다 — 경로 조작 방지(coding-rules §3.1). */
    Path path(long tenantId, String runId, String format) {
        if (tenantId < 0 || !RUN_ID.matcher(runId).matches() || !FORMATS.contains(format)) {
            throw new IllegalArgumentException("보고서 파일 경로 값이 틀렸다");
        }
        Path path = root.resolve(Long.toString(tenantId)).resolve(runId + "." + format).normalize();
        if (!path.startsWith(root)) {
            throw new IllegalArgumentException("보고서 파일 경로가 영역 밖이다");
        }
        return path;
    }

    /** 쓴 파일의 크기와 sha256. */
    record Written(long size, String sha256) {
    }

    /** 파일 쓰는 함수(그리기). */
    @FunctionalInterface
    interface Writer {
        void write(OutputStream out) throws IOException;
    }

    /**
     * 임시 파일에 쓰고 끝나면 이름을 바꾼다. 실패하면 임시 파일을 지운다.
     *
     * @throws IOException 쓰기·이름 바꾸기 실패(그리기의 {@code ReportTooLargeException} 포함)
     */
    Written write(long tenantId, String runId, String format, Writer writer) throws IOException {
        Path target = path(tenantId, runId, format);
        Path part = target.resolveSibling(runId + "." + format + ".part");
        Files.createDirectories(root.resolve(Long.toString(tenantId)));
        MessageDigest digest = sha256();
        try {
            try (OutputStream out = new DigestOutputStream(Files.newOutputStream(part), digest)) {
                writer.write(out);
            }
            try {
                Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                // 같은 디렉터리 안이라 보통은 원자적 이름 바꾸기가 된다. 안 되는 파일 시스템이면 그냥 바꾼다(받기는 끝난 뒤에만 열린다).
                Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return new Written(Files.size(target), HexFormat.of().formatHex(digest.digest()));
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(part);
            throw e;
        }
    }

    /** 있으면 그 파일. */
    Optional<Path> existing(long tenantId, String runId, String format) {
        Path path = path(tenantId, runId, format);
        return Files.isRegularFile(path) ? Optional.of(path) : Optional.empty();
    }

    /** 실행 하나의 파일을 모두 지운다. */
    void delete(long tenantId, String runId) {
        for (String format : FORMATS) {
            try {
                Files.deleteIfExists(path(tenantId, runId, format));
                Files.deleteIfExists(path(tenantId, runId, format).resolveSibling(runId + "." + format + ".part"));
            } catch (IOException e) {
                // 지우지 못한 파일은 다음 정리가 다시 본다. 이력에는 이미 지웠다고 적지 않았다(호출자가 이 뒤에 적는다).
                LOG.log(System.Logger.Level.WARNING, "보고서 파일을 지우지 못했다: run_id={0}", runId);
            }
        }
    }

    /**
     * 정리한다(하루 한 번 + 기동 때 — §4.7).
     *
     * @param runs 파일이 남은 이력(오래된 것부터)
     * @param exists 이 실행 ID의 이력이 있는가(고아 판단)
     * @param deleted 지운 실행을 이력에 적는 함수
     * @return 지운 실행 수(고아 파일 포함)
     */
    int purge(List<ReportStore.Run> runs, java.util.function.Predicate<String> exists, Instant keepAfter,
            long maxBytes, java.util.function.BiConsumer<ReportStore.Run, Instant> deleted, Clock clock) {
        int removed = 0;
        Instant now = clock.instant();
        long total = 0;
        for (ReportStore.Run run : runs) {
            total += run.files().stream().filter(file -> file.deletedAt().isEmpty()).mapToLong(ReportStore.FileRef::sizeBytes)
                    .sum();
        }
        for (ReportStore.Run run : runs) {
            long size = run.files().stream().filter(file -> file.deletedAt().isEmpty())
                    .mapToLong(ReportStore.FileRef::sizeBytes).sum();
            boolean expired = run.createdAt().isBefore(keepAfter);
            boolean overCap = total > maxBytes;
            if (!expired && !overCap) {
                continue;
            }
            delete(run.tenantId(), run.id());
            deleted.accept(run, now);
            total -= size;
            removed++;
            if (!expired) {
                LOG.log(System.Logger.Level.WARNING, "보고서 영역이 상한({0} MiB)을 넘어 보관 기간 안의 파일을 지웠다: run_id={1}",
                        String.valueOf(maxBytes >> 20), run.id());
            }
        }
        return removed + purgeOrphans(exists);
    }

    /** 이력이 없는 파일과 남은 임시 파일을 지운다. 영역 밖·모르는 이름은 건드리지 않는다. */
    private int purgeOrphans(java.util.function.Predicate<String> exists) {
        if (!Files.isDirectory(root)) {
            return 0;
        }
        int removed = 0;
        try (DirectoryStream<Path> tenants = Files.newDirectoryStream(root, entry -> Files.isDirectory(entry)
                && name(entry).matches("^[0-9]{1,19}$"))) {
            for (Path tenant : tenants) {
                try (DirectoryStream<Path> files = Files.newDirectoryStream(tenant)) {
                    for (Path file : files) {
                        var match = FILE_NAME.matcher(name(file));
                        if (!match.matches() || !Files.isRegularFile(file)) {
                            continue;
                        }
                        // 임시 파일은 작업이 쓰는 중일 수 있다 — 하루 넘게 남은 것만 지운다.
                        boolean stalePart = match.group(3) != null && Files.getLastModifiedTime(file).toInstant()
                                .isBefore(Instant.now().minus(java.time.Duration.ofDays(1)));
                        if (stalePart || (match.group(3) == null && !exists.test(match.group(1)))) {
                            Files.deleteIfExists(file);
                            removed++;
                        }
                    }
                }
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "보고서 고아 파일 정리 실패 — 다음 정리에 다시 본다: {0}", e.getClass().getName());
        }
        return removed;
    }

    /** 마지막 이름(뿌리면 빈 글자). */
    private static String name(Path path) {
        Path last = path.getFileName();
        return last == null ? "" : last.toString();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK에 SHA-256이 없다", e);
        }
    }
}
