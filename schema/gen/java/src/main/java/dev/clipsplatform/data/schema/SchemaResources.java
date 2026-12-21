// 이 파일은 생성물이다. 손으로 고치지 않는다.
// 생성: ./gradlew :schema:generator:generate  (입력: schema/의 선언형 콘텐츠)
// 관련 문서: schema/README.md, ADR-0009(장비 중립성), spec/journal/record.proto
package dev.clipsplatform.data.schema;

import java.io.InputStream;
import java.util.List;

/**
 * :schema:model jar에 클래스패스 리소스로 들어 있는 schema/ 콘텐츠의 경로.
 *
 * <p>경로는 클래스패스 루트 기준이고 앞에 '/'가 없다. 원본은 저장소의 같은 상대 경로
 * (앞의 "schema/"를 뗀 schema/ 아래)이고, 빌드가 원본에서 가져와 넣는다.
 * JSON 파싱은 쓰는 쪽 몫이다 — 이 모듈은 외부 의존성이 0이다.
 *
 * <p>스레드 안전: 상수뿐이고 {@link #open(String)}은 상태가 없다.
 */
public final class SchemaResources {

    /** 질의에서 쓸 수 있는 이름 색인. kind: common | category | alias | device (schema/model/field-index.json). */
    public static final String FIELD_INDEX = "schema/model/field-index.json";

    /** module_id 코드값 사전 (원천 159개 모듈 전체) (schema/dictionaries/module-id.json). */
    public static final String MODULE_ID = "schema/dictionaries/module-id.json";

    /** device_type 코드값 사전 (schema/dictionaries/device-type.json). */
    public static final String DEVICE_TYPE = "schema/dictionaries/device-type.json";

    /** 표시용 코드값 사전. dictionaries[]의 항목 하나가 spec Dictionary 하나 (schema/gen/json/dictionaries.json). */
    public static final String DISPLAY_DICTIONARIES = "schema/gen/json/dictionaries.json";

    /** 범위별 검색 프리셋. 범위 키는 코드값 (schema/gen/json/search-presets.json). */
    public static final String SEARCH_PRESETS = "schema/gen/json/search-presets.json";

    /** 콘텐츠 팩 묶음(위젯·화면·상수). 키는 id, 이름 → 코드 풀이는 쓰는 쪽 몫 (schema/gen/json/content-pack.json). */
    public static final String CONTENT_PACK = "schema/gen/json/content-pack.json";

    /** 기본 알람 룰 묶음. rules의 키는 룰 id, 값은 alert-rule.schema.json 모양 그대로 (schema/gen/json/alert-rules.json). */
    public static final String ALERT_RULES = "schema/gen/json/alert-rules.json";

    /** 위 경로 전체. 선언 순서다. */
    public static final List<String> ALL = List.of(FIELD_INDEX, MODULE_ID, DEVICE_TYPE, DISPLAY_DICTIONARIES, SEARCH_PRESETS, CONTENT_PACK, ALERT_RULES);

    private SchemaResources() {
    }

    /**
     * 리소스를 연다. 호출자가 닫는다.
     *
     * @param path 이 클래스의 상수 중 하나
     * @throws IllegalArgumentException path가 이 클래스의 상수가 아닐 때. 임의 경로를
     *         클래스패스에서 읽는 통로가 되지 않게 막는다
     * @throws IllegalStateException 리소스가 클래스패스에 없을 때 (빌드 구성 오류)
     */
    public static InputStream open(String path) {
        if (!ALL.contains(path)) {
            throw new IllegalArgumentException("SchemaResources의 경로가 아니다: " + path);
        }
        InputStream in = SchemaResources.class.getResourceAsStream("/" + path);
        if (in == null) {
            throw new IllegalStateException("클래스패스 리소스가 없다: " + path
                    + " — :schema:model에 의존하는지 본다");
        }
        return in;
    }
}
