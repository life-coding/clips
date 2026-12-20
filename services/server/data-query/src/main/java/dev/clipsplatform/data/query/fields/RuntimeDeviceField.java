package dev.clipsplatform.data.query.fields;

import java.util.Objects;

/**
 * 실행 중 등록한 로그 유형(사용자 모듈, ADR-0011 §9)의 장비 고유 칸 하나. 빌드 생성물에 없어 {@link SchemaFieldRegistry}가
 * 모른다(H13).
 *
 * @param name 질의 이름(공통·카테고리·헤더 이름과 겹치면 {@code dev.<이름>}, ingest 컴파일러와 같은 규칙)
 * @param type 값 타입
 * @param category 그 모듈의 카테고리(저장 테이블)
 * @param moduleId 모듈 코드(10억 이상)
 * @param moduleKey 모듈 키({@code user_<module_id>})
 */
public record RuntimeDeviceField(String name, FieldType type, String category, long moduleId, String moduleKey) {

    public RuntimeDeviceField {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(category, "category");
        Objects.requireNonNull(moduleKey, "moduleKey");
    }
}
