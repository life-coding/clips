package dev.clipsplatform.platform.authz;

// 경로 → 판정 분류 표 (docs/spec/access.md §4.5.3 1·4단계). 표 자체는 빌드 때 계약에서 생성한 access-table.tsv다
// (generator 소스셋의 AccessTableGenerator). 여기서는 읽어 들이고 요청 경로를 경로 틀에 맞춘다.

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 경로 → 분류 표. 불변이고 스레드 안전하다.
 *
 * <h2>왜 맞추지 못한 경로가 빈 값인가</h2>
 *
 * 기본 거부(AC-N5)다. 표에 없는 경로·모양이 이상한 경로({@code ..}, 빈 칸, 너무 긴 경로)는 분류를 주지 않고,
 * 필터는 분류가 없으면 거부한다. 처리기가 어떻게 경로를 해석하든 판정이 먼저 막는다.
 *
 * <h2>비용</h2>
 *
 * 메서드·칸 수로 먼저 나눠 후보가 몇 개뿐이다. 요청마다 할당은 경로를 칸으로 나누는 것 하나다(AC-N12 0.1 ms 안).
 */
public final class AccessTable {

    /** 생성물의 클래스패스 위치. 생성 작업(build.gradle.kts {@code generateAccessTable})의 출력 경로와 같다. */
    public static final String RESOURCE = "/dev/clipsplatform/platform/authz/access-table.tsv";

    /**
     * 판정할 경로 길이 상한(문자). 계약에서 가장 긴 경로 틀이 100자 안팎이고 경로 변수도 짧다(ID ≤ 64).
     * 이보다 긴 경로는 맞출 것도 없이 거부한다 — 적대적 입력에 칸 나누기 비용을 쓰지 않는다.
     */
    static final int MAX_PATH_CHARS = 2048;

    /** 생성물 한 줄의 칸 수: 메서드, 경로 틀, 권한 문자열(없으면 {@code -}), 분류, 계약 파일. */
    private static final int COLUMNS = 5;

    private final Map<String, List<Route>> byMethodAndSize;
    private final int size;

    private AccessTable(List<Route> routes) {
        Map<String, List<Route>> grouped = new HashMap<>();
        for (Route route : routes) {
            grouped.computeIfAbsent(key(route.method(), route.segments().size()), ignored -> new ArrayList<>())
                    .add(route);
        }
        // 같은 칸 수끼리는 앞 칸부터 "글자 그대로인 칸"이 경로 변수보다 앞서게 세운다. 그래야
        // /api/v1/logs/export/estimate가 /api/v1/logs/export/{jobId}보다 먼저 맞는다(OpenAPI의 경로 우선순위와 같다).
        Map<String, List<Route>> sorted = new HashMap<>();
        grouped.forEach((key, list) -> {
            List<Route> copy = new ArrayList<>(list);
            copy.sort(Route.SPECIFIC_FIRST);
            sorted.put(key, List.copyOf(copy));
        });
        this.byMethodAndSize = Map.copyOf(sorted);
        this.size = routes.size();
    }

