package dev.clipsplatform.app.visibility.ops;

// /api/v1/device-types* (spec/openapi/device-registry.yaml): 내장(읽기만) + 사용자 정의(1000+) 장비 유형.

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.data.ingestconfig.ConfigRejection;
import dev.clipsplatform.data.ingestconfig.DeviceType;
import dev.clipsplatform.data.ingestconfig.DeviceTypeSpec;
import dev.clipsplatform.data.ingestconfig.DeviceTypes;
import dev.clipsplatform.data.ingestconfig.IngestConfig;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 장비 유형 엔드포인트. 스레드 안전하다. */
final class DeviceTypeEndpoints {

    static final String PREFIX = "/api/v1/device-types";

    private static final Set<String> FIELDS = Set.of("name", "display_name", "ocsf_device_type_id",
            "default_log_type_id", "log_type_ids");

    /** spec DeviceTypeLogTypes.log_type_ids. 상한(32)은 도메인이 422로 낸다 — 여기서는 터무니없는 크기만 400으로 막는다. */
    private static final int MAX_LOG_TYPE_IDS = 256;

    private final IngestConfig config;
    private final ChangeAudit audit;

    DeviceTypeEndpoints(IngestConfig config, ChangeAudit audit) {
        this.config = config;
        this.audit = audit;
    }

    static boolean handles(String path) {
        return path.equals(PREFIX) || path.startsWith(PREFIX + "/");
    }

    Optional<ApiResponse> route(ApiRequest request, Caller caller) {
        String path = request.path();
        String method = request.method();
        if (PREFIX.equals(path)) {
            return switch (method) {
                case "GET" -> Optional.of(list(request, caller));
                case "POST" -> Optional.of(create(request, caller));
                default -> Optional.empty();
            };
        }
        String rest = path.substring(PREFIX.length() + 1);
        if (rest.endsWith("/log-types")) {
            Optional<Long> owner = code(rest.substring(0, rest.length() - "/log-types".length()));
            if (owner.isEmpty()) {
                return Optional.of(OpsProblems.problem(OpsProblems.NOT_FOUND, "그런 장비 유형이 없다", caller.requestId()));
            }
            return "PUT".equals(method) ? Optional.of(putLogTypes(owner.get(), request, caller)) : Optional.empty();
        }
        Optional<Long> code = code(rest);
        if (code.isEmpty()) {
            return Optional.of(OpsProblems.problem(OpsProblems.NOT_FOUND, "그런 장비 유형이 없다", caller.requestId()));
        }
        return switch (method) {
            case "GET" -> Optional.of(config.deviceTypes().get(code.get())
                    .map(type -> OpsProblems.json(200, ConfigJson.deviceType(type).toJson(), caller.requestId()))
                    .orElseGet(() -> OpsProblems.problem(OpsProblems.NOT_FOUND, "그런 장비 유형이 없다",
                            caller.requestId())));
            case "PUT" -> Optional.of(update(code.get(), request, caller));
            case "DELETE" -> Optional.of(retire(code.get(), caller));
            default -> Optional.empty();
        };
    }

    private ApiResponse list(ApiRequest request, Caller caller) {
        List<String> problems = new ArrayList<>();
        boolean includeRetired = Parameters.bool(request, "include_retired", problems).orElse(false);
        Optional<String> origin = request.queryParameter("origin");
        if (origin.filter(value -> !"builtin".equals(value) && !"custom".equals(value)).isPresent()) {
            problems.add("origin");
        }
        if (!problems.isEmpty()) {
            return Parameters.badRequest(problems, caller.requestId());
        }
        List<Json> types = new ArrayList<>();
        config.deviceTypes().list(origin.map("builtin"::equals), includeRetired)
                .forEach(type -> types.add(ConfigJson.deviceType(type)));
        return OpsProblems.json(200, JsonObject.builder().put("device_types", new JsonArray(types)).build().toJson(),
                caller.requestId());
    }

    private ApiResponse create(ApiRequest request, Caller caller) {
        Parsed parsed = spec(request, caller.requestId());
        if (parsed.rejected().isPresent()) {
            return parsed.rejected().get();
        }
        try {
            DeviceType created = audit.change(who(caller), DeviceType.class,
                    type -> Optional.of(entry("ingest.device-type.create", type.code(), Optional.empty(),
                            Optional.of(ConfigJson.deviceType(type)))),
                    () -> config.deviceTypes().create(parsed.spec().orElseThrow(), caller.actor()));
            JsonObject body = ConfigJson.deviceType(created);
            Map<String, String> headers = OpsProblems.requestIdHeader(caller.requestId());
            headers.put("Location", PREFIX + "/" + created.code());
            return new ApiResponse(201, ApiResponse.JSON, headers, body.toJson());
        } catch (ConfigRejection e) {
            return ConfigProblems.of(e, caller.requestId());
        }
    }

    private ApiResponse update(long code, ApiRequest request, Caller caller) {
        Parsed parsed = spec(request, caller.requestId());
        if (parsed.rejected().isPresent()) {
            return parsed.rejected().get();
        }
        try {
            DeviceTypes.Change change = audit.change(who(caller), DeviceTypes.Change.class,
                    result -> Optional.of(entry("ingest.device-type.update", code,
                            Optional.of(ConfigJson.deviceType(result.before())),
                            Optional.of(ConfigJson.deviceType(result.after())))),
                    () -> config.deviceTypes().update(code, parsed.spec().orElseThrow(), caller.actor()));
            JsonObject after = ConfigJson.deviceType(change.after());
            return OpsProblems.json(200, after.toJson(), caller.requestId());
        } catch (ConfigRejection e) {
            return ConfigProblems.of(e, caller.requestId());
        }
    }

