package dev.clipsplatform.bootstrap;

// 감사 CSV·무결성 검사 작업 (audit.yaml createAuditExport·createAuditVerification, ADR-0007, 작업 P4).
//
// 왜 bootstrap인가: platform-audit과 platform-job은 같은 계층이라 서로를 모른다(JobAuditBridge 주석). 작업 핸들러(platform-job)가
// 감사 본체(platform-audit)를 읽으니 둘을 아는 조립에 둔다. 할 일의 알맹이(검색·CSV 칸·체인 검사)는 platform-audit에 있다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.platform.audit.AuditCsv;
import dev.clipsplatform.platform.audit.AuditDeliverer;
import dev.clipsplatform.platform.audit.AuditQuery;
import dev.clipsplatform.platform.audit.AuditStore;
import dev.clipsplatform.platform.audit.AuditVerifier;
import dev.clipsplatform.platform.job.JobContext;
import dev.clipsplatform.platform.job.JobHandler;
import dev.clipsplatform.platform.job.JobOutcome;
import dev.clipsplatform.platform.job.JobProgress;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** 작업 핸들러 둘과 CSV 파일 영역. 스레드 안전하다(상태 없음). */
final class AuditJobs {

    private static final System.Logger LOG = System.getLogger(AuditJobs.class.getName());

    /** CSV 상한(access.md §4.4.5). 넘으면 최근 것부터 이만큼 쓰고 끊는다. */
    static final long MAX_EXPORT_ROWS = 1_000_000;

    /** CSV 파일 보관(audit.yaml download — 내보내기 SS-D18과 같은 값). */
    static final Duration KEEP = Duration.ofDays(7);

    /** 한 번에 읽는 쪽 크기. */
    private static final int PAGE = AuditQuery.MAX_LIMIT;

    /** 작업 ID는 platform-job이 만든 난수다. 그래도 파일 이름이 되므로 꼴을 다시 본다(경로 조작 방지, coding-rules §3.1). */
    private static final Pattern JOB_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private AuditJobs() {
    }

    /**
     * 작업의 CSV 파일 위치. 이름은 작업 ID로만 만든다 — 사용자 글자가 경로에 들어가지 않는다.
     *
     * @throws IllegalArgumentException 작업 ID 꼴이 아니다
     */
    static Path exportFile(Path root, String jobId) {
        if (!JOB_ID.matcher(jobId).matches()) {
            throw new IllegalArgumentException("작업 ID 꼴이 아니다");
        }
        return root.resolve(jobId + ".csv");
    }

