package dev.clipsplatform.data.query.catalog;

// 표시용 코드값 사전 전체 (작업 H3). 원천: :schema:model의 schema/gen/json/dictionaries.json (A3 생성물).
//
// 이 클래스에는 사전 이름·코드값이 하나도 없다. 전부 생성물에서 온다 (ADR-0009).
// 기동 때 한 번 읽어 불변으로 들고 있고, 요청마다 JSON을 파싱하지 않는다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.schema.SchemaResources;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 표시용 코드값 사전 목록. 만든 뒤에는 불변이므로 스레드 안전하다.
 *
 * <p><b>버전 태그.</b> {@link #listTag()}·{@link #tagOf}는 HTTP {@code ETag}의 원천이다. 내용 해시가 아니라
 * <b>버전</b>에서 만든다(spec/openapi/data-query.yaml). 사전 {@code version}에 생성물의 {@code schema_version}을
 * 섞는다 — module_id 사전처럼 사람이 올리지 않는 버전(대장의 {@code version}, A3 남은 문제)도 스키마가 바뀌면
 * 태그가 달라지게 하기 위해서다.
 */
public final class DisplayDictionaries {

    /** spec {@code DictionaryListResponse.dictionaries.maxItems}. */
    private static final int MAX_DICTIONARIES = 1000;

    /**
     * 목록 태그에 넣는 버전 요약의 길이(16진 문자 수). 사전 이름·버전을 늘어놓으면 사전 1000개에서 ETag 상한(256자)을
     * 넘으므로 SHA-256으로 줄인다. 64비트면 버전 조합끼리 우연히 겹칠 일이 없다.
     */
    private static final int LIST_DIGEST_HEX = 16;

    private static final Set<String> MEMBERS = Set.of("$comment", "version", "schema_version", "dictionaries");

    private final long version;
    private final long schemaVersion;
    private final List<DisplayDictionary> dictionaries;
    private final Map<String, DisplayDictionary> byName;
    private final String listTag;

    private DisplayDictionaries(long version, long schemaVersion, List<DisplayDictionary> dictionaries) {
        this.version = version;
        this.schemaVersion = schemaVersion;
        this.dictionaries = List.copyOf(dictionaries);
        Map<String, DisplayDictionary> index = new LinkedHashMap<>();
        StringBuilder versions = new StringBuilder();
        for (DisplayDictionary dictionary : dictionaries) {
            if (index.put(dictionary.name(), dictionary) != null) {
                throw new IllegalStateException("사전 이름이 겹친다: " + dictionary.name());
            }
            versions.append(dictionary.name()).append('=').append(dictionary.version()).append(';');
        }
        this.byName = Collections.unmodifiableMap(index);
        this.listTag = "dl;v=" + version + ";s=" + schemaVersion + ";h=" + digest(versions.toString());
    }

    /**
     * {@code :schema:model}의 클래스패스 리소스로 만든다. 한 번만 읽고 재사용한다.
     *
     * @throws IllegalStateException 생성물이 없거나 모양이 다르다 (빌드 구성 오류)
     */
    public static DisplayDictionaries load() {
        return Loaded.INSTANCE;
    }

    /**
     * 주어진 내용으로 만든다. 테스트가 작은 사전으로 규칙을 검증할 때 쓴다.
     *
     * @param generated gen/json/dictionaries.json 모양의 내용
     * @throws IllegalStateException 모양이 다르다
     */
    public static DisplayDictionaries of(String generated) {
        var root = ContentReader.document(generated, "dictionaries.json");
        ContentReader.allowOnly(root, MEMBERS, "dictionaries.json");
        var items = ContentReader.array(root, "dictionaries", "dictionaries.json");
        if (items.size() > MAX_DICTIONARIES) {
            throw new IllegalStateException("사전 수가 상한(" + MAX_DICTIONARIES + ")을 넘는다");
        }
        List<DisplayDictionary> dictionaries = new ArrayList<>();
        for (Json item : items.items()) {
            dictionaries.add(DisplayDictionary.read(ContentReader.object(item, "dictionaries[]")));
        }
        return new DisplayDictionaries(
                ContentReader.count(root, "version", "dictionaries.json"),
                ContentReader.count(root, "schema_version", "dictionaries.json"),
                dictionaries);
    }

    /** 생성물 순서의 사전 전체. */
    public List<DisplayDictionary> all() {
        return dictionaries;
    }

    /** 이름으로 찾는다. 없으면 빈 값. */
    public Optional<DisplayDictionary> find(String name) {
        return Optional.ofNullable(byName.get(name));
    }

    /** 생성물을 만든 스키마 레지스트리 버전. */
    public long schemaVersion() {
        return schemaVersion;
    }

    /** 목록 전체의 버전 태그. 어느 사전 하나의 버전이나 스키마 버전이 바뀌어도 달라진다. 불투명 값이다. */
    public String listTag() {
        return listTag;
    }

    /**
     * 사전 하나의 버전 태그. 불투명 값이다.
     *
     * @param dictionary 이 목록의 사전
     */
    public String tagOf(DisplayDictionary dictionary) {
        // 이름은 DictionaryName 규칙([a-z0-9_])이라 ETag에 그대로 넣어도 된다(RFC 9110 etagc).
        return "d=" + dictionary.name() + ";v=" + dictionary.version() + ";f=" + version + ";s=" + schemaVersion;
    }

    private static String digest(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, LIST_DIGEST_HEX);
        } catch (NoSuchAlgorithmException e) {
            // 모든 Java 구현은 SHA-256을 갖춰야 한다(MessageDigest 명세). 없으면 실행 환경이 깨진 것이다.
            throw new IllegalStateException("SHA-256을 쓸 수 없다", e);
        }
    }

    /** {@link #load()}의 지연 초기화. 클래스 초기화가 한 번만 일어나는 것을 이용한다. */
    private static final class Loaded {
        private static final DisplayDictionaries INSTANCE =
                of(ContentReader.resource(SchemaResources.DISPLAY_DICTIONARIES));

        private Loaded() {
        }
    }
}
