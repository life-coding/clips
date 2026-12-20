package dev.clipsplatform.data.query;

import java.util.Optional;

/**
 * 결과 행 하나.
 *
 * <p><b>호출이 돌아간 뒤 이 객체를 들고 있지 않는다.</b> 엔진이 재사용할 수 있다. 보관해야 하면 복사한다.
 */
public interface ResultRow {

    /** 질의의 {@code time_range.field}에 해당하는 시각. 항상 있다. */
    long timeMicros();

    /** 이 행이 가진 필드를 훑는다. 값이 없는 필드는 들어 있지 않다. */
    ResultFieldCursor fields();

    /** 원본 바이트. 저장소가 원본을 보관하지 않으면 {@code Optional.empty()}. */
    Optional<byte[]> raw();
}