    /** spec putDeviceTypeLogTypes(S33): 붙인 사용자 유형 목록을 통째로 바꾼다. 감사에 전후 목록(장비 유형 응답의 log_types)을 남긴다. */
    private ApiResponse putLogTypes(long code, ApiRequest request, Caller caller) {
        BodyReader.Parsed parsed = BodyReader.parse(request.body(), false, caller.requestId());
        if (parsed.rejected().isPresent()) {
            return parsed.rejected().get();
        }
        BodyReader body = parsed.reader().orElseThrow().closed(Set.of("log_type_ids"));
        if (!body.has("log_type_ids")) {
            body.text("log_type_ids", 1, 1, Optional.empty(), true);
        }
        List<String> ids = body.strings("log_type_ids", MAX_LOG_TYPE_IDS, 64);
        Optional<ApiResponse> rejected = body.rejection(caller.requestId());
        if (rejected.isPresent()) {
            return rejected.get();
        }
        if (ids.stream().distinct().count() != ids.size()) {
            return Parameters.badRequest(List.of("log_type_ids"), caller.requestId());
        }
        try {
            DeviceTypes.Change change = audit.change(who(caller), DeviceTypes.Change.class,
                    result -> result.before().equals(result.after()) ? Optional.empty()
                            : Optional.of(entry("ingest.device-type.log-types", code,
                                    Optional.of(ConfigJson.deviceType(result.before())),
                                    Optional.of(ConfigJson.deviceType(result.after())))),
                    () -> config.deviceTypes().putLogTypes(code, ids, caller.actor()));
            return OpsProblems.json(200, ConfigJson.deviceType(change.after()).toJson(), caller.requestId());
        } catch (ConfigRejection e) {
            return ConfigProblems.of(e, caller.requestId());
        }
    }

    private ApiResponse retire(long code, Caller caller) {
        try {
            audit.changeOptional(who(caller), DeviceType.class, before -> entry("ingest.device-type.retire", code,
                    Optional.of(ConfigJson.deviceType(before)), Optional.empty()),
                    () -> config.deviceTypes().retire(code, caller.actor()));
            return new ApiResponse(204, ApiResponse.JSON, OpsProblems.requestIdHeader(caller.requestId()), "");
        } catch (ConfigRejection e) {
            return ConfigProblems.of(e, caller.requestId());
        }
    }

    private static ChangeAudit.Who who(Caller caller) {
        return caller.who();
    }

    private static ChangeAudit.Entry entry(String legacy, long code, Optional<Json> before, Optional<Json> after) {
        return new ChangeAudit.Entry(ChangeAudit.INGEST_WRITE, "device_type", Long.toString(code),
                ChangeAudit.nameOf(after.isPresent() ? after : before), before, after, legacy);
    }

    private static Parsed spec(ApiRequest request, String requestId) {
        BodyReader.Parsed parsed = BodyReader.parse(request.body(), false, requestId);
        if (parsed.rejected().isPresent()) {
            return new Parsed(Optional.empty(), parsed.rejected());
        }
        BodyReader body = parsed.reader().orElseThrow().closed(FIELDS);
        Optional<String> name = body.text("name", 2, 32, Optional.empty(), true);
        Optional<String> displayName = body.text("display_name", 1, 32, Optional.empty(), true);
        Optional<Long> ocsf = body.integer("ocsf_device_type_id", 0, Integer.MAX_VALUE, false);
        Optional<String> logType = body.text("default_log_type_id", 1, 64, Optional.empty(), false);
        // S33: log_type_ids null = 빈 목록, 생략 = 그대로(수정)·빈 목록(등록). 옛 칸과 함께 오면 400(spec DeviceTypeSpec).
        Optional<List<String>> ids = body.present("log_type_ids")
                ? Optional.of(body.strings("log_type_ids", MAX_LOG_TYPE_IDS, 64)) : Optional.empty();
        Optional<ApiResponse> rejected = body.rejection(requestId);
        if (rejected.isPresent()) {
            return new Parsed(Optional.empty(), rejected);
        }
        if (logType.isPresent() && ids.isPresent()) {
            return new Parsed(Optional.empty(), Optional.of(Parameters.badRequest(List.of("default_log_type_id"),
                    requestId)));
        }
        if (ids.filter(list -> list.stream().distinct().count() != list.size()).isPresent()) {
            return new Parsed(Optional.empty(), Optional.of(Parameters.badRequest(List.of("log_type_ids"), requestId)));
        }
        return new Parsed(Optional.of(new DeviceTypeSpec(name.orElseThrow(), displayName.orElseThrow(), ocsf,
                logType, ids)), Optional.empty());
    }

    private record Parsed(Optional<DeviceTypeSpec> spec, Optional<ApiResponse> rejected) {
    }

    private static Optional<Long> code(String text) {
        if (text.isEmpty() || text.length() > 10 || !text.chars().allMatch(Character::isDigit)) {
            return Optional.empty();
        }
        long code = Long.parseLong(text);
        return code >= 1 && code <= 4_294_967_295L ? Optional.of(code) : Optional.empty();
    }
}
