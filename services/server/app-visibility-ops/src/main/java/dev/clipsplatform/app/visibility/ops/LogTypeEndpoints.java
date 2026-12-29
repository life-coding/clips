package dev.clipsplatform.app.visibility.ops;

// 로그 유형 등록 (log-onboarding.yaml, 작업 H11): log-types·draft·versions·activations, mapping-preview, suggestion,
// sample-suggestion(붙여넣은 샘플, 작업 J44), ocsf/classes. 후보(candidates*)는 CandidateEndpoints다. 저장·검증·변환은 data-ingest-config(LogTypes·mapping 패키지)가
// 하고, 여기서는 JSON 모양(400·413), 응답, 감사를 맡는다. 감사는 변경과 같은 트랜잭션의 아웃박스다(ChangeAudit, P5 틀 —
// access.md §4.4.2 "수신 설정: 리스너·로그 유형·매핑 변경과 적용", 동작 ingest:config:write, 대상 종류 log_type, 전후). 감사를 못
// 쓰면 변경이 되돌아가고 OpsApi가 503으로 바꾼다(AC-N10·AC-D13). 상태 흐름은 J5 목 서버(web/mock-server/src/onboarding)와 같다.

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.app.visibility.search.ProblemItem;
import dev.clipsplatform.data.ingestconfig.ConfigRejection;
import dev.clipsplatform.data.ingestconfig.IngestConfig;
import dev.clipsplatform.data.ingestconfig.LogTypes;
import dev.clipsplatform.data.ingestconfig.mapping.LogSamples;
import dev.clipsplatform.data.ingestconfig.mapping.MappingDocument;
import dev.clipsplatform.data.ingestconfig.mapping.MappingPreview;
import dev.clipsplatform.data.ingestconfig.mapping.MappingSuggester;
import dev.clipsplatform.data.ingestconfig.mapping.PastedSamples;
import dev.clipsplatform.data.ingestconfig.mapping.SuggestEngine;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Pattern;

/** 로그 유형 등록 엔드포인트. 스레드 안전하다. */
final class LogTypeEndpoints {

    static final String BASE = "/api/v1/ingest";
    static final String LOG_TYPES = BASE + "/log-types";
    static final String PREVIEW = BASE + "/mapping-preview";
    static final String SUGGESTION = BASE + "/suggestion";
    static final String SAMPLE_SUGGESTION = BASE + "/sample-suggestion";
    static final String OCSF_CLASSES = BASE + "/ocsf/classes";

    /** spec "상한": 매핑 저장·제안·미리보기 요청 본문 1 MiB. */
    static final int MAX_BODY_BYTES = 1 << 20;

    /** spec LogTypeId·CandidateId. */
    private static final Pattern LOG_TYPE_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$");
    private static final Pattern CANDIDATE_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    /** spec LogFormat·ListenerRef.protocol·PastedSampleRequest.csv_header. */
    private static final Set<String> FORMATS = Set.of("cef", "leef", "json", "csv", "kv", "unknown");
    private static final Set<String> PROTOCOLS = Set.of("udp", "tcp", "tls", "http");
    private static final Set<String> HEADER_MODES = Set.of("auto", "first_line", "none");
    /** spec PastedSampleRequest.text.maxLength(글자). 바이트 상한(256 KiB)은 따로 413으로 본다. */
    private static final int MAX_PASTE_CHARS = 262_144;

    private final LogTypes logTypes;
    private final MappingPreview preview;
    private final MappingSuggester suggester;
    private final ChangeAudit audit;
    private final Clock clock;

    LogTypeEndpoints(IngestConfig config, ChangeAudit audit, Clock clock) {
        this.logTypes = config.logTypes();
        this.preview = new MappingPreview(logTypes.content());
        // 제안 엔진은 하나다(LO-R7·LO-D18). 시작할 때 한 번 띄우고 두 제안 경로가 함께 쓴다.
        this.suggester = new MappingSuggester(logTypes.content(), SuggestEngine.load());
        this.audit = audit;
        this.clock = clock;
    }

