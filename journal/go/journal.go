// 이 패키지의 공개 계약: Writer·Reader 인터페이스, 레코드 타입 별칭, 센티넬 오류.
// 기준: docs/architecture.md §4.3 "추상화" · spec/journal/streams.md
package journal

import (
	"context"
	"errors"

	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
)

// Record는 레코드 하나, 즉 spec/journal/record.proto의 메시지다.
//
// 별칭으로 두는 이유: 생성 코드의 위치는 C 흐름이 정하고 앞으로 옮길 수 있다
// (spec/journal/README.md). 생산자·소비자가 생성 패키지 경로에 직접 의존하면
// 옮길 때마다 전부 고쳐야 한다.
type Record = journalv1alpha1.JournalRecord

// Field는 레코드 안의 field_id 하나와 그 타입 있는 값이다.
type Field = journalv1alpha1.Field

// Writer는 스트림 하나에 레코드를 append한다.
// docs/architecture.md §4.3의 JournalWriter 자리이고, StreamWriter가 로컬 파일 구현이다.
//
// # 동시성
//
// 구현은 여러 고루틴에서 동시에 불러도 안전하다. 다만 offset을 단조 증가로 유지하려면
// append를 직렬화해야 하므로 동시성으로 얻는 것은 없다.
// **스트림 디렉터리 하나에 writer는 하나뿐이다** (streams.md §1). 이 패키지는
// 프로세스 간 잠금을 걸지 않으므로 운영에서 보장해야 한다.
//
// # 자원
//
// 호출자는 반드시 Close를 부르고 **그 오류를 확인해야 한다.** Close가 마지막
// commit을 하므로, 오류를 버리면 append가 성공했다고 믿은 레코드가 사라질 수 있다.
type Writer interface {
	// Append는 레코드 하나를 추가하고 부여된 offset을 돌려준다.
	//
	// 레코드는 호출 중에 직렬화되므로, Append가 돌아오면 호출자는 rec를 바로
	// 재사용할 수 있다(핫 패스에서 레코드 객체를 돌려쓰기 위한 계약이다).
	//
	// 돌려준 offset은 **아직 지속되지 않았다.** Commit이 돌거나 group commit
	// 간격이 지나기 전까지 reader에게 보이지 않는다. 여기서 fsync하지 않는 것은
	// 의도된 것이다 — group commit이 묶어서 처리한다 (docs/architecture.md §4.3).
	//
	// 오류: 직렬화 결과가 max_record_bytes를 넘으면 ErrRecordTooLarge,
	// primary와 spill이 모두 가득 차 보관 삭제로도 공간을 못 만들면 ErrNoSpace,
	// 닫힌 writer면 ErrClosed. 오류가 나면 offset은 부여되지 않는다. 거꾸로 레코드를 넣은 뒤 이어진 블록
	// 내보내기가 실패하면 이 호출은 성공이고(레코드는 버퍼에 남아 다시 내보내진다) 그 실패는 다음 Append·Commit이
	// 알린다 — 호출자가 같은 레코드를 다시 넣어 중복되지 않게 하려는 것이다.
	Append(rec *Record) (offset uint64, err error)

	// AppendBatch는 레코드들을 순서대로 추가하고 첫 offset을 돌려준다.
	// 데이터 경로는 이벤트마다가 아니라 **ingest 배치마다** 이것을 부른다
	// (AGENTS.md §5.6).
	//
	// 중간에 실패하면 그 앞까지는 append된 상태로 남는다(부분 성공). 돌려준
	// firstOffset과 오류를 함께 보고, 몇 건이 들어갔는지는 NextOffset으로 확인한다.
	AppendBatch(recs []*Record) (firstOffset uint64, err error)

	// AppendRaw는 이미 직렬화된 JournalRecord 바이트를 추가한다.
	//
	// eventTimeUS는 그 레코드의 event_time_us여야 한다. 블록의 min/max
	// event_time을 채우는 데 쓰이고 그 값이 시간 기준 탐색의 근거다
	// (segment-format.md §4.2). 바이트를 다시 파싱해서 얻으면 미리 직렬화해
	// 넘긴 이유가 없어지므로 호출자가 넘긴다.
	//
	// rec는 호출 중에만 읽는다. 돌아오면 호출자가 재사용할 수 있다.
	AppendRaw(rec []byte, eventTimeUS int64) (offset uint64, err error)

	// Commit은 쓰다 만 블록을 내보내고 fdatasync로 지속시킨 뒤 head에 새 위치를
	// 공개한다. 돌아온 뒤에는 그 전에 append한 모든 레코드를 reader가 볼 수 있다.
	Commit() error

	// NextOffset은 다음 append가 받을 offset이다. 지속된 위치가 아니라
	// **부여 예정 위치**다. 지속된 위치는 head가 가진다.
	NextOffset() uint64

	// Close는 commit한 뒤 스트림의 파일들을 닫는다.
	//
	// 열려 있는 세그먼트를 seal하지 **않는다.** 다음 writer가 그 세그먼트에 이어
	// 쓰기 때문이다. 재시작 때마다 세그먼트를 새로 만들면 256MiB짜리 조각 파일만
	// 쌓인다.
	Close() error
}

