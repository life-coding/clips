package dev.clipsplatform.bootstrap;

// com.sun.net.httpserver ↔ QueryApi. 바인딩은 얇게 둔다: 프레임워크 타입은 이 패키지 밖으로 나가지 않는다(H4 결정).
// 요청을 값(ApiRequest)으로 바꾸고, 응답은 ResponseSink로 흘려보낸다. 경로·오류 형식은 QueryApi가 정한다.

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import dev.clipsplatform.app.visibility.ops.OpsApi;
import dev.clipsplatform.app.visibility.ops.SessionCheck;
import dev.clipsplatform.app.visibility.report.ReportApi;
import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.app.visibility.search.QueryApi;
import dev.clipsplatform.app.visibility.search.ResponseAbortedException;
import dev.clipsplatform.app.visibility.search.StreamAbortCounter;
import dev.clipsplatform.data.alerting.AlertingApi;
import dev.clipsplatform.data.forwarding.ForwardingApi;
import dev.clipsplatform.platform.iam.Principal;
import dev.clipsplatform.data.query.json.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@code /api/...} 요청을 {@link QueryApi}로, {@code /api/v1/ops/...}는 {@link OpsApi}로 넘긴다.
 *
 * <p>경로로 엔드포인트를 가르지 않는다. 모든 경로를 {@code QueryApi}에 넘기고, 모르는 경로는 거기서 404 오류 본문이
 * 된다. 그래서 H3(사전·프리셋)처럼 {@code QueryApi}에 엔드포인트가 늘어도 이 바인딩은 고치지 않는다.
 *
 * <p>이 클래스가 하는 검사는 {@code QueryApi}가 할 수 없는 것뿐이다: 본문 크기 상한, UTF-8 검사, 질의 문자열 상한.
 * 본문 상한은 <b>읽기 전에</b>({@code Content-Length}) 그리고 읽는 중에(상한 + 1바이트까지만 읽는다) 본다
 * (docs/coding-rules.md §3.1 자원 고갈).
 *
 * <p>상태가 없으므로 스레드 안전하다. 요청마다 가상 스레드 하나가 이 객체를 부른다.
 */
final class ApiHandler implements HttpHandler {

    /** 질의 문자열 길이 상한. 필드 목록의 필터 파라미터 몇 개면 충분하다. */
    static final int MAX_QUERY_STRING_CHARS = 4096;

    /** 질의 파라미터 개수 상한. */
    static final int MAX_QUERY_PARAMETERS = 64;

    private static final System.Logger LOG = System.getLogger(ApiHandler.class.getName());

    private final QueryApi api;
    private final OpsApi ops;
    private final int maxRequestBytes;
    private final StreamAbortCounter aborts;
    /** 알람 API(H30). 설정 저장소(PostgreSQL)가 없으면 비어 있고, 알람 경로는 503이다. */
    private final Optional<AlertingApi> alerting;
    private final Optional<ForwardingApi> forwarding;
    /** 보고서 API(H38). 설정 저장소·작업 실행·알람이 없으면 비어 있고, 보고서 경로는 503이다. */
    private final Optional<ReportApi> reports;
    /** 인증·권한 필터와 계정 API. */
    private final AccessAssembly access;
    /** 시스템 정보·설정 백업·복원(OP2). 시스템 정보는 늘 있고, 백업 경로는 설정 저장소가 없으면 503이다. */
    private final SystemApi system;
    /** 감사 조회·CSV·무결성 검사(작업 P4). 설정 저장소가 없으면 비어 있고, 감사 경로는 503이다. */
    private final Optional<AuditApi> audit;

