package dev.clipsplatform.data.query.engine.remote;

// 원격 어댑터: QueryEngine 호출을 저장소 프로세스의 내부 조회 API로 옮긴다.
// 계약: spec/interfaces/query-engine.md §9, spec/openapi/remote-query.yaml.
// 강제 사항(§3)은 원격 쪽이 지킨다. 이 클래스는 컨텍스트를 그대로 보내고, 결과·오류를 그대로 돌려준다.

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.ColumnRole;
import dev.clipsplatform.data.query.CountOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryTimeoutException;
import dev.clipsplatform.data.query.ResultColumn;
import dev.clipsplatform.data.query.RowSink;
import dev.clipsplatform.data.query.SafeText;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.IrWriter;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 원격 QueryEngine 어댑터. 이름은 설정에서 정한다(예: {@code lucene}). 저장소 이름에 묶이지 않는다.
 *
 * <p>스레드 안전하다. 요청마다 상태를 따로 두고, 공유 상태는 엔진 정보 캐시(불변 값의 volatile 참조)뿐이다.
 *
 * <p>HTTP 클라이언트는 JDK 내장({@code java.net.http})이다. HTTP/1.1로 고정한다 — S.5의 "어댑터가 스트림을
 * 닫으면 연결이 끊긴다"를 HTTP/1.1에서 가장 확실하게 얻고, h2c 업그레이드 왕복을 피한다.
 *
 * <p>{@link #close()}로 클라이언트와 감시 스레드를 닫는다.
 */
public final class RemoteQueryEngine implements QueryEngine, AutoCloseable {

    private static final System.Logger LOG = System.getLogger(RemoteQueryEngine.class.getName());

    /**
     * 집계·건수·오류 응답 본문의 상한. 집계 표는 행 수 상한(최대 10만 행 × 차원·지표 12칸)이 있지만
     * 원격이 고장 나 그보다 큰 본문을 보내도 server 힙이 무한히 커지지 않게 둔다.
     */
    static final int MAX_JSON_BODY_BYTES = 64 << 20;

    private static final String CONTENT_TYPE_JSON = "application/json";

    private final RemoteEngineConfig config;
    private final HttpClient client;
    private final ScheduledExecutorService watchdog;
    private final Object probeLock = new Object();
    private volatile Probe lastProbe;
    private volatile Capabilities capabilities = RemoteWire.noCapabilities();

    /** 마지막 엔진 정보 조회 결과. */
    private record Probe(long atNanos, boolean available) {
    }

    public RemoteQueryEngine(RemoteEngineConfig config) {
        this.config = config;
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(config.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        this.watchdog = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "remote-query-watchdog-" + config.name());
            // 마감 감시만 한다. 프로세스 종료를 막지 않게 데몬으로 둔다.
            thread.setDaemon(true);
            return thread;
        });
    }

    @Override
    public String name() {
        return config.name();
    }

    /** 마지막으로 받은 capability. 한 번도 받지 못했으면 아무것도 못 한다는 값이다. */
    @Override
    public Capabilities capabilities() {
        return capabilities;
    }

    /**
     * 저장소가 질의를 받을 수 있는가. {@link RemoteEngineConfig#probeInterval()}보다 오래된 결과면 다시 묻는다.
     * 연결 실패·시간 초과·200이 아닌 응답·프로토콜 메이저 불일치·이름 불일치·{@code available: false}면 false.
     */
    @Override
    public boolean available() {
        Probe probe = lastProbe;
        if (probe != null && System.nanoTime() - probe.atNanos() < config.probeInterval().toNanos()) {
            return probe.available();
        }
        synchronized (probeLock) {
            probe = lastProbe;
            if (probe == null || System.nanoTime() - probe.atNanos() >= config.probeInterval().toNanos()) {
                probe = new Probe(System.nanoTime(), probe());
                lastProbe = probe;
            }
            return probe.available();
        }
    }

    private boolean probe() {
        HttpRequest request = HttpRequest.newBuilder(uri(RemoteWire.PATH_ENGINE))
                .timeout(config.probeTimeout())
                .GET()
                .build();
        try {
            HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200 || response.body().length > MAX_JSON_BODY_BYTES) {
                return false;
            }
            if (!(Json.parse(new String(response.body(), StandardCharsets.UTF_8)) instanceof JsonObject info)) {
                return false;
            }
            if (!sameMajor(string(info, "protocol_version"))) {
                return false;
            }
            String remoteName = string(info, "name");
            if (!config.name().equals(remoteName)) {
                // 잘못된 저장소에 붙었다. 그 저장소의 capability도 믿지 않는다.
                LOG.log(System.Logger.Level.WARNING, "원격 엔진 이름이 설정과 다르다: 설정 {0}, 원격 {1}",
                        config.name(), SafeText.safe(remoteName));
                return false;
            }
            info.find("capabilities").ifPresent(value -> capabilities = RemoteWire.readCapabilities(value));
            return info.find("available").orElse(JsonNull.INSTANCE) instanceof JsonBool flag && flag.value();
        } catch (IOException | JsonParseException | IllegalArgumentException e) {
            // 죽어 있거나 다른 것이 응답했다. 그것이 available() = false의 뜻이다.
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static boolean sameMajor(String version) {
        int dot = version.indexOf('.');
        String major = dot < 0 ? version : version.substring(0, dot);
        String ours = RemoteWire.PROTOCOL_VERSION.substring(0, RemoteWire.PROTOCOL_VERSION.indexOf('.'));
        return ours.equals(major);
    }

    // --- 검색 ---------------------------------------------------------------

    @Override
    public SearchOutcome search(SearchQuery query, ExecutionContext ctx, RowSink sink) throws QueryException {
        long startNanos = System.nanoTime();
        Call call = open(RemoteWire.PATH_SEARCH, IrWriter.write(query), ctx, true);
        try (call) {
            BoundedLineReader reader = new BoundedLineReader(call.body(), RemoteWire.MAX_LINE_BYTES);
            Map<String, FieldValueType> declared = new HashMap<>();
            RemoteResultRow row = new RemoteResultRow();
            long returned = 0;
            while (true) {
                JsonObject line = readStreamLine(reader, call);
                String kind = line.names().iterator().next();
                Json value = line.members().get(kind);
                switch (kind) {
                    case "types" -> declare(declared, value);
                    case "row" -> {
                        bindRow(row, value, declared);
                        returned++;
                        if (!sink.accept(row)) {
                            // §4.2·S.5: 스트림을 닫으면(try-with-resources) 연결이 끊기고 원격이 읽기를 멈춘다.
                            // S.6: end 줄을 받지 못했으므로 스캔 행 수·원격 실행 시간·커서는 모른다.
                            return new SearchOutcome(millisSince(startNanos), OptionalLong.empty(), returned,
                                    true, Optional.empty(), List.of(), OptionalLong.empty());
                        }
                    }
                    case "end" -> {
                        return searchOutcome(value, returned, startNanos);
                    }
                    case "error" -> throw remoteProblem(value);
                    default -> {
                        // 모르는 줄 종류는 건너뛴다. 같은 메이저 안의 추가다(remote-query.yaml "버전과 변경 규칙").
                    }
                }
            }
        }
    }

    private JsonObject readStreamLine(BoundedLineReader reader, Call call) throws QueryException {
        String text;
        try {
            text = reader.readLine();
        } catch (BoundedLineReader.LineTooLongException e) {
            throw new QueryException(ProblemTypes.INTERNAL_ERROR, "원격 엔진이 줄 크기 상한을 넘는 줄을 보냈다", e);
        } catch (IOException e) {
            throw call.readFailure(e);
        }
        if (text == null) {
            // S.4: end·error 없이 끝난 스트림은 실패다. 받은 행을 완전한 결과로 다루지 않는다.
            throw unavailable("원격 엔진의 검색 스트림이 끝 줄 없이 끝났다", null);
        }
        try {
            if (Json.parse(text) instanceof JsonObject object && object.names().size() == 1) {
                return object;
            }
        } catch (JsonParseException e) {
            throw unavailable("원격 엔진이 JSON이 아닌 줄을 보냈다", e);
        }
        throw unavailable("원격 엔진이 키 하나짜리 객체가 아닌 줄을 보냈다", null);
    }

    /** {@code types} 줄을 적용한다. 같은 필드의 재선언은 덮어쓴다(remote-query.yaml R.3). */
    private static void declare(Map<String, FieldValueType> declared, Json value) throws QueryException {
        if (!(value instanceof JsonObject types)) {
            throw unavailable("types 줄이 객체가 아니다", null);
        }
        for (Map.Entry<String, Json> entry : types.members().entrySet()) {
            Optional<FieldValueType> type = entry.getValue() instanceof JsonString name
                    ? RemoteWire.parseType(name.value()) : Optional.empty();
            if (type.isEmpty()) {
                throw unavailable("types 줄에 모르는 타입이 있다", null);
            }
            // R.3·R.4: 다시 선언하면 그 줄 뒤의 행부터 새 타입으로 읽는다. 이 어댑터는 검색마다 retype을 협상하므로
            // (open) 재선언은 정상이다. 앞서 넘긴 행은 이미 sink가 받았으므로 해석이 바뀌지 않는다.
            declared.put(entry.getKey(), type.get());
        }
    }

    private static void bindRow(RemoteResultRow row, Json value, Map<String, FieldValueType> declared)
            throws QueryException {
        if (!(value instanceof JsonObject object)) {
            throw unavailable("row 줄이 객체가 아니다", null);
        }
        try {
            row.bind(object, declared);
        } catch (RemoteResultRow.UndeclaredFieldException e) {
            throw new QueryException(ProblemTypes.INTERNAL_ERROR, "원격 엔진이 선언하지 않은 필드를 보냈다", e);
        } catch (IllegalArgumentException e) {
            throw unavailable("row 줄의 값이 명세와 다르다", e);
        }
    }

    private static SearchOutcome searchOutcome(Json value, long returned, long startNanos) throws QueryException {
        try {
            JsonObject end = (JsonObject) value;
            long storeTook = RemoteWire.readLong(required(end, "took_ms"));
            OptionalLong scanned = RemoteWire.optionalLong(end.find("scanned_rows"));
            boolean truncated = ((JsonBool) required(end, "truncated")).value();
            Json cursor = required(end, "next_cursor");
            Optional<String> nextCursor = cursor instanceof JsonString text
                    ? Optional.of(text.value()) : Optional.empty();
            if (!(cursor instanceof JsonString) && !(cursor instanceof JsonNull)) {
                throw new IllegalArgumentException("next_cursor");
            }
            return new SearchOutcome(millisSince(startNanos), scanned, returned, truncated, nextCursor,
                    warnings(required(end, "warnings")), OptionalLong.of(storeTook));
        } catch (ClassCastException | IllegalArgumentException e) {
            throw unavailable("end 줄이 명세와 다르다", e);
        }
    }

    // --- 집계·건수 -----------------------------------------------------------

    @Override
    public AggregationOutcome aggregate(AggregationQuery query, ExecutionContext ctx) throws QueryException {
        long startNanos = System.nanoTime();
        JsonObject body = readJsonBody(RemoteWire.PATH_AGGREGATE, IrWriter.write(query), ctx);
        try {
            List<ResultColumn> columns = new ArrayList<>();
            for (Json item : ((JsonArray) required(body, "columns")).items()) {
                columns.add(column((JsonObject) item));
            }
            List<List<Object>> rows = new ArrayList<>();
            for (Json item : ((JsonArray) required(body, "rows")).items()) {
                JsonArray cells = (JsonArray) item;
                if (cells.size() != columns.size()) {
                    throw new IllegalArgumentException("행 길이가 컬럼 수와 다르다");
                }
                List<Object> row = new ArrayList<>(cells.size());
                for (int i = 0; i < cells.size(); i++) {
                    row.add(RemoteWire.readCell(columns.get(i).type(), cells.get(i)));
                }
                rows.add(row);
            }
            Json rollup = required(body, "from_rollup");
            Optional<Boolean> fromRollup = rollup instanceof JsonBool flag
                    ? Optional.of(flag.value()) : Optional.empty();
            Json interval = required(body, "rollup_interval");
            Optional<String> rollupInterval = interval instanceof JsonString text
                    ? Optional.of(text.value()) : Optional.empty();
            return new AggregationOutcome(millisSince(startNanos),
                    RemoteWire.optionalLong(body.find("scanned_rows")), columns, rows, fromRollup,
                    rollupInterval, ((JsonBool) required(body, "truncated")).value(),
                    warnings(required(body, "warnings")),
                    OptionalLong.of(RemoteWire.readLong(required(body, "took_ms"))));
        } catch (ClassCastException | IllegalArgumentException e) {
            throw unavailable("집계 응답이 명세와 다르다", e);
        }
    }

    private static ResultColumn column(JsonObject object) {
        String name = ((JsonString) required(object, "name")).value();
        ColumnRole role = RemoteWire.parseRole(((JsonString) required(object, "role")).value())
                .orElseThrow(() -> new IllegalArgumentException("role"));
        FieldValueType type = RemoteWire.parseType(((JsonString) required(object, "type")).value())
                .orElseThrow(() -> new IllegalArgumentException("type"));
        boolean approximate = ((JsonBool) required(object, "approximate")).value();
        return new ResultColumn(name, role, type, approximate);
    }

    @Override
    public CountOutcome count(CountQuery query, ExecutionContext ctx) throws QueryException {
        long startNanos = System.nanoTime();
        // CountQuery는 SearchQuery에서 sort·page·limit·fields를 뺀 것이다. 그 모양으로 쓴다.
        SearchQuery asSearch = new SearchQuery(query.comment(), query.timeRange(), query.filter(), List.of(),
                Optional.empty(), Optional.empty(), List.of(), query.source());
        JsonObject body = readJsonBody(RemoteWire.PATH_COUNT, IrWriter.write(asSearch), ctx);
        try {
            return new CountOutcome(millisSince(startNanos), RemoteWire.optionalLong(body.find("scanned_rows")),
                    RemoteWire.readLong(required(body, "count")),
                    ((JsonBool) required(body, "approximate")).value(),
                    OptionalLong.of(RemoteWire.readLong(required(body, "took_ms"))));
        } catch (ClassCastException | IllegalArgumentException e) {
            throw unavailable("건수 응답이 명세와 다르다", e);
        }
    }

    private JsonObject readJsonBody(String path, JsonObject ir, ExecutionContext ctx) throws QueryException {
        Call call = open(path, ir, ctx, false);
        try (call) {
            byte[] bytes;
            try {
                bytes = call.body().readNBytes(MAX_JSON_BODY_BYTES + 1);
            } catch (IOException e) {
                throw call.readFailure(e);
            }
            if (bytes.length > MAX_JSON_BODY_BYTES) {
                throw new QueryException(ProblemTypes.INTERNAL_ERROR, "원격 엔진의 응답이 크기 상한을 넘었다");
            }
            try {
                if (Json.parse(new String(bytes, StandardCharsets.UTF_8)) instanceof JsonObject object) {
                    return object;
                }
            } catch (JsonParseException e) {
                throw unavailable("원격 엔진의 응답이 JSON이 아니다", e);
            }
            throw unavailable("원격 엔진의 응답이 객체가 아니다", null);
        }
    }

    // --- 요청 한 번 -----------------------------------------------------------

    /**
     * 요청을 보내고 200 응답의 본문을 연다. 200이 아니면 본문의 problem을 읽어 던진다.
     *
     * <p>마감(T.2: {@code timeout} + 여유)이 되면 감시 스레드가 본문을 닫는다. 그러면 읽기가 실패하고,
     * {@link Call#readFailure}가 그것을 시간 초과로 바꾼다. 원격이 멈춰도 server 스레드가 붙잡히지 않는다.
     */
    private Call open(String path, JsonObject ir, ExecutionContext ctx, boolean stream) throws QueryException {
        Duration deadline = ctx.timeout().plus(config.timeoutGrace());
        String body = JsonObject.builder().put("ir", ir).put("context", RemoteWire.writeContext(ctx)).build()
                .toJson();
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path))
                .timeout(deadline)
                .header("Content-Type", CONTENT_TYPE_JSON)
                .header(RemoteWire.HEADER_REQUEST_ID, ctx.requestId());
        if (stream) {
            // R.1: 재선언을 이해한다고 알린다. 다중 타입 칸의 값이 빠지지 않고 행마다 제 타입으로 온다(§9.7).
            builder.header(RemoteWire.HEADER_STREAM_FEATURES, RemoteWire.FEATURE_RETYPE);
        }
        HttpRequest request = builder.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        long deadlineNanos = System.nanoTime() + deadline.toNanos();
        HttpResponse<InputStream> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (HttpTimeoutException e) {
            throw new QueryTimeoutException("원격 엔진이 마감 " + deadline.toMillis() + "ms 안에 응답하지 않았다");
        } catch (IOException e) {
            throw unavailable("원격 엔진에 연결하지 못했다", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable("원격 엔진 호출이 중단되었다", e);
        }
        Call call = new Call(response.body(), deadline);
        call.arm(deadlineNanos - System.nanoTime());
        if (response.statusCode() != 200) {
            try (call) {
                throw failureResponse(call, response.statusCode());
            }
        }
        return call;
    }

    private static QueryException failureResponse(Call call, int status) throws QueryException {
        byte[] bytes;
        try {
            bytes = call.body().readNBytes(RemoteWire.MAX_LINE_BYTES + 1);
        } catch (IOException e) {
            throw call.readFailure(e);
        }
        try {
            if (bytes.length <= RemoteWire.MAX_LINE_BYTES
                    && Json.parse(new String(bytes, StandardCharsets.UTF_8)) instanceof JsonObject problem) {
                return remoteProblem(problem);
            }
        } catch (JsonParseException | QueryException e) {
            return unavailable("원격 엔진이 HTTP " + status + "에 해석할 수 없는 본문을 보냈다", e);
        }
        return unavailable("원격 엔진이 HTTP " + status + "에 problem이 아닌 본문을 보냈다", null);
    }

    /**
     * 원격의 problem을 같은 유형의 예외로 바꾼다(§9.4). {@code limit-exceeded} + {@code limit: timeout}이면
     * 시간 초과로 구분한다.
     */
    private static QueryException remoteProblem(Json value) throws QueryException {
        if (!(value instanceof JsonObject problem)
                || !(problem.find("type").orElse(JsonNull.INSTANCE) instanceof JsonString type)) {
            throw unavailable("원격 오류가 problem 모양이 아니다", null);
        }
        String detail = problem.find("detail").orElse(JsonNull.INSTANCE) instanceof JsonString text
                ? text.value() : "원격 엔진이 거절했다";
        boolean timeout = problem.find("limit").orElse(JsonNull.INSTANCE) instanceof JsonString limit
                && RemoteWire.LIMIT_TIMEOUT.equals(limit.value());
        if (ProblemTypes.LIMIT_EXCEEDED.equals(type.value()) && timeout) {
            return new QueryTimeoutException(detail);
        }
        return new QueryException(type.value(), detail);
    }

    /** 요청 하나의 응답 본문과 그 마감 감시. */
    private final class Call implements AutoCloseable {

        private final InputStream body;
        private final Duration deadline;
        private final AtomicBoolean expired = new AtomicBoolean();
        private ScheduledFuture<?> timer;

        Call(InputStream body, Duration deadline) {
            this.body = body;
            this.deadline = deadline;
        }

        InputStream body() {
            return body;
        }

        void arm(long remainingNanos) {
            timer = watchdog.schedule(() -> {
                expired.set(true);
                closeQuietly();
            }, Math.max(0L, remainingNanos), TimeUnit.NANOSECONDS);
        }

        /** 읽기 실패의 뜻: 마감이 끊었으면 시간 초과, 아니면 연결이 끊긴 것이다(§9.4). */
        QueryException readFailure(IOException cause) {
            if (expired.get()) {
                return new QueryTimeoutException("원격 엔진이 마감 " + deadline.toMillis() + "ms 안에 끝나지 않았다");
            }
            return unavailable("원격 엔진 응답을 읽는 중 연결이 끊겼다", cause);
        }

        private void closeQuietly() {
            try {
                body.close();
            } catch (IOException e) {
                // 닫는 목적은 연결을 끊는 것이다. 닫기 실패는 이미 끊겼다는 뜻이라 더 할 일이 없다.
                LOG.log(System.Logger.Level.DEBUG, "원격 응답 본문 닫기 실패", e);
            }
        }

        @Override
        public void close() {
            if (timer != null) {
                timer.cancel(false);
            }
            closeQuietly();
        }
    }

    // --- 도우미 -------------------------------------------------------------

    private URI uri(String path) {
        return config.baseUri().resolve(path);
    }

    private static long millisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    private static Json required(JsonObject object, String name) {
        return object.find(name).orElseThrow(() -> new IllegalArgumentException(name + "가 없다"));
    }

    private static String string(JsonObject object, String name) {
        return ((JsonString) required(object, name)).value();
    }

    private static List<String> warnings(Json value) {
        List<String> out = new ArrayList<>();
        for (Json item : ((JsonArray) value).items()) {
            out.add(((JsonString) item).value());
        }
        return out;
    }

    private static QueryException unavailable(String message, Throwable cause) {
        return new QueryException(ProblemTypes.ENGINE_UNAVAILABLE, message, cause);
    }

    /** HTTP 클라이언트와 감시 스레드를 닫는다. 닫은 뒤의 호출은 엔진 없음으로 실패한다. */
    @Override
    public void close() {
        watchdog.shutdownNow();
        client.close();
    }
}
