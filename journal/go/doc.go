// Package journal은 ingest와 소비자(store, archive, realtime, forward-*)를 잇는
// 로컬 append-only 버스다. 버퍼링, 소비자별 offset, 재처리, 장애 격리를 제공한다
// (docs/architecture.md §4.3).
//
// 디스크 계약은 spec/journal이다: 레코드는 record.proto, 바이트는
// segment-format.md, 스트림·소비자 이름과 삭제 조건은 streams.md.
// **이 패키지는 그 형식을 바꿀 수 없다.** 형식 변경은 별도 spec/ PR이다
// (AGENTS.md §5.4).
//
// # 디렉터리
//
// 스트림 하나는 디렉터리 하나이고, 그 안에 writer가 **하나만** 있다.
//
//	<root>/<stream>/segments/00000000000000000000.seg   사전 할당, 기본 256MiB
//	<root>/<stream>/segments/00000000000000000000.idx   블록 색인(파생 파일)
//	<root>/<stream>/head                                지속 완료 위치
//	<root>/<stream>/consumers/store.offset              소비자별 위치
//
// performance 모드에서는 위 디렉터리가 tmpfs에 있고, 차오르면 sealed 세그먼트가
// <spill_root>/<stream>/segments로 옮겨진다. reader는 primary → spill 순서로 찾으므로
// 소비자는 세그먼트가 지금 어디 있는지 신경 쓰지 않는다 (segment-format.md §2.1).
//
// # 동시성
//
// 스트림 하나에 writer 하나, reader는 여럿이다.
//
//   - StreamWriter: 프로세스 안에서는 여러 고루틴이 같이 써도 안전하다(내부 잠금).
//     하지만 **같은 디렉터리에 writer 프로세스를 둘 이상 띄우면 안 된다.**
//     offset이 겹치고 세그먼트가 깨진다. 이 패키지는 프로세스 간 잠금을 걸지 않는다.
//   - StreamReader: 하나의 Reader를 여러 고루틴이 동시에 쓰면 안 된다. 소비자마다
//     Reader 하나, offset 파일 하나다. 서로의 속도에 영향을 주지 않는다.
//     같은 소비자 이름으로 둘 이상 돌릴 수 없다(offset 파일이 하나다, streams.md §2).
//
// # 추상화
//
// Writer·Reader는 docs/architecture.md §4.3이 말하는 JournalWriter·JournalReader
// 자리다. StreamWriter·StreamReader가 로컬 파일 구현이고, Kafka·NATS 구현으로
// 바꿀 때 생산자·소비자 코드를 고치지 않아도 되게 하기 위한 경계다.
//
// # 할당
//
// 쓰기 경로는 버퍼를 전부 재사용한다. 레코드는 스크래치 슬라이스 하나에
// 직렬화하고, 블록 버퍼 하나에 프레이밍하고, 블록 헤더 자리를 미리 비워 둔
// 프레임 버퍼 하나에 압축해서, 정렬된 WriteAt **한 번**으로 쓴다. 레코드 하나를
// append할 때 할당이 없다 (AGENTS.md §5.6). TestAppendDoesNotAllocate가 이것을
// 지키고, BenchmarkAppend가 처리량을 잰다.
package journal
