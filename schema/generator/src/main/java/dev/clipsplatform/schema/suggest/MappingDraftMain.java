package dev.clipsplatform.schema.suggest;

import dev.clipsplatform.data.schema.suggest.BoundedJson;
import dev.clipsplatform.data.schema.suggest.InputLimits;
import dev.clipsplatform.data.schema.suggest.MappingSuggester;
import dev.clipsplatform.data.schema.suggest.ModuleInput;
import dev.clipsplatform.data.schema.suggest.ModuleSuggestion;
import dev.clipsplatform.data.schema.suggest.SuggestionKnowledge;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * 일괄 매핑 초안 도구 (작업 A7). 제안 엔진({@link MappingSuggester}) 위의 얇은 명령이다.
 * {@code ./gradlew :schema:generator:mappingDraft}(write)·{@code mappingDraftCheck}(check)가 부른다.
 *
 * <p>인자: {@code <schema 디렉터리> <write|check>}. 출력은 언제나 {@code <schema>/model/mappings-draft/}다 — 출력 경로를
 * 인자로 받지 않고, 파일 이름은 {@link ModuleInput#isSafeKey}를 통과한 모듈 키로만 만든다(경로 조작 방지).
 * <ul>
 *   <li>{@code write}: 초안 {@code <모듈>.json}과 {@code REPORT.md}를 쓰고, 이제 원천에 없는 모듈의 초안은 지운다.</li>
 *   <li>{@code check}: 쓰지 않는다. 커밋된 파일이 지금 만든 것과 바이트 단위로 다르면 목록을 찍고 1로 끝난다.</li>
 * </ul>
 * 네트워크·외부 서비스를 쓰지 않는다.
 */
public final class MappingDraftMain {

    /** 출력 디렉터리(schema/ 기준). 생성기는 이 디렉터리를 읽지 않는다. */
    static final String OUTPUT_DIR = "model/mappings-draft";
    static final String REPORT_FILE = "REPORT.md";

    private MappingDraftMain() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 2 || !("write".equals(args[1]) || "check".equals(args[1]))) {
            System.err.println("사용법: MappingDraftMain <schema 디렉터리> <write|check>");
            System.exit(2);
            return;
        }
        Path schemaDir = Path.of(args[0]).toAbsolutePath().normalize();
        Path outDir = schemaDir.resolve(OUTPUT_DIR);
        SortedMap<String, String> files = render(schemaDir);
        if ("write".equals(args[1])) {
            int removed = write(outDir, files);
            System.out.println("초안 " + (files.size() - 1) + "개 + " + REPORT_FILE + " 작성: " + outDir
                    + (removed > 0 ? " (원천에 없는 초안 " + removed + "개 지움)" : ""));
            return;
        }
        List<String> stale = check(outDir, files);
        if (!stale.isEmpty()) {
            stale.forEach(name -> System.err.println("초안이 다시 만든 것과 다르다: " + name));
            System.err.println("'./gradlew :schema:generator:mappingDraft'로 다시 만들고 커밋한다");
            System.exit(1);
        }
        System.out.println("초안 최신: 파일 " + files.size() + "개");
    }

    /**
     * 초안과 보고서를 메모리에서 만든다. 키는 출력 디렉터리 안의 파일 이름, 값은 내용(UTF-8로 쓴다).
     * 같은 콘텐츠면 같은 결과다 — 테스트가 두 번 만들어 비교한다.
     */
    static SortedMap<String, String> render(Path schemaDir) {
        SuggestionKnowledge knowledge = SuggestionKnowledge.load(schemaDir);
        MappingSuggester suggester = new MappingSuggester(knowledge);
        List<ModuleInput> modules = SourceInputs.load(schemaDir);
        Map<String, ConfirmedMapping> confirmed = ConfirmedMapping.loadAll(schemaDir.resolve("model").resolve("mappings"));

        SortedMap<String, String> files = new TreeMap<>();
        List<ReportWriter.Entry> entries = new ArrayList<>();
        for (ModuleInput module : modules) {
            ModuleSuggestion suggestion = suggester.suggest(module);
            Optional<ConfirmedMapping> truth = Optional.ofNullable(confirmed.get(module.key()));
            String fileName = module.key() + ".json";
            if (files.put(fileName, DraftWriter.draft(module, suggestion, truth.isPresent())) != null) {
                throw new IllegalStateException("모듈 키 '" + module.key() + "'가 두 번 나온다");
            }
            entries.add(new ReportWriter.Entry(module, suggestion, truth));
        }
        files.put(REPORT_FILE, ReportWriter.report(entries, knowledge.tokens(),
                SuggestionKnowledge.schemaVersion(schemaDir), SuggestionKnowledge.ocsfVersion(schemaDir),
                pocTen(schemaDir)));
        return files;
    }

    /** {@code registry.json}의 {@code poc_modules} 앞 10개 — 작업 문서가 말하는 처음 확정한 PoC 10개 모듈이다. */
    private static List<String> pocTen(Path schemaDir) {
        JsonNode registry = BoundedJson.read(schemaDir.resolve("registry.json"), InputLimits.MAX_MAPPING_BYTES);
        List<String> out = new ArrayList<>();
        for (JsonNode module : registry.path("poc_modules")) {
            if (out.size() == 10) {
                break;
            }
            out.add(module.asText());
        }
        return out;
    }

    private static int write(Path outDir, SortedMap<String, String> files) throws IOException {
        Files.createDirectories(outDir);
        for (Map.Entry<String, String> file : files.entrySet()) {
            Files.writeString(resolveInside(outDir, file.getKey()), file.getValue(), StandardCharsets.UTF_8);
        }
        int removed = 0;
        for (Path existing : draftFiles(outDir)) {
            String name = String.valueOf(existing.getFileName());
            if (!files.containsKey(name)) {
                Files.delete(existing);
                removed++;
            }
        }
        return removed;
    }

    private static List<String> check(Path outDir, SortedMap<String, String> files) throws IOException {
        List<String> stale = new ArrayList<>();
        for (Map.Entry<String, String> file : files.entrySet()) {
            Path path = resolveInside(outDir, file.getKey());
            String committed = Files.exists(path) ? Files.readString(path, StandardCharsets.UTF_8) : "";
            if (!committed.equals(file.getValue())) {
                stale.add(file.getKey());
            }
        }
        if (Files.isDirectory(outDir)) {
            for (Path existing : draftFiles(outDir)) {
                String name = String.valueOf(existing.getFileName());
                if (!files.containsKey(name)) {
                    stale.add(name + " (원천에 없는 모듈)");
                }
            }
        }
        return stale;
    }

    /** 출력 디렉터리의 초안 JSON. 지울 수 있는 것은 이 도구가 만드는 모양({@code *.json})뿐이다. */
    private static List<Path> draftFiles(Path outDir) {
        try (Stream<Path> listing = Files.list(outDir)) {
            return listing.filter(p -> Files.isRegularFile(p) && String.valueOf(p.getFileName()).endsWith(".json"))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("초안 디렉터리 읽기 실패: " + outDir, e);
        }
    }

    /**
     * 출력 디렉터리 안의 파일 경로. 이름은 이미 안전한 모듈 키로 만들었지만, 한 번 더 정규화한 경로가 디렉터리 안에
     * 있는지 본다(심층 방어, docs/coding-rules.md §3.1 경로 조작).
     */
    static Path resolveInside(Path outDir, String fileName) {
        Path resolved = outDir.resolve(fileName).normalize();
        if (!java.util.Objects.equals(resolved.getParent(), outDir.normalize())) {
            throw new IllegalArgumentException("출력 디렉터리 밖을 가리키는 파일 이름이다");
        }
        return resolved;
    }
}
