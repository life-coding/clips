package dev.clipsplatform.data.ingest.pipeline;

import dev.clipsplatform.data.journal.JournalWriter;
import java.io.IOException;

/**
 * 파이프라인이 쓰는 Journal writer의 부분. {@link JournalWriter}는 final 클래스라 테스트에서 Commit 실패를 흉내 낼 수
 * 없어 이 경계를 둔다(Go 구현의 fakeWriter와 같은 시험을 하려고).
 *
 * <p>구현은 여러 스레드에서 불러도 안전해야 한다(파이프라인은 append 스레드 하나에서만 부르지만, 지표 스레드가
 * {@link #headNextOffset()}을 읽는다).
 */
public interface JournalSink {

    /** 직렬화된 JournalRecord 하나를 append하고 offset을 돌려준다. <b>돌아와도 아직 지속되지 않았다.</b> */
    long appendRaw(byte[] record, int off, int len, long eventTimeUs) throws IOException;

    /** 지금까지 append한 것을 지속시키고 공개한다. */
    void commit() throws IOException;

    /** 지속되어 공개된 다음 offset(head). */
    long headNextOffset();

    /** {@link JournalWriter}를 감싼다. */
    static JournalSink of(JournalWriter w) {
        return new JournalSink() {
            @Override
            public long appendRaw(byte[] record, int off, int len, long eventTimeUs) throws IOException {
                return w.appendRaw(record, off, len, eventTimeUs);
            }

            @Override
            public void commit() throws IOException {
                w.commit();
            }

            @Override
            public long headNextOffset() {
                return w.metrics().headNextOffset();
            }
        };
    }
}
