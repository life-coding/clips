package dev.clipsplatform.data.query.source;

import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.ir.Source;
import java.util.Optional;

/**
 * 레코드가 아닌 원천의 닫힌 이름 공간을 원천 이름으로 찾는다(spec/ir/README.md §4 4.12). 콘텐츠 펼치기(§4.11·§4.30)처럼 원천을
 * 글자로 받는 곳이 쓴다.
 *
 * <p>상태가 없어 스레드 안전하다.
 */
public final class SourceFields {

    private SourceFields() {
    }

    /**
     * @param wireName IR 원천 이름({@code attacks}·{@code entities} …)
     * @return 그 원천의 필드 레지스트리. {@code records}(스키마 레지스트리가 소유)·모르는 이름이면 빈 값
     */
    public static Optional<FieldRegistry> of(String wireName) {
        return Source.fromWireName(wireName).flatMap(source -> switch (source) {
            case ATTACKS -> Optional.of(AttackSource.REGISTRY);
            case ENTITIES -> Optional.of(EntitySource.REGISTRY);
            case RECORDS -> Optional.<FieldRegistry>empty();
        });
    }
}
