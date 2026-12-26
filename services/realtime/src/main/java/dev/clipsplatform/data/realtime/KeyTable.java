package dev.clipsplatform.data.realtime;

// 룰 하나의 묶음 키 표 + 키마다 1초 칸 고리(alerting.md §4.3.2 "미끄럼 창 구현", AL-N7·N8).
//
// 왜 이런 모양인가: 2만 eps에서 레코드마다 키를 찾고 칸을 더한다. HashMap<String, Window>는 레코드마다 키 문자열과 상자 값을
// 만든다(AGENTS.md §5.6). 그래서 원시 배열만 쓴다 — 열린 주소 색인(int) + 항목 배열(키 바이트는 한 덩어리 arena) + 칸 고리
// (항목 × 창 길이의 int 하나). 할당은 표가 커질 때(두 배)와 죽은 키를 치울 때(compact)만 생긴다 — 레코드마다가 아니다.
//
// 메모리: 키 하나 ≈ 창 길이 × 4바이트(15분 창이면 3.6 KB) + 키 바이트 + 상태 칸 약 80바이트. 키 상한(key_limit)과 프로세스 전체
// 예산(MemoryBudget) 둘 다 넘지 않게 커진다. 넘으면 새 키를 세지 않고 센다(AL-N8 key_limit_exceeded).

import java.util.Arrays;

/** 묶음 키 표. 스레드 안전하지 않다 — 평가 스레드 하나가 소유한다. */
final class KeyTable {

    /** 항목 배열의 처음 크기. 키가 적은 룰(대부분)이 메모리를 거의 쓰지 않게 작게 시작한다. */
    private static final int INITIAL_ENTRIES = 16;

    /** 항목 하나가 칸 고리 밖에 쓰는 바이트(아래 배열들의 칸 하나씩, 대략). 예산 계산용. */
    private static final int ENTRY_OVERHEAD_BYTES = 96;

    private final int windowSeconds;
    /** 키 상한(스냅샷 key_limit). 룰을 이어 쓸 때 새 스냅샷의 값으로 바뀐다({@link #keyLimit}). */
    private int maxKeys;
    private final MemoryBudget budget;

    /** 열린 주소 색인: 값은 항목 번호 + 1, 0이면 빈 칸. 길이는 2의 거듭제곱, 항목 수의 두 배 이상. */
    private int[] index;
    private int size;

    // 항목 배열(길이 = 항목 용량). i번째 키의 상태다.
    private long[] hashes;
    private int[] keyStart;
    private int[] keyLength;
    /** 이 키의 마지막 칸(초). 고리는 이 초까지 맞춰져 있다. */
    long[] lastSecond;
    /** 창 안 건수 합. */
    long[] sum;
    /** 발동한 상태인가(조건 active). */
    boolean[] fired;
    /** 이 초 전까지는 fire를 다시 보내지 않는다(억제 창, §4.3.3). */
    long[] suppressUntilSecond;
    /** 억제 창 동안 더 온 건수(update로 보낼 것)와 그 첫·끝 수신 시각(마이크로초). */
    long[] pendingCount;
    long[] pendingFirstUs;
    long[] pendingLastUs;
    /** 마지막으로 센 로그의 수신 시각. clear의 시각 칸에 쓴다. */
    long[] lastRecvUs;
    /** 연속으로 임계 아래였던 평가 수(AL-D7: 2번이면 해소). */
    byte[] belowCount;
    private int[] ring;

    private byte[] arena;
    private int arenaUsed;
    private long reservedBytes;

    /**
     * @param windowSeconds 창 길이 = 칸 수(1~900)
     * @param maxKeys 키 상한(스냅샷 key_limit)
     */
    KeyTable(int windowSeconds, int maxKeys, MemoryBudget budget) {
        this.windowSeconds = windowSeconds;
        this.maxKeys = maxKeys;
        this.budget = budget;
        // 첫 키가 올 때 예산 안에서 잡는다(ensureRoom). 처음부터 16칸 고리를 잡으면 15분 창 룰 하나가 약 60 KB를 예산 밖에서 쥐어,
        // 룰이 아주 많으면 예산을 넘는다. 빈 표는 색인 두 칸뿐이다.
        allocate(0, 2, 0);
        reservedBytes = 0;
    }

