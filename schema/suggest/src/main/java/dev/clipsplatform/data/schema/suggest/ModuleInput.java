package dev.clipsplatform.data.schema.suggest;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 제안 엔진에 넣는 모듈(로그 종류) 하나.
 *
 * <p>생성자가 상한({@link InputLimits})과 칸 이름 중복을 검사한다. 어기면 {@link IllegalArgumentException}.
 *
 * @param key         모듈 키(원천 moduleId). 초안 파일 이름이 되므로 {@link #isSafeKey(String)}를 지켜야 한다
 * @param logName     로그 이름(예: {@code 허용 로그(Traffic_Allow)}). 카테고리 추정에 쓴다
 * @param device      원천의 장비 표기(예: {@code NGFW}). 보고서에 보이기만 하고 제안에는 쓰지 않는다 — 한 장비가
 *                    탐지·상태·통계 로그를 모두 내서 근거가 못 된다. 엔진 코드에 장비 분기도 없다(ADR-0009)
 * @param fields      칸 목록. 칸 순서대로
 */
public record ModuleInput(String key, String logName, String device, List<FieldInput> fields) {

    public ModuleInput {
        InputLimits.requireName(key, "모듈 키");
        if (!isSafeKey(key)) {
            throw new IllegalArgumentException("모듈 키에 쓸 수 없는 문자가 있다(영숫자·'_'·'-'·'.'·공백, '.'로 시작 금지)");
        }
        InputLimits.requireLength(logName, InputLimits.MAX_MODULE_TEXT_CHARS, "로그 이름");
        InputLimits.requireLength(device, InputLimits.MAX_MODULE_TEXT_CHARS, "장비 표기");
        if (fields.size() > InputLimits.MAX_FIELDS_PER_MODULE) {
            throw new IllegalArgumentException("모듈 '" + key + "'의 칸 " + fields.size() + "개가 상한 "
                    + InputLimits.MAX_FIELDS_PER_MODULE + "개를 넘는다");
        }
        fields = List.copyOf(fields);
        Set<String> names = new HashSet<>();
        for (FieldInput field : fields) {
            if (!names.add(field.name())) {
                throw new IllegalArgumentException("모듈 '" + key + "'에 칸 이름 '" + field.name() + "'이 두 번 나온다");
            }
        }
    }

    /**
     * 파일 이름으로 써도 되는 모듈 키인가. 경로 조작을 막는다(docs/coding-rules.md §3.1): 구분자({@code /}, {@code \})와
     * 드라이브 문자({@code :})가 없고 {@code .}으로 시작하지 않는다(그래서 {@code ..}도 안 된다).
     * 원천에 공백이 든 키가 있어({@code Global System Quarantine_Block}) 공백은 허용한다.
     */
    public static boolean isSafeKey(String key) {
        if (key.isEmpty() || key.charAt(0) == '.' || key.charAt(0) == ' ' || key.charAt(key.length() - 1) == ' ') {
            return false;
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            boolean ok = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
                    || c == '_' || c == '-' || c == '.' || c == ' ';
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
