package dev.clipsplatform.data.store.clickhouse.http;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ClickHouse HTTP 인터페이스에 붙는 얇은 클라이언트. JDK {@link HttpClient}만 쓴다.
 *
 * <p><b>왜 공식 Java 클라이언트가 아닌가:</b> 필요한 것은 "문 하나 보내기, RowBinary로 넣기, 결과를 스트림으로
 * 읽기, 질의 취소"뿐이다. 공식 클라이언트(client-v2)는 Apache HttpClient·압축 라이브러리 등 전이 의존성을 함께
 * 끌고 오고, 그 위에서도 RowBinary 인코딩·매개변수 바인딩은 결국 직접 다뤄야 한다. JDK만 쓰면 새 외부 의존성이
 * 0이고 데이터 경로에서 무엇이 할당되는지 다 보인다.
 *
 * <p><b>매개변수 바인딩:</b> SQL에 값을 이어 붙이지 않는다. 문에는 {@code {name:Type}} 자리표만 두고 값은
 * {@code param_name} URL 매개변수로 보낸다(ClickHouse가 타입에 맞춰 읽는다). 식별자는 호출자가 검증된 것만 쓴다.
 *
 * <p><b>자격 증명</b>은 {@code X-ClickHouse-User}·{@code X-ClickHouse-Key} 헤더로만 보낸다. URL은 서버·프록시
 * 로그에 남는다. {@link #toString()}과 예외 메시지에 비밀번호가 들어가지 않는다.
 *
 * <p>스레드 안전하다({@link HttpClient}가 스레드 안전하고 나머지는 불변이다).
 */
public final class ClickHouseConnection {

    private static final Pattern ERROR_CODE = Pattern.compile("Code: (\\d+)");
    private static final Pattern PARAM_NAME = Pattern.compile("[a-z][a-z0-9_]{0,31}");
    private static final int MAX_ERROR_CHARS = 2000;

    private final URI base;
    private final String database;
    private final String user;
    private final String password;
    private final Duration requestTimeout;
    private final HttpClient http;

    /**
     * @param url            예: {@code http://127.0.0.1:18123}. 경로·쿼리는 붙이지 않는다
     * @param database       접속의 기본 DB. 질의의 테이블 이름은 이 DB에서 찾는다
     * @param requestTimeout 요청 하나의 상한. 질의별 상한이 더 짧으면 그쪽을 쓴다
     */
    public ClickHouseConnection(String url, String database, String user, String password,
            Duration connectTimeout, Duration requestTimeout) {
        this.base = URI.create(Objects.requireNonNull(url, "url"));
        if (base.getScheme() == null || !(base.getScheme().equals("http") || base.getScheme().equals("https"))) {
            throw new IllegalArgumentException("http 또는 https URL이어야 한다");
        }
        this.database = Objects.requireNonNull(database, "database");
        this.user = Objects.requireNonNull(user, "user");
        this.password = Objects.requireNonNull(password, "password");
        this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
        this.http = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
    }

    public String database() {
        return database;
    }

    /** 문을 실행하고 본문 전체를 문자열로 받는다. DDL·짧은 질의용. */
    public String execute(String sql) throws IOException {
        return execute(sql, Map.of(), Map.of(), requestTimeout);
    }

    /**
     * 문을 실행하고 본문 전체를 문자열로 받는다.
     *
     * @param params   {@code {name:Type}} 자리표의 값. 이름은 {@code [a-z][a-z0-9_]*}
     * @param settings ClickHouse 설정(URL 매개변수). 값은 호출자가 정한 상수·숫자다
     */
    public String execute(String sql, Map<String, String> params, Map<String, String> settings, Duration timeout)
            throws IOException {
        HttpResponse<String> response = send(post(uri(params, settings, null), sql, timeout),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw error(response.statusCode(), response.body());
        }
        return response.body();
    }

    /**
     * 질의는 URL로, 데이터는 본문으로 보낸다(INSERT ... FORMAT RowBinary).
     *
     * @param body   보낼 바이트. {@code length}까지만 보낸다(버퍼를 재사용하기 위해)
     */
    public void insert(String sql, Map<String, String> settings, byte[] body, int length) throws IOException {
        Map<String, String> all = new LinkedHashMap<>(settings);
        all.put("query", sql);
        HttpRequest request = builder(uri(Map.of(), all, null), requestTimeout)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body, 0, length))
                .build();
        HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw error(response.statusCode(), response.body());
        }
    }

    /**
     * 결과를 스트림으로 받는다. 호출자가 스트림을 닫는다 — 다 읽기 전에 닫으면 연결이 끊기고 서버가 질의를
     * 취소한다({@code cancel_http_readonly_queries_on_client_close}).
     *
     * @param queryId 취소({@link #kill})에 쓸 질의 ID
     */
    public Response stream(String sql, Map<String, String> params, Map<String, String> settings, String queryId,
            Duration timeout) throws IOException {
        HttpResponse<InputStream> response = send(post(uri(params, settings, queryId), sql, timeout),
                HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            String body;
            try (InputStream in = response.body()) {
                body = new String(in.readNBytes(MAX_ERROR_CHARS * 4), StandardCharsets.UTF_8);
            }
            throw error(response.statusCode(), body);
        }
        return new Response(response.body(), response.headers().firstValue("X-ClickHouse-Summary").orElse(""));
    }

    /** 스트림 응답. {@code summary}는 응답 헤더의 진행 요약(JSON)이다. */
    public record Response(InputStream body, String summary) {
    }

    /**
     * 질의를 서버 쪽에서 취소한다. 시간 상한을 넘긴 질의가 서버 자원을 계속 쓰지 않게 한다(query-engine.md §3.6).
     * 실패해도 던지지 않는다 — 취소는 최선을 다하는 정리이고, 원래 오류를 가리면 안 된다.
     */
    public boolean kill(String queryId) {
        try {
            execute("KILL QUERY WHERE query_id = {qid:String} ASYNC", Map.of("qid", queryId), Map.of(),
                    Duration.ofSeconds(5));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** {@code SELECT 1}이 짧은 시간 안에 돌아오는가. */
    public boolean ping(Duration timeout) {
        try {
            return "1\n".equals(execute("SELECT 1", Map.of(), Map.of(), timeout));
        } catch (IOException e) {
            return false;
        }
    }

    @Override
    public String toString() {
        return "ClickHouseConnection[" + base + ", database=" + database + ", user=" + user + "]";
    }

    private URI uri(Map<String, String> params, Map<String, String> settings, String queryId)
            throws ClickHouseException {
        StringBuilder query = new StringBuilder("database=").append(encode(database));
        if (queryId != null) {
            query.append("&query_id=").append(encode(queryId));
        }
        for (Map.Entry<String, String> setting : settings.entrySet()) {
            query.append('&').append(encode(setting.getKey())).append('=').append(encode(setting.getValue()));
        }
        for (Map.Entry<String, String> param : params.entrySet()) {
            if (!PARAM_NAME.matcher(param.getKey()).matches()) {
                throw new IllegalArgumentException("매개변수 이름 규칙에 맞지 않는다: " + param.getKey());
            }
            query.append("&param_").append(param.getKey()).append('=').append(encode(param.getValue()));
        }
        String root = base.toString().endsWith("/") ? base.toString() : base + "/";
        if (root.length() + 1 + query.length() > MAX_URI_CHARS) {
            throw new ClickHouseException(ClickHouseException.REQUEST_TOO_LARGE, 0,
                    "요청 URL이 " + MAX_URI_CHARS + "자를 넘는다(매개변수가 너무 크다)");
        }
        return URI.create(root + "?" + query);
    }

    /**
     * 보낼 URL 길이 상한. ClickHouse 기본 {@code http_max_uri_size}가 1 MiB이고 넘으면 연결을 끊는다(오류 본문 없이 — 연결 실패로
     * 보인다). 요청 줄의 나머지("POST ", " HTTP/1.1")를 위해 여유를 둔다.
     */
    static final int MAX_URI_CHARS = 1_000_000;

    private HttpRequest post(URI uri, String sql, Duration timeout) {
        return builder(uri, timeout).POST(HttpRequest.BodyPublishers.ofString(sql, StandardCharsets.UTF_8)).build();
    }

    private HttpRequest.Builder builder(URI uri, Duration timeout) {
        Duration effective = timeout.compareTo(requestTimeout) < 0 ? timeout : requestTimeout;
        return HttpRequest.newBuilder(uri)
                .timeout(effective)
                .header("X-ClickHouse-User", user)
                .header("X-ClickHouse-Key", password);
    }

    private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws IOException {
        try {
            return http.send(request, handler);
        } catch (HttpTimeoutException e) {
            throw new ClickHouseException(ClickHouseException.TIMEOUT_EXCEEDED, 0, "요청 시간 상한을 넘었다");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ClickHouseException("요청이 중단되었다", e);
        } catch (IOException e) {
            throw new ClickHouseException("ClickHouse에 연결할 수 없다: " + base, e);
        }
    }

    private static ClickHouseException error(int status, String body) {
        String text = body.length() > MAX_ERROR_CHARS ? body.substring(0, MAX_ERROR_CHARS) : body;
        Matcher m = ERROR_CODE.matcher(text);
        int code = m.find() ? Integer.parseInt(m.group(1)) : ClickHouseException.UNKNOWN;
        return new ClickHouseException(code, status, text.strip());
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /**
     * 문자열 매개변수 값을 ClickHouse 매개변수 형식(TSV 이스케이프)으로 바꾼다.
     *
     * <p>{@code param_x}의 String 값은 TSV 규칙으로 읽힌다. 백슬래시·탭·줄바꿈을 이스케이프하지 않으면 값이
     * 바뀌거나 읽기가 실패한다.
     */
    public static String escapeParam(String value) {
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '\t' -> out.append("\\t");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\0' -> out.append("\\0");
                case '\'' -> out.append("\\'");
                default -> out.append(c);
            }
        }
        return out.toString();
    }
}
