// 아카이브 소비자의 **인터페이스 자리**. 구현은 후속 작업이다.
//
// C1 범위 밖이다 (docs/plan/tasks/C1.md 범위 밖: "아카이브(압축·해시체인·이동) —
// 인터페이스 자리만 두고 구현은 후속"). 아카이브 파일 형식과 해시 알고리즘은
// 미결정 J1이다 (spec/journal/segment-format.md §11).
//
// 자리를 지금 두는 이유: archive가 `received`의 **필수 소비자**이므로
// (streams.md §2) 세그먼트 삭제 조건이 이 소비자의 offset에 걸린다. 즉 보관
// 로직은 이미 archive를 전제로 돌고 있고, 나중에 붙을 구현이 어디에 들어오는지
// 지금 정해 두어야 그 전제가 흩어지지 않는다.
package journal

import "context"

// SealedSegment는 아카이브로 넘길 닫힌 세그먼트 하나다.
//
// 닫힌 세그먼트만 넘긴다. 쓰고 있는 세그먼트는 바이트가 계속 늘어나므로
// 해시체인을 걸 수 없다 (streams.md §3.1 1번).
type SealedSegment struct {
	Stream     string
	BaseOffset uint64
	NextOffset uint64
	// Path는 지금 이 세그먼트가 있는 위치다. primary(tmpfs)일 수도 spill(디스크)일
	// 수도 있다. 아카이브는 위치를 신경 쓰지 않는다 (segment-format.md §2.1).
	Path string
	// DataBytes는 블록 영역의 크기다. 사전 할당분(파일 크기)이 아니라 실제 내용이다.
	DataBytes      int64
	MinEventTimeUS int64
	MaxEventTimeUS int64
	SealedTimeUS   int64
}

// ArchiveSink는 닫힌 세그먼트를 장기 보관으로 옮긴다.
//
// 구현 계약(후속 작업이 지켜야 할 것):
//   - 멱등이어야 한다. 최소 1회 전달이므로 같은 세그먼트를 두 번 받을 수 있고,
//     멱등 키는 (Stream, BaseOffset)이다.
//   - 성공을 돌려준 뒤에야 journal이 archive 소비자의 offset을 진행시킨다.
//     그 offset이 세그먼트 삭제 조건이므로, 성공을 먼저 말하면 보관되지 않은
//     세그먼트가 지워진다 (streams.md §3.1).
//   - ctx가 끝나면 중단하고 오류를 돌려줘야 한다. 그러지 않으면 종료가 막힌다.
//
// TODO(후속 아카이브 작업): 구현을 붙인다. 파일 형식·해시 알고리즘은 미결정 J1이
// 정해진 뒤에만 쓸 수 있다. C1은 이 자리만 둔다.
type ArchiveSink interface {
	ArchiveSegment(ctx context.Context, segment SealedSegment) error
}
