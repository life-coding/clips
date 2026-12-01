package dev.clipsplatform.app.visibility.search;

// 요청의 engine 값 검사. 출처: spec/openapi/data-query.yaml의 EngineName.

import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.SafeText;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.Optional;
import java.util.regex.Pattern;

/** 엔진 이름을 읽는다. */
final class EngineNames {

    /**
     * 출처: spec/openapi/data-query.yaml {@code EngineName}의 {@code pattern}.
     *
     * <p>열거로 닫지 않는 이유는 엔진 추가가 같은 메이저 버전의 "추가"여야 하기 때문이다(ADR-0008).
     * 그래서 <b>등록부를 찾기 전에 문자 규칙을 먼저 본다.</b> 아무 문자열이나 등록부 조회와
     * 오류 메시지로 흘러들지 않게 하는 장치다.
     */
    private static final Pattern PATTERN = Pattern.compile("^[a-z][a-z0-9-]{0,31}$");

    private EngineNames() {
    }

    /**
     * 요청 본문의 {@code engine}. 없으면 빈 값이고, 그때는 서버가 기본 엔진을 고른다.
     *
     * @throws QueryException 문자 규칙에 맞지 않는다
     */
    static Optional<String> read(JsonObject body, String pointer) throws QueryException {
        Optional<String> name = JsonRequests.optionalString(body, "engine", pointer);
        if (name.isPresent()) {
            require(name.get(), pointer + "/engine");
        }
        return name;
    }

    /** @throws QueryException 문자 규칙에 맞지 않는다 */
    static void require(String name, String pointer) throws QueryException {
        if (!PATTERN.matcher(name).matches()) {
            throw JsonRequests.badRequest(pointer,
                    "엔진 이름은 소문자·숫자·붙임표 32자 이내다: " + SafeText.safe(name));
        }
    }
}