    static boolean handles(String path) {
        return path.equals(LOG_TYPES) || path.startsWith(LOG_TYPES + "/") || PREVIEW.equals(path)
                || SUGGESTION.equals(path) || SAMPLE_SUGGESTION.equals(path) || OCSF_CLASSES.equals(path);
    }

    Optional<ApiResponse> route(ApiRequest request, Caller caller) {
        String path = request.path();
        String method = request.method();
        if (OCSF_CLASSES.equals(path)) {
            return "GET".equals(method) ? Optional.of(json(logTypes.content().catalogJson(), caller)) : Optional.empty();
        }
        if (PREVIEW.equals(path)) {
            return "POST".equals(method) ? Optional.of(preview(request, caller)) : Optional.empty();
        }
        if (SUGGESTION.equals(path)) {
            return "POST".equals(method) ? Optional.of(suggest(request, caller)) : Optional.empty();
        }
        if (SAMPLE_SUGGESTION.equals(path)) {
            return "POST".equals(method) ? Optional.of(suggestPasted(request, caller)) : Optional.empty();
        }
        if (LOG_TYPES.equals(path)) {
            return switch (method) {
                case "GET" -> Optional.of(list(request, caller));
                case "POST" -> Optional.of(create(request, caller));
                default -> Optional.empty();
            };
        }
        String[] parts = path.substring(LOG_TYPES.length() + 1).split("/", -1);
        String id = parts[0];
        if (!LOG_TYPE_ID.matcher(id).matches()) {
            return Optional.of(notFound(caller));
        }
        if (parts.length == 1 && "GET".equals(method)) {
            return Optional.of(logTypes.detail(id).map(d -> json(d, caller)).orElseGet(() -> notFound(caller)));
        }
        if (parts.length == 2 && "draft".equals(parts[1])) {
            return switch (method) {
                case "PUT" -> Optional.of(saveDraft(id, request, caller));
                case "DELETE" -> Optional.of(discardDraft(id, caller));
                default -> Optional.empty();
            };
        }
        if (parts.length == 2 && "versions".equals(parts[1]) && "GET".equals(method)) {
            return Optional.of(logTypes.versions(id).map(v -> json(v, caller)).orElseGet(() -> notFound(caller)));
        }
        if (parts.length == 3 && "versions".equals(parts[1]) && "GET".equals(method)) {
            OptionalInt version = positive(parts[2]);
            return Optional.of(version.isEmpty() ? notFound(caller) : logTypes.version(id, version.getAsInt())
                    .map(v -> json(v, caller)).orElseGet(() -> notFound(caller)));
        }
        if (parts.length == 2 && "activations".equals(parts[1])) {
            return switch (method) {
                case "GET" -> Optional.of(logTypes.activations(id).map(a -> json(a, caller))
                        .orElseGet(() -> notFound(caller)));
                case "POST" -> Optional.of(activate(id, request, caller));
                default -> Optional.empty();
            };
        }
        return Optional.empty();
    }

    private ApiResponse list(ApiRequest request, Caller caller) {
        List<String> problems = new ArrayList<>();
        int limit = Parameters.limit(request, problems);
        Optional<Integer> offset = Parameters.offsetCursor(request, problems);
        Optional<String> origin = request.queryParameter("origin");
        if (origin.filter(o -> !"builtin".equals(o) && !"custom".equals(o)).isPresent()) {
            problems.add("origin");
        }
        Optional<String> text = Parameters.text(request, "q", 0, 128, problems).filter(q -> !q.isEmpty());
        if (!problems.isEmpty()) {
            return Parameters.badRequest(problems, caller.requestId());
        }
        List<JsonObject> all = logTypes.list(origin, text);
        int from = Math.min(offset.orElse(0), all.size());
        int to = Math.min(from + limit, all.size());
        Optional<String> next = to < all.size() ? Optional.of(Parameters.encodeOffset(to)) : Optional.empty();
        return json(JsonObject.builder().put("log_types", new JsonArray(new ArrayList<>(all.subList(from, to))))
                .put("page", Parameters.page(next)).build(), caller);
    }