    /** 보관 기간이 지난 CSV를 지운다. 지운 개수. */
    static int purgeExpired(Path root, Clock clock) {
        if (!Files.isDirectory(root)) {
            return 0;
        }
        Instant cutoff = clock.instant().minus(KEEP);
        int deleted = 0;
        try (Stream<Path> files = Files.list(root)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                try {
                    if (Files.getLastModifiedTime(file).toInstant().isBefore(cutoff)) {
                        Files.deleteIfExists(file);
                        deleted++;
                    }
                } catch (IOException e) {
                    // 하나를 못 지워도 나머지를 지운다. 다음 청소가 다시 본다.
                    LOG.log(System.Logger.Level.DEBUG, "오래된 감사 CSV를 지우지 못했다: {0}", file.getFileName());
                }
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "감사 CSV 영역을 훑지 못했다: {0}", e.getClass().getName());
        }
        return deleted;
    }

    /** {@code audit.export}: 거른 결과를 최근 순으로 CSV에 쓴다. */
    static final class ExportHandler implements JobHandler {

        private final AuditStore store;
        private final Path root;
        private final Clock clock;

        ExportHandler(AuditStore store, Path root, Clock clock) {
            this.store = store;
            this.root = root;
            this.clock = clock;
        }

        @Override
        public String kind() {
            return AuditApi.EXPORT_KIND;
        }

        @Override
        public JobOutcome run(JobContext context) throws Exception {
            JsonObject params = (JsonObject) Json.parse(context.paramsJson());
            AuditQuery first = AuditApi.filterOf(params, context.tenantId(), PAGE);
            Files.createDirectories(root);
            Path target = exportFile(root, context.jobId());
            // 다 쓴 뒤에 이름을 바꾼다 — 받기가 반쯤 쓴 파일을 내주지 않게. 다시 실행되면(attempt > 1) 덮어쓴다.
            Path part = root.resolve(context.jobId() + ".csv.part");
            long rows = 0;
            boolean truncated = false;
            try (Writer out = new BufferedWriter(new OutputStreamWriter(Files.newOutputStream(part),
                    StandardCharsets.UTF_8))) {
                AuditCsv.writeHeader(out);
                Optional<AuditQuery.Position> cursor = Optional.empty();
                while (true) {
                    AuditQuery query = new AuditQuery(first.tenantId(), first.from(), first.to(), first.actorId(),
                            first.resourceType(), first.actions(), first.action(), first.outcome(), cursor, PAGE);
                    AuditQuery.Page page = store.search(query);
                    for (AuditDeliverer.Chained row : page.events()) {
                        if (rows >= MAX_EXPORT_ROWS) {
                            truncated = true;
                            break;
                        }
                        AuditCsv.writeRow(out, row);
                        rows++;
                    }
                    context.reportProgress(JobProgress.of(rows, JobProgress.Unit.ROWS));
                    if (truncated || page.next().isEmpty() || context.cancelRequested()) {
                        break;
                    }
                    cursor = page.next();
                }
            }
            if (context.cancelRequested()) {
                Files.deleteIfExists(part);
                return JobOutcome.done();
            }
            Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            String result = JsonObject.builder().put("rows", rows).put("bytes", Files.size(target))
                    .put("truncated", truncated)
                    .put("download_expires_at", AuditApi.timestamp(clock.instant().plus(KEEP))).build().toJson();
            return truncated ? JobOutcome.partial(result) : JobOutcome.done(result);
        }
    }

    /** {@code audit.verify}: 해시체인을 다시 계산한다. */
    static final class VerifyHandler implements JobHandler {

        private final AuditVerifier verifier;

        VerifyHandler(AuditVerifier verifier) {
            this.verifier = verifier;
        }

        @Override
        public String kind() {
            return AuditApi.VERIFY_KIND;
        }

        @Override
        public JobOutcome run(JobContext context) throws Exception {
            JsonObject params = (JsonObject) Json.parse(context.paramsJson());
            Instant from = java.time.OffsetDateTime.parse(((dev.clipsplatform.data.query.json.JsonString) params
                    .find("from").orElseThrow()).value()).toInstant();
            Instant to = java.time.OffsetDateTime.parse(((dev.clipsplatform.data.query.json.JsonString) params
                    .find("to").orElseThrow()).value()).toInstant();
            AuditVerifier.Result result = verifier.verify(from, to,
                    done -> context.reportProgress(JobProgress.of(done, JobProgress.Unit.ROWS)), context::cancelRequested);
            context.reportProgress(JobProgress.of(result.checkedEvents(), JobProgress.Unit.ROWS));
            if (result.status() != AuditVerifier.Status.INTACT) {
                // 검사가 이상을 찾았다. 작업은 "검사를 마쳤다"가 성공이다 — 결과가 이상을 말한다. 운영 로그에도 남긴다.
                LOG.log(System.Logger.Level.WARNING, "감사 무결성 검사: {0}, 첫 불일치 {1}, 빠짐 {2}건(작업 {3})",
                        result.status().wire(), result.firstMismatchSeq().isPresent()
                                ? String.valueOf(result.firstMismatchSeq().getAsLong()) : "-",
                        String.valueOf(result.missingSeqs().size()), context.jobId());
            }
            return JobOutcome.done(resultJson(result));
        }
    }

    /** audit.yaml {@code AuditVerificationResult}. */
    static String resultJson(AuditVerifier.Result result) {
        List<Json> missing = new ArrayList<>(result.missingSeqs().size());
        result.missingSeqs().forEach(seq -> missing.add(Json.of(seq)));
        return JsonObject.builder().put("status", result.status().wire()).put("checked_events", result.checkedEvents())
                .put("first_seq", optional(result.firstSeq())).put("last_seq", optional(result.lastSeq()))
                .put("first_mismatch_seq", optional(result.firstMismatchSeq()))
                .put("missing_seqs", JsonArray.of(missing))
                .put("retention_cut_seq", optional(result.retentionCutSeq())).build().toJson();
    }

    private static Json optional(java.util.OptionalLong value) {
        return value.isPresent() ? Json.of(value.getAsLong()) : Json.ofNull();
    }
}