    /**
     * 키 상한을 바꾼다(같은 판의 룰을 이어 쓰는데 스냅샷의 key_limit이 바뀌었을 때). 내리면 이미 있는 키는 그대로 두고 새 키만 막는다 —
     * 창 안 건수를 버리지 않게. 죽은 키를 치우면(compact) 상한 아래로 내려온다.
     */
    void keyLimit(int limit) {
        this.maxKeys = limit;
    }

    int size() {
        return size;
    }

    int windowSeconds() {
        return windowSeconds;
    }

    private void allocate(int entries, int indexSize, int arenaSize) {
        index = new int[indexSize];
        hashes = new long[entries];
        keyStart = new int[entries];
        keyLength = new int[entries];
        lastSecond = new long[entries];
        sum = new long[entries];
        fired = new boolean[entries];
        suppressUntilSecond = new long[entries];
        pendingCount = new long[entries];
        pendingFirstUs = new long[entries];
        pendingLastUs = new long[entries];
        lastRecvUs = new long[entries];
        belowCount = new byte[entries];
        ring = new int[entries * windowSeconds];
        arena = new byte[arenaSize];
    }

    private long bytesFor(int entries, int indexSize, int arenaSize) {
        return (long) entries * (windowSeconds * 4L + ENTRY_OVERHEAD_BYTES) + indexSize * 4L + arenaSize;
    }

    /** 이 표가 쥔 바이트(예산에 잡힌 양). */
    long reservedBytes() {
        return reservedBytes;
    }

    /** 표를 버린다 — 예산을 돌려준다. 그 뒤로 쓰지 않는다. */
    void release() {
        budget.release(reservedBytes);
        reservedBytes = 0;
    }

    /**
     * 키를 찾는다. 할당하지 않는다.
     *
     * @return 항목 번호, 없으면 -1
     */
    int find(byte[] key, int length, long hash) {
        int mask = index.length - 1;
        int slot = (int) (hash ^ (hash >>> 32)) & mask;
        while (index[slot] != 0) {
            int entry = index[slot] - 1;
            if (hashes[entry] == hash && keyLength[entry] == length
                    && Arrays.equals(arena, keyStart[entry], keyStart[entry] + length, key, 0, length)) {
                return entry;
            }
            slot = (slot + 1) & mask;
        }
        return -1;
    }

    /**
     * 키를 찾고 없으면 넣는다. 새 키는 {@code second}에 맞춘 빈 창으로 시작한다.
     *
     * @return 항목 번호, 키 상한·메모리 예산 때문에 넣지 못하면 -1(부르는 쪽이 key_limit으로 센다)
     */
    int findOrInsert(byte[] key, int length, long hash, long second) {
        int found = find(key, length, hash);
        if (found >= 0) {
            return found;
        }
        if (size >= maxKeys || !ensureRoom(length)) {
            return -1;
        }
        int entry = size++;
        hashes[entry] = hash;
        keyStart[entry] = arenaUsed;
        keyLength[entry] = length;
        System.arraycopy(key, 0, arena, arenaUsed, length);
        arenaUsed += length;
        lastSecond[entry] = second;
        sum[entry] = 0;
        fired[entry] = false;
        suppressUntilSecond[entry] = 0;
        pendingCount[entry] = 0;
        pendingFirstUs[entry] = 0;
        pendingLastUs[entry] = 0;
        lastRecvUs[entry] = 0;
        belowCount[entry] = 0;
        Arrays.fill(ring, entry * windowSeconds, (entry + 1) * windowSeconds, 0);
        insertIndex(entry);
        return entry;
    }

    private void insertIndex(int entry) {
        int mask = index.length - 1;
        long hash = hashes[entry];
        int slot = (int) (hash ^ (hash >>> 32)) & mask;
        while (index[slot] != 0) {
            slot = (slot + 1) & mask;
        }
        index[slot] = entry + 1;
    }