    private ApiResponse create(ApiRequest request, Caller caller) {
        BodyReader.Parsed parsed = BodyReader.parse(request.body(), false, caller.requestId(), MAX_BODY_BYTES);
        if (parsed.rejected().isPresent()) {
            return parsed.rejected().get();
        }
        BodyReader body = parsed.reader().orElseThrow()
                .closed(Set.of("display_name", "candidate_id", "mapping", "samples", "comment"));
        Optional<String> name = body.text("display_name", 1, 128, Optional.empty(), true).map(String::strip)
                .filter(n -> !n.isEmpty());
        Optional<String> candidate = body.text("candidate_id", 1, 64, Optional.of(CANDIDATE_ID), false);
        Optional<String> comment = body.text("comment", 0, 512, Optional.empty(), false);
        Optional<ApiResponse> rejected = body.rejection(caller.requestId());
        if (rejected.isPresent()) {
            return rejected.get();
        }
        if (name.isEmpty()) {
            return badRequest("/display_name", "앞뒤 공백을 뺀 1~128자", caller);
        }
        Documents docs = documents(body, LogSamples.MAX_DRAFT_SAMPLES, 0, caller);
        if (docs.rejected().isPresent()) {
            return docs.rejected().get();
        }
        try {
            JsonObject created = audit.change(who(caller), JsonObject.class,
                    detail -> Optional.of(entry("ingest.log-type.create", idOf(detail), displayName(detail), Optional.empty(),
                            Optional.of(withoutSamples(detail)))),
                    () -> logTypes.create(name.get(), candidate, docs.mapping().orElseThrow(), docs.samples(), comment,
                            caller.actor()));
            String id = idOf(created);
            Map<String, String> headers = OpsProblems.requestIdHeader(caller.requestId());
            headers.put("Location", LOG_TYPES + "/" + id);
            return new ApiResponse(201, ApiResponse.JSON, headers, created.toJson());
        } catch (ConfigRejection e) {
            return ConfigProblems.of(e, caller.requestId());
        }
    }

    private ApiResponse saveDraft(String id, ApiRequest request, Caller caller) {
        BodyReader.Parsed parsed = BodyReader.parse(request.body(), false, caller.requestId(), MAX_BODY_BYTES);
        if (parsed.rejected().isPresent()) {
            return parsed.rejected().get();
        }
        BodyReader body = parsed.reader().orElseThrow()
                .closed(Set.of("base_revision", "based_on_version", "mapping", "samples", "comment"));
        if (!body.present("base_revision")) {
            return badRequest("/base_revision", "필수 칸이다(초안이 없으면 null)", caller);
        }
        Optional<Long> base = body.integer("base_revision", 1, Integer.MAX_VALUE, false);
        Optional<Long> basedOn = body.integer("based_on_version", 1, Integer.MAX_VALUE, false);
        Optional<String> comment = body.text("comment", 0, 512, Optional.empty(), false);
        Optional<ApiResponse> rejected = body.rejection(caller.requestId());
        if (rejected.isPresent()) {
            return rejected.get();
        }
        Documents docs = documents(body, LogSamples.MAX_DRAFT_SAMPLES, 0, caller);
        if (docs.rejected().isPresent()) {
            return docs.rejected().get();
        }
        try {
            // 전: 지금 초안(없으면 활성판). 트랜잭션 밖에서 읽지만, 초안이 있으면 base_revision 검사(409)가 그 사이 바뀐 초안을
            // 막으므로 저장이 성공했다면 이 값이 바로 앞 판이다.
            Optional<JsonObject> current = logTypes.detail(id);
            Optional<Json> before = current.flatMap(LogTypeEndpoints::editedVersion).map(LogTypeEndpoints::withoutSamples);
            Optional<String> displayName = current.flatMap(LogTypeEndpoints::displayName);
            JsonObject saved = audit.change(who(caller), JsonObject.class,
                    version -> Optional.of(entry("ingest.log-type.draft.save", id, displayName, before,
                            Optional.of(withoutSamples(version)))),
                    () -> logTypes.saveDraft(id, base.map(Long::intValue), basedOn.map(Long::intValue),
                            docs.mapping().orElseThrow(), docs.samples(), comment, caller.actor()));
            return json(saved, caller);
        } catch (ConfigRejection e) {
            return ConfigProblems.of(e, caller.requestId());
        }
    }

