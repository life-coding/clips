package dev.clipsplatform.data.query.content;

// spec/content/examples(새 모양 — monitor.security tabs, dashboard.overview selector, entity.ip drawer, 개체 사전)를
// 콘텐츠 팩 묶음(README §7 + H16 entities·H17 scores 멤버) 모양으로 모은다. 생성기(A18)가 새 칸을 묶기 전에 server가 새 모양을
// 펼칠 수 있는지 보는 테스트 자료다.

import dev.clipsplatform.data.query.SpecFiles;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

final class ExampleContentPack {

    private ExampleContentPack() {
    }

    /** 예제 묶음 텍스트. {@code pack_version}은 가짜 값이다. */
    static String json() {
        JsonObject constants = SpecFiles.readJson("content/examples/constants.json");
        JsonObject root = JsonObject.builder().put("schema_version", 1).put("pack_version", "sha256:examples")
                .put("constants", constants.find("constants").orElseThrow())
                .put("entities", constants.find("entities").orElseThrow())
                .put("scores", constants.find("scores").orElseThrow())
                .put("widgets", byId("widgets")).put("boards", byId("boards")).build();
        StringBuilder out = new StringBuilder();
        root.writeTo(new JsonWriter(out));
        return out.toString();
    }

    static ContentPack load() {
        return ContentPack.of(json());
    }

    private static JsonObject byId(String directory) {
        Path dir = SpecFiles.dir().resolve("content/examples").resolve(directory);
        JsonObject.Builder out = JsonObject.builder();
        List<Path> files;
        try (Stream<Path> listing = Files.list(dir)) {
            files = listing.filter(path -> path.getFileName().toString().endsWith(".json")).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException("예제 디렉터리를 읽을 수 없다: " + dir, e);
        }
        for (Path file : files) {
            JsonObject item = SpecFiles.readJson("content/examples/" + directory + "/" + file.getFileName());
            Json id = item.find("id").orElseThrow();
            out.put(((dev.clipsplatform.data.query.json.JsonString) id).value(), item);
        }
        return out.build();
    }
}