    /** 항목·색인·arena 자리를 확보한다. 예산을 넘으면 false. */
    private boolean ensureRoom(int keyBytes) {
        int entries = hashes.length;
        int indexSize = index.length;
        int arenaSize = arena.length;
        if (size + 1 > entries) {
            entries = Math.min(Math.max(entries * 2, INITIAL_ENTRIES), Math.max(maxKeys, INITIAL_ENTRIES));
        }
        while ((size + 1) * 2 > indexSize) {
            indexSize = indexSize * 2;
        }
        while (arenaUsed + keyBytes > arenaSize) {
            arenaSize = Math.max(arenaSize * 2, 64 * INITIAL_ENTRIES);
        }
        if (entries == hashes.length && indexSize == index.length && arenaSize == arena.length) {
            return true;
        }
        long needed = bytesFor(entries, indexSize, arenaSize);
        if (!budget.tryReserve(needed - reservedBytes)) {
            return false;
        }
        reservedBytes = needed;
        grow(entries, indexSize, arenaSize);
        return true;
    }

    private void grow(int entries, int indexSize, int arenaSize) {
        hashes = Arrays.copyOf(hashes, entries);
        keyStart = Arrays.copyOf(keyStart, entries);
        keyLength = Arrays.copyOf(keyLength, entries);
        lastSecond = Arrays.copyOf(lastSecond, entries);
        sum = Arrays.copyOf(sum, entries);
        fired = Arrays.copyOf(fired, entries);
        suppressUntilSecond = Arrays.copyOf(suppressUntilSecond, entries);
        pendingCount = Arrays.copyOf(pendingCount, entries);
        pendingFirstUs = Arrays.copyOf(pendingFirstUs, entries);
        pendingLastUs = Arrays.copyOf(pendingLastUs, entries);
        lastRecvUs = Arrays.copyOf(lastRecvUs, entries);
        belowCount = Arrays.copyOf(belowCount, entries);
        ring = Arrays.copyOf(ring, entries * windowSeconds);
        arena = Arrays.copyOf(arena, arenaSize);
        if (indexSize != index.length) {
            index = new int[indexSize];
            for (int entry = 0; entry < size; entry++) {
                insertIndex(entry);
            }
        }
    }

    // ---------------------------------------------------------------- 1초 칸 고리

    /**
     * 키의 창을 {@code second}까지 민다: 지난 칸을 비우고 합에서 뺀다. 이미 그 초 이후면 아무것도 하지 않는다.
     * 비우는 칸 수는 창 길이를 넘지 않는다(오래 쉰 키도 한 번에 끝난다).
     */
    void advance(int entry, long second) {
        long last = lastSecond[entry];
        if (second <= last) {
            return;
        }
        int base = entry * windowSeconds;
        long gap = second - last;
        if (gap >= windowSeconds) {
            Arrays.fill(ring, base, base + windowSeconds, 0);
            sum[entry] = 0;
        } else {
            for (long s = last + 1; s <= second; s++) {
                int slot = base + (int) Math.floorMod(s, (long) windowSeconds);
                sum[entry] -= ring[slot];
                ring[slot] = 0;
            }
        }
        lastSecond[entry] = second;
    }

    /**
     * {@code second} 칸에 하나를 더한다. 창보다 오래된 초면 세지 않는다(재정렬로 늦게 온 로그가 창 밖이다).
     *
     * @return 셌으면 true
     */
    boolean add(int entry, long second) {
        if (second > lastSecond[entry]) {
            advance(entry, second);
        } else if (second <= lastSecond[entry] - windowSeconds) {
            return false;
        }
        int slot = entry * windowSeconds + (int) Math.floorMod(second, (long) windowSeconds);
        ring[slot]++;
        sum[entry]++;
        return true;
    }

    /** 창을 비운다(clear_filter로 해소된 키가 남은 건수로 곧바로 다시 발동하지 않게). */
    void resetWindow(int entry) {
        int base = entry * windowSeconds;
        Arrays.fill(ring, base, base + windowSeconds, 0);
        sum[entry] = 0;
    }

    // ---------------------------------------------------------------- 키 바이트

    /** 키 바이트가 든 배열(발동할 때 GroupKey가 푼다). 다음 삽입·정리에서 바뀔 수 있다. */
    byte[] keyArray() {
        return arena;
    }

    int keyOffset(int entry) {
        return keyStart[entry];
    }