    private ApiResponse discardDraft(String id, Caller caller) {
        try {
            // 버리기는 멱등이다 — 초안이 없었으면 바뀐 것이 없어 감사하지 않는다.
            Optional<JsonObject> current = logTypes.detail(id);
            Optional<Json> draft = current.flatMap(d -> d.find("draft")).filter(JsonObject.class::isInstance)
                    .map(v -> withoutSamples((JsonObject) v));
            Optional<String> displayName = current.flatMap(LogTypeEndpoints::displayName);
            audit.change(who(caller), Boolean.class,
                    done -> draft.map(before -> entry("ingest.log-type.draft.discard", id, displayName, Optional.of(before),
                            Optional.empty())),
                    () -> {
                        logTypes.discardDraft(id);
                        return Boolean.TRUE;
                    });
            return new ApiResponse(204, ApiResponse.JSON, OpsProblems.requestIdHeader(caller.requestId()), "");
        } catch (ConfigRejection e) {
            return ConfigProblems.of(e, caller.requestId());
        }
    }

    private ApiResponse activate(String id, ApiRequest request, Caller caller) {
        BodyReader.Parsed parsed = BodyReader.parse(request.body(), false, caller.requestId());
        if (parsed.rejected().isPresent()) {
            return parsed.rejected().get();
        }
        BodyReader body = parsed.reader().orElseThrow().closed(Set.of("version", "comment", "attach"));
        Optional<Long> version = body.integer("version", 1, Integer.MAX_VALUE, true);
        Optional<String> comment = body.text("comment", 0, 512, Optional.empty(), false);
        Optional<LogTypes.Attach> attach = attach(body);
        Optional<ApiResponse> rejected = body.rejection(caller.requestId());
        if (rejected.isPresent()) {
            return rejected.get();
        }
        try {
            Optional<String> displayName = logTypes.detail(id).flatMap(LogTypeEndpoints::displayName);
            JsonObject activation = audit.change(who(caller), JsonObject.class,
                    row -> Optional.of(entry("ingest.log-type.activate", id, displayName,
                            Optional.of(activeVersion(row.find("previous_version"))), Optional.of(row))),
                    () -> logTypes.activate(id, version.orElseThrow().intValue(), comment, attach, caller.tenantId(),
                            caller.actor()));
            return new ApiResponse(202, ApiResponse.JSON, OpsProblems.requestIdHeader(caller.requestId()),
                    activation.toJson());
        } catch (ConfigRejection e) {
            return ConfigProblems.of(e, caller.requestId());
        }
    }

    /**
     * spec LogTypeAttach(S33): {@code scope}에 맞는 칸만 — 빠지거나 남으면 400. 생략하면 붙이지 않는다(IC-D41).
     */
    private static Optional<LogTypes.Attach> attach(BodyReader body) {
        if (!body.has("attach")) {
            return Optional.empty();
        }
        BodyReader attach = body.child("attach").closed(Set.of("scope", "device_type_code", "device_id"));
        Optional<String> scope = attach.oneOf("scope", Set.of("device_type", "device", "none"), true);
        Optional<Long> code = attach.integer("device_type_code", 1, 4_294_967_295L, false);
        Optional<Long> device = attach.integer("device_id", 1, 9_007_199_254_740_991L, false);
        if (scope.isEmpty()) {
            return Optional.empty();
        }
        LogTypes.Attach.Scope kind = switch (scope.get()) {
            case "device_type" -> LogTypes.Attach.Scope.DEVICE_TYPE;
            case "device" -> LogTypes.Attach.Scope.DEVICE;
            default -> LogTypes.Attach.Scope.NONE;
        };
        boolean typeOk = (kind == LogTypes.Attach.Scope.DEVICE_TYPE) == code.isPresent();
        boolean deviceOk = (kind == LogTypes.Attach.Scope.DEVICE) == device.isPresent();
        if (!typeOk || !deviceOk) {
            // spec: 필요한 칸이 없거나 남는 칸이 있으면 400. 위치를 남기려고 필수 칸 검사를 한 번 더 부른다.
            attach.text(typeOk ? "device_id" : "device_type_code", 1, 1, Optional.empty(), true);
            return Optional.empty();
        }
        return Optional.of(new LogTypes.Attach(kind, code, device));
    }

