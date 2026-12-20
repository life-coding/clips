// StoreWriter 경계 타입. spec/interfaces/store-writer.md §2를 문서 그대로 옮겼다.
// 문서와 다르면 문서가 기준이다. 바꾸려면 spec/ 단독 PR이 먼저다 (store-writer.md §8).
package dev.clipsplatform.data.store;

import java.time.Instant;

/**
 * Journal 배치를 저장소에 넣는다.
 *
 * <p>구현은 **스레드 안전이 아니다**. 소비자 이름 하나에 인스턴스 하나, 스레드 하나다
 * (spec/journal/streams.md §2: 같은 이름의 소비자가 둘 이상 동시에 돌 수 없다).
 * 구현 내부에서 병렬로 넣는 것은 자유다.
 *
 * <p>이 인터페이스를 부르는 쪽은 {@link ConsumerRunner}다. 구현자가 할 일과 하지 말 일은
 * {@code journal/java/README.md}의 "소비자 런너"에 있다.
 */
public interface StoreWriter extends AutoCloseable {

    /** 구현의 이름과 성질. 런너가 커밋 주기와 중복 처리 방식을 정할 때 쓴다. */
    StoreWriterInfo info();

    /**
     * 배치 하나를 저장한다.
     *
     * <p>이 메서드가 {@link WriteStatus#OK}로 돌아오면, {@code durableNextOffset}까지는
     * **프로세스가 죽어도 조회된다**는 뜻이다. 그보다 앞을 돌려주면 런너는 거기까지만 커밋한다
     * (버퍼에 들고 있는 구현은 {@code batch.firstOffset()}을 돌려주고, 나중에
     * {@link #flush()}에서 올린다).
     *
     * @param batch 저장할 배치. 런너가 재사용하므로 돌아간 뒤에는 들고 있지 않는다
     * @return 결과
     * @throws StoreWriteException 넣지 못했다. 런너는 RETRY와 같이 다룬다
     */
    WriteResult write(RecordBatch batch) throws StoreWriteException;

    /**
     * 버퍼에 들고 있는 것을 모두 지속시킨다.
     *
     * <p>런너는 배치 주기마다, 그리고 종료할 때 부른다. 돌아온 offset까지 커밋할 수 있다.
     *
     * @return 결과
     * @throws StoreWriteException 지속시키지 못했다. 런너는 RETRY와 같이 다룬다
     */
    WriteResult flush() throws StoreWriteException;

    /**
     * 보관 기간이 지난 데이터를 지운다.
     *
     * <p>런너가 주기적으로(기본 1분) 부른다. 오래 걸리는 작업은 구현이 쪼개서 하고,
     * 한 번 호출에서 끝내지 않아도 된다({@code more}로 알린다).
     *
     * @param now 지금 시각. 보관 기간의 기준은 레코드의 {@code event_time}이다(§6.1)
     * @return 결과
     * @throws StoreWriteException 지우지 못했다
     */
    RetentionResult applyRetention(Instant now) throws StoreWriteException;

    /** 남은 것을 지속시키고 자원을 닫는다. */
    @Override
    void close() throws StoreWriteException;
}
