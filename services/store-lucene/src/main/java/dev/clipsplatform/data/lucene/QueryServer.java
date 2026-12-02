package dev.clipsplatform.data.lucene;

// 원격 QueryEngine 프로토콜(spec/openapi/remote-query.yaml)의 서버 쪽 + GET /internal/metrics.
// HTTP 서버는 JDK 내장(com.sun.net.httpserver)이다 — 내부 API 다섯 개에 프레임워크를 끌어오지 않는다.
//
// 보안(remote-query.yaml "보안"): 이 API는 테넌트를 요청 본문으로 받아 믿는다. 루프백에만 바인딩하는 것이
// 기본값이고, 아니면 시작 때 경고한다(StoreLuceneMain).

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.QueryTimeoutException;
import dev.clipsplatform.data.query.QueryValidator;
import dev.clipsplatform.data.query.ResultColumn;
import dev.clipsplatform.data.query.ResultFieldCursor;
import dev.clipsplatform.data.query.ResultRow;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.CountOutcome;
import dev.clipsplatform.data.query.engine.remote.RemoteWire;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonWriter;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * 내부 조회 서버. 스레드 안전하다(요청마다 상태를 따로 둔다).
 *
 * <p>{@link #close()}로 멈춘다. 처리 중인 요청은 짧게 기다린 뒤 끊는다.
 */
final class QueryServer implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(QueryServer.class.getName());

    private static final String CONTENT_JSON = "application/json";
    private static final String CONTENT_PROBLEM = "application/problem+json";
    private static final String CONTENT_NDJSON = "application/x-ndjson";

    /** 종료 때 처리 중인 요청을 기다리는 시간(초). */
    private static final int STOP_DELAY_SECONDS = 1;

    /** 쓰기 버퍼. 행을 이만큼 모아 보내되, 끊김 확인 주기(1024행)마다 비운다(S.5). */
    private static final int STREAM_BUFFER_BYTES = 64 * 1024;

    /** count 요청의 IR에 있으면 안 되는 항목 (remote-query.yaml {@code RemoteCountRequest}). */
    private static final Set<String> COUNT_FORBIDDEN = Set.of("sort", "page", "limit", "fields");

    private final HttpServer server;
    private final ExecutorService executor;
    private final QueryEngine engine;
    private final QueryValidator validator;
    private final Supplier<String> metrics;

    /**
     * 바인딩하고 시작한다.
     *
     * @param address 바인딩 주소. v0 기본은 루프백
     * @param threads 요청 처리 스레드 수
     * @param engine 실행할 엔진
     * @param fields IR 재검증에 쓸 필드 이름의 출처(내부 입력도 믿지 않는다, remote-query.yaml)
     * @param metrics 미리 만들어 둔 {@code ProcessMetrics} JSON (요청 때 계산하지 않는다, ops-metrics.yaml)
     */
    QueryServer(InetSocketAddress address, int threads, QueryEngine engine, FieldRegistry fields,
            Supplier<String> metrics) throws IOException {
        this.engine = engine;
        this.validator = new QueryValidator(fields, QueryLimits.defaults());
        this.metrics = metrics;
        this.executor = Executors.newFixedThreadPool(threads, runnable -> {
            Thread thread = new Thread(runnable, "query-server");
            thread.setDaemon(true);
            return thread;
        });
        this.server = HttpServer.create(address, 0);
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    /** 실제로 바인딩한 포트. 설정이 0이면 운영체제가 고른 값이다(테스트). */
    int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(STOP_DELAY_SECONDS);
        executor.shutdownNow();
    }

    // --- 분기 ---------------------------------------------------------------

    private void handle(HttpExchange exchange) {
        long receivedNanos = System.nanoTime();
        String requestId = exchange.getRequestHeaders().getFirst(RemoteWire.HEADER_REQUEST_ID);
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            if ("GET".equals(method) && "/internal/metrics".equals(path)) {
                sendJson(exchange, 200, CONTENT_JSON, metrics.get());
            } else if ("GET".equals(method) && RemoteWire.PATH_ENGINE.equals(path)) {
                sendJson(exchange, 200, CONTENT_JSON, engineInfo());
            } else if ("POST".equals(method) && isQueryPath(path)) {
                query(exchange, path, requestId == null ? "" : requestId, receivedNanos);
            } else {
                sendProblem(exchange, new QueryException(ProblemTypes.NOT_FOUND, "없는 경로다"),
                        requestId == null ? "" : requestId);
            }
        } catch (IOException e) {
            // 응답을 쓰는 중 연결이 끊겼다. 클라이언트가 떠났으므로 알릴 곳이 없다.
            LOG.log(System.Logger.Level.DEBUG, "응답 쓰기 실패", e);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "요청 처리 중 예외", e);
        }
    }

    private static boolean isQueryPath(String path) {
        return RemoteWire.PATH_SEARCH.equals(path) || RemoteWire.PATH_AGGREGATE.equals(path)
                || RemoteWire.PATH_COUNT.equals(path);
    }

    private String engineInfo() {
        return JsonObject.builder()
                .put("name", engine.name())
                .put("protocol_version", RemoteWire.PROTOCOL_VERSION)
                .put("available", engine.available())
                .put("capabilities", RemoteWire.writeCapabilities(engine.capabilities()))
                .build().toJson();
    }

    private void query(HttpExchange exchange, String path, String requestId, long receivedNanos)
            throws IOException {
        Request request;
        try {
            request = readRequest(exchange, requestId, receivedNanos);
        } catch (QueryException e) {
            sendProblem(exchange, e, requestId);
            return;
        }
        try {
            switch (path) {
                case RemoteWire.PATH_SEARCH -> search(exchange, request, receivedNanos);
                case RemoteWire.PATH_AGGREGATE -> aggregate(exchange, request, receivedNanos);
                default -> count(exchange, request, receivedNanos);
            }
        } catch (QueryException e) {
            sendProblem(exchange, e, requestId);
        }
    }

    /** 본문을 읽고 모양을 검사한다. {@code context}는 빠짐없이 있어야 한다. */
    private static Request readRequest(HttpExchange exchange, String requestId, long receivedNanos)
            throws QueryException, IOException {
        if (requestId.isEmpty() || requestId.length() > RemoteWire.REQUEST_ID_MAX_LENGTH) {
            throw badRequest("X-Request-Id가 없거나 너무 길다");
        }
        byte[] body;
        try (InputStream in = exchange.getRequestBody()) {
            body = in.readNBytes(RemoteWire.MAX_REQUEST_BYTES + 1);
        }
        if (body.length > RemoteWire.MAX_REQUEST_BYTES) {
            throw badRequest("요청 본문이 상한 " + RemoteWire.MAX_REQUEST_BYTES + "바이트를 넘는다");
        }
        Json json;
        try {
            json = Json.parse(new String(body, StandardCharsets.UTF_8));
        } catch (JsonParseException e) {
            throw badRequest("요청 본문이 JSON이 아니다");
        }
        if (!(json instanceof JsonObject root) || !root.names().equals(Set.of("ir", "context"))) {
            throw badRequest("요청 본문은 ir과 context 두 항목만 가진 객체다");
        }
        ExecutionContext context = RemoteWire.readContext(root.members().get("context"), requestId);
        // T.1: 상한은 요청을 받은 시각부터 잰다. 본문을 읽고 검사한 시간을 엔진에 줄 상한에서 뺀다.
        Duration spent = Duration.ofNanos(System.nanoTime() - receivedNanos);
        Duration remaining = context.timeout().minus(spent);
        if (remaining.isNegative() || remaining.isZero()) {
            throw new QueryTimeoutException("실행 전에 시간 상한을 넘었다: " + context.timeout().toMillis() + "ms");
        }
        ExecutionContext adjusted = new ExecutionContext(context.tenantId(), context.siteIds(), context.maxRows(),
                context.maxScannedRows(), context.maxBytes(), remaining, context.requestId());
        return new Request(root.members().get("ir") instanceof JsonObject ir ? ir : null, adjusted);
    }

    private record Request(JsonObject ir, ExecutionContext context) {
    }

    private static JsonObject requireIr(Request request) throws QueryException {
        if (request.ir() == null) {
            throw badRequest("ir이 객체가 아니다");
        }
        return request.ir();
    }

    // --- 건수·집계 -----------------------------------------------------------

    private void count(HttpExchange exchange, Request request, long receivedNanos)
            throws QueryException, IOException {
        JsonObject ir = requireIr(request);
        for (String name : ir.names()) {
            if (COUNT_FORBIDDEN.contains(name)) {
                throw badRequest("건수 질의에는 " + name + "가 없어야 한다");
            }
        }
        SearchQuery query = IrReader.readSearchQuery(ir, "/ir");
        validator.validate(query.toCountQuery(), engine.capabilities());
        CountOutcome outcome = engine.count(query.toCountQuery(), request.context());
        JsonObject.Builder body = JsonObject.builder()
                .put("took_ms", millisSince(receivedNanos))
                .put("scanned_rows", optional(outcome.scannedRows()))
                .put("count", outcome.count())
                .put("approximate", outcome.approximate());
        sendJson(exchange, 200, CONTENT_JSON, body.build().toJson());
    }

    private void aggregate(HttpExchange exchange, Request request, long receivedNanos)
            throws QueryException, IOException {
        AggregationQuery query = IrReader.readAggregationQuery(requireIr(request), "/ir");
        validator.validate(query, engine.capabilities(), request.context().maxRows());
        AggregationOutcome outcome = engine.aggregate(query, request.context());
        StringBuilder out = new StringBuilder();
        JsonWriter writer = new JsonWriter(out);
        writer.beginObject();
        writer.name("took_ms").writeNumber(millisSince(receivedNanos));
        writer.name("scanned_rows");
        writeOptional(writer, outcome.scannedRows());
        writer.name("columns").beginArray();
        for (ResultColumn column : outcome.columns()) {
            writer.beginObject();
            writer.name("name").writeString(column.name());
            writer.name("role").writeString(RemoteWire.roleName(column.role()));
            writer.name("type").writeString(RemoteWire.typeName(column.type()));
            writer.name("approximate").writeBool(column.approximate());
            writer.endObject();
        }
        writer.endArray();
        writer.name("rows").beginArray();
        for (List<Object> row : outcome.rows()) {
            writer.beginArray();
            for (int i = 0; i < row.size(); i++) {
                RemoteWire.writeCell(writer, outcome.columns().get(i).type(), row.get(i));
            }
            writer.endArray();
        }
        writer.endArray();
        writer.name("from_rollup");
        if (outcome.fromRollup().isPresent()) {
            writer.writeBool(outcome.fromRollup().get());
        } else {
            writer.writeNull();
        }
        writer.name("rollup_interval");
        if (outcome.rollupInterval().isPresent()) {
            writer.writeString(outcome.rollupInterval().get());
        } else {
            writer.writeNull();
        }
        writer.name("truncated").writeBool(outcome.truncated());
        writer.name("warnings");
        writeWarnings(writer, outcome.warnings());
        writer.endObject();
        sendJson(exchange, 200, CONTENT_JSON, out.toString());
    }

    // --- 검색 스트림 ---------------------------------------------------------

    private void search(HttpExchange exchange, Request request, long receivedNanos)
            throws QueryException, IOException {
        SearchQuery query = IrReader.readSearchQuery(requireIr(request), "/ir");
        validator.validate(query, engine.capabilities());
        // R.1: 어댑터가 retype을 알면 다중 타입 칸을 재선언으로 보내고, 모르면(옛 어댑터) 0.0처럼 값을 뺀다(R.5).
        boolean retype = RemoteWire.hasStreamFeature(
                exchange.getRequestHeaders().getFirst(RemoteWire.HEADER_STREAM_FEATURES), RemoteWire.FEATURE_RETYPE);
        Stream stream = new Stream(exchange, request.context().requestId(), retype);
        SearchOutcome outcome;
        try {
            outcome = engine.search(query, request.context(), stream::row);
        } catch (RuntimeException e) {
            // 행을 쓰다 난 예외(§4.5: sink의 예외는 엔진이 그대로 올린다). 내부 오류로 알린다.
            QueryException internal = new QueryException(ProblemTypes.INTERNAL_ERROR, "행을 쓰지 못했다", e);
            if (!stream.started) {
                throw internal;
            }
            stream.finish(errorLine(internal, request.context().requestId()));
            return;
        } catch (QueryException e) {
            if (!stream.started) {
                // S.2: 행을 하나도 보내지 않았으면 스트림을 열지 않고 problem으로 답한다.
                throw e;
            }
            // S.3: 200을 보낸 뒤의 실패는 error 줄로 알리고 끝낸다.
            stream.finish(errorLine(e, request.context().requestId()));
            return;
        }
        if (stream.disconnected) {
            // S.5: 클라이언트가 떠났다. 엔진은 이미 읽기를 멈췄다. 끝 줄을 쓸 곳이 없다.
            return;
        }
        List<String> warnings = new ArrayList<>(outcome.warnings());
        warnings.addAll(stream.warnings());
        StringBuilder end = new StringBuilder();
        JsonWriter writer = new JsonWriter(end);
        writer.beginObject().name("end").beginObject();
        writer.name("took_ms").writeNumber(millisSince(receivedNanos));
        writer.name("scanned_rows");
        writeOptional(writer, outcome.scannedRows());
        writer.name("returned_rows").writeNumber(outcome.returnedRows());
        writer.name("truncated").writeBool(outcome.truncated());
        writer.name("next_cursor");
        if (outcome.nextCursor().isPresent()) {
            writer.writeString(outcome.nextCursor().get());
        } else {
            writer.writeNull();
        }
        writer.name("warnings");
        writeWarnings(writer, warnings);
        writer.endObject().endObject();
        stream.finish(end.toString());
    }

    /**
     * 열린 검색 스트림 하나. 첫 행이 올 때 200을 보낸다 — 그 전에 난 실패는 problem 응답으로 갈 수 있게(S.2).
     */
    private static final class Stream {

        private final HttpExchange exchange;
        private final String requestId;
        /** 재선언을 협상했는가(R.1). */
        private final boolean retype;
        /** 필드마다 지금 유효한 선언. retype이면 재선언 때 바뀌고, 아니면 처음 선언에 고정된다. */
        private final java.util.Map<String, FieldValueType> declared = new java.util.HashMap<>();
        /** R.5: 협상하지 않은 스트림에서 타입이 달라 뺀 값의 행 수(필드별). 끝 줄 warnings에 적는다. */
        private final java.util.Map<String, Long> dropped = new java.util.LinkedHashMap<>();
        private final List<String> warnings = new ArrayList<>();
        private OutputStream out;
        private boolean started;
        private boolean disconnected;
        private boolean rawDropped;
        private long rows;

        Stream(HttpExchange exchange, String requestId, boolean retype) {
            this.exchange = exchange;
            this.requestId = requestId;
            this.retype = retype;
        }

        /** 끝 줄에 더할 경고: 줄 크기 때문에 뺀 raw, 그리고 R.5로 뺀 값(필드 이름과 행 수). */
        List<String> warnings() {
            List<String> out = new ArrayList<>(warnings);
            dropped.forEach((field, rowCount) -> out.add("필드 " + field + "가 처음 선언과 다른 타입이라 " + rowCount
                    + "개 행에서 값을 뺐다(재선언을 협상하지 않은 스트림, remote-query.yaml R.5)"));
            return out;
        }

        /** RowSink. 쓰기가 실패하면(연결 끊김) false를 돌려 엔진이 읽기를 멈추게 한다(S.5). */
        boolean row(ResultRow row) {
            try {
                start();
                String types = typesLine(row);
                if (types != null) {
                    writeLine(types);
                }
                String line = rowLine(row, true);
                if (line.getBytes(StandardCharsets.UTF_8).length > RemoteWire.MAX_LINE_BYTES && row.raw().isPresent()) {
                    // S.7: 줄이 상한을 넘으면 raw를 빼고 경고에 적는다.
                    line = rowLine(row, false);
                    if (!rawDropped) {
                        warnings.add("줄 크기 상한을 넘는 행의 raw를 뺐다");
                        rawDropped = true;
                    }
                }
                if (line.getBytes(StandardCharsets.UTF_8).length > RemoteWire.MAX_LINE_BYTES) {
                    throw new IllegalStateException("raw를 빼도 행이 줄 크기 상한을 넘는다");
                }
                writeLine(line);
                rows++;
                if (rows % LuceneEngine.CHECK_INTERVAL == 0) {
                    // 버퍼를 비워 끊김을 알아챈다. 비우지 않으면 클라이언트가 떠나도 버퍼가 찰 때까지 모른다.
                    out.flush();
                }
                return true;
            } catch (IOException e) {
                disconnected = true;
                return false;
            }
        }

        private void start() throws IOException {
            if (!started) {
                exchange.getResponseHeaders().set("Content-Type", CONTENT_NDJSON);
                exchange.getResponseHeaders().set(RemoteWire.HEADER_REQUEST_ID, requestId);
                // 길이 0 = chunked. 행이 준비되는 대로 보낸다(§4.1).
                exchange.sendResponseHeaders(200, 0);
                out = new BufferedOutputStream(exchange.getResponseBody(), STREAM_BUFFER_BYTES);
                started = true;
            }
        }

        /**
         * 이 행을 쓰기 전에 보낼 타입 선언 줄. 없으면 null.
         *
         * <p>처음 나온 필드는 선언한다. 같은 이름이 앞 선언과 다른 타입이면(다중 타입 칸, schema field-index):
         * 재선언을 협상했으면 바뀐 필드만 다시 선언하고(R.2·R.3), 아니면 선언을 그대로 두고 그 값을 행에서 빼고
         * 센다(R.5). 값을 다른 타입으로 바꿔 싣지 않는다.
         */
        private String typesLine(ResultRow row) {
            JsonObject.Builder types = null;
            ResultFieldCursor fields = row.fields();
            while (fields.next()) {
                FieldValueType previous = declared.get(fields.name());
                if (previous == fields.type()) {
                    continue;
                }
                if (previous == null || retype) {
                    declared.put(fields.name(), fields.type());
                    if (types == null) {
                        types = JsonObject.builder();
                    }
                    types.put(fields.name(), RemoteWire.typeName(fields.type()));
                } else {
                    dropped.merge(fields.name(), 1L, Long::sum);
                }
            }
            return types == null ? null : JsonObject.builder().put("types", types.build()).build().toJson();
        }

        private String rowLine(ResultRow row, boolean withRaw) {
            StringBuilder line = new StringBuilder(256);
            JsonWriter writer = new JsonWriter(line);
            writer.beginObject().name("row").beginObject();
            writer.name("time_micros").writeNumber(row.timeMicros());
            writer.name("fields").beginObject();
            ResultFieldCursor fields = row.fields();
            while (fields.next()) {
                if (declared.get(fields.name()) != fields.type()) {
                    continue;
                }
                writer.name(fields.name());
                writeValue(writer, fields);
            }
            writer.endObject();
            Optional<byte[]> raw = row.raw();
            if (withRaw && raw.isPresent()) {
                writer.name("raw").writeString(Base64.getEncoder().encodeToString(raw.get()));
            }
            writer.endObject().endObject();
            return line.toString();
        }

        private static void writeValue(JsonWriter writer, ResultFieldCursor field) {
            FieldValueType type = field.type();
            switch (type) {
                case STRING, COUNTRY -> writer.writeString(field.stringValue().toString());
                case INT32, INT64 -> writer.writeNumber(field.longValue());
                case TIMESTAMP -> writer.writeNumber(field.timestampMicrosValue());
                case DOUBLE -> RemoteWire.writeDouble(writer, field.doubleValue());
                case BOOL -> writer.writeBool(field.boolValue());
                case IP -> writer.writeString(LuceneFields.ipText(field.ipValue()));
                case STRING_LIST -> {
                    writer.beginArray();
                    for (CharSequence value : field.stringListValue()) {
                        writer.writeString(value.toString());
                    }
                    writer.endArray();
                }
                case INT64_LIST -> {
                    writer.beginArray();
                    for (long value : field.longListValue()) {
                        writer.writeNumber(value);
                    }
                    writer.endArray();
                }
            }
        }

        private void writeLine(String line) throws IOException {
            // S.9: 줄 구분은 \n 하나다.
            out.write(line.getBytes(StandardCharsets.UTF_8));
            out.write('\n');
        }

        /** 끝 줄을 쓰고 닫는다. 행이 하나도 없었으면 여기서 200을 연다. */
        void finish(String lastLine) throws IOException {
            start();
            writeLine(lastLine);
            out.flush();
            out.close();
        }
    }

    // --- 오류 ---------------------------------------------------------------

    private static void sendProblem(HttpExchange exchange, QueryException error, String requestId)
            throws IOException {
        JsonObject problem = problem(error, requestId);
        sendJson(exchange, RemoteWire.status(error.problemType()), CONTENT_PROBLEM, problem.toJson());
    }

    private static String errorLine(QueryException error, String requestId) {
        return JsonObject.builder().put("error", problem(error, requestId)).build().toJson();
    }

    /**
     * 예외 → {@code RemoteProblem}. {@code limit-exceeded}에는 걸린 상한을 반드시 붙인다. 이 프로세스에서
     * 종류 정보가 없는 {@code limit-exceeded}는 검증기의 "차원 × limit &gt; max_rows" 하나뿐이다.
     */
    private static JsonObject problem(QueryException error, String requestId) {
        Optional<String> limit = Optional.empty();
        if (ProblemTypes.LIMIT_EXCEEDED.equals(error.problemType())) {
            limit = Optional.of(switch (error) {
                case QueryTimeoutException ignored -> RemoteWire.LIMIT_TIMEOUT;
                case LimitExceededException limited -> limited.limit();
                default -> RemoteWire.LIMIT_MAX_ROWS;
            });
        }
        String detail = ProblemTypes.INTERNAL_ERROR.equals(error.problemType())
                // 내부 구조·경로를 담지 않는다(remote-query.yaml "오류").
                ? "저장소 내부 오류" : String.valueOf(error.getMessage());
        if (ProblemTypes.INTERNAL_ERROR.equals(error.problemType())) {
            LOG.log(System.Logger.Level.ERROR, "질의 실행 실패", error);
        }
        return RemoteWire.problem(error.problemType(), detail, requestId, limit);
    }

    // --- 도우미 -------------------------------------------------------------

    private static void sendJson(HttpExchange exchange, int status, String contentType, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        String requestId = exchange.getRequestHeaders().getFirst(RemoteWire.HEADER_REQUEST_ID);
        if (requestId != null && !requestId.isEmpty() && requestId.length() <= RemoteWire.REQUEST_ID_MAX_LENGTH) {
            exchange.getResponseHeaders().set(RemoteWire.HEADER_REQUEST_ID, requestId);
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static Json optional(java.util.OptionalLong value) {
        return value.isPresent() ? Json.of(value.getAsLong()) : Json.ofNull();
    }

    private static void writeOptional(JsonWriter writer, java.util.OptionalLong value) {
        if (value.isPresent()) {
            writer.writeNumber(value.getAsLong());
        } else {
            writer.writeNull();
        }
    }

    private static void writeWarnings(JsonWriter writer, List<String> warnings) {
        writer.beginArray();
        for (int i = 0; i < warnings.size() && i < RemoteWire.MAX_WARNINGS; i++) {
            String warning = warnings.get(i);
            writer.writeString(warning.length() > RemoteWire.MAX_WARNING_LENGTH
                    ? warning.substring(0, RemoteWire.MAX_WARNING_LENGTH) : warning);
        }
        writer.endArray();
    }

    private static long millisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    private static QueryException badRequest(String message) {
        return new QueryException(ProblemTypes.BAD_REQUEST, message);
    }
}
