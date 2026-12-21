package dev.clipsplatform.platform.authz.generator;

// 빌드 때 계약(spec/openapi/*.yaml)에서 경로 → 판정 분류 표를 만든다 (spec/openapi/common.yaml §5, docs/spec/access.md §4.5.3 1단계).
// 실행: platform-authz build.gradle.kts의 generateAccessTable. 결과는 main 리소스 access-table.tsv로 jar에 들어간다.
//
// 대상이 아닌 계약은 common.yaml §5 "대상이 아닌 계약"과 spec/verify s28NotUserFacing이 같은 목록이다.

import dev.clipsplatform.platform.authz.AccessClass;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * 표 생성기. 상태가 없다.
 *
 * <p>빌드를 <b>실패</b>시키는 것: 같은 (메서드, 경로)가 두 계약에서 다른 분류, 분류 {@code public}인데 {@code security: []}가
 * 아님(또는 거꾸로), 권한 문자열 모양이 틀림. 셋 다 그대로 두면 운영에서 엉뚱한 경로가 열리거나 막힌다.
 *
 * <p>분류가 없는 사용자 경로는 표에 넣지 않는다 — 런타임이 기본 거부한다(AC-N5). 빠진 표기는 spec/verify
 * {@code TestS28EveryUserOperationIsClassified}가 계약 쪽에서 먼저 잡는다.
 */
public final class AccessTableGenerator {

    /** 사용자 권한 판정의 대상이 아닌 계약(common.yaml §5). */
    static final Set<String> NOT_USER_FACING = Set.of(
            "common.yaml",       // 경로 없음
            "ingest.yaml",       // 장비 토큰 — ingest가 연다
            "loadgen.yaml",      // 측정 도구가 직접 연다
            "remote-query.yaml"  // 프로세스 사이(/internal/*)
    );

    private static final List<String> METHODS = List.of("get", "put", "post", "delete", "patch", "head", "options");

    /** ADR-0003 {@code <도메인>:<리소스>:<동작>}. spec/verify s28PermissionRe와 같다. */
    private static final Pattern PERMISSION = Pattern.compile("^[a-z][a-z0-9-]*:[a-z][a-z0-9-]*:[a-z]+$");

    private AccessTableGenerator() {
    }

    /**
     * @param args {@code <spec/openapi 디렉터리> <출력 파일>}
     * @throws IOException 읽기·쓰기 실패
     * @throws IllegalStateException 계약이 위 규칙을 어겼다 — 빌드가 실패한다
     */
    public static void main(String[] args) throws IOException {
        if (args.length != 2) {
            throw new IllegalArgumentException("사용법: AccessTableGenerator <spec/openapi 디렉터리> <출력 파일>");
        }
        Path out = Path.of(args[1]);
        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.writeString(out, render(generate(Path.of(args[0]))), StandardCharsets.UTF_8);
    }

    /**
     * 표 한 줄.
     *
     * @param method 대문자 메서드
     * @param path 경로 틀
     * @param permission {@code x-permission}
     * @param accessClass 분류
     * @param file 출처 계약 파일
     */
    public record Row(String method, String path, Optional<String> permission, AccessClass accessClass, String file) {
    }

