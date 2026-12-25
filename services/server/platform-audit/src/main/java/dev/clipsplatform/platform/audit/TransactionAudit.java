package dev.clipsplatform.platform.audit;

// 변경을 한 모듈의 트랜잭션 안에 감사를 넣는 이음매 (ADR-0006 §결정 3, access.md AC-N10·AC-D13, 작업 P5).
//
// 문제: 수신 설정·장비 변경은 data-ingest-config·device-registry가 자기 트랜잭션을 열고 닫는다. 바꾼 결과(전후)는 그 모듈이 돌려준
// 뒤에야 HTTP 쪽(app-visibility-ops)이 안다. 커밋 뒤에 감사를 따로 쓰면 "변경은 남고 감사는 없다"가 생긴다.
//
// 그래서 HTTP 쪽이 "이 변경의 감사는 이렇게 만든다"를 이 이음매에 걸어 두고 모듈을 부른다. 모듈의 쓰기 틀(Tx.write,
// DeviceRegistry.write)은 커밋 **직전에** beforeCommit(tx, 결과)를 부른다 — 감사가 같은 트랜잭션에 들어가고, 감사 쓰기가 실패하면
// 예외가 올라가 변경까지 되돌아간다(fail closed).
//
// 왜 스레드 지역 값인가: 모든 모듈 메서드에 "감사 만들기"를 인자로 더하면 공개 API 수십 개가 바뀐다(다른 작업자의 파일 포함).
// 요청 하나의 범위 안에서만 살고(around가 finally로 지운다) 요청이 한 스레드(가상 스레드)에서 끝까지 돌므로 새지 않는다.
// 전역 가변 상태 금지(coding-rules §2.7)의 예외로 둔다 — 값은 이 호출 하나의 것이고 다른 요청이 볼 수 없다.

import java.sql.Connection;
import java.sql.SQLException;

/** 상태는 호출 스레드의 지역 값뿐이다. 스레드 안전하다(스레드마다 따로). */
public final class TransactionAudit {

    /**
     * 커밋 직전에 감사를 쓴다.
     *
     * @param <T> 모듈 쓰기의 결과 형
     */
    @FunctionalInterface
    public interface Writer<T> {

        /**
         * @param tx 변경을 한 트랜잭션. 여기에 감사를 넣는다({@link AuditLog#recordInTransaction})
         * @param result 모듈이 돌려줄 값
         * @throws SQLException·RuntimeException 감사를 못 썼다 — 변경도 되돌아간다
         */
        void write(Connection tx, T result) throws SQLException;
    }

    /** 감쌀 호출. */
    @FunctionalInterface
    public interface Call<T, E extends Exception> {
        T run() throws E;
    }

    /** 걸어 둔 것과 그 결과 형. 결과 형이 맞지 않으면 감사를 만들 수 없다 — 변경을 되돌린다. */
    private record Pending(Writer<Object> writer, Class<?> resultType) {
    }

    private static final ThreadLocal<Pending> PENDING = new ThreadLocal<>();

    private TransactionAudit() {
    }

    /**
     * {@code call} 안에서 처음 커밋되는 쓰기에 감사를 붙인다.
     *
     * @param resultType 모듈 쓰기가 커밋 직전에 넘길 결과의 형(모듈 공개 메서드의 반환형과 같다)
     * @param writer 감사 만들기
     * @param call 모듈 호출
     * @return {@code call}의 값
     * @throws IllegalStateException 이미 감싼 호출 안에서 또 감쌌다(감사가 어느 쓰기에 붙는지 모호하다)
     */
    public static <T, R, E extends Exception> R around(Class<T> resultType, Writer<T> writer, Call<R, E> call)
            throws E {
        if (PENDING.get() != null) {
            throw new IllegalStateException("감사 이음매를 겹쳐 걸었다");
        }
        @SuppressWarnings("unchecked")
        Writer<Object> erased = (tx, result) -> writer.write(tx, (T) result);
        PENDING.set(new Pending(erased, resultType));
        try {
            return call.run();
        } finally {
            PENDING.remove();
        }
    }

    /**
     * 모듈의 쓰기 틀이 커밋 직전에 부른다. 걸어 둔 것이 없으면 아무것도 하지 않는다(감사를 걸지 않은 호출).
     * 한 번 쓰면 지운다 — 같은 요청의 다음 쓰기에 같은 감사가 또 붙지 않게.
     *
     * @param tx 커밋할 트랜잭션
     * @param result 모듈이 돌려줄 값
     * @throws SQLException 감사를 못 썼다. 쓰기 틀이 되돌린다
     * @throws IllegalStateException 결과 형이 걸어 둔 것과 다르다 — 감사를 만들 수 없으니 변경도 하지 않는다
     */
    public static void beforeCommit(Connection tx, Object result) throws SQLException {
        Pending pending = PENDING.get();
        if (pending == null) {
            return;
        }
        if (!pending.resultType().isInstance(result)) {
            throw new IllegalStateException("감사 이음매의 결과 형이 다르다: " + pending.resultType().getSimpleName() + " 기대, "
                    + (result == null ? "null" : result.getClass().getSimpleName()));
        }
        PENDING.remove();
        pending.writer().write(tx, result);
    }
}
