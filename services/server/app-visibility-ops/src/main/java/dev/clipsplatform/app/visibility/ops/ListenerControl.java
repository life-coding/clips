package dev.clipsplatform.app.visibility.ops;

// POST /api/v1/ops/listeners, DELETE /api/v1/ops/listeners/{id} → ingest의 POST·DELETE /internal/listeners (S4).
//
// server는 본문을 바꾸지 않고 넘기며, ingest의 판단(201·204, 400·409·413·422)을 그대로 돌려준다. 바꾸는 것은 둘뿐이다:
// 성공 응답의 Listener에 process·instance를 채우고, ingest에 닿지 못한 경우를 503으로 알린다(ops-metrics.yaml).

import dev.clipsplatform.app.visibility.search.ApiRequest;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * 리스너 추가·중지 위임. 상태가 없고 스레드 안전하다({@link BoundedHttp}가 스레드 안전하다).
 *
 * <p><b>대상 ingest 고르기</b>(ops-metrics.yaml {@code createListener}): 수집 대상 중 {@code ingest}가 하나면 그것,
 * 둘 이상이면 {@code instance} 질의 인자로 고른다. 생략했는데 하나가 아니면, 또는 수집하지 않는 이름이면 400이다.
 */
final class ListenerControl {

    /** ingest 내부 API 경로 (ops-metrics.yaml {@code /internal/listeners}). */
    static final String INTERNAL_PATH = "/internal/listeners";

    /** ingest의 판단이라 그대로 돌려주는 상태 (ops-metrics.yaml "ingest의 400·409·413·422 그대로 전달한다"). */
    private static final Set<Integer> PASS_THROUGH = Set.of(400, 409, 413, 422);

    /** {@code ListenerInstance}: 1~64자. 응답 헤더(Location)에 들어가므로 수집 대상 이름 규칙으로 좁혀 비교한다. */
    private static final int MAX_INSTANCE_LENGTH = 64;

    private final List<ScrapeTarget> targets;
    private final BoundedHttp http;
    /** ingest 요청 하나의 시간 상한(설정 {@code app.visibility.ops.listeners.timeout}). */
    private final Duration timeout;
    /** 대상이 지표에 적은 instance(설정에 없을 때 쓴다). 수집기의 최신 스냅샷에서 읽는다. */
    private final Function<ScrapeTarget, Optional<String>> reportedInstance;

    ListenerControl(List<ScrapeTarget> targets, Duration timeout, BoundedHttp http,
            Function<ScrapeTarget, Optional<String>> reportedInstance) {
        this.targets = targets.stream().filter(target -> ListenerView.INGEST.equals(target.process())).toList();
        this.timeout = timeout;
        this.http = http;
        this.reportedInstance = reportedInstance;
    }