    private ApiResponse preview(ApiRequest request, Caller caller) {
        BodyReader.Parsed parsed = BodyReader.parse(request.body(), false, caller.requestId(), MAX_BODY_BYTES);
        if (parsed.rejected().isPresent()) {
            return parsed.rejected().get();
        }
        BodyReader body = parsed.reader().orElseThrow().closed(Set.of("mapping", "samples"));
        Optional<ApiResponse> rejected = body.rejection(caller.requestId());
        if (rejected.isPresent()) {
            return rejected.get();
        }
        Documents docs = documents(body, LogSamples.MAX_PREVIEW_SAMPLES, 1, caller);
        if (docs.rejected().isPresent()) {
            return docs.rejected().get();
        }
        return json(preview.run(docs.mapping().orElseThrow(), docs.samples(), clock.instant()), caller);
    }

    private ApiResponse suggest(ApiRequest request, Caller caller) {
        BodyReader.Parsed parsed = BodyReader.parse(request.body(), false, caller.requestId(), MAX_BODY_BYTES);
        if (parsed.rejected().isPresent()) {
            return parsed.rejected().get();
        }
        BodyReader body = parsed.reader().orElseThrow().closed(Set.of("candidate_id", "samples", "class_uid"));
        Optional<String> candidate = body.text("candidate_id", 1, 64, Optional.of(CANDIDATE_ID), false);
        Optional<Long> classUid = body.integer("class_uid", 0, Integer.MAX_VALUE, false);
        Optional<ApiResponse> rejected = body.rejection(caller.requestId());
        if (rejected.isPresent()) {
            return rejected.get();
        }
        if (classUid.isPresent() && logTypes.content().ocsfClass(classUid.get()).isEmpty()) {
            return badRequest("/class_uid", "카탈로그에 없는 class다", caller);
        }
        try {
            List<LogSamples.Sample> samples = LogSamples.read(body.raw("samples"), "/samples", 1,
                    LogSamples.MAX_SUGGEST_SAMPLES);
            return json(suggester.suggest(candidate, samples, classUid), caller);
        } catch (LogSamples.InvalidSamples e) {
            return badRequest(e.pointer(), e.getMessage(), caller);
        }
    }