    /**
     * 빌드 때 생성한 표를 읽는다.
     *
     * @throws IllegalStateException 생성물이 없거나 모양이 틀렸다 — 빌드가 잘못됐다. 판정 없이 뜨면 모든 경로가
     *         거부되므로 기동을 멈추는 편이 낫다
     */
    public static AccessTable load() {
        try (InputStream in = AccessTable.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("판정 표 생성물이 클래스패스에 없다: " + RESOURCE);
            }
            return parse(new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)));
        } catch (IOException e) {
            throw new IllegalStateException("판정 표 생성물을 읽을 수 없다: " + RESOURCE, e);
        }
    }

    /** 줄 목록으로 만든다(테스트용). */
    public static AccessTable of(List<Route> routes) {
        return new AccessTable(routes);
    }

    static AccessTable parse(BufferedReader reader) throws IOException {
        List<Route> routes = new ArrayList<>();
        String line;
        int number = 0;
        while ((line = reader.readLine()) != null) {
            number++;
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] columns = line.split("\t", -1);
            if (columns.length != COLUMNS) {
                throw new IllegalStateException("판정 표 " + number + "번째 줄의 칸 수가 " + COLUMNS + "가 아니다");
            }
            int row = number;
            AccessClass accessClass = AccessClass.of(columns[3])
                    .orElseThrow(() -> new IllegalStateException("판정 표 " + row + "번째 줄: 모르는 분류"));
            Optional<String> permission = "-".equals(columns[2]) ? Optional.empty() : Optional.of(columns[2]);
            routes.add(Route.of(columns[0], columns[1], permission, accessClass));
        }
        if (routes.isEmpty()) {
            throw new IllegalStateException("판정 표가 비었다");
        }
        return new AccessTable(routes);
    }

    /** 표의 줄 수. */
    public int size() {
        return size;
    }

    /**
     * 요청 경로에 맞는 경로 틀.
     *
     * @param method HTTP 메서드(대소문자 무시)
     * @param path 질의 문자열을 뺀 경로(퍼센트 인코딩을 푼 것). 적대적 입력이다
     * @return 맞는 줄. 표에 없거나 모양이 이상하면 빈 값 — 호출자는 거부한다
     */
    public Optional<Route> find(String method, String path) {
        Optional<List<String>> segments = segments(path);
        if (segments.isEmpty()) {
            return Optional.empty();
        }
        List<Route> candidates = byMethodAndSize.get(key(method.toUpperCase(Locale.ROOT), segments.get().size()));
        if (candidates == null) {
            return Optional.empty();
        }
        for (Route route : candidates) {
            if (route.matches(segments.get())) {
                return Optional.of(route);
            }
        }
        return Optional.empty();
    }

    /** 경로를 칸으로 나눈다. 빈 칸·{@code .}·{@code ..}·제어 문자가 있으면 빈 값이다. */
    private static Optional<List<String>> segments(String path) {
        if (path == null || path.length() < 2 || path.length() > MAX_PATH_CHARS || path.charAt(0) != '/') {
            return Optional.empty();
        }
        List<String> segments = new ArrayList<>();
        int start = 1;
        for (int i = 1; i <= path.length(); i++) {
            if (i == path.length() || path.charAt(i) == '/') {
                String segment = path.substring(start, i);
                if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                    return Optional.empty();
                }
                segments.add(segment);
                start = i + 1;
            } else if (Character.isISOControl(path.charAt(i))) {
                return Optional.empty();
            }
        }
        return Optional.of(segments);
    }

    private static String key(String method, int segments) {
        return method + " " + segments;
    }

    /**
     * 표의 한 줄.
     *
     * @param method HTTP 메서드(대문자)
     * @param template 경로 틀({@code /api/v1/users/{userId}})
     * @param permission {@code x-permission}. 없으면 빈 값(인증 전·로그인만 경로)
     * @param accessClass 분류
     * @param segments 경로 틀을 칸으로 나눈 것. 중괄호로 싸인 칸이 경로 변수다
     */
    public record Route(String method, String template, Optional<String> permission, AccessClass accessClass,
            List<String> segments) {

        static final Comparator<Route> SPECIFIC_FIRST = (left, right) -> {
            for (int i = 0; i < left.segments.size(); i++) {
                boolean leftParameter = isParameter(left.segments.get(i));
                boolean rightParameter = isParameter(right.segments.get(i));
                if (leftParameter != rightParameter) {
                    return leftParameter ? 1 : -1;
                }
            }
            return left.template.compareTo(right.template);
        };

        public Route {
            segments = List.copyOf(segments);
        }

        /**
         * 경로 틀에서 만든다.
         *
         * @throws IllegalArgumentException 경로 틀이 {@code /}로 시작하지 않거나 빈 칸이 있다
         */
        public static Route of(String method, String template, Optional<String> permission,
                AccessClass accessClass) {
            if (template.length() < 2 || template.charAt(0) != '/') {
                throw new IllegalArgumentException("경로 틀은 /로 시작한다: " + template);
            }
            List<String> segments = new ArrayList<>();
            for (String part : template.substring(1).split("/", -1)) {
                if (part.isEmpty()) {
                    throw new IllegalArgumentException("경로 틀에 빈 칸이 있다: " + template);
                }
                if (part.startsWith("{") != part.endsWith("}") || part.indexOf('{', 1) >= 0) {
                    // 칸 일부만 변수인 틀(a{b})은 계약에 없다. 맞추는 법을 정하지 않았으니 받지 않는다.
                    throw new IllegalArgumentException("경로 변수는 칸 전체여야 한다: " + template);
                }
                segments.add(part);
            }
            return new Route(method.toUpperCase(Locale.ROOT), template, permission, accessClass, segments);
        }

        /** 경로 <b>틀</b>의 칸이 변수인가. 요청 경로의 칸에는 부르지 않는다(요청 경로에는 중괄호가 올 수 있다). */
        private static boolean isParameter(String templateSegment) {
            return templateSegment.startsWith("{");
        }

        boolean matches(List<String> path) {
            for (int i = 0; i < segments.size(); i++) {
                String expected = segments.get(i);
                if (!isParameter(expected) && !expected.equals(path.get(i))) {
                    return false;
                }
            }
            return true;
        }
    }
}
