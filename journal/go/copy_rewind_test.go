package journal

import (
	"testing"

	"github.com/life-coding/clips/journal/go/format"
)

// TestRewindAlsoRewindsConsumerCopy는 writer가 열 때 소비자 위치를 복구된 next_offset으로 되돌리면 spill의 소비자 위치 사본도
// 같이 되돌리는지 본다(segment-format.md §9.1 "사본은 원본과 같거나 뒤처진다"). 사본을 그대로 두면 tmpfs를 한 번 더 잃었을 때
// 앞선 사본이 되살아나, 되돌린 사이에 새로 쓰인 구간을 소비자가 조용히 건너뛴다.
func TestRewindAlsoRewindsConsumerCopy(t *testing.T) {
	env := newTestEnv(t)
	w, err := OpenWriter(env.cfg)
	if err != nil {
		t.Fatalf("OpenWriter: %v", err)
	}
	writeRecords(t, w, 10)
	if err := w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}

	// 소비자가 복구될 위치(10)보다 앞선 50을 커밋해 둔 상태(장애로 꼬리를 잃었다).
	store := offsetStore{lay: newLayout(env.cfg)}
	ahead := format.ConsumerOffset{CommittedNextOffset: 50, CommitTimeUS: 1, LastEventTimeUS: 7}
	if err := store.writeConsumer(format.ConsumerStore, ahead); err != nil {
		t.Fatalf("writeConsumer: %v", err)
	}
	if err := store.ensureConsumerCopyDir(); err != nil {
		t.Fatalf("ensureConsumerCopyDir: %v", err)
	}
	if err := store.writeConsumerCopy(format.ConsumerStore, ahead); err != nil {
		t.Fatalf("writeConsumerCopy: %v", err)
	}
	// 원본은 없고 사본만 앞선 소비자도 되돌린다(사본 ≤ 원본이 깨진 상태로 남기지 않는다).
	if err := store.writeConsumerCopy("forward-a", ahead); err != nil {
		t.Fatalf("writeConsumerCopy: %v", err)
	}

	env.openWriter(t)

	primary, found, err := store.readConsumer(format.ConsumerStore)
	if err != nil || !found || primary.CommittedNextOffset != 10 {
		t.Fatalf("원본 %+v found=%v err=%v, 기대 10", primary, found, err)
	}
	for _, consumer := range []string{format.ConsumerStore, "forward-a"} {
		copyOffset := readConsumerCopyForTest(t, store, consumer)
		if copyOffset.CommittedNextOffset != 10 {
			t.Fatalf("%s 사본 %d, 기대 10(되돌린 원본과 같게)", consumer, copyOffset.CommittedNextOffset)
		}
		if copyOffset.LastEventTimeUS != 7 {
			t.Fatalf("%s 사본 last_event_time_us %d, 기대 7", consumer, copyOffset.LastEventTimeUS)
		}
	}
}

func readConsumerCopyForTest(t *testing.T, store offsetStore, consumer string) format.ConsumerOffset {
	t.Helper()
	raw, err := readFile(store.lay.offsetCopyPath(consumer))
	if err != nil {
		t.Fatalf("사본 읽기: %v", err)
	}
	var offset format.ConsumerOffset
	if err := offset.Unmarshal(raw); err != nil {
		t.Fatalf("사본 해석: %v", err)
	}
	return offset
}
