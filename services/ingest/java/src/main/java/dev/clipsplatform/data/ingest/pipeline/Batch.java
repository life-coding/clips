package dev.clipsplatform.data.ingest.pipeline;

import dev.clipsplatform.data.ingest.metrics.ListenerCounters;
import dev.clipsplatform.data.ingest.parse.ByteSink;
import dev.clipsplatform.data.ingest.parse.Source;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;

/**
 * 수신기 하나가 모은 메시지 묶음. 버퍼는 재사용한다(이벤트마다 객체를 만들지 않는다 — 줄은 버퍼 안의 위치 쌍이다).
 *
 * <p>한 배치는 한 번에 한 스레드만 만진다: 수신기가 채우고, {@link Pipeline#submit} 뒤로는 파싱 스레드, 그다음 append
 * 스레드 순서로 넘어간다. 넘겨줄 때는 {@code BlockingQueue}가 happens-before를 보장한다.
 */
public final class Batch {

    ListenerCounters listener;

    /** 메시지 바이트. */
    final ByteSink buf = new ByteSink(64 << 10);
    // 줄 i는 buf[lineStart[i], lineEnd[i]). src·recvTime은 장비 식별 결과와 수신 시각이다.
    int[] lineStart = new int[64];
    int[] lineEnd = new int[64];
    long[] lineRecvUs = new long[64];
    Source[] lineSrc = new Source[64];
    int lines;

    /** 인코딩한 레코드들. */
    final ByteSink out = new ByteSink(64 << 10);
    // 레코드 k는 out[recStart[k], recEnd[k]), 그 레코드를 만든 줄 번호는 recLine[k].
    int[] recStart = new int[64];
    int[] recEnd = new int[64];
    long[] recEventUs = new long[64];
    int[] recLine = new int[64];
    int recs;

    // SubmitWait(HTTP) 결과.
    boolean waiting;
    CountDownLatch done;
    int appended;
    Exception error;
    /** 이 배치의 첫 레코드가 받은 offset. append 스레드 하나가 배치를 끊지 않고 쓰므로 배치의 offset은 연속이다. */
    long firstOffset;

    Batch() {
    }

    void reset(ListenerCounters l) {
        listener = l;
        buf.reset();
        out.reset();
        Arrays.fill(lineSrc, 0, lines, null);
        lines = 0;
        recs = 0;
        waiting = false;
        done = null;
        appended = 0;
        error = null;
        firstOffset = 0;
    }

    /**
     * 메시지 하나를 복사해 넣는다. {@code msg}는 호출 뒤 재사용해도 된다.
     *
     * @param src 장비 식별 결과. 수신기가 기동 시 만든 불변 객체라 참조만 담는다
     */
    public void add(byte[] msg, int off, int len, Source src, long recvTimeUs) {
        growLines();
        int start = buf.length();
        buf.put(msg, off, len);
        lineStart[lines] = start;
        lineEnd[lines] = start + len;
        lineRecvUs[lines] = recvTimeUs;
        lineSrc[lines] = src;
        lines++;
    }

    /** {@code msg}의 남은 바이트를 메시지 하나로 넣는다(UDP가 direct 버퍼에서 바로 옮긴다). 위치를 끝으로 옮긴다. */
    public void add(ByteBuffer msg, Source src, long recvTimeUs) {
        growLines();
        int len = msg.remaining();
        int start = buf.grow(len);
        msg.get(buf.array(), start, len);
        lineStart[lines] = start;
        lineEnd[lines] = start + len;
        lineRecvUs[lines] = recvTimeUs;
        lineSrc[lines] = src;
        lines++;
    }

    private void growLines() {
        if (lines < lineStart.length) {
            return;
        }
        int n = lineStart.length * 2;
        lineStart = Arrays.copyOf(lineStart, n);
        lineEnd = Arrays.copyOf(lineEnd, n);
        lineRecvUs = Arrays.copyOf(lineRecvUs, n);
        lineSrc = Arrays.copyOf(lineSrc, n);
    }

    void addRecord(int start, int end, long eventUs, int line) {
        if (recs == recStart.length) {
            int n = recStart.length * 2;
            recStart = Arrays.copyOf(recStart, n);
            recEnd = Arrays.copyOf(recEnd, n);
            recEventUs = Arrays.copyOf(recEventUs, n);
            recLine = Arrays.copyOf(recLine, n);
        }
        recStart[recs] = start;
        recEnd[recs] = end;
        recEventUs[recs] = eventUs;
        recLine[recs] = line;
        recs++;
    }

    /** 레코드 k를 뺀다(그 레코드만 버릴 때). */
    void removeRecord(int k) {
        int tail = recs - k - 1;
        System.arraycopy(recStart, k + 1, recStart, k, tail);
        System.arraycopy(recEnd, k + 1, recEnd, k, tail);
        System.arraycopy(recEventUs, k + 1, recEventUs, k, tail);
        System.arraycopy(recLine, k + 1, recLine, k, tail);
        recs--;
    }

    /** 메시지 수. */
    public int size() {
        return lines;
    }

    /** 메시지 바이트 합. */
    public int bytes() {
        return buf.length();
    }

    /**
     * {@link Pipeline#submitWait} 뒤의 결과: 지속되지 않은 첫 메시지의 번호({@link #add} 순서, 0부터). 전부 지속되었으면
     * -1. wait 배치의 "지속"은 Commit까지 끝난 것이다.
     */
    public int firstUnpersistedLine() {
        if (error == null || appended >= recs) {
            return -1;
        }
        return recLine[appended];
    }

    /** 멈춘 이유. 없으면 null(결과 조회 API라 Optional 대신 null을 쓴다 — 호출자는 HTTP 처리 하나다). */
    public Exception error() {
        return error;
    }
}
