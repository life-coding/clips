package dev.clipsplatform.data.realtime;

// 공유 Journal 설정 파일(/etc/clips/journal.json) 읽기. ingest·forwarder(Go, journal/go/shared.go)와 같은 규칙이다 — 세 프로세스가
// 같은 파일 하나를 읽어 모드를 바꿀 때 Journal 위치가 갈라지지 않게(docs/spec/operations.md §4.4, 작업 OP1 T8).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** 공유 Journal 설정 파일 로더. 상태가 없다. */
final class SharedJournalSettings {

    /** Journal 설정 키 앞머리(ADR-0008, journal/README.md §2). */
    static final String KEY_PREFIX = "data.journal.";

    /** 파일 상한. Go 쪽(journal/go/shared.go maxSharedFileBytes)과 같다 — 키 수십 개면 수 KB다. */
    static final int MAX_FILE_BYTES = 64 * 1024;

    private SharedJournalSettings() {
    }

    /**
     * 파일을 읽는다. 형식은 {@code {"settings": {"data.journal.…": "값", …}}}이고 {@code data.journal.*} 키만 둘 수 있다.
     * 값의 뜻은 검사하지 않는다 — 쓰는 쪽(ingest)이 모든 키를 검사하고, 이 프로세스는 root·spill_root만 쓴다.
     *
     * @return 키-값(바꿀 수 없다)
     * @throws IOException 읽을 수 없다
     * @throws IllegalArgumentException 상한을 넘었거나 모양이 틀렸다. 메시지에 값은 넣지 않는다
     */
    static Map<String, String> load(Path file) throws IOException {
        byte[] body;
        try (InputStream in = Files.newInputStream(file)) {
            body = in.readNBytes(MAX_FILE_BYTES + 1);
        }
        if (body.length > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("공유 Journal 설정 파일이 상한 " + MAX_FILE_BYTES + "바이트를 넘는다: " + file);
        }
        try {
            return parse(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(body)).toString());
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("공유 Journal 설정 파일이 UTF-8이 아니다: " + file, e);
        }
    }

    /** 본문을 해석한다. 규칙은 {@link #load}와 같다. */
    static Map<String, String> parse(String text) {
        Json document;
        try {
            document = Json.parse(text);
        } catch (JsonParseException e) {
            throw new IllegalArgumentException("공유 Journal 설정 파일이 JSON이 아니다", e);
        }
        if (!(document instanceof JsonObject root) || !root.names().equals(Set.of("settings"))
                || !(root.find("settings").orElseThrow() instanceof JsonObject settings)) {
            throw new IllegalArgumentException("공유 Journal 설정 파일은 {\"settings\": {…}} 하나만 가진다");
        }
        Map<String, String> values = new HashMap<>();
        for (String name : new TreeSet<>(settings.names())) {
            if (!name.startsWith(KEY_PREFIX)) {
                throw new IllegalArgumentException("공유 Journal 설정 파일에 " + KEY_PREFIX + " 밖의 키가 있다: " + name);
            }
            if (!(settings.find(name).orElseThrow() instanceof JsonString value)) {
                throw new IllegalArgumentException(name + "의 값은 문자열이다");
            }
            values.put(name, value.value());
        }
        return Map.copyOf(values);
    }

    /**
     * 공유 값을 자기 설정 앞에 합친다. 같은 키가 양쪽에 있으면 거절한다(operations.md §4.4 — 두 값이 갈라지지 않게).
     *
     * @param shared 공유 파일 값
     * @param own 자기 설정(속성 파일 + 시스템 속성). 바꾸지 않는다
     * @return 합친 새 맵
     * @throws IllegalArgumentException 같은 키가 있다. 메시지에 키 이름만 넣는다
     */
    static Map<String, String> merge(Map<String, String> shared, Map<String, String> own) {
        List<String> duplicated = shared.keySet().stream().filter(own::containsKey).sorted().toList();
        if (!duplicated.isEmpty()) {
            throw new IllegalArgumentException(String.join(", ", duplicated)
                    + " 키가 공유 Journal 설정 파일과 자기 설정에 함께 있다 — 공유 파일에만 둔다");
        }
        Map<String, String> merged = new HashMap<>(own);
        merged.putAll(shared);
        return merged;
    }
}