    /**
     * 붙여넣은 샘플 글 → 줄·칸 분할 + 제안(spec suggestFromPastedSample). 상태를 바꾸지 않고 글을 남기지 않는다 —
     * 감사 대상이 아니다(suggestion과 같다). 글은 적대적 입력이다: 바이트 상한(256 KiB, 413)을 여기서, 줄 수·줄 길이 상한을
     * {@link PastedSamples}에서 본다.
     */
    private ApiResponse suggestPasted(ApiRequest request, Caller caller) {
        BodyReader.Parsed parsed = BodyReader.parse(request.body(), false, caller.requestId(), MAX_BODY_BYTES);
        if (parsed.rejected().isPresent()) {
            return parsed.rejected().get();
        }
        BodyReader body = parsed.reader().orElseThrow()
                .closed(Set.of("text", "listener", "log_name", "format", "csv_header", "class_uid"));
        Optional<String> text = body.text("text", 1, MAX_PASTE_CHARS, Optional.empty(), true);
        BodyReader listener = body.child("listener").closed(Set.of("protocol", "port"));
        Optional<String> protocol = listener.oneOf("protocol", PROTOCOLS, true);
        Optional<Long> port = listener.integer("port", 1, 65_535, true);
        Optional<String> logName = body.text("log_name", 0, 128, Optional.empty(), false).filter(v -> !v.isBlank());
        Optional<String> format = body.oneOf("format", FORMATS, false);
        String headerMode = body.oneOf("csv_header", HEADER_MODES, false).orElse("auto");
        Optional<Long> classUid = body.integer("class_uid", 0, Integer.MAX_VALUE, false);
        Optional<ApiResponse> rejected = body.rejection(caller.requestId());
        if (rejected.isPresent()) {
            return rejected.get();
        }
        byte[] utf8 = text.orElseThrow().getBytes(StandardCharsets.UTF_8);
        if (utf8.length > PastedSamples.MAX_TEXT_BYTES) {
            return OpsProblems.problem(OpsProblems.PAYLOAD_TOO_LARGE,
                    "붙여넣은 글 상한은 UTF-8 " + PastedSamples.MAX_TEXT_BYTES + "바이트다", caller.requestId());
        }
        if (classUid.isPresent() && logTypes.content().ocsfClass(classUid.get()).isEmpty()) {
            return badRequest("/class_uid", "카탈로그에 없는 class다", caller);
        }
        PastedSamples.Split split = PastedSamples.split(utf8, protocol.orElseThrow(), port.orElseThrow(),
                clock.instant(), format, PastedSamples.HeaderMode.ofWire(headerMode).orElseThrow());
        if (split.samples().isEmpty()) {
            return badRequest("/text", "샘플로 쓸 줄이 없다(빈 줄과 칸 이름 줄만 있다)", caller);
        }
        JsonObject out = JsonObject.builder()
                .put("split", split.json())
                .put("samples", LogSamples.toJson(split.samples()))
                .put("suggestion", suggester.suggestPasted(split, logName, classUid))
                .build();
        return json(out, caller);
    }

    /**
     * 본문의 {@code mapping}·{@code samples}.
     *
     * @param mapping 읽은 문서
     * @param samples 샘플
     * @param rejected 읽지 못했을 때 응답(400·413)
     */
    private record Documents(Optional<MappingDocument> mapping, List<LogSamples.Sample> samples,
            Optional<ApiResponse> rejected) {

        static Documents reject(ApiResponse response) {
            return new Documents(Optional.empty(), List.of(), Optional.of(response));
        }
    }

    /**
     * 매핑 문서와 샘플을 읽는다. 초안 샘플이 상한(20건·64 KiB)을 넘으면 413이다(spec).
     *
     * @param maxSamples 샘플 건수 상한(초안 20, 미리보기 200)
     * @param minSamples 샘플 건수 하한
     */
    private Documents documents(BodyReader body, int maxSamples, int minSamples, Caller caller) {
        MappingDocument mapping;
        try {
            mapping = MappingDocument.read(body.raw("mapping").orElse(Json.ofNull()), "/mapping");
        } catch (MappingDocument.ShapeException e) {
            List<ProblemItem> items = new ArrayList<>();
            e.problems().forEach(p -> items.add(ProblemItem.ofPointer(p.pointer(), p.reason())));
            return Documents.reject(OpsProblems.problem(OpsProblems.BAD_REQUEST, "매핑 문서 모양이 명세와 다르다",
                    caller.requestId(), items));
        }
        List<LogSamples.Sample> samples;
        try {
            // 초안 샘플은 건수 상한을 넘어도 모양은 먼저 본다 — 넘음은 413으로 따로 알린다(spec DraftSave).
            boolean draft = maxSamples == LogSamples.MAX_DRAFT_SAMPLES;
            samples = LogSamples.read(body.raw("samples"), "/samples", minSamples,
                    draft ? LogSamples.MAX_PREVIEW_SAMPLES : maxSamples);
            if (draft && LogSamples.overDraftLimit(samples)) {
                return Documents.reject(OpsProblems.problem(OpsProblems.PAYLOAD_TOO_LARGE,
                        "초안에 저장하는 샘플은 " + LogSamples.MAX_DRAFT_SAMPLES + "건, 원본 합계 "
                                + LogSamples.MAX_DRAFT_RAW_BYTES + "바이트까지다", caller.requestId()));
            }
        } catch (LogSamples.InvalidSamples e) {
            return Documents.reject(badRequest(e.pointer(), e.getMessage(), caller));
        }
        return new Documents(Optional.of(mapping), samples, Optional.empty());
    }

