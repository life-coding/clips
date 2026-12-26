package dev.clipsplatform.app.visibility.search;

// 원본 내보내기와 작업 조회 엔드포인트 (SS-R17, ADR-0007). 계약은 spec/openapi/data-query.yaml·jobs.yaml.

import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.export.ExportFormat;
import dev.clipsplatform.data.query.export.ExportJobHandler;
import dev.clipsplatform.data.query.export.ExportLimits;
import dev.clipsplatform.data.query.export.ExportRequest;
import dev.clipsplatform.data.query.export.ExportRequestJson;
import dev.clipsplatform.data.query.export.ExportStore;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.platform.job.Job;
import dev.clipsplatform.platform.job.JobActor;
import dev.clipsplatform.platform.job.JobProgress;
import dev.clipsplatform.platform.job.JobService;
import dev.clipsplatform.platform.job.JobState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 내보내기 작업을 만들고, 상태를 보고, 결과를 내려준다.
 *
 * <h2>왜 작업 경로가 둘로 나뉘나</h2>
 *
 * <b>만드는 것</b>은 도메인 경로({@code /api/v1/logs/export})이고 <b>보고 취소하는 것</b>은 공통 경로
 * ({@code /api/v1/jobs/*})다. 내보내기 전용으로 상태·취소를 만들면 보고서 생성·장비 설정 적용이 각자 또
 * 만든다 — ADR-0007 §배경이 막으려던 것이다.
 *
 * <h2>누구의 작업인가</h2>
 *
 * 작업은 <b>만든 사람에게만</b> 보인다(jobs.yaml "권한"). 조회·목록·취소·받기 모두 요청한 사람({@link JobActor})이 만든
 * 작업만 다루고, 아니면 없는 것과 같은 404다 — 남의 작업이 있는지조차 알리지 않는다. 시스템 작업(주기 룰 등)도 사람에게는 없다.
 * 주체는 바인딩이 세션에서 만든다(본문·헤더에서 받지 않는다).
 */
public final class ExportEndpoints {

    /** 내보내기 작업을 만든다. */
    public static final String EXPORT_PATH = "/api/v1/logs/export";

    /** 결과 받기. {@code /api/v1/logs/export/{jobId}/download} */
    public static final String EXPORT_PREFIX = EXPORT_PATH + "/";

    /** 작업 목록. */
    public static final String JOBS_PATH = "/api/v1/jobs";

    /** 작업 하나. {@code /api/v1/jobs/{jobId}} */
    public static final String JOB_PREFIX = JOBS_PATH + "/";

    /** 크기 어림(J42, SR-G4). 작업을 만들지 않는다. */
    public static final String ESTIMATE_PATH = EXPORT_PATH + "/estimate";

    private static final String DOWNLOAD_SUFFIX = "/download";

    private final JobService jobs;
    private final ExportStore store;
    private final ExportLimits limits;
    private final EstimateBytes estimate;
    private final ExportJobHandler.RetentionWindow retention;
    private final DslCheck dslCheck;

    /** 요청 본문에 올 수 있는 멤버(data-query.yaml {@code LogExportRequest} — additionalProperties: false). */
    private static final java.util.Set<String> MEMBERS = java.util.Set.of("target", "format", "dsl", "ir", "time_range",
            "engine", "include_meta_header");

    /** DSL 길이 상한(data-query.yaml {@code LogExportRequest.dsl.maxLength}). */
    static final int MAX_DSL_CHARS = 8192;

    /** 만들 때 DSL을 해석해 본다 — 틀린 DSL이 작업으로 들어가 실행 중에야 실패하지 않게. */
    @FunctionalInterface
    public interface DslCheck {

        /**
         * @throws dev.clipsplatform.data.query.QueryException 해석할 수 없다(파싱 오류·복잡도 상한). 400으로 바뀐다
         */
        void check(String dsl) throws dev.clipsplatform.data.query.QueryException;
    }

    /** 조건에 걸리는 바이트를 미리 어림한다. */
    @FunctionalInterface
    public interface EstimateBytes {

        /**
         * 어림한 바이트.
         *
         * <p>모르면 음수를 돌려준다 — 모르는 것을 0으로 보면 사전 검사가 늘 통과해 1 GiB 초과를 실행 중에야
         * 알게 된다. 그래도 그때는 {@code partially_succeeded}로 끊기므로 데이터가 사라지지는 않는다.
         */
        long estimate(ExportRequest request, QueryCaller caller);
    }

    public ExportEndpoints(JobService jobs, ExportStore store, ExportLimits limits, EstimateBytes estimate) {
        // 보관 기간을 모르면 사전에 거절하지 않는다 — 핸들러가 실행할 때 다시 본다.
        this(jobs, store, limits, estimate, tenantId -> Long.MIN_VALUE);
    }

    public ExportEndpoints(JobService jobs, ExportStore store, ExportLimits limits, EstimateBytes estimate,
            ExportJobHandler.RetentionWindow retention) {
        // DSL 검사가 없으면 실행기가 해석할 때 실패로 끝난다(작업 failed). 조립은 아래 생성자로 검사를 꽂는다.
        this(jobs, store, limits, estimate, retention, dsl -> { });
    }

    /**
     * @param retention 보관 시작 시각. 요청 기간 <b>전체</b>가 그 앞이면 작업을 만들기 전에
     *     {@code 422 logs.export.out-of-retention}으로 거절한다(SS-D15). 일부만 앞이면 핸들러가 잘라 내보낸다
     */
    public ExportEndpoints(JobService jobs, ExportStore store, ExportLimits limits, EstimateBytes estimate,
            ExportJobHandler.RetentionWindow retention, DslCheck dslCheck) {
        this.dslCheck = java.util.Objects.requireNonNull(dslCheck, "dslCheck");
        this.jobs = java.util.Objects.requireNonNull(jobs, "jobs");
        this.store = java.util.Objects.requireNonNull(store, "store");
        this.limits = java.util.Objects.requireNonNull(limits, "limits");
        this.estimate = java.util.Objects.requireNonNull(estimate, "estimate");
        this.retention = java.util.Objects.requireNonNull(retention, "retention");
    }

    /** 이 경로가 내보내기·작업 엔드포인트인가. */
    public static boolean handles(String path) {
        return EXPORT_PATH.equals(path) || path.startsWith(EXPORT_PREFIX)
                || JOBS_PATH.equals(path) || path.startsWith(JOB_PREFIX);
    }

    /**
     * 내보내기 작업을 만든다 ({@code POST /api/v1/logs/export}).
     *
     * <p><b>언제나 작업을 만든다</b>(SS-D17). 작아도 동기로 돌려주지 않는다 — 크기에 따라 동작이 갈리면
     * 사용자가 어느 쪽인지 예측할 수 없다.
     *
     * @param requester 요청한 사람. 작업의 주인이 되고 감사 주체·출발지 IP가 된다
     */
    public ApiResponse create(ApiRequest request, QueryCaller caller, JobActor requester) {
        ExportRequest parsed;
        try {
            parsed = readRequest(request.body());
        } catch (IllegalArgumentException e) {
            return ApiResponse.problem(Problems.of(dev.clipsplatform.data.query.ProblemTypes.BAD_REQUEST,
                    e.getMessage(), caller.requestId()));
        } catch (UnsupportedTarget e) {
            return unsupportedTarget(e, caller.requestId());
        }
        Optional<ApiResponse> badDsl = checkDsl(parsed, caller.requestId());
        if (badDsl.isPresent()) {
            return badDsl.get();
        }

        // 보관 기간(SS-D15). 전체가 밖이면 작업을 만들어 봐야 실패할 뿐이다 — 지금 알려 준다.
        // 모르면(Long.MIN_VALUE) 통과한다. 일부만 밖이면 핸들러가 잘라 내보내고 range_clamped를 적는다.
        long oldest = retention.oldestAvailableMicros(caller.tenantId());
        if (oldest != Long.MIN_VALUE && oldest >= parsed.toMicros()) {
            return ApiResponse.problem(Problems.of("urn:problem:logs.export.out-of-retention",
                    "요청 기간 전체가 보관 기간 밖이다. 내보낼 수 있는 기간: " + instant(oldest) + " 이후",
                    caller.requestId()));
        }

        // 사전 검사(SS-D16). 넘으면 거절하고 **얼마나 넘는지와 어떻게 좁힐지**를 함께 알려준다 —
        // "너무 큽니다"만 주면 사용자가 얼마나 줄여야 할지 모른다.
        long estimated = estimate.estimate(parsed, caller);
        if (estimated > limits.maxBytes()) {
            return tooLarge(caller.requestId(), estimated);
        }

        // ApiRequest가 헤더 이름을 소문자로 정규화한다(ApiRequest.lowerCaseKeys). 대문자로 찾으면 늘 못 찾는다.
        Optional<String> idempotencyKey = Optional.ofNullable(request.headers().get("idempotency-key"))
                .filter(key -> !key.isBlank());
        Job job = jobs.create(new JobService.NewJob(
                caller.tenantId(),
                ExportJobHandler.KIND,
                ExportRequestJson.toJson(parsed),
                requester.id(),
                // 진행률 단위는 바이트다 — 상한이 바이트이므로 사용자가 보는 숫자와 단위가 같아야 한다.
                JobProgress.Unit.BYTES,
                idempotencyKey,
                // 내보내기는 다시 돌려도 파일을 덮어쓰므로 재시도가 안전하다.
                3), requester.sourceIp());
        return new ApiResponse(202, ApiResponse.JSON,
                java.util.Map.of("X-Request-Id", caller.requestId()), jobJson(job));
    }

    /**
     * 크기를 어림한다 ({@code POST /api/v1/logs/export/estimate}, J42). 만들기({@link #create})의 사전 검사와 <b>같은 계산·같은
     * 보관 기간 규칙</b>이다 — 여기서 {@code exceeds_limit}이면 만들기도 {@code 422 too-large}가 된다. 작업을 만들지 않는다.
     */
    public ApiResponse estimate(ApiRequest request, QueryCaller caller) {
        ExportRequest parsed;
        try {
            parsed = readRequest(request.body());
        } catch (IllegalArgumentException e) {
            return ApiResponse.problem(Problems.of(dev.clipsplatform.data.query.ProblemTypes.BAD_REQUEST,
                    e.getMessage(), caller.requestId()));
        } catch (UnsupportedTarget e) {
            return unsupportedTarget(e, caller.requestId());
        }
        Optional<ApiResponse> badDsl = checkDsl(parsed, caller.requestId());
        if (badDsl.isPresent()) {
            return badDsl.get();
        }
        long oldest = retention.oldestAvailableMicros(caller.tenantId());
        if (oldest != Long.MIN_VALUE && oldest >= parsed.toMicros()) {
            return ApiResponse.problem(Problems.of("urn:problem:logs.export.out-of-retention",
                    "요청 기간 전체가 보관 기간 밖이다. 내보낼 수 있는 기간: " + instant(oldest) + " 이후",
                    caller.requestId()));
        }
        long estimated = estimate.estimate(parsed, caller);
        JsonObject body = JsonObject.builder()
                // 모르면(음수) null — 0으로 두면 "비었다"로 읽힌다(common.yaml §6).
                .put("estimated_bytes", estimated < 0 ? Json.ofNull() : Json.of(estimated))
                .put("limit_bytes", limits.maxBytes())
                .put("exceeds_limit", estimated > limits.maxBytes())
                .put("range_clamped", oldest != Long.MIN_VALUE && oldest > parsed.fromMicros())
                .build();
        return ApiResponse.json(body.toJson(), caller.requestId());
    }

    /**
     * 내보낼 수 없는 대상. 모르는 값과 아직 실행하지 않는 값(격리분·log_raw — 실행기가 읽지 못한다)을 함께 422로 거절한다
     * (data-query.yaml "대상"). 받아 두고 검색 레코드를 내보내면 머리줄과 내용이 어긋난다.
     */
    private static final class UnsupportedTarget extends Exception {
        private static final long serialVersionUID = 1L;

        UnsupportedTarget(String message) {
            super(message, null, false, false);
        }
    }

    private static ApiResponse unsupportedTarget(UnsupportedTarget e, String requestId) {
        return ApiResponse.problem(Problems.of("urn:problem:logs.export.unsupported-target", e.getMessage(), requestId));
    }

    private Optional<ApiResponse> checkDsl(ExportRequest parsed, String requestId) {
        try {
            dslCheck.check(parsed.dsl().orElse(""));
            return Optional.empty();
        } catch (dev.clipsplatform.data.query.QueryException e) {
            // 검색과 같은 오류 본문이다(줄·열 위치 포함) — 화면이 같은 방식으로 보인다.
            return Optional.of(ApiResponse.problem(Problems.of(e, requestId)));
        }
    }

    private ApiResponse tooLarge(String requestId, long estimated) {
        String detail = "내보낼 크기가 상한을 넘는다(어림 " + mib(estimated) + ", 상한 " + mib(limits.maxBytes())
                + "). 기간을 좁히거나 조건을 더하세요.";
        // 확장 멤버 이름은 계약(data-query.yaml 422 logs.export.too-large)이 정했다. 화면이 문장을 파싱하지 않고
        // "얼마나 줄여야 하나"를 계산하게 숫자로도 준다.
        java.util.Map<String, Json> sizes = new java.util.LinkedHashMap<>();
        sizes.put("estimated_bytes", Json.of(estimated));
        sizes.put("limit_bytes", Json.of(limits.maxBytes()));
        Problem problem = Problems.of("urn:problem:logs.export.too-large", detail, requestId).withExtensions(sizes);
        return ApiResponse.problem(problem);
    }

    private static String mib(long bytes) {
        return (bytes / (1024L * 1024)) + " MiB";
    }

    /** 작업 하나 ({@code GET /api/v1/jobs/{jobId}}). */
    public ApiResponse job(String jobId, QueryCaller caller, JobActor requester) {
        Optional<Job> found = jobs.getOwned(caller.tenantId(), jobId, requester.id());
        if (found.isEmpty()) {
            return notFound(caller.requestId());
        }
        return ApiResponse.json(jobJson(found.get()), caller.requestId());
    }

    /** 작업 목록 ({@code GET /api/v1/jobs}). 요청한 사람이 만든 작업만이다. 질의 값이 틀리면 400이다. */
    public ApiResponse list(ApiRequest request, QueryCaller caller, JobActor requester) {
        Optional<String> kind = first(request, "kind");
        if (kind.isPresent() && !Job.isKind(kind.get())) {
            return badRequest("kind가 <도메인>.<동작> 형식이 아니다", caller.requestId());
        }
        List<JobState> states = new java.util.ArrayList<>();
        for (String state : request.queryParameters().getOrDefault("state", List.of())) {
            Optional<JobState> parsed = state(state);
            if (parsed.isEmpty()) {
                return badRequest("state는 pending·running·succeeded·partially_succeeded·failed·cancelled 중 하나다",
                        caller.requestId());
            }
            states.add(parsed.get());
        }
        Optional<String> limitText = first(request, "limit");
        int limit = 100;
        if (limitText.isPresent()) {
            try {
                limit = Integer.parseInt(limitText.get());
            } catch (NumberFormatException e) {
                limit = 0;
            }
            if (limit < 1 || limit > 1000) {
                return badRequest("limit은 1~1000의 정수다", caller.requestId());
            }
        }
        List<Job> found = jobs.listOwned(caller.tenantId(), requester.id(), kind, states, limit);

        StringBuilder json = new StringBuilder(256).append("{\"jobs\":[");
        for (int i = 0; i < found.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            json.append(jobJson(found.get(i)));
        }
        // 커서 페이징은 작업 수가 늘면 붙인다. 지금은 보관 기간이 짧아 한 쪽에 들어간다.
        json.append("],\"page\":{\"has_more\":false,\"next_cursor\":null}}");
        return ApiResponse.json(json.toString(), caller.requestId());
    }

    /**
     * 작업 취소 ({@code DELETE /api/v1/jobs/{jobId}}). 만든 사람만 취소한다 — 남의 작업·시스템 작업은 404다.
     * 감사에는 취소한 사람이 남는다.
     */
    public ApiResponse cancel(String jobId, QueryCaller caller, JobActor requester) {
        if (jobs.getOwned(caller.tenantId(), jobId, requester.id()).isEmpty()) {
            return notFound(caller.requestId());
        }
        Optional<Job> cancelled = jobs.cancel(caller.tenantId(), jobId, requester);
        if (cancelled.isEmpty()) {
            // 그 사이 끝났다(주인은 바뀌지 않는다). 끝난 작업에 취소는 409다.
            if (jobs.get(caller.tenantId(), jobId).isPresent()) {
                return ApiResponse.problem(Problems.of("urn:problem:platform.job.already-finished",
                        "이미 끝난 작업은 취소할 수 없다", caller.requestId()));
            }
            return notFound(caller.requestId());
        }
        return new ApiResponse(202, ApiResponse.JSON,
                java.util.Map.of("X-Request-Id", caller.requestId()), jobJson(cancelled.get()));
    }

    /**
     * 결과 파일을 받는다 ({@code GET /api/v1/logs/export/{jobId}/download}).
     *
     * <p>{@code partially_succeeded}여도 받을 수 있다 — 1 GiB까지는 제대로 된 파일이다.
     */
    public ApiResponse download(String jobId, QueryCaller caller, JobActor requester) {
        // 내보내기 작업만 받는다 — 다른 종류의 작업 ID로 이 경로를 부르면 없는 것과 같다.
        Optional<Job> found = jobs.getOwned(caller.tenantId(), jobId, requester.id())
                .filter(job -> ExportJobHandler.KIND.equals(job.kind()));
        if (found.isEmpty()) {
            return notFound(caller.requestId());
        }
        Job job = found.get();
        if (!job.state().finished()) {
            return ApiResponse.problem(Problems.of("urn:problem:logs.export.not-ready",
                    "아직 끝나지 않았다(" + job.state().wire() + ")", caller.requestId()));
        }
        if (job.state() != JobState.SUCCEEDED && job.state() != JobState.PARTIALLY_SUCCEEDED) {
            return ApiResponse.problem(Problems.of("urn:problem:logs.export.not-ready",
                    "받을 결과가 없다(" + job.state().wire() + ")", caller.requestId()));
        }

        // 형식을 추측하지 않는다 — 저장소가 작업 ID로 찾는다(ExportStore.findAny 주석).
        Optional<ExportStore.Found> file = store.findAny(jobId);
        if (file.isEmpty()) {
            // 보관 기간(7일)이 지나 지워졌다. 작업 기록은 남아 있어도 파일은 없다.
            return ApiResponse.problem(Problems.of("urn:problem:logs.export.expired",
                    "보관 기간이 지나 파일이 없다", caller.requestId()));
        }
        try {
            return fileResponse(file.get().file(), fileName(job, file.get().format()), caller.requestId());
        } catch (IOException e) {
            return ApiResponse.problem(Problems.of(dev.clipsplatform.data.query.ProblemTypes.INTERNAL_ERROR,
                    "결과 파일을 읽을 수 없다", caller.requestId()));
        }
    }

    /**
     * 결과 파일을 본문으로 하는 응답. 파일을 읽지 않는다 — 크기만 재고 경로를 넘긴다.
     *
     * <p>왜 문자열로 읽지 않나: 1 GiB를 힙에 올리게 되고(SS-N8), 원본에 UTF-8이 아닌 바이트가 있으면
     * {@code Files.readString}이 실패한다(H28). 원본은 바이트 그대로 내보내야 한다. 복사는 HTTP 계층이 한다
     * ({@link ResponseSink#sendFile}).
     *
     * @param file 결과 파일
     * @param name 사용자가 보는 파일 이름. 이 클래스가 만든 값이라 따옴표·개행이 없다
     * @param requestId 요청 추적 ID
     * @throws IOException 파일 크기를 잴 수 없다(그 사이 지워졌다 등)
     */
    static ApiResponse fileResponse(Path file, String name, String requestId) throws IOException {
        long length = Files.size(file);
        return ApiResponse.file("application/octet-stream",
                java.util.Map.of("X-Request-Id", requestId,
                        "Content-Disposition", "attachment; filename=\"" + name + '"'),
                new ApiResponse.FileBody(file, length));
    }

    /** 사용자가 보는 파일 이름. 작업 ID는 난수라 사람이 알아볼 수 없으므로 종류와 시각을 적는다. */
    private static String fileName(Job job, ExportFormat format) {
        String when = job.finishedAt().orElse(job.createdAt()).toString().replace(':', '-');
        return "clips-export-" + when + '.' + format.extension();
    }

    private static Optional<String> first(ApiRequest request, String name) {
        List<String> values = request.queryParameters().get(name);
        return values == null || values.isEmpty() ? Optional.empty() : Optional.of(values.get(0));
    }

    private static ApiResponse badRequest(String detail, String requestId) {
        return ApiResponse.problem(Problems.of(dev.clipsplatform.data.query.ProblemTypes.BAD_REQUEST, detail,
                requestId));
    }

    private static Optional<JobState> state(String wire) {
        try {
            return Optional.of(JobState.of(wire));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static ApiResponse notFound(String requestId) {
        return ApiResponse.problem(Problems.of(dev.clipsplatform.data.query.ProblemTypes.NOT_FOUND,
                "그런 작업이 없다", requestId));
    }

    private ExportRequest readRequest(String body) throws UnsupportedTarget {
        Json parsed;
        try {
            parsed = Json.parse(body);
        } catch (JsonParseException e) {
            throw new IllegalArgumentException("요청 본문이 JSON이 아니다");
        }
        if (!(parsed instanceof JsonObject object)) {
            throw new IllegalArgumentException("요청 본문이 객체가 아니다");
        }
        for (String name : object.names()) {
            if (!MEMBERS.contains(name)) {
                // 모르는 멤버를 조용히 버리면 사용자가 건 조건이 빠진 채 내보낸다(additionalProperties: false).
                throw new IllegalArgumentException("모르는 멤버: " + clip(name));
            }
        }
        if (object.has("dsl") && object.has("ir")) {
            // 검색과 같은 규칙이다 — 둘을 섞으면 어느 쪽을 쓸지 정할 수 없다.
            throw new IllegalArgumentException("dsl과 ir을 함께 보낼 수 없다");
        }
        if (object.has("ir")) {
            // 실행기는 DSL만 읽는다. 받아 두고 무시하면 조건 없이 기간 안 전부가 나간다 — 거절한다(data-query.yaml).
            throw new IllegalArgumentException("ir은 아직 받지 않는다 — dsl을 쓴다");
        }
        Optional<String> dsl = text(object, "dsl");
        if (object.has("dsl") && !(object.find("dsl").orElseThrow() instanceof JsonString)) {
            throw new IllegalArgumentException("dsl은 문자열이다");
        }
        if (dsl.filter(value -> value.length() > MAX_DSL_CHARS).isPresent()) {
            throw new IllegalArgumentException("dsl은 " + MAX_DSL_CHARS + "자까지다");
        }
        boolean metaHeader = true;
        if (object.has("include_meta_header")) {
            if (!(object.find("include_meta_header").orElseThrow() instanceof dev.clipsplatform.data.query.json.JsonBool
                    flag)) {
                throw new IllegalArgumentException("include_meta_header는 true 또는 false다");
            }
            metaHeader = flag.value();
        }
        String targetText = text(object, "target").orElse("search");
        ExportRequest.Target target;
        try {
            target = ExportRequest.Target.of(targetText);
        } catch (IllegalArgumentException e) {
            throw new UnsupportedTarget("모르는 내보내기 대상: " + clip(targetText));
        }
        if (target != ExportRequest.Target.SEARCH) {
            throw new UnsupportedTarget("이 대상은 아직 내보내지 않는다: " + target.wire() + " (지금은 search만)");
        }
        TimeWindow window = timeRange(object);
        return new ExportRequest(
                target,
                ExportFormat.of(text(object, "format").orElse("raw")),
                dsl,
                window.fromMicros(),
                window.toMicros(),
                text(object, "engine"),
                metaHeader);
    }

    /** 오류 문장에 넣을 입력값. 길이를 자르고 제어 문자를 지운다(적대적 입력 — docs/coding-rules.md). */
    private static String clip(String value) {
        String cleaned = value.codePoints().filter(cp -> !Character.isISOControl(cp))
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
        return cleaned.length() > 40 ? cleaned.substring(0, 40) + "…" : cleaned;
    }

    private record TimeWindow(long fromMicros, long toMicros) {
    }

    private static TimeWindow timeRange(JsonObject object) {
        JsonObject range = object.find("time_range")
                .filter(JsonObject.class::isInstance)
                .map(JsonObject.class::cast)
                .orElseThrow(() -> new IllegalArgumentException("time_range는 필수다"));
        Instant from = instant(range, "from");
        Instant to = instant(range, "to");
        if (!from.isBefore(to)) {
            throw new IllegalArgumentException("time_range가 비어 있다(from이 to보다 앞서야 한다)");
        }
        return new TimeWindow(micros(from), micros(to));
    }

    private static Instant instant(JsonObject range, String name) {
        String text = range.find(name)
                .filter(JsonString.class::isInstance)
                .map(value -> ((JsonString) value).value())
                .orElseThrow(() -> new IllegalArgumentException("time_range." + name + "이 없다"));
        try {
            return Instant.parse(text);
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException("time_range." + name + "이 RFC 3339가 아니다: " + text);
        }
    }

    private static Instant instant(long micros) {
        return Instant.EPOCH.plus(java.time.Duration.ofNanos(micros * 1000L));
    }

    private static long micros(Instant value) {
        return value.getEpochSecond() * 1_000_000L + value.getNano() / 1000;
    }

    private static Optional<String> text(JsonObject object, String name) {
        return object.find(name)
                .filter(JsonString.class::isInstance)
                .map(value -> ((JsonString) value).value())
                .filter(value -> !value.isBlank());
    }

    /** 작업 하나를 jobs.yaml {@code Job} 모양으로. */
    private static String jobJson(Job job) {
        StringBuilder json = new StringBuilder(256);
        json.append("{\"id\":\"").append(job.id()).append('"')
                .append(",\"kind\":\"").append(job.kind()).append('"')
                .append(",\"state\":\"").append(job.state().wire()).append('"')
                .append(",\"created_at\":\"").append(job.createdAt()).append('"')
                .append(",\"created_by\":\"").append(job.createdBy()).append('"')
                // 아직 집어 가지 않은 작업은 저장소에서 0번째 시도다. 계약은 1부터(jobs.yaml attempt.minimum) — 기다리는 것도 첫 시도로 보인다.
                .append(",\"attempt\":").append(Math.max(1, job.attempt()));
        job.startedAt().ifPresent(at -> json.append(",\"started_at\":\"").append(at).append('"'));
        job.finishedAt().ifPresent(at -> json.append(",\"finished_at\":\"").append(at).append('"'));
        job.progress().ifPresent(progress -> {
            json.append(",\"progress\":{\"done\":").append(progress.done())
                    .append(",\"unit\":\"").append(progress.unit().wire()).append('"');
            if (progress.total().isPresent()) {
                json.append(",\"total\":").append(progress.total().getAsLong());
            }
            json.append('}');
        });
        job.error().ifPresent(error -> json.append(",\"error\":{\"code\":\"").append(error.code())
                .append("\",\"message\":\"").append(escape(error.message())).append("\"}"));
        job.resultJson().ifPresent(result -> json.append(",\"result\":").append(result));
        return json.append('}').toString();
    }

    /** 오류 메시지에 사용자 입력이 섞일 수 있다. JSON을 깨뜨리지 않게 빠져나가기한다. */
    private static String escape(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    /** 경로에서 작업 ID를 뽑는다. {@code /api/v1/jobs/{id}} 또는 {@code /api/v1/logs/export/{id}/download}. */
    public static Optional<String> jobIdOf(String path) {
        if (path.startsWith(JOB_PREFIX)) {
            String id = path.substring(JOB_PREFIX.length());
            return id.isEmpty() || id.contains("/") ? Optional.empty() : Optional.of(id);
        }
        if (path.startsWith(EXPORT_PREFIX) && path.endsWith(DOWNLOAD_SUFFIX)) {
            String id = path.substring(EXPORT_PREFIX.length(), path.length() - DOWNLOAD_SUFFIX.length());
            return id.isEmpty() || id.contains("/") ? Optional.empty() : Optional.of(id);
        }
        return Optional.empty();
    }

    /** 이 경로가 결과 받기인가. */
    public static boolean isDownload(String path) {
        return path.startsWith(EXPORT_PREFIX) && path.endsWith(DOWNLOAD_SUFFIX);
    }
}
