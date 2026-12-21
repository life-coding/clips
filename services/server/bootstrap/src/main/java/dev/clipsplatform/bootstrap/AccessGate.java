package dev.clipsplatform.bootstrap;

// 인증·권한 필터 (docs/spec/access.md §4.5.3 3·4단계, spec/openapi/common.yaml §5). 요청 → 인증(쿠키 → 세션 → 주체, 없으면 401)
// → 권한(경로 틀 → 분류 → allows, 없으면 403) → 처리기. 처리기에 닿기 전에 본문도 읽지 않는다.

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.platform.authz.AccessClass;
import dev.clipsplatform.platform.authz.AccessTable;
import dev.clipsplatform.platform.authz.Authorizer;
import dev.clipsplatform.platform.iam.Principal;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * 요청 하나를 통과시킬지 정한다. 상태가 없고 스레드 안전하다(세션 조회는 {@link SessionLookup}이 스레드 안전하게 한다).
 *
 * <h2>순서와 응답</h2>
 * <ol>
 *   <li>분류가 {@code public}(로그인 하나)이면 CSRF만 보고 통과</li>
 *   <li>세션이 없거나 끝났다 → {@code 401 common.unauthorized}</li>
 *   <li>표에 없는 경로 → {@code 403 common.forbidden} (기본 거부, AC-N5)</li>
 *   <li>상태를 바꾸는 요청의 {@code Origin}(없으면 {@code Referer})이 콘솔 출처가 아니다 → {@code 403 common.forbidden} (AC-N4)</li>
 *   <li>비밀번호를 바꿔야 하는데 변경·내 정보·로그아웃이 아니다 → {@code 403 common.password-change-required} (AC-R3)</li>
 *   <li>분류가 권한 집합에 없다 → {@code 403 common.forbidden}</li>
 * </ol>
 * 401을 표 검사보다 먼저 하는 이유: 로그인하지 않은 사람에게 어떤 경로가 있는지 알려 주지 않으려고.
 */
final class AccessGate {

    /** 세션 쿠키 이름(common.yaml {@code sessionCookie}). */
    static final String SESSION_COOKIE = "session";

    /** 자동 갱신 요청 표시(access.yaml "세션") — 유휴 시계를 늘리지 않는다. */
    static final String BACKGROUND_HEADER = "x-background";

    /** 비밀번호를 바꿔야 할 때도 열리는 경로(access.yaml "로그인" 5번). 메서드 + 경로 틀. */
    private static final Set<String> PASSWORD_CHANGE_ALLOWED = Set.of("GET /api/v1/session", "DELETE /api/v1/session",
            "PUT /api/v1/session/pass" + "word");

    private static final Set<String> UNSAFE_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");

    private static final String UNAUTHORIZED = "urn:problem:common.unauthorized";
    private static final String FORBIDDEN = "urn:problem:common.forbidden";
    private static final String PASSWORD_CHANGE_REQUIRED = "urn:problem:common.password-change-required";

    /** 쿠키의 세션 식별자 → 주체. {@code IamService::authenticate}가 구현이다. 스레드 안전해야 한다. */
    @FunctionalInterface
    interface SessionLookup {
        Optional<Principal> authenticate(String token, boolean background);
    }

    /**
     * 판정.
     *
     * @param principal 통과한 주체. 인증 전 경로(로그인)면 빈 값
     * @param denial 막았으면 그 응답
     */
    record Decision(Optional<Principal> principal, Optional<ApiResponse> denial) {

        static Decision allow(Optional<Principal> principal) {
            return new Decision(principal, Optional.empty());
        }

        static Decision deny(ApiResponse response) {
            return new Decision(Optional.empty(), Optional.of(response));
        }
    }

    private final AccessTable table;
    private final SessionLookup sessions;
    private final List<String> allowedOrigins;

    /**
     * @param table 빌드 때 생성한 경로 → 분류 표
     * @param sessions 세션 조회
     * @param allowedOrigins 상태를 바꾸는 요청에 더 받아 줄 출처(소문자 {@code scheme://host[:port]}). 요청 {@code Host}와
     *        같은 출처는 늘 받는다
     */
    AccessGate(AccessTable table, SessionLookup sessions, List<String> allowedOrigins) {
        this.table = table;
        this.sessions = sessions;
        this.allowedOrigins = List.copyOf(allowedOrigins);
    }

