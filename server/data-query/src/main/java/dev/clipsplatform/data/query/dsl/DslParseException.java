package dev.clipsplatform.data.query.dsl;

import dev.clipsplatform.data.query.QueryException;
import java.util.List;

/**
 * DSL을 해석할 수 없다.
 *
 * <p>{@code problemType}은 보통 {@code urn:problem:data.query.dsl-parse-error}지만, 원인이 필드 쪽이면
 * {@code unknown-field}·{@code field-type-mismatch}를 쓴다. 어느 경우든 {@link #errors()}에 열 번호가
 * 있으므로 화면이 입력창의 위치를 가리킬 수 있다 (spec/openapi/data-query.yaml
 * {@code SearchRequestDsl} 설명).
 */
public final class DslParseException extends QueryException {

    private static final long serialVersionUID = 1L;

    private final transient List<DslError> errors;

    public DslParseException(String problemType, String message, List<DslError> errors) {
        super(problemType, message);
        this.errors = List.copyOf(errors);
    }

    /** 위치가 있는 세부 오류. 비어 있지 않다. */
    public List<DslError> errors() {
        return errors;
    }
}
