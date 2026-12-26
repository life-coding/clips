package dev.clipsplatform.app.visibility.ops;

// 프로세스가 내준 ProcessMetrics(JSON)를 명세의 모양으로 거른다. 출처: spec/openapi/ops-metrics.yaml components.schemas.
//
// 왜 그대로 옮기지 않는가:
//  1. server가 내보내는 PipelineSnapshot은 모든 묶음이 additionalProperties: false다. 프로세스가 명세에 없는 필드를
//     더하면(오타, 먼저 구현한 필드) server 응답이 명세를 어긴다. 아는 필드만 옮긴다.
//  2. 입력은 다른 프로세스의 응답이다. 같은 장비 안이라도 믿지 않는다(AGENTS.md §5.7): 타입·범위·길이를 본다.
//  3. 값이 틀리면 0이 아니라 null(모른다)로 둔다 — 명세의 가장 중요한 규칙(null ≠ 0)을 server가 깨지 않게.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 지표 JSON의 모양 검사·정리.
 *
 * <p>규칙:
 * <ul>
 *   <li>모르는 필드는 버린다.</li>
 *   <li>null을 허용하는 숫자·참거짓 필드의 값이 틀리면(타입, 음수, 범위) {@code null}로 둔다.</li>
 *   <li>null을 허용하지 않는 필드(이름, 열거값)의 값이 틀리면: 필수면 그 객체를 버리고, 선택이면 그 필드만 뺀다.
 *       배열 원소가 버려지면 배열에서 빠진다.</li>
 *   <li>배열은 {@value #MAX_ARRAY_ITEMS}개까지만 옮긴다.</li>
 * </ul>
 *
 * <p>상태가 없고 스레드 안전하다.
 */
final class MetricsShape {

    /** 배열 하나의 원소 상한. 리스너·단계·소비자·상위 N 분포가 이보다 많을 이유가 없다. 넘으면 자른다. */
    static final int MAX_ARRAY_ITEMS = 1024;

    /** 사람이 읽는 문자열(label 등)의 길이 상한. 명세에 상한이 없는 문자열에 server가 두는 값이다. */
    static final int MAX_TEXT_LENGTH = 256;

    private static final Pattern PROCESS_NAME = Pattern.compile("^[a-z][a-z0-9-]{0,31}$");
    private static final Pattern CONSUMER_NAME = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");
    private static final Set<String> STAGES = Set.of("recv", "parse", "journal_append", "store_insert");
    private static final Set<String> STREAMS = Set.of("received", "event");
    private static final Set<String> PROTOCOLS = Set.of("udp", "tcp", "tls", "http");
    private static final Set<String> RUNTIMES = Set.of("go", "jvm", "other");
    private static final Set<String> COLLECT_STATUSES =
            Set.of("ok", "stale", "unreachable", "error", "not_configured");
    /** ops-metrics.yaml ConfigApplyState.source·last_result (S5). */
    private static final Set<String> CONFIG_SOURCES = Set.of("server", "local", "seed", "none");
    private static final Set<String> APPLY_RESULTS = Set.of("applied", "failed");
    /** ops-metrics.yaml ModuleCounter.origin (S5). */
    private static final Set<String> MODULE_ORIGINS = Set.of("content", "user");

    // --- 값 종류 ------------------------------------------------------------------------------------------

    private static final Kind COUNT = Kind.nullable(MetricsShape::count);
    private static final Kind NUMBER = Kind.nullable(MetricsShape::nonNegative);
    private static final Kind RATIO = Kind.nullable(MetricsShape::ratio);
    private static final Kind FLAG = Kind.nullable(value -> value instanceof JsonBool);
    private static final Kind PORT = Kind.nullable(MetricsShape::port);
    private static final Kind LABEL = Kind.nullable(value -> value instanceof JsonString text && safeText(text.value()));
    private static final Kind TIMESTAMP_OR_NULL = Kind.nullable(MetricsShape::timestamp);
    private static final Kind TIMESTAMP = Kind.strict(MetricsShape::timestamp);
    private static final Kind PROCESS = Kind.strict(value -> matches(value, PROCESS_NAME));
    private static final Kind CONSUMER = Kind.strict(value -> matches(value, CONSUMER_NAME));
    private static final Kind INSTANCE = Kind.strict(value -> value instanceof JsonString text
            && !text.value().isEmpty() && text.value().length() <= 64 && safeText(text.value()));
    private static final Kind ID = INSTANCE;
    private static final Kind CODE = Kind.strict(value -> value instanceof JsonNumber number && number.integral()
            && number.longValue() >= 0);
    private static final Kind WINDOW = Kind.strict(value -> value instanceof JsonNumber number
            && number.doubleValue() >= 0.1);
    private static final Kind STAGE = Kind.strict(value -> oneOf(value, STAGES));
    private static final Kind STREAM = Kind.strict(value -> oneOf(value, STREAMS));
    private static final Kind PROTOCOL = Kind.strict(value -> oneOf(value, PROTOCOLS));
    private static final Kind RUNTIME = Kind.strict(value -> oneOf(value, RUNTIMES));
    private static final Kind COLLECT_STATUS = Kind.strict(value -> oneOf(value, COLLECT_STATUSES));
    private static final Kind CONFIG_SOURCE = Kind.strict(value -> oneOf(value, CONFIG_SOURCES));
    private static final Kind APPLY_RESULT = Kind.nullable(value -> oneOf(value, APPLY_RESULTS));
    private static final Kind MODULE_ORIGIN = Kind.nullable(value -> oneOf(value, MODULE_ORIGINS));

    // --- 모양 (ops-metrics.yaml components.schemas와 1:1) ----------------------------------------------

    static final Shape LISTENER_COUNTERS = new Shape()
            .required("id", ID).optional("process", PROCESS).optional("instance", INSTANCE)
            .optional("protocol", PROTOCOL).optional("port", PORT)
            .optional("received_events_total", COUNT).optional("received_bytes_total", COUNT)
            .optional("eps", NUMBER).optional("bytes_per_sec", NUMBER)
            .optional("udp_dropped_total", COUNT).optional("connections", COUNT);

    static final Shape DEVICE_TYPE_COUNTER = new Shape()
            .required("device_type", CODE).optional("label", LABEL)
            .optional("events_total", COUNT).optional("eps", NUMBER);

    static final Shape MODULE_COUNTER = new Shape()
            .required("module_id", CODE).optional("label", LABEL)
            .optional("events_total", COUNT).optional("eps", NUMBER)
            // S5(IC-R11): 모듈별 파싱 실패·부분 파싱, 실행 중 등록한 로그 유형의 모듈 표시.
            .optional("parse_failed_total", COUNT).optional("parse_partial_total", COUNT)
            .optional("origin", MODULE_ORIGIN).optional("log_type_id", LABEL);

    /**
     * S5 큰 표의 개수·상한(ops-metrics.yaml UnregisteredTable·CandidateTable). 행(sources·items)은 옮기지 않는다 — 1초
     * 스냅샷에 담기엔 크고, 표 자체는 server가 따로 모은다(IngestTables).
     */
    static final Shape COUNTER_TABLE = new Shape()
            .optional("tracked", COUNT).optional("limit", COUNT).optional("evicted_total", COUNT)
            .optional("since", TIMESTAMP_OR_NULL);

    /** ops-metrics.yaml QuarantineUsage (S5, IC-R11). */
    static final Shape QUARANTINE_USAGE = new Shape()
            .optional("bytes_used", COUNT).optional("bytes_limit", COUNT).optional("retention_seconds", COUNT)
            .optional("lines", COUNT).optional("files", COUNT).optional("oldest_received_at", TIMESTAMP_OR_NULL)
            .optional("written_lines_total", COUNT).optional("deleted_lines_total", COUNT)
            .optional("deleted_bytes_total", COUNT).optional("dropped_total", COUNT)
            .optional("reprocessed_lines_total", COUNT);

    static final Shape INGEST = new Shape()
            .array("listeners", LISTENER_COUNTERS).array("by_device_type", DEVICE_TYPE_COUNTER)
            .array("by_module", MODULE_COUNTER)
            .optional("top_n_limit", COUNT).optional("unregistered_devices", COUNT)
            .optional("quarantined_events_total", COUNT).optional("parse_failed_total", COUNT)
            .optional("parse_partial_total", COUNT)
            // S16·D6: 형식 묶음에서 어떤 줄 모양에도 맞지 않은 줄(parse_failed_total에도 들어 있다). 선택 — 옛 ingest·Java
            // 스파이크는 내놓지 않고, 합칠 때는 내놓은 원천만 더한다(없으면 0으로 본다).
            .optional("shape_unmatched_total", COUNT)
            .object("unregistered", COUNTER_TABLE).object("candidates", COUNTER_TABLE)
            .object("quarantine", QUARANTINE_USAGE);

    static final Shape STAGE_METRICS = new Shape()
            .required("stage", STAGE).optional("process", PROCESS).optional("instance", INSTANCE)
            .optional("eps", NUMBER).optional("bytes_per_sec", NUMBER)
            .optional("events_total", COUNT).optional("bytes_total", COUNT).optional("errors_total", COUNT)
            .optional("dropped_total", COUNT).optional("queue_depth", COUNT).optional("queue_capacity", COUNT)
            .optional("backpressure", FLAG).optional("batch_size_avg", NUMBER).optional("p99_ms", NUMBER);

    static final Shape JOURNAL_STREAM = new Shape()
            .required("stream", STREAM).optional("process", PROCESS).optional("instance", INSTANCE)
            .optional("head_next_offset", COUNT).optional("earliest_offset", COUNT).optional("segments", COUNT)
            .optional("segments_deleted_total", COUNT).optional("segments_force_deleted_total", COUNT)
            .optional("bytes_used", COUNT);

    static final Shape JOURNAL = new Shape().array("streams", JOURNAL_STREAM);

    static final Shape CONSUMER_LAG = new Shape()
            .required("stream", STREAM).required("consumer", CONSUMER).optional("process", PROCESS)
            .optional("instance", INSTANCE).optional("required", FLAG)
            .optional("committed_next_offset", COUNT).optional("head_next_offset", COUNT)
            .optional("lag_records", COUNT).optional("lag_seconds", NUMBER).optional("status", COLLECT_STATUS);

    static final Shape RESOURCES = new Shape()
            .required("process", PROCESS).optional("instance", INSTANCE).optional("runtime", RUNTIME)
            .optional("cpu_percent", NUMBER).optional("rss_bytes", COUNT).optional("virtual_bytes", COUNT)
            .optional("off_heap_bytes", COUNT).optional("jvm_heap_used_bytes", COUNT)
            .optional("jvm_heap_max_bytes", COUNT).optional("jvm_gc_pause_p99_ms", NUMBER)
            .optional("jvm_gc_pause_total_ms", NUMBER).optional("go_heap_bytes", COUNT)
            .optional("go_gc_pause_p99_ms", NUMBER).optional("threads", COUNT).optional("open_fds", COUNT);

    static final Shape IO = new Shape()
            .optional("journal_write_bytes_per_sec", NUMBER).optional("journal_write_iops", NUMBER)
            .optional("journal_fsync_p99_ms", NUMBER).optional("bytes_per_event", NUMBER)
            .optional("daily_bytes_estimate", COUNT).optional("tmpfs_used_bytes", COUNT)
            .optional("tmpfs_total_bytes", COUNT).optional("tmpfs_used_ratio", RATIO)
            .optional("spill_active", FLAG).optional("spill_events_total", COUNT)
            .optional("spill_bytes_total", COUNT).optional("disk_used_bytes", COUNT)
            .optional("disk_total_bytes", COUNT).optional("store_write_bytes_per_sec", NUMBER)
            .optional("store_disk_used_bytes", COUNT).optional("store_merges_running", COUNT)
            .optional("store_merge_bytes", COUNT).optional("retention_delete_active", FLAG)
            .optional("retention_deleted_bytes_total", COUNT)
            // S18: 근실시간 저장소(Lucene)의 검색기 새로 고침 — 멈추면 새 문서가 검색에 보이지 않는다(G23).
            .optional("store_last_refresh_age_seconds", NUMBER).optional("store_refresh_failures_total", COUNT)
            // H39: 롤업(MV) 오류 누적 — 판정 store.rollup_error의 입력. 원본은 저장됐고 롤업만 빠졌다는 신호다.
            .optional("store_rollup_errors_total", COUNT).optional("store_rollup_last_error_view", LABEL)
            // FX11: 디스크 상한이 보관 기간 안의 날을 지운 수 — 판정 store.retention_early_delete의 입력.
            .optional("store_retention_early_deleted_days_total", COUNT);

    static final Shape LATENCY = new Shape()
            .optional("recv_to_searchable_p50_ms", NUMBER).optional("recv_to_searchable_p95_ms", NUMBER)
            .optional("parse_p99_ms", NUMBER).optional("journal_append_p99_ms", NUMBER)
            .optional("store_insert_p99_ms", NUMBER).optional("event_loss_ratio", RATIO);

    /** 엔진 이름은 프로세스 이름과 같은 문자 규칙이다(data-query.yaml EngineName). */
    static final Shape QUERY_ENGINE = new Shape()
            .required("engine", PROCESS).optional("available", FLAG).optional("qps", NUMBER)
            .optional("took_p50_ms", NUMBER).optional("took_p95_ms", NUMBER)
            .optional("stream_aborted_total", COUNT);

    static final Shape QUERY = new Shape()
            .optional("in_flight", COUNT).optional("qps", NUMBER).optional("took_p50_ms", NUMBER)
            .optional("took_p95_ms", NUMBER).optional("rejected_total", COUNT)
            .optional("stream_aborted_total", COUNT).array("by_engine", QUERY_ENGINE);

    /** ops-metrics.yaml ConfigApplyState (S5, IC-R15). server가 ingest마다의 적용 리비전을 보이는 데 쓴다. */
    static final Shape CONFIG_APPLY_STATE = new Shape()
            .required("applied_revision", CODE).required("source", CONFIG_SOURCE)
            .optional("applied_at", TIMESTAMP_OR_NULL).optional("last_attempted_revision", COUNT)
            .optional("last_result", APPLY_RESULT).optional("last_error", LABEL)
            .optional("server_reachable", FLAG);

    static final Shape PROCESS_METRICS = new Shape()
            .required("process", PROCESS).optional("instance", INSTANCE)
            .required("collected_at", TIMESTAMP).optional("started_at", TIMESTAMP_OR_NULL)
            .optional("last_recovery_ms", NUMBER).required("window_seconds", WINDOW)
            .optional("schema_version", COUNT)
            .object("ingest", INGEST).array("stages", STAGE_METRICS).object("journal", JOURNAL)
            .array("consumers", CONSUMER_LAG).object("resources", RESOURCES).object("io", IO)
            .object("latency", LATENCY).object("query", QUERY).object("config", CONFIG_APPLY_STATE);

    private MetricsShape() {
    }

    /**
     * {@code GET /internal/metrics} 응답 하나를 거른다.
     *
     * @return 명세의 필드만 남긴 값. 최상위가 객체가 아니거나 필수 필드({@code process}, {@code collected_at},
     *         {@code window_seconds})가 틀렸으면 빈 값 — 호출자는 수집 실패({@code error})로 본다
     */
    static Optional<JsonObject> processMetrics(Json value) {
        return PROCESS_METRICS.normalize(value);
    }

    /** {@code collected_at} 같은 시각 문자열을 읽는다. 형식이 틀리면 빈 값. */
    static Optional<java.time.Instant> instant(Json value) {
        if (!(value instanceof JsonString text) || text.value().length() > 64) {
            return Optional.empty();
        }
        try {
            // RFC 3339(오프셋 포함)를 받는다. Instant.parse보다 너그럽게 +09:00 꼴도 받는다.
            return Optional.of(OffsetDateTime.parse(text.value()).toInstant());
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }

    private static boolean count(Json value) {
        return value instanceof JsonNumber number && number.integral() && number.longValue() >= 0;
    }

    private static boolean nonNegative(Json value) {
        return value instanceof JsonNumber number && number.doubleValue() >= 0;
    }

    private static boolean ratio(Json value) {
        return value instanceof JsonNumber number && number.doubleValue() >= 0 && number.doubleValue() <= 1;
    }

    private static boolean port(Json value) {
        return value instanceof JsonNumber number && number.integral() && number.longValue() >= 1
                && number.longValue() <= 65_535;
    }

    private static boolean timestamp(Json value) {
        return instant(value).isPresent();
    }

    private static boolean matches(Json value, Pattern pattern) {
        return value instanceof JsonString text && pattern.matcher(text.value()).matches();
    }

    private static boolean oneOf(Json value, Set<String> allowed) {
        return value instanceof JsonString text && allowed.contains(text.value());
    }

    /** 화면·로그에 그대로 나가는 문자열. 제어문자가 섞이면 받지 않는다(로그 위조, docs/coding-rules.md §3.2). */
    private static boolean safeText(String text) {
        if (text.length() > MAX_TEXT_LENGTH) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (Character.isISOControl(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 값 하나의 검사.
     *
     * @param nullable {@code null}을 받는가. 받는다면 틀린 값도 {@code null}로 바꿔 받는다
     * @param valid {@code null}이 아닌 값이 맞는가
     */
    private record Kind(boolean nullable, java.util.function.Predicate<Json> valid) {

        static Kind nullable(java.util.function.Predicate<Json> valid) {
            return new Kind(true, valid);
        }

        static Kind strict(java.util.function.Predicate<Json> valid) {
            return new Kind(false, valid);
        }

        /** 옮길 값. 비어 있으면 받지 않는다(null을 허용하지 않는 필드의 틀린 값). */
        Optional<Json> accept(Json value) {
            if (value instanceof JsonNull) {
                return nullable ? Optional.of(value) : Optional.empty();
            }
            if (valid.test(value)) {
                return Optional.of(value);
            }
            return nullable ? Optional.of(JsonNull.INSTANCE) : Optional.empty();
        }
    }

    /** 객체 하나의 모양. 필드 순서를 지킨다(응답이 안정되게). 만든 뒤에는 바꾸지 않는다. */
    static final class Shape {

        private final Map<String, Field> fields = new LinkedHashMap<>();

        private Shape required(String name, Kind kind) {
            fields.put(name, new Scalar(kind, true));
            return this;
        }

        private Shape optional(String name, Kind kind) {
            fields.put(name, new Scalar(kind, false));
            return this;
        }

        private Shape object(String name, Shape shape) {
            fields.put(name, new Nested(shape));
            return this;
        }

        private Shape array(String name, Shape item) {
            fields.put(name, new Items(item));
            return this;
        }

        /** 이 모양으로 거른다. 객체가 아니거나 필수 필드가 틀렸으면 빈 값. */
        Optional<JsonObject> normalize(Json value) {
            if (!(value instanceof JsonObject object)) {
                return Optional.empty();
            }
            JsonObject.Builder out = JsonObject.builder();
            for (Map.Entry<String, Field> entry : fields.entrySet()) {
                String name = entry.getKey();
                Json raw = object.members().get(name);
                Field field = entry.getValue();
                if (raw == null) {
                    if (field.required()) {
                        return Optional.empty();
                    }
                    continue;
                }
                Optional<Json> accepted = field.accept(raw);
                if (accepted.isPresent()) {
                    out.put(name, accepted.get());
                } else if (field.required()) {
                    return Optional.empty();
                }
            }
            return Optional.of(out.build());
        }
    }

    private sealed interface Field permits Scalar, Nested, Items {
        boolean required();

        Optional<Json> accept(Json value);
    }

    private record Scalar(Kind kind, boolean required) implements Field {
        @Override
        public Optional<Json> accept(Json value) {
            return kind.accept(value);
        }
    }

    /** 묶음 객체. 틀리면 통째로 뺀다(묶음은 모두 선택이다). */
    private record Nested(Shape shape) implements Field {
        @Override
        public boolean required() {
            return false;
        }

        @Override
        public Optional<Json> accept(Json value) {
            return shape.normalize(value).map(Json.class::cast);
        }
    }

    /** 객체 배열. 틀린 원소는 빼고, 상한까지만 옮긴다. */
    private record Items(Shape item) implements Field {
        @Override
        public boolean required() {
            return false;
        }

        @Override
        public Optional<Json> accept(Json value) {
            if (!(value instanceof JsonArray array)) {
                return Optional.empty();
            }
            List<Json> items = new ArrayList<>(Math.min(array.size(), MAX_ARRAY_ITEMS));
            for (int i = 0; i < array.size() && items.size() < MAX_ARRAY_ITEMS; i++) {
                item.normalize(array.get(i)).ifPresent(items::add);
            }
            return Optional.of(new JsonArray(items));
        }
    }
}
