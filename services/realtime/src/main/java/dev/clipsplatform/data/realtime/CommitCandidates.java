package dev.clipsplatform.data.realtime;

// 커밋 후보(묶음 끝 위치 + 그때까지 낸 발동 순번)의 고리 (realtime-alerting.md §4 "위치 확정": 묶음의 발동을 모두 server가 받은 뒤
// 커밋한다). 원시 배열이라 묶음마다 객체를 만들지 않는다. 넘치면 가장 새 후보를 덮는다 — 그 후보도 제 순번으로 판단하므로 안전하다.

/** 소비 스레드 하나가 쓴다(스레드 안전하지 않다). */
final class CommitCandidates {

    /** 고리 크기. server가 멈춘 동안 쌓이는 묶음 수의 상한이다(넘치면 가장 새 칸을 덮는다). */
    static final int CAPACITY = 256;

    private final long[] offsets = new long[CAPACITY];
    private final long[] sequences = new long[CAPACITY];
    private final long[] eventUs = new long[CAPACITY];
    private int head;
    private int count;

    /**
     * 묶음 끝을 넣는다. 위치가 앞 후보와 같으면(새로 읽은 것이 없다 — idle 평가의 clear·update만 났다) 그 칸의 순번만 고친다.
     *
     * @param sequence 이 위치까지 낸 발동의 마지막 순번
     */
    void add(long offset, long sequence, long lastEventUs) {
        if (count > 0) {
            int last = (head + count - 1) % CAPACITY;
            if (offsets[last] == offset || count == CAPACITY) {
                offsets[last] = offset;
                sequences[last] = sequence;
                if (lastEventUs != 0) {
                    eventUs[last] = lastEventUs;
                }
                return;
            }
        }
        int slot = (head + count) % CAPACITY;
        offsets[slot] = offset;
        sequences[slot] = sequence;
        eventUs[slot] = lastEventUs;
        count++;
    }

    /**
     * 순번이 {@code acknowledged} 이하인 후보 중 가장 뒤 것을 꺼낸다(그 앞 후보도 함께 버린다).
     *
     * @return 칸 번호({@link #offset}·{@link #eventUs}로 읽는다), 없으면 -1
     */
    int takeAcknowledged(long acknowledged) {
        int chosen = -1;
        int consumed = 0;
        for (int i = 0; i < count; i++) {
            int slot = (head + i) % CAPACITY;
            if (sequences[slot] > acknowledged) {
                break;
            }
            chosen = slot;
            consumed = i + 1;
        }
        head = (head + consumed) % CAPACITY;
        count -= consumed;
        return chosen;
    }

    long offset(int slot) {
        return offsets[slot];
    }

    long eventUs(int slot) {
        return eventUs[slot];
    }
}