    /** {@code POST /api/v1/ops/listeners}. */
    ApiResponse create(ApiRequest request, String requestId) {
        Choice choice = choose(request, requestId);
        if (choice.rejected().isPresent()) {
            return choice.rejected().get();
        }
        ScrapeTarget target = choice.target().orElseThrow();
        HttpRequest forward = HttpRequest.newBuilder(internalUri(target, INTERNAL_PATH)).timeout(timeout)
                .header("X-Request-Id", requestId)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(request.body(), StandardCharsets.UTF_8))
                .build();
        Optional<HttpResponse<byte[]>> response = call(forward);
        if (response.isEmpty()) {
            return unreachable(requestId);
        }
        int status = response.get().statusCode();
        if (status == 201) {
            return created(response.get().body(), target, choice.instance(), requestId);
        }
        return failure(status, response.get().body(), requestId);
    }

    /** {@code DELETE /api/v1/ops/listeners/{id}}. 멱등이다(ingest가 없는 리스너에도 204를 준다). */
    ApiResponse delete(String id, ApiRequest request, String requestId) {
        if (!ListenerView.LISTENER_ID.matcher(id).matches()) {
            // 경로 칸이 명세 규칙(Listener.id)에 맞지 않는다. 그대로 ingest 경로에 붙이지 않는다(경로 조작).
            return OpsProblems.problem(OpsProblems.BAD_REQUEST, "리스너 id 규칙에 맞지 않는다", requestId);
        }
        Choice choice = choose(request, requestId);
        if (choice.rejected().isPresent()) {
            return choice.rejected().get();
        }
        HttpRequest forward = HttpRequest.newBuilder(internalUri(choice.target().orElseThrow(),
                        INTERNAL_PATH + "/" + id)).timeout(timeout)
                .header("X-Request-Id", requestId)
                .DELETE()
                .build();
        Optional<HttpResponse<byte[]>> response = call(forward);
        if (response.isEmpty()) {
            return unreachable(requestId);
        }
        int status = response.get().statusCode();
        if (status == 204) {
            return new ApiResponse(204, ApiResponse.JSON, OpsProblems.requestIdHeader(requestId), "");
        }
        return failure(status, response.get().body(), requestId);
    }

    /**
     * {@code instance} 인자로 대상 ingest를 고른다.
     *
     * @return 고른 대상과 그 instance 이름(있으면), 또는 거절 응답
     */
    Choice choose(ApiRequest request, String requestId) {
        Optional<String> wanted = request.queryParameter("instance");
        if (wanted.isPresent()) {
            String name = wanted.get();
            if (name.isEmpty() || name.length() > MAX_INSTANCE_LENGTH) {
                return Choice.reject(OpsProblems.problem(OpsProblems.BAD_REQUEST, "instance는 1~64자다", requestId));
            }
            List<ScrapeTarget> matched = new ArrayList<>();
            for (ScrapeTarget target : targets) {
                if (instanceOf(target).filter(name::equals).isPresent()) {
                    matched.add(target);
                }
            }
            if (matched.size() != 1) {
                // 받은 값을 문장에 넣지 않는다(응답에 입력을 되돌리지 않는다).
                return Choice.reject(OpsProblems.problem(OpsProblems.BAD_REQUEST,
                        "server가 수집하는 ingest의 instance가 아니다", requestId));
            }
            return ready(matched.get(0), requestId);
        }
        if (targets.isEmpty()) {
            return Choice.reject(OpsProblems.problem(OpsProblems.SERVICE_UNAVAILABLE,
                    "수집 대상에 ingest가 없다", requestId));
        }
        if (targets.size() > 1) {
            return Choice.reject(OpsProblems.problem(OpsProblems.BAD_REQUEST,
                    "ingest가 여럿이다. instance 질의 인자로 고른다", requestId));
        }
        return ready(targets.get(0), requestId);
    }

    private Choice ready(ScrapeTarget target, String requestId) {
        if (target.baseUrl().isEmpty()) {
            return Choice.reject(OpsProblems.problem(OpsProblems.SERVICE_UNAVAILABLE,
                    "그 ingest는 이 구성에서 쓰지 않는다(주소가 없다)", requestId));
        }
        return new Choice(Optional.of(target), instanceOf(target), Optional.empty());
    }

    /** 설정의 instance가 우선이다. 없으면 프로세스가 지표에 적은 값(SnapshotAssembler와 같은 규칙). */
    private Optional<String> instanceOf(ScrapeTarget target) {
        return target.instance().isPresent() ? target.instance() : reportedInstance.apply(target);
    }

    private static URI internalUri(ScrapeTarget target, String path) {
        // 설정 주소는 http://host:port만 허용된다(ScrapeTarget.checkBaseUrl). 경로는 이 클래스가 정한 값뿐이다.
        return URI.create("http://" + target.baseUrl().orElseThrow().getRawAuthority() + path);
    }

    /** 요청을 보내고 기다린다. 닿지 못했거나 시간 상한을 넘었으면 빈 값. */
    private Optional<HttpResponse<byte[]>> call(HttpRequest request) {
        CompletableFuture<HttpResponse<byte[]>> future = http.send(request);
        try {
            // 요청 timeout은 응답 머리까지만 덮는다. 본문까지 합쳐 같은 상한을 한 번 더 건다.
            return Optional.of(future.get(timeout.toNanos(), TimeUnit.NANOSECONDS));
        } catch (TimeoutException e) {
            future.cancel(true);
            return Optional.empty();
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (ExecutionException e) {
            // 연결 거절·끊김·시간 상한·본문 상한 초과. 원인 메시지는 담지 않는다(주소·내부 정보가 섞일 수 있다).
            return Optional.empty();
        }
    }

    private static ApiResponse unreachable(String requestId) {
        return OpsProblems.problem(OpsProblems.SERVICE_UNAVAILABLE, "ingest에 닿을 수 없다", requestId);
    }

    /**
     * 201: ingest의 {@code Listener}에 {@code process}·{@code instance}를 채워 돌려준다. ingest가 그 칸을 적었어도
     * server가 아는 값으로 덮는다(명세: "server가 채운다"). S5에서 리스너 계약이 뺀 {@code device_type}·{@code format_version}은
     * 지운다 — ingest-go는 D4 전까지 그 칸을 돌려주지만 응답 {@code Listener}는 닫힌 잎이라 그대로 넘기면 계약을 어긴다.
     */
    private static ApiResponse created(byte[] body, ScrapeTarget target, Optional<String> instance,
            String requestId) {
        Optional<JsonObject> listener = jsonObject(body);
        Optional<String> id = listener.flatMap(object -> object.find("id"))
                .filter(JsonString.class::isInstance).map(value -> ((JsonString) value).value())
                .filter(value -> ListenerView.LISTENER_ID.matcher(value).matches());
        if (listener.isEmpty() || id.isEmpty()) {
            // 열었는데 무엇을 열었는지 모른다. 성공으로 꾸미지 않는다 — 운영자가 목록에서 확인해야 한다.
            return OpsProblems.problem(OpsProblems.INTERNAL_ERROR,
                    "ingest가 리스너를 열었다고 했지만 응답을 해석할 수 없다. 목록에서 확인한다", requestId);
        }
        Map<String, Json> members = new LinkedHashMap<>(listener.get().members());
        members.put("process", Json.of(target.process()));
        members.remove("instance");
        // S5: 리스너는 장비 유형·포맷 버전을 갖지 않는다(docs/spec/ingest-config.md IC-R1). H9가 저장 방식으로 바꿀 때까지의 맞춤.
        members.remove("device_type");
        members.remove("format_version");
        instance.ifPresent(name -> members.put("instance", Json.of(name)));
        Map<String, String> headers = OpsProblems.requestIdHeader(requestId);
        // 같은 id가 여러 ingest에 있을 수 있으므로 instance를 아는 경우 경로에 붙인다(GET /{id}의 instance 규칙).
        // 지표에서 온 이름은 헤더·URL에 안전한 문자만일 때 붙인다(헤더 주입 방지, 설정 값은 이미 이 규칙이다).
        headers.put("Location", OpsApi.LISTENER_PREFIX + id.get() + instance
                .filter(name -> ListenerView.LISTENER_ID.matcher(name).matches())
                .map(name -> "?instance=" + name).orElse(""));
        return new ApiResponse(201, ApiResponse.JSON, headers, new JsonObject(members).toJson());
    }

    /**
     * 201·204가 아닌 응답.
     *
     * <ul>
     *   <li>400·409·413·422: ingest의 problem을 그대로 준다. 본문이 problem 모양이 아니면 ingest 결함이므로 503이다</li>
     *   <li>404·405: 그 ingest가 관리 API를 열지 않았다(D1·E1 이전, 또는 지표 주소가 루프백이 아니다) → 503</li>
     *   <li>그 밖(5xx 등): ingest 쪽 실패. 원인을 옮기지 않고 500이다</li>
     * </ul>
     */
    private static ApiResponse failure(int status, byte[] body, String requestId) {
        if (PASS_THROUGH.contains(status)) {
            Optional<JsonObject> problem = jsonObject(body).filter(object -> object.find("type")
                    .filter(JsonString.class::isInstance).isPresent());
            if (problem.isPresent()) {
                return new ApiResponse(status, ApiResponse.PROBLEM_JSON, OpsProblems.requestIdHeader(requestId),
                        problem.get().toJson());
            }
            return OpsProblems.problem(OpsProblems.SERVICE_UNAVAILABLE,
                    "ingest의 거절 응답을 해석할 수 없다(HTTP " + status + ")", requestId);
        }
        if (status == 404 || status == 405) {
            return OpsProblems.problem(OpsProblems.SERVICE_UNAVAILABLE,
                    "그 ingest가 리스너 관리 API를 열지 않았다", requestId);
        }
        return OpsProblems.problem(OpsProblems.INTERNAL_ERROR,
                "ingest가 리스너 요청을 처리하지 못했다(HTTP " + status + ")", requestId);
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

    /**
     * 대상 고르기의 결과.
     *
     * @param target 고른 ingest
     * @param instance 그 ingest의 instance 이름(설정 또는 지표). 하나뿐이고 이름이 없으면 빈 값
     * @param rejected 고르지 못했을 때의 응답
     */
    record Choice(Optional<ScrapeTarget> target, Optional<String> instance, Optional<ApiResponse> rejected) {

        static Choice reject(ApiResponse response) {
            return new Choice(Optional.empty(), Optional.empty(), Optional.of(response));
        }
    }
}