    private static ChangeAudit.Who who(Caller caller) {
        return caller.who();
    }

    /** 로그 유형 감사 한 건. 동작은 계약의 x-permission(ingest:config:write), 대상 종류는 log_type(장비 유형 device_type과 같은 꼴). */
    private static ChangeAudit.Entry entry(String legacy, String id, Optional<String> name, Optional<Json> before,
            Optional<Json> after) {
        return new ChangeAudit.Entry(ChangeAudit.INGEST_WRITE, "log_type", id, name, before, after, legacy);
    }

    /** {@code LogTypeDetail.log_type.id}. */
    private static String idOf(JsonObject detail) {
        return ((dev.clipsplatform.data.query.json.JsonString) ((JsonObject) detail.find("log_type").orElseThrow())
                .find("id").orElseThrow()).value();
    }

    /** {@code LogTypeDetail.log_type.display_name}. */
    private static Optional<String> displayName(JsonObject detail) {
        return detail.find("log_type").filter(JsonObject.class::isInstance)
                .flatMap(t -> ((JsonObject) t).find("display_name"))
                .filter(dev.clipsplatform.data.query.json.JsonString.class::isInstance)
                .map(v -> ((dev.clipsplatform.data.query.json.JsonString) v).value());
    }

    /** 초안 저장의 "전": 지금 초안, 없으면 활성판(초안은 활성판에서 시작한다). 둘 다 없으면 빈 값. */
    private static Optional<JsonObject> editedVersion(JsonObject detail) {
        return detail.find("draft").filter(JsonObject.class::isInstance).map(JsonObject.class::cast)
                .or(() -> detail.find("active").filter(JsonObject.class::isInstance).map(JsonObject.class::cast));
    }

    /** 적용의 "전": 앞 활성 버전({@code Activation.previous_version}, 없으면 null). */
    private static Json activeVersion(Optional<Json> previous) {
        return JsonObject.builder().put("active_version", previous.orElse(Json.ofNull())).build();
    }

    /** 감사에는 원본 로그(샘플)를 넣지 않는다(IC-N13과 같은 이유 — 원본에 개인정보가 있을 수 있다). */
    private static Json withoutSamples(JsonObject value) {
        Map<String, Json> members = new java.util.LinkedHashMap<>(value.members());
        if (members.containsKey("samples")) {
            members.put("samples", Json.of("(" + ((JsonArray) members.get("samples")).size() + "건, 감사에 담지 않는다)"));
        }
        for (String nested : List.of("active", "draft")) {
            if (members.get(nested) instanceof JsonObject version) {
                members.put(nested, withoutSamples(version));
            }
        }
        return new JsonObject(members);
    }

    private static OptionalInt positive(String text) {
        if (text.isEmpty() || text.length() > 9 || !text.chars().allMatch(Character::isDigit)) {
            return OptionalInt.empty();
        }
        int value = Integer.parseInt(text);
        return value >= 1 ? OptionalInt.of(value) : OptionalInt.empty();
    }

    private static ApiResponse json(JsonObject body, Caller caller) {
        return OpsProblems.json(200, body.toJson(), caller.requestId());
    }

    private static ApiResponse badRequest(String pointer, String reason, Caller caller) {
        return OpsProblems.problem(OpsProblems.BAD_REQUEST, "요청 본문이 명세와 다르다", caller.requestId(),
                List.of(ProblemItem.ofPointer(pointer, reason)));
    }

    private static ApiResponse notFound(Caller caller) {
        return OpsProblems.problem(OpsProblems.NOT_FOUND, "그런 로그 유형이 없다", caller.requestId());
    }
}