    /**
     * 디렉터리의 계약 전부에서 표를 만든다.
     *
     * @return (메서드, 경로) 순으로 정렬한 줄
     */
    public static List<Row> generate(Path openapiDir) throws IOException {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(openapiDir, "*.yaml")) {
            stream.forEach(files::add);
        }
        files.sort(null);
        if (files.isEmpty()) {
            throw new IllegalStateException("계약 파일이 없다: " + openapiDir);
        }
        Map<String, Row> rows = new TreeMap<>();
        for (Path file : files) {
            String name = file.getFileName().toString();
            if (NOT_USER_FACING.contains(name)) {
                continue;
            }
            for (Row row : rowsOf(name, load(file))) {
                String key = row.path() + " " + row.method();
                Row existing = rows.putIfAbsent(key, row);
                if (existing != null && existing.accessClass() != row.accessClass()) {
                    throw new IllegalStateException(row.method() + " " + row.path() + ": " + existing.file() + "는 "
                            + existing.accessClass().wire() + ", " + name + "는 " + row.accessClass().wire()
                            + " — 같은 경로의 분류가 계약마다 다르다");
                }
            }
        }
        return List.copyOf(rows.values());
    }

    private static Map<String, Object> load(Path file) throws IOException {
        // 우리 계약이지만 YAML 태그로 임의 객체를 만들지 못하게 안전한 생성자만 쓴다.
        Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Object document = yaml.load(reader);
            if (!(document instanceof Map<?, ?> map)) {
                throw new IllegalStateException(file.getFileName() + ": 최상위가 맵이 아니다");
            }
            return cast(map);
        }
    }

    /** 계약 하나의 줄. {@code /internal/*}과 분류 없는 연산은 뺀다. */
    static List<Row> rowsOf(String file, Map<String, Object> document) {
        List<Row> rows = new ArrayList<>();
        if (!(document.get("paths") instanceof Map<?, ?> paths)) {
            return rows;
        }
        for (Map.Entry<?, ?> entry : paths.entrySet()) {
            String path = String.valueOf(entry.getKey());
            if (path.startsWith("/internal/") || !(entry.getValue() instanceof Map<?, ?> item)) {
                continue;
            }
            for (String method : METHODS) {
                if (item.get(method) instanceof Map<?, ?> operation) {
                    rowOf(file, method.toUpperCase(java.util.Locale.ROOT), path, cast(operation))
                            .ifPresent(rows::add);
                }
            }
        }
        return rows;
    }

    private static Optional<Row> rowOf(String file, String method, String path, Map<String, Object> operation) {
        String where = file + " " + method + " " + path;
        Optional<String> permission = text(operation.get("x-permission"));
        Optional<String> declaredClass = text(operation.get("x-access-class"));
        if (permission.isPresent() && !PERMISSION.matcher(permission.get()).matches()) {
            throw new IllegalStateException(where + ": x-permission이 <도메인>:<리소스>:<동작> 형식이 아니다");
        }
        if (declaredClass.isPresent() && AccessClass.of(declaredClass.get()).isEmpty()) {
            throw new IllegalStateException(where + ": 모르는 x-access-class " + declaredClass.get());
        }
        Optional<AccessClass> accessClass = AccessClass.classify(permission, declaredClass);
        if (accessClass.isEmpty()) {
            return Optional.empty();
        }
        boolean openSecurity = operation.get("security") instanceof List<?> list && list.isEmpty();
        if ((accessClass.get() == AccessClass.PUBLIC) != openSecurity) {
            throw new IllegalStateException(where + ": 분류 public과 security: []가 함께 가야 한다 — 인증 없이 열리는 경로가 "
                    + "한쪽에만 적혔다");
        }
        return Optional.of(new Row(method, path, permission, accessClass.get(), file));
    }

    /** 탭으로 가른 표. 첫 줄들은 주석이다. */
    static String render(List<Row> rows) {
        StringBuilder out = new StringBuilder();
        out.append("# 생성물 — 손으로 고치지 않는다. 원본: spec/openapi/*.yaml (platform-authz generateAccessTable)\n");
        out.append("# method\tpath\tx-permission\taccess-class\tfile\n");
        for (Row row : rows) {
            out.append(row.method()).append('\t').append(row.path()).append('\t')
                    .append(row.permission().orElse("-")).append('\t').append(row.accessClass().wire()).append('\t')
                    .append(row.file()).append('\n');
        }
        return out.toString();
    }

    private static Optional<String> text(Object value) {
        return value instanceof String string && !string.isBlank() ? Optional.of(string.strip()) : Optional.empty();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> map) {
        // SnakeYAML이 만든 맵의 키는 문자열이다(계약 YAML). 값 쪽은 쓰는 곳에서 instanceof로 다시 본다.
        return (Map<String, Object>) map;
    }
}
