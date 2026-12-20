package dev.clipsplatform.data.query.ir;

import dev.clipsplatform.data.query.QueryException;
import java.util.List;

/**
 * IR이 스키마나 의미 규칙을 어겼다.
 *
 * <p>{@link #errors()}는 위치가 있는 세부 오류다. API 계층이 RFC 9457의 {@code errors[]}로 옮긴다.
 */
public final class IrException extends QueryException {

    private static final long serialVersionUID = 1L;

    private final transient List<IrError> errors;

    public IrException(String problemType, String message, List<IrError> errors) {
        super(problemType, message);
        this.errors = List.copyOf(errors);
    }

    public IrException(String problemType, String pointer, String reason) {
        this(problemType, reason, List.of(new IrError(pointer, reason)));
    }

    public List<IrError> errors() {
        return errors;
    }
}
