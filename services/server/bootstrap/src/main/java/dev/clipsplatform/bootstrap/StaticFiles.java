package dev.clipsplatform.bootstrap;

// 콘솔 정적 파일(web 빌드 결과)을 API와 같은 출처로 내준다(docs/spec/operations.md §5 T9, 작업 OP1).
// 같은 출처라 브라우저가 상태를 바꾸는 요청에 붙이는 Origin이 요청 Host와 같다 — CSRF 검사(AccessGate, AC-N4)를 그대로 지난다.

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * {@code GET}·{@code HEAD}로 오는 {@code /api}·{@code /internal} 밖의 경로를 정적 파일로 답하고, 나머지는 {@code api}에 넘긴다.
 *
 * <p><b>인증 필터보다 앞에 있다.</b> 로그인 화면을 그리는 파일은 로그인 전에 받아야 하고, 이 파일들에는 사용자 데이터가 없다(빌드
 * 산출물뿐). 데이터는 모두 {@code /api}로만 오고 거기서 인증·권한을 본다.
 *
 * <p>경로 조작을 막는다(docs/coding-rules.md §3.1): 경로 조각에 {@code .}·{@code ..}·빈 조각·{@code \}·NUL·점으로 시작하는 이름이
 * 있으면 404이고, 찾은 파일의 실제 경로(심볼릭 링크를 따라간 뒤)가 루트 밖이면 404다. 파일 이름 확장자가 없는 경로는 화면 주소
 * (SPA 라우트)로 보고 {@code index.html}을 준다.
 *
 * <p>상태가 없어 스레드 안전하다.
 */
final class StaticFiles implements HttpHandler {

    /** 화면 시작 파일. 빌드 결과(vite build)의 맨 위에 있다. */
    static final String INDEX = "index.html";

    /**
     * 해시가 붙은 빌드 파일 디렉터리(vite 기본 {@code assets/}). 내용이 바뀌면 이름이 바뀌므로 오래 캐시해도 된다. 나머지
     * (특히 index.html)는 판을 올렸을 때 바로 새 것을 받게 매번 다시 확인시킨다.
     */
    private static final String HASHED_PREFIX = "/assets/";

    /** URL 경로 상한. 화면 주소·빌드 파일 이름은 짧다 — 긴 경로를 파일 시스템까지 가져가지 않는다. */
    static final int MAX_PATH_CHARS = 1024;

    private static final Map<String, String> CONTENT_TYPES = Map.ofEntries(
            Map.entry("html", "text/html; charset=utf-8"),
            Map.entry("js", "text/javascript; charset=utf-8"),
            Map.entry("mjs", "text/javascript; charset=utf-8"),
            Map.entry("css", "text/css; charset=utf-8"),
            Map.entry("json", "application/json"),
            Map.entry("map", "application/json"),
            Map.entry("webmanifest", "application/manifest+json"),
            Map.entry("txt", "text/plain; charset=utf-8"),
            Map.entry("svg", "image/svg+xml"),
            Map.entry("png", "image/png"),
            Map.entry("jpg", "image/jpeg"),
            Map.entry("jpeg", "image/jpeg"),
            Map.entry("gif", "image/gif"),
            Map.entry("webp", "image/webp"),
            Map.entry("ico", "image/x-icon"),
            Map.entry("woff", "font/woff"),
            Map.entry("woff2", "font/woff2"),
            Map.entry("wasm", "application/wasm"));

    private final Path root;
    private final HttpHandler api;

    private StaticFiles(Path root, HttpHandler api) {
        this.root = root;
        this.api = api;
    }

    /**
     * @param directory 빌드 결과 디렉터리({@code platform.http.static_dir}). {@value #INDEX}가 있어야 한다
     * @param api 정적 파일이 아닌 요청을 넘길 곳
     * @throws IOException 디렉터리가 없거나 {@value #INDEX}가 없다 — 설치가 틀렸으므로 기동을 멈춘다
     */
    static StaticFiles open(Path directory, HttpHandler api) throws IOException {
        Path real = directory.toRealPath();
        if (!Files.isDirectory(real) || !Files.isRegularFile(real.resolve(INDEX))) {
            throw new IOException(ServerConfig.HTTP_STATIC_DIR + ": " + directory + "에 " + INDEX + "가 없다");
        }
        return new StaticFiles(real, api);
    }

