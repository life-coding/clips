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
            "default_log_type_id");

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
        Optional<Long> code = code(path.substring(PREFIX.length() + 1));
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

    private ApiResponse retire(long code, Caller caller) {
        try {
            audit.change(who(caller), ChangeAudit.OPTIONAL, removed -> removed
                    .filter(DeviceType.class::isInstance).map(DeviceType.class::cast)
                    .map(before -> entry("ingest.device-type.retire", code, Optional.of(ConfigJson.deviceType(before)),
                            Optional.empty())),
                    () -> config.deviceTypes().retire(code, caller.actor()));
            return new ApiResponse(204, ApiResponse.JSON, OpsProblems.requestIdHeader(caller.requestId()), "");
        } catch (ConfigRejection e) {
            return ConfigProblems.of(e, caller.requestId());
        }
    }

    private static ChangeAudit.Who who(Caller caller) {
        return new ChangeAudit.Who(caller.tenantId(), caller.actor(), caller.requestId());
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
        Optional<ApiResponse> rejected = body.rejection(requestId);
        if (rejected.isPresent()) {
            return new Parsed(Optional.empty(), rejected);
        }
        return new Parsed(Optional.of(new DeviceTypeSpec(name.orElseThrow(), displayName.orElseThrow(), ocsf,
                logType)), Optional.empty());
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
