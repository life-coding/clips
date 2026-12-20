package dev.clipsplatform.app.visibility.ops;

// /api/v1/ops/loadgen (GET·PUT, PoC 전용) → loggen 제어 API(B1·B2 `--control-addr`)로 넘긴다.
// loggen은 같은 명세(ops-metrics.yaml)의 같은 경로를 구현한다(tools/internal/loadgen/control.go). server는 모양을
// 바꾸지 않고 전달하되, 받은 것이 JSON인지와 크기·시간 상한은 본다.

import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * loggen 제어 위임.
 *
 * <p>응답 규칙:
 * <table>
 *   <caption>loggen 응답 → server 응답</caption>
 *   <tr><th>loggen</th><th>GET</th><th>PUT</th></tr>
 *   <tr><td>200 + LoadgenState</td><td>그대로 200</td><td>그대로 200</td></tr>
 *   <tr><td>4xx·5xx + problem</td><td colspan="2">상태와 본문을 그대로(오류를 problem으로 그대로)</td></tr>
 *   <tr><td>주소 없음, 연결 실패, 시간 초과, 해석 불가</td><td>200 {@code state: unavailable}</td>
 *       <td>503 {@code data.ops.loadgen-unavailable}</td></tr>
 * </table>
 * GET이 200 {@code unavailable}인 이유: 명세의 {@code LoadgenState.state}에 "생성기에 닿을 수 없다"가 있다 — 상태
 * 조회는 그 상태를 값으로 알리고, 명령(PUT)은 실행할 수 없으므로 거절한다.
 *
 * <p>스레드 안전하다.
 */
final class LoadgenClient {

    /** loggen의 제어 경로. 명세의 경로를 그대로 쓴다(tools/internal/loadgen/control.go ControlPath). */
    static final String PATH = "/api/v1/ops/loadgen";

    private final Optional<URI> endpoint;
    private final Duration timeout;
    private final BoundedHttp http;

    LoadgenClient(Optional<URI> baseUrl, Duration timeout, BoundedHttp http) {
        this.endpoint = baseUrl.map(base -> URI.create("http://" + base.getRawAuthority() + PATH));
        this.timeout = timeout;
        this.http = http;
    }

    ApiResponse get(String requestId) {
        if (endpoint.isEmpty()) {
            return unavailableState("부하 생성기 주소가 설정되지 않았다", requestId);
        }
        Reply reply = call(BoundedHttp.get(endpoint.get(), timeout, requestId));
        return reply.response().orElseGet(() -> unavailableState(reply.reason(), requestId));
    }

    /**
     * @param body 요청 본문(LoadgenCommand). JSON 객체인지만 보고 그대로 넘긴다 — 명령 검증(모르는 필드, action)은
     *        loggen이 명세대로 한다. 두 곳에서 검증하면 규칙이 갈라진다
     */
    ApiResponse put(String body, String requestId) {
        try {
            if (!(Json.parse(body) instanceof JsonObject)) {
                return OpsProblems.problem(OpsProblems.BAD_REQUEST, "본문은 LoadgenCommand JSON 객체다", requestId);
            }
        } catch (JsonParseException e) {
            return OpsProblems.problem(OpsProblems.BAD_REQUEST, "본문이 JSON이 아니다", requestId);
        }
        if (endpoint.isEmpty()) {
            return OpsProblems.problem(OpsProblems.LOADGEN_UNAVAILABLE, "부하 생성기 주소가 설정되지 않았다", requestId);
        }
        HttpRequest request = HttpRequest.newBuilder(endpoint.get()).timeout(timeout)
                .header("X-Request-Id", requestId)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        Reply reply = call(request);
        return reply.response().orElseGet(() ->
                OpsProblems.problem(OpsProblems.LOADGEN_UNAVAILABLE, reply.reason(), requestId));
    }

    private Reply timedOut() {
        return Reply.failed("부하 생성기가 시간 상한(" + timeout.toMillis() + "ms) 안에 응답하지 않았다");
    }

    private Reply call(HttpRequest request) {
        CompletableFuture<HttpResponse<byte[]>> future = http.send(request);
        HttpResponse<byte[]> response;
        try {
            // 요청 timeout은 응답 머리까지만 덮는다. 본문까지 합쳐 같은 상한을 한 번 더 건다.
            response = future.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            return timedOut();
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return Reply.failed("요청이 중단되었다");
        } catch (ExecutionException e) {
            // 요청 timeout이 위의 기다림 상한보다 먼저 끝난 경우(같은 길이)도 시간 상한으로 알린다.
            if (BoundedHttp.timedOut(e.getCause())) {
                return timedOut();
            }
            // 원인 메시지는 담지 않는다(주소·내부 정보가 섞일 수 있다).
            return Reply.failed("부하 생성기에 연결하지 못했다");
        }
        Optional<JsonObject> body = jsonObject(response.body());
        int status = response.statusCode();
        if (body.isEmpty()) {
            return Reply.failed("부하 생성기의 응답을 해석할 수 없다(HTTP " + status + ")");
        }
        if (status == 200 && body.get().find("state").filter(JsonString.class::isInstance).isPresent()) {
            return Reply.of(OpsProblems.json(200, body.get().toJson(), sentRequestId(request)));
        }
        if (status >= 400 && status <= 599) {
            return Reply.of(new ApiResponse(status, ApiResponse.PROBLEM_JSON,
                    OpsProblems.requestIdHeader(sentRequestId(request)), body.get().toJson()));
        }
        return Reply.failed("부하 생성기가 예상하지 못한 응답을 했다(HTTP " + status + ")");
    }

    /** 응답 헤더로 돌려줄 ID는 우리가 보낸 값이다. loggen이 돌려준 헤더 값을 클라이언트에 옮기지 않는다(헤더 주입). */
    private static String sentRequestId(HttpRequest request) {
        return request.headers().firstValue("X-Request-Id").orElse("");
    }

    private static Optional<JsonObject> jsonObject(byte[] bytes) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
            return Json.parse(text) instanceof JsonObject object ? Optional.of(object) : Optional.empty();
        } catch (CharacterCodingException | JsonParseException e) {
            return Optional.empty();
        }
    }

    /** {@code LoadgenState} {@code unavailable}. */
    private static ApiResponse unavailableState(String reason, String requestId) {
        JsonObject state = JsonObject.builder().put("state", "unavailable").put("error", reason).build();
        return OpsProblems.json(200, state.toJson(), requestId);
    }

    /**
     * loggen 호출 결과.
     *
     * @param response 그대로 돌려줄 응답. 비어 있으면 닿지 못했다
     * @param reason 닿지 못한 이유(고정 문장)
     */
    private record Reply(Optional<ApiResponse> response, String reason) {
        static Reply of(ApiResponse response) {
            return new Reply(Optional.of(response), "");
        }

        static Reply failed(String reason) {
            return new Reply(Optional.empty(), reason);
        }
    }
}