    /** 이 요청을 정적 파일로 답하는가. API·내부 경로와 상태를 바꾸는 요청은 늘 API 쪽이다. */
    static boolean serves(String method, String path) {
        boolean read = "GET".equals(method) || "HEAD".equals(method);
        return read && !path.equals("/api") && !path.startsWith("/api/") && !path.startsWith("/internal/");
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        if (path == null || !serves(method, path)) {
            api.handle(exchange);
            return;
        }
        try (exchange) {
            Optional<Path> file = resolve(path);
            if (file.isEmpty()) {
                notFound(exchange);
                return;
            }
            send(exchange, file.get(), path.startsWith(HASHED_PREFIX), "HEAD".equals(method));
        }
    }

    /** 요청 경로 → 루트 안의 보통 파일. 없거나 받을 수 없는 경로면 빈 값. */
    Optional<Path> resolve(String path) throws IOException {
        if (path.length() > MAX_PATH_CHARS || !path.startsWith("/")) {
            return Optional.empty();
        }
        String relative = path.substring(1);
        if (relative.isEmpty() || relative.endsWith("/")) {
            return Optional.of(root.resolve(INDEX));
        }
        String[] segments = relative.split("/", -1);
        for (String segment : segments) {
            if (segment.isEmpty() || segment.startsWith(".") || segment.indexOf('\\') >= 0 || segment.indexOf('\0') >= 0
                    || segment.indexOf(':') >= 0) {
                return Optional.empty();
            }
        }
        Path candidate = root.resolve(relative).normalize();
        if (!candidate.startsWith(root)) {
            return Optional.empty();
        }
        if (Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.of(candidate);
        }
        if (Files.isRegularFile(candidate)) {
            // 심볼릭 링크다. 링크가 가리키는 실제 파일이 루트 안일 때만 준다.
            Path real = candidate.toRealPath();
            return real.startsWith(root) ? Optional.of(real) : Optional.empty();
        }
        // 확장자 없는 마지막 조각은 화면 주소다(예: /monitor/system). 클라이언트 라우터가 그린다.
        return segments[segments.length - 1].indexOf('.') < 0 ? Optional.of(root.resolve(INDEX)) : Optional.empty();
    }

    private static void send(HttpExchange exchange, Path file, boolean hashed, boolean head) throws IOException {
        long size = Files.size(file);
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", contentType(file));
        headers.set("Cache-Control", hashed ? "public, max-age=31536000, immutable" : "no-cache");
        securityHeaders(headers);
        if (head) {
            headers.set("Content-Length", Long.toString(size));
            exchange.sendResponseHeaders(200, -1);
            return;
        }
        exchange.sendResponseHeaders(200, size == 0 ? -1 : size);
        if (size > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                Files.copy(file, out);
            }
        }
    }

    private static void notFound(HttpExchange exchange) throws IOException {
        byte[] body = "404 not found\n".getBytes(StandardCharsets.UTF_8);
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "text/plain; charset=utf-8");
        securityHeaders(headers);
        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(404, -1);
            return;
        }
        exchange.sendResponseHeaders(404, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    /**
     * 콘솔 화면 보호 헤더. 다른 사이트가 콘솔을 틀 안에 넣어 누르게 하는 공격(clickjacking)을 막고, 주소(세션 화면 경로)를
     * 다른 출처로 보내지 않는다. API 응답의 nosniff와 같은 이유로 형식 추측도 끈다.
     */
    private static void securityHeaders(Headers headers) {
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("X-Frame-Options", "DENY");
        headers.set("Referrer-Policy", "same-origin");
    }

    static String contentType(Path file) {
        Path fileName = file.getFileName();
        String name = fileName == null ? "" : fileName.toString();
        int dot = name.lastIndexOf('.');
        String extension = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        return CONTENT_TYPES.getOrDefault(extension, "application/octet-stream");
    }
}