// Reader는 스트림 하나를 소비자 하나의 이름으로, 자기 속도로 읽는다.
// docs/architecture.md §4.3의 JournalReader 자리다.
//
// # 전달 보장
//
// **최소 1회.** 소비자는 처리한 뒤 Commit하므로 커밋 전에 죽으면 같은 레코드를
// 다시 받는다. 중복을 거를 책임은 소비자에게 있고 멱등 키는 (stream, offset)이다
// (spec/interfaces/store-writer.md).
//
// # 동시성
//
// **Reader 하나를 여러 고루틴에서 동시에 쓰면 안 된다.** 소비자마다 Reader 하나,
// offset 파일 하나다. 서로 다른 소비자의 Reader는 동시에 돌아도 서로의 속도에
// 영향을 주지 않는다. 같은 소비자 이름으로 둘 이상 돌릴 수 없다 — offset 파일이
// 하나이므로 서로의 위치를 덮어쓴다 (streams.md §2).
//
// # 자원
//
// 호출자는 Close를 불러야 한다. Close는 commit하지 않으므로, 위치를 남기려면
// 먼저 Commit한다.
type Reader interface {
	// Next는 다음 레코드로 넘어간다. writer가 아직 공개하지 않았으면 공개될
	// 때까지, 또는 ctx가 끝날 때까지 기다린다.
	//
	// false는 ctx가 끝났을 때, 또는 on_out_of_range=skip reader가 잃은 구간을 알릴 때(*GapError, errors.Is로
	// ErrOffsetOutOfRange) 돌려준다. 잃은 구간을 알린 뒤 reader는 이미 다시 읽을 위치에 있다 — 다음 Next가 이어 읽는다.
	// 세그먼트가 손상된 레코드를 만나면 그 레코드만 건너뛰고(경고 로그) 계속
	// 나아간다. 즉 손상은 오류로 나오지 않는다 (segment-format.md §6).
	Next(ctx context.Context) (bool, error)

	// Record는 현재 레코드를 디코딩해서 돌려준다.
	//
	// 돌려주는 포인터는 **다음 호출에서 재사용된다.** 레코드를 보관하려면 필요한
	// 값을 복사해야 한다. 이벤트마다 객체를 만들지 않기 위한 계약이다.
	Record() (*Record, error)

	// RecordBytes는 현재 레코드의 디코딩하지 않은 protobuf 바이트다.
	//
	// reader의 블록 버퍼를 **가리키므로** 다음 Next까지만 유효하다. 소비자가
	// 자기 쪽 재사용 구조체로 바로 디코딩해서 복사를 없앨 수 있게 열어 둔다.
	RecordBytes() []byte

	// Offset은 현재 레코드의 offset이다.
	Offset() uint64

	// Commit은 "현재 레코드까지 처리했다"를 지속시킨다. 재시작 후에는
	// Offset()+1부터 읽는다. 임시 파일 + rename이므로 부분 갱신이 보이지 않는다
	// (segment-format.md §9).
	Commit() error

	// Close는 reader의 파일을 닫는다. **commit하지 않는다.**
	Close() error
}

// 호출자가 분기해야 하는 오류들. errors.Is로 판별한다.
var (
	// ErrOffsetOutOfRange는 커밋된 offset이 현존하는 가장 오래된 세그먼트보다
	// 과거라는 뜻이다. 즉 강제 삭제가 이 소비자를 추월했고 **유실이 있었다**.
	//
	// 자동으로 건너뛰지 않는다. 유실을 조용히 넘기면 아무도 모르기 때문이다.
	// 운영자가 journal-cli offset --to-earliest 또는 --to-time으로 되돌린다
	// (streams.md §3.2, segment-format.md §9).
	ErrOffsetOutOfRange = errors.New("journal: 커밋된 offset이 현존하는 가장 오래된 세그먼트보다 과거다")

	// ErrNoSpace는 primary도 spill도 쓸 수 없고 보관 삭제로 비울 것도 없다는
	// 뜻이다. writer는 **조용히 버리지 않고 실패한다.** ingest가 역압으로
	// 대응한다 (streams.md §3.2, docs/architecture.md §4.1).
	ErrNoSpace = errors.New("journal: primary와 spill 모두 공간이 없다")

	// ErrRecordTooLarge는 직렬화 결과가 max_record_bytes를 넘는 레코드다.
	ErrRecordTooLarge = errors.New("journal: 레코드가 max_record_bytes를 넘는다")

	// ErrLocked는 스트림의 writer 잠금(<root>/<stream>/writer.lock)을 다른 writer가 잡고
	// 있다는 뜻이다. 같은 프로세스의 다른 StreamWriter, 다른 Go 프로세스, Java JournalWriter
	// 모두 해당한다 (streams.md §1: 스트림 하나에 writer는 하나). 기다리지 않고 바로 실패한다.
	ErrLocked = errors.New("journal: 스트림을 다른 writer가 쓰고 있다")

	// ErrClosed는 닫힌 writer·reader를 쓴 것이다.
	ErrClosed = errors.New("journal: 이미 닫혔다")

	// ErrNotReady는 writer가 지속 위치(head)를 잃은 스트림을 아직 복구하지 않았다는 뜻이다(segment-format.md §9.2):
	// 세대 파일은 있는데 head가 없다. reader는 이때 시작 위치를 정하지 않는다 — 소비자 위치 사본이 되살아나기 전의 빈 위치로
	// 시작해 그것을 커밋하면 사본을 덮는다. 호출자는 잠시 뒤 다시 연다.
	ErrNotReady = errors.New("journal: writer가 스트림을 아직 복구하지 않았다(head 없음)")

	// ErrSegmentMissing은 primary와 spill 어디에도 없는 세그먼트다.
	ErrSegmentMissing = errors.New("journal: 세그먼트를 primary와 spill에서 찾을 수 없다")
)

// 구현이 추상화를 계속 만족하는지 컴파일 시점에 확인한다.
var (
	_ Writer = (*StreamWriter)(nil)
	_ Reader = (*StreamReader)(nil)
)