    int keyLength(int entry) {
        return keyLength[entry];
    }

    // ---------------------------------------------------------------- 정리

    /** 죽은 키: 발동 상태가 아니고 창이 비었다({@code now}까지 밀면 합이 0). */
    boolean dead(int entry, long now) {
        return !fired[entry] && (sum[entry] == 0 || lastSecond[entry] <= now - windowSeconds);
    }

    /**
     * 죽은 키를 치운다(배열을 새로 만든다 — 1초 평가 때만, 죽은 키가 많을 때만). 예산은 줄어든 크기로 다시 잡는다.
     *
     * @return 치운 키 수
     */
    int compact(long now) {
        int live = 0;
        for (int entry = 0; entry < size; entry++) {
            if (!dead(entry, now)) {
                live++;
            }
        }
        int removed = size - live;
        if (removed == 0) {
            return 0;
        }
        int entries = Math.max(INITIAL_ENTRIES, Integer.highestOneBit(Math.max(1, live)) * 2);
        int indexSize = Math.max(4 * INITIAL_ENTRIES, Integer.highestOneBit(Math.max(1, live)) * 4);
        int arenaBytes = 0;
        for (int entry = 0; entry < size; entry++) {
            if (!dead(entry, now)) {
                arenaBytes += keyLength[entry];
            }
        }
        int arenaSize = Math.max(64 * INITIAL_ENTRIES, Integer.highestOneBit(Math.max(1, arenaBytes)) * 2);
        KeyTable copy = new KeyTable(this, entries, indexSize, arenaSize);
        int target = 0;
        for (int entry = 0; entry < size; entry++) {
            if (dead(entry, now)) {
                continue;
            }
            copy.copyEntry(this, entry, target++);
        }
        copy.size = target;
        for (int entry = 0; entry < target; entry++) {
            copy.insertIndex(entry);
        }
        long newBytes = bytesFor(entries, indexSize, arenaSize);
        budget.release(reservedBytes - newBytes);
        reservedBytes = newBytes;
        adopt(copy);
        return removed;
    }

    /** compact용 빈 표(예산을 따로 잡지 않는다 — compact가 정산한다). */
    private KeyTable(KeyTable shape, int entries, int indexSize, int arenaSize) {
        this.windowSeconds = shape.windowSeconds;
        this.maxKeys = shape.maxKeys;
        this.budget = shape.budget;
        allocate(entries, indexSize, arenaSize);
    }

    private void copyEntry(KeyTable from, int source, int target) {
        int length = from.keyLength[source];
        hashes[target] = from.hashes[source];
        keyStart[target] = arenaUsed;
        keyLength[target] = length;
        System.arraycopy(from.arena, from.keyStart[source], arena, arenaUsed, length);
        arenaUsed += length;
        lastSecond[target] = from.lastSecond[source];
        sum[target] = from.sum[source];
        fired[target] = from.fired[source];
        suppressUntilSecond[target] = from.suppressUntilSecond[source];
        pendingCount[target] = from.pendingCount[source];
        pendingFirstUs[target] = from.pendingFirstUs[source];
        pendingLastUs[target] = from.pendingLastUs[source];
        lastRecvUs[target] = from.lastRecvUs[source];
        belowCount[target] = from.belowCount[source];
        System.arraycopy(from.ring, source * windowSeconds, ring, target * windowSeconds, windowSeconds);
    }

    private void adopt(KeyTable copy) {
        index = copy.index;
        size = copy.size;
        hashes = copy.hashes;
        keyStart = copy.keyStart;
        keyLength = copy.keyLength;
        lastSecond = copy.lastSecond;
        sum = copy.sum;
        fired = copy.fired;
        suppressUntilSecond = copy.suppressUntilSecond;
        pendingCount = copy.pendingCount;
        pendingFirstUs = copy.pendingFirstUs;
        pendingLastUs = copy.pendingLastUs;
        lastRecvUs = copy.lastRecvUs;
        belowCount = copy.belowCount;
        ring = copy.ring;
        arena = copy.arena;
        arenaUsed = copy.arenaUsed;
    }

    /** 키 상한에 닿았는가. */
    boolean full() {
        return size >= maxKeys;
    }
}