    /**
     * 요청 하나를 본다. 본문은 보지 않는다(헤더만 채운 요청을 넘긴다).
     *
     * @param request 메서드·경로·헤더
     */
    Decision check(ApiRequest request) {
        String method = request.method();
        Optional<AccessTable.Route> route = table.find(method, request.path());
        boolean unsafe = UNSAFE_METHODS.contains(method);
        if (route.isPresent() && route.get().accessClass() == AccessClass.PUBLIC) {
            if (unsafe && !sameOrigin(request)) {
                return deny(request, 403, FORBIDDEN, "권한이 없다", "요청 출처(Origin)가 콘솔 주소와 다르다");
            }
            return Decision.allow(Optional.empty());
        }
        boolean background = request.header(BACKGROUND_HEADER).filter("1"::equals).isPresent();
        Optional<Principal> principal = sessionToken(request)
                .flatMap(token -> sessions.authenticate(token, background));
        if (principal.isEmpty()) {
            return deny(request, 401, UNAUTHORIZED, "인증이 없거나 유효하지 않다", "로그인이 필요하다 — 세션이 없거나 끝났다");
        }
        if (route.isEmpty()) {
            return deny(request, 403, FORBIDDEN, "권한이 없다", "판정 분류가 정해지지 않은 경로다");
        }
        if (unsafe && !sameOrigin(request)) {
            return deny(request, 403, FORBIDDEN, "권한이 없다", "요청 출처(Origin)가 콘솔 주소와 다르다");
        }
        if (principal.get().mustChangePassword()
                && !PASSWORD_CHANGE_ALLOWED.contains(method + " " + route.get().template())) {
            return deny(request, 403, PASSWORD_CHANGE_REQUIRED, "비밀번호를 바꿔야 한다",
                    "비밀번호를 바꾸기 전에는 비밀번호 변경·내 정보·로그아웃만 할 수 있다");
        }
        if (!Authorizer.allows(principal.get(), route.get().accessClass())) {
            return deny(request, 403, FORBIDDEN, "권한이 없다",
                    "이 경로의 분류(" + route.get().accessClass().wire() + ")가 권한 집합에 없다");
        }
        return Decision.allow(principal);
    }

    /**
     * 쿠키 헤더에서 세션 식별자를 꺼낸다. 같은 이름이 여러 번이면 <b>없는 것으로</b> 본다 — 어느 쪽을 쓸지 모호한 요청은
     * 다른 하위 도메인이 쿠키를 끼워 넣은 것일 수 있다.
     */
    static Optional<String> sessionToken(ApiRequest request) {
        Optional<String> header = request.header("cookie");
        if (header.isEmpty()) {
            return Optional.empty();
        }
        Optional<String> found = Optional.empty();
        for (String part : header.get().split(";", -1)) {
            String pair = part.strip();
            int eq = pair.indexOf('=');
            if (eq > 0 && SESSION_COOKIE.equals(pair.substring(0, eq).strip())) {
                if (found.isPresent()) {
                    return Optional.empty();
                }
                found = Optional.of(pair.substring(eq + 1).strip());
            }
        }
        return found.filter(value -> !value.isEmpty());
    }

    /**
     * CSRF 검사(AC-N4): {@code Origin}(없으면 {@code Referer})의 출처가 요청 {@code Host}와 같거나 허용 목록에 있다.
     * 둘 다 없으면 거부한다 — 브라우저는 상태를 바꾸는 요청에 {@code Origin}을 붙인다.
     */
    private boolean sameOrigin(ApiRequest request) {
        Optional<String> origin = request.header("origin").filter(value -> !"null".equals(value))
                .or(() -> request.header("referer"))
                .flatMap(AccessGate::originOf);
        if (origin.isEmpty()) {
            return false;
        }
        if (allowedOrigins.contains(origin.get())) {
            return true;
        }
        Optional<String> host = request.header("host").map(value -> value.strip().toLowerCase(Locale.ROOT));
        // MVP는 HTTP다(AC-D11). HTTPS가 서면 여기 scheme을 바꾼다(access.md §4.7).
        return host.isPresent() && origin.get().equals("http://" + host.get());
    }

    /** {@code scheme://host[:port]} 소문자. 모양이 틀리면 빈 값. */
    static Optional<String> originOf(String value) {
        try {
            URI uri = new URI(value.strip());
            if (uri.getScheme() == null || uri.getRawAuthority() == null || uri.getRawUserInfo() != null) {
                return Optional.empty();
            }
            return Optional.of((uri.getScheme() + "://" + uri.getRawAuthority()).toLowerCase(Locale.ROOT));
        } catch (URISyntaxException e) {
            // 깨진 헤더는 출처가 없는 것과 같다 — 거부 쪽으로 간다.
            return Optional.empty();
        }
    }

    private static Decision deny(ApiRequest request, int status, String type, String title, String detail) {
        return Decision.deny(Problems.of(status, type, title, detail, Problems.requestId(request)));
    }
}
