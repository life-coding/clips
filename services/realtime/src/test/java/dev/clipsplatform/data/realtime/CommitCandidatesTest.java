package dev.clipsplatform.data.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** 위치 확정: 발동이 확인된 묶음까지만 커밋한다(realtime-alerting.md §4). */
class CommitCandidatesTest {

    @Test
    void takesNewestAcknowledgedCandidate() {
        CommitCandidates candidates = new CommitCandidates();
        candidates.add(100, 0, 1);
        candidates.add(200, 3, 2);
        candidates.add(300, 5, 3);
        assertEquals(-1, candidates.takeAcknowledged(-1));
        int slot = candidates.takeAcknowledged(4);
        assertEquals(200, candidates.offset(slot), "순번 3까지 받았으면 200까지 확정한다 — 300은 순번 5를 기다린다");
        slot = candidates.takeAcknowledged(5);
        assertEquals(300, candidates.offset(slot));
        assertEquals(-1, candidates.takeAcknowledged(5));
    }

    @Test
    void overflowOverwritesNewestSlot() {
        CommitCandidates candidates = new CommitCandidates();
        for (int i = 0; i < CommitCandidates.CAPACITY + 10; i++) {
            candidates.add(i + 1, i, i);
        }
        int slot = candidates.takeAcknowledged(Long.MAX_VALUE);
        assertEquals(CommitCandidates.CAPACITY + 10, candidates.offset(slot));
    }
}