    /**
     * @param access 인증·권한 필터와 계정 API(작업 P3). 모든 요청이 본문을 읽기 전에 이 필터를 지난다
     */
    ApiHandler(QueryApi api, OpsApi ops, int maxRequestBytes, StreamAbortCounter aborts,
            Optional<AlertingApi> alerting, Optional<ForwardingApi> forwarding, Optional<ReportApi> reports,
            AccessAssembly access, SystemApi system, Optional<AuditApi> audit) {
        this.audit = audit;
        this.system = system;
        this.reports = reports;
        this.forwarding = forwarding;
        this.access = access;
        this.alerting = alerting;
        this.api = api;
        this.ops = ops;
        this.maxRequestBytes = maxRequestBytes;
        this.aborts = aborts;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeSink sink = new ExchangeSink(exchange);
        ApiRequest headersOnly = new ApiRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                Map.of(), headers(exchange), "");
        // 인증·권한 판정을 본문보다 먼저 한다(docs/spec/access.md §4.5.3 3단계) — 인증 전 요청에 본문 상한만큼 읽어 주지 않는다.
        AccessGate.Decision decision = access.check(headersOnly);
        if (decision.denial().isPresent()) {
            sink.send(decision.denial().get());
            return;
        }
        Optional<Principal> principal = decision.principal();
        Optional<String> sourceIp = Optional.ofNullable(exchange.getRemoteAddress())
                .map(address -> address.getAddress() == null ? address.getHostString()
                        : address.getAddress().getHostAddress());
        if (SystemApi.isUpload(headersOnly.method(), headersOnly.path())) {
            // 백업 파일 올리기: 본문이 이진이고 1 MiB보다 크다 — 문자열 본문 상한·UTF-8 검사를 거치지 않고 따로 상한(64 MiB)까지 읽는다.
            sink.send(system.upload(headersOnly, exchange.getRequestBody(), declaredLength(exchange), principal,
                    sourceIp));
            return;
        }
        Optional<Map<String, List<String>>> query = queryParameters(exchange.getRequestURI().getRawQuery());
        if (query.isEmpty()) {
            sink.send(api.badRequest(headersOnly, "질의 문자열이 상한을 넘었거나 올바르지 않다"));
            return;
        }
        String body;
        try {
            body = readBody(exchange);
        } catch (BodyTooLargeException e) {
            // 413(common.yaml §7). 남은 본문은 읽지 않는다 — HttpServer가 응답 뒤 남은 입력을 조금만 비우고 연결을 닫는다.
            sink.send(api.payloadTooLarge(headersOnly, maxRequestBytes));
            return;
        } catch (CharacterCodingException e) {
            sink.send(api.badRequest(headersOnly, "요청 본문이 UTF-8이 아니다"));
            return;
        }
        ApiRequest request = new ApiRequest(headersOnly.method(), headersOnly.path(), query.get(),
                headersOnly.headers(), body);
        if (AccessApi.handles(request.path())) {
            sink.send(access.api().map(bound -> bound.handle(request, principal, sourceIp))
                    .orElseGet(() -> Problems.of(503, "urn:problem:common.service-unavailable", "하위 구성요소를 쓸 수 없다",
                            "계정 저장소(PostgreSQL)가 구성되지 않았다", Problems.requestId(request))));
            return;
        }
        if (SystemApi.handles(request.path())) {
            sink.send(system.handle(request, principal, sourceIp));
            return;
        }
        if (AuditApi.handles(request.path())) {
            sink.send(audit.map(bound -> bound.handle(request, principal))
                    .orElseGet(() -> Problems.of(503, "urn:problem:common.service-unavailable", "하위 구성요소를 쓸 수 없다",
                            "감사 아웃박스(PostgreSQL)가 구성되지 않았다", Problems.requestId(request))));
            return;
        }
        if (AlertingApi.handles(request.path())) {
            sink.send(alerting(request, principal));
            return;
        }
        if (ReportApi.handles(request.path())) {
            reports(request, principal, sink);
            return;
        }
        if (ForwardingApi.handles(request.path())) {
            sink.send(forwarding(request, principal));
            return;
        }
        if (QueryApi.handlesSavedSearches(request.path())) {
            // 저장된 검색(J42): 주인·공유 판단에 사람이 필요하다. 테넌트는 QueryApi가 RequestIdentity에서 따로 얻는다.
            sink.send(api.savedSearches(request, AccessAssembly.savedSearchActor(principal)));
            return;
        }
        if (QueryApi.handlesJobs(request.path())) {
            // 내보내기·작업: 작업은 만든 사람에게만 보인다(jobs.yaml "권한"). 주체와 출발지 IP를 세션·연결에서 붙인다.
            sink.send(api.jobs(request, AccessAssembly.jobActor(principal, sourceIp)));
            return;
        }
        if (OpsApi.handles(request.path())) {
            // 운영 API — 설정 변경 감사의 주체·출발지 IP를 세션·연결에서 붙인다. SSE는 연결이 끝날 때까지 여기서 돌아오지 않는다. 출력 실패(클라이언트가 끊었다, 읽지 않아
            // 끊었다)는 IOException으로 HttpServer에 올라가 연결이 닫힌다 — 끊긴 스트림을 정상 종료로 보이지 않게.
            ops.handle(request, AccessAssembly.opsActor(principal, sourceIp), sink,
                    new SessionCheck(() -> access.stillAllowed(headersOnly), SessionCheck.DEFAULT_INTERVAL));
            sink.finish();
            return;
        }
        try {
            api.handle(request, sink);
        } catch (ResponseAbortedException e) {
            // 응답을 이미 내보내기 시작한 뒤의 실패다(H4 결정 2). 응답을 정상 종료하면 클라이언트가 잘린 JSON을
            // 완결된 응답으로 받는다. 그래서 마지막 조각을 보내지 않고 예외를 HttpServer로 올린다 — HttpServer는
            // 핸들러 예외를 받으면 연결을 닫는다. 원인 메시지는 로그에 쓰지 않는다(입력·내부 정보가 섞일 수 있다).
            // 서버 쪽 실패만 query.stream_aborted_total에 센다(클라이언트가 먼저 끊은 것은 세지 않는다, ops-metrics.yaml).
            aborts.record(e);
            LOG.log(System.Logger.Level.WARNING,
                    "응답 중단, 연결을 끊는다: request_id={0}, type={1}, engine={2}, server_failure={3}, 원인={4}",
                    e.requestId(), e.problemType(), e.engine().orElse("-"), e.serverFailure(),
                    e.getCause() == null ? "-" : e.getCause().getClass().getName());
            throw new IOException("응답 중단: request_id=" + e.requestId(), e);
        }
        sink.finish();
    }

    /**
     * 알람 API(/api/v1/alerts·alert-rules·notification-channels·maintenance-windows). 로그인한 주체로 부른다. 개발 우회 모드면 개발용 사용자다.
     */
    private ApiResponse alerting(ApiRequest request, Optional<Principal> principal) {
        Optional<String> requestId = request.header(ApiRequest.REQUEST_ID_HEADER);
        if (alerting.isEmpty()) {
            String id = requestId.orElse("-");
            String body = JsonObject.builder().put("type", "urn:problem:common.service-unavailable")
                    .put("title", "하위 구성요소를 쓸 수 없다").put("status", 503)
                    .put("detail", "알람 저장소(PostgreSQL)가 구성되지 않았다").put("request_id", id).build().toJson();
            return new ApiResponse(503, ApiResponse.PROBLEM_JSON, Map.of("X-Request-Id", id), body);
        }
        AlertingApi.Response response = alerting.get().handle(request.method(), request.path(),
                request.queryParameters(), requestId, request.body(), AccessAssembly.operator(principal));
        return new ApiResponse(response.status(), response.contentType(), response.headers(), response.body());
    }

    /**
     * 보고서 API(/api/v1/reports/*, H38). 파일 받기는 파일을 그대로 흘려 보낸다 — 중간에 끊기면 연결을 닫는다(ResponseSink.sendFile).
     */
    private void reports(ApiRequest request, Optional<Principal> principal, ExchangeSink sink) throws IOException {
        Optional<String> requestId = request.header(ApiRequest.REQUEST_ID_HEADER);
        if (reports.isEmpty()) {
            sink.send(Problems.of(503, "urn:problem:common.service-unavailable", "하위 구성요소를 쓸 수 없다",
                    "보고서 저장소(PostgreSQL)·작업 실행이 구성되지 않았다", Problems.requestId(request)));
            return;
        }
        ReportApi.Response response = reports.get().handle(request.method(), request.path(), request.queryParameters(),
                requestId, request.body(), ReportAssembly.actor(principal));
        if (response.file().isPresent()) {
            sink.sendFile(response.status(), response.contentType(), response.headers(), response.file().get(),
                    response.fileLength());
            sink.finish();
            return;
        }
        sink.send(new ApiResponse(response.status(), response.contentType(), response.headers(), response.body()));
    }

    /** 전송 API(/api/v1/forwarding/*, H32). 로그인한 주체로 부른다. 개발 우회 모드면 기본 테넌트의 관리자다. */
    private ApiResponse forwarding(ApiRequest request, Optional<Principal> principal) {
        Optional<String> requestId = request.header(ApiRequest.REQUEST_ID_HEADER);
        if (forwarding.isEmpty()) {
            String id = requestId.orElse("-");
            String body = JsonObject.builder().put("type", "urn:problem:common.service-unavailable")
                    .put("title", "하위 구성요소를 쓸 수 없다").put("status", 503)
                    .put("detail", "전송 설정 저장소(PostgreSQL)가 구성되지 않았다").put("request_id", id).build().toJson();
            return new ApiResponse(503, ApiResponse.PROBLEM_JSON, Map.of("X-Request-Id", id), body);
        }
        dev.clipsplatform.data.forwarding.Response response = forwarding.get().handle(request.method(),
                request.path(), requestId, request.body(), ForwardingAssembly.actor(principal));
        return new ApiResponse(response.status(), response.contentType(), response.headers(), response.body());
    }

    private static Map<String, String> headers(HttpExchange exchange) {
        Map<String, String> headers = new LinkedHashMap<>();
        // 같은 이름이 여러 번 오면 첫 값을 쓴다. 이 API가 읽는 헤더(X-Request-Id, 인증)는 한 번만 온다.
        exchange.getRequestHeaders().forEach((name, values) -> {
            if (!values.isEmpty()) {
                headers.put(name, values.get(0));
            }
        });
        return headers;
    }

    /**
     * 질의 문자열을 푼다.
     *
     * @return 파라미터. 상한을 넘었거나 퍼센트 인코딩이 깨졌으면 빈 값 — 호출자가 400으로 바꾼다
     */
    static Optional<Map<String, List<String>>> queryParameters(String rawQuery) {
        Map<String, List<String>> parameters = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return Optional.of(parameters);
        }
        if (rawQuery.length() > MAX_QUERY_STRING_CHARS) {
            return Optional.empty();
        }
        String[] pairs = rawQuery.split("&", -1);
        if (pairs.length > MAX_QUERY_PARAMETERS) {
            return Optional.empty();
        }
        try {
            for (String pair : pairs) {
                if (pair.isEmpty()) {
                    continue;
                }
                int eq = pair.indexOf('=');
                String name = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
                String value = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                parameters.computeIfAbsent(name, ignored -> new ArrayList<>()).add(value);
            }
        } catch (IllegalArgumentException e) {
            // 깨진 퍼센트 인코딩. 거절 이유만 호출자에게 알리면 되므로 예외를 더 올리지 않는다.
            return Optional.empty();
        }
        return Optional.of(parameters);
    }

    /** {@code Content-Length}. 없거나 숫자가 아니면 빈 값(읽은 양으로 판단한다). */
    private static Optional<Long> declaredLength(HttpExchange exchange) {
        String declared = exchange.getRequestHeaders().getFirst("Content-Length");
        if (declared == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(Long.parseLong(declared.strip()));
        } catch (NumberFormatException e) {
            // 숫자가 아니면 HttpServer가 이미 거절했을 값이다. 읽는 쪽 상한이 따로 지킨다.
            return Optional.empty();
        }
    }

    private String readBody(HttpExchange exchange) throws IOException, BodyTooLargeException {
        String declared = exchange.getRequestHeaders().getFirst("Content-Length");
        if (declared != null) {
            try {
                if (Long.parseLong(declared.strip()) > maxRequestBytes) {
                    throw new BodyTooLargeException();
                }
            } catch (NumberFormatException e) {
                // 숫자가 아니면 HttpServer가 이미 거절했을 값이다. 실제로 읽은 양으로 다시 판단한다.
                LOG.log(System.Logger.Level.DEBUG, "Content-Length를 숫자로 읽지 못했다. 읽은 양으로 판단한다");
            }
        }
        InputStream in = exchange.getRequestBody();
        // 상한 + 1바이트까지만 읽는다. 선언 없이(chunked) 큰 본문을 보내도 힙에 상한 이상 올리지 않는다.
        byte[] bytes = in.readNBytes(maxRequestBytes + 1);
        if (bytes.length > maxRequestBytes) {
            // 여기서 스트림을 닫지 않는다. JDK HttpServer는 요청 스트림을 닫을 때 남은 본문을 비우느라(최대 64 KiB)
            // 클라이언트를 기다리므로, 413을 보내기도 전에 막힌다. 응답을 보낸 뒤 exchange를 닫을 때 비우고, 다 비우지
            // 못하면 연결을 닫는다 — 본문을 끝까지 읽지 않는다(common.yaml §7).
            throw new BodyTooLargeException();
        }
        // 상한보다 적게 읽혔으면 이미 끝에 닿았다. 닫아도 기다리지 않는다.
        in.close();
        // 깨진 UTF-8을 대체 문자로 바꾸지 않고 거절한다. 바꾸면 사용자가 보낸 것과 다른 질의가 실행된다.
        return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
    }

    /** 본문이 상한을 넘었다. 응답은 413 {@code common.payload-too-large}다(common.yaml §7, S4). */
    private static final class BodyTooLargeException extends Exception {
        private static final long serialVersionUID = 1L;

        BodyTooLargeException() {
            super("요청 본문 상한 초과", null, false, false);
        }
    }
}
