package dev.clipsplatform.data.schema.suggest.content;

import java.util.List;
import java.util.Optional;

/**
 * 공통 모델 필드 하나. 3계층(공통·카테고리·장비 고유) 모두 이 모양으로 다룬다
 * (docs/architecture.md §4.2).
 *
 * @param name       저장·질의에 쓰는 평탄화된 이름 (예: {@code src_ip})
 * @param type       표준 타입
 * @param collation  문자열 비교 규칙. {@code ci} | {@code cs} | {@code n/a} (미결정 I3의 결정)
 * @param layer      어느 계층의 필드인가
 * @param category   {@link Layer#CATEGORY}일 때 카테고리 이름, 아니면 빈 문자열
 * @param module     {@link Layer#DEVICE}일 때 모듈 키, 아니면 빈 문자열
 * @param journal    {@code header:<칸>}이면 JournalRecord 헤더에 있고 Field로 담지 않는다. {@code field}면 Field로 담는다
 * @param ocsfPath   OCSF 경로와의 대응. 평탄화 컬럼명과의 대응을 기록해 둔다 (A1 산출물 §2)
 * @param enumValues 값이 닫힌 목록이면 그 목록, 아니면 빈 목록
 * @param dictionary 코드값 사전 이름(있으면)
 */
public record ModelField(
        String name,
        StandardType type,
        String collation,
        Layer layer,
        String category,
        String module,
        String journal,
        String ocsfPath,
        boolean required,
        List<String> enumValues,
        String dictionary,
        String description) {

    public ModelField {
        // 콘텐츠는 읽은 뒤 바뀌지 않는다. 방어적 복사를 생성자에 두어 불변을
        // 구조로 보장한다 (docs/coding-rules.md §4 Java: 불변을 기본으로 한다).
        enumValues = List.copyOf(enumValues);
    }

    public enum Layer {
        /** 1계층: 모든 로그가 가지는 필드. */
        COMMON,
        /** 2계층: 카테고리별 필드. */
        CATEGORY,
        /** 3계층: 원래 이름을 유지하는 장비 고유 필드. */
        DEVICE
    }

    /** 값이 JournalRecord 헤더에 있으면 비어 있지 않은 헤더 칸 이름을 돌려준다. */
    public Optional<String> journalHeaderField() {
        return journal.startsWith("header:")
                ? Optional.of(journal.substring("header:".length()))
                : Optional.empty();
    }

    /** Journal의 {@code repeated Field}로 담기는 필드인가. */
    public boolean storedAsField() {
        return journalHeaderField().isEmpty();
    }
}
