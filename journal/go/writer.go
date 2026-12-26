// StreamWriter: 스트림 하나의 유일한 writer.
// 기준: docs/architecture.md §4.3 (동작 규칙) · spec/journal/segment-format.md §4, §8
//
// 쓰기 경로는 레코드마다 할당하지 않는다. 버퍼 네 개를 재사용한다 (AGENTS.md §5.6):
//
//	recordBuf  protobuf 직렬화 결과
//	blockBuf   프레이밍된 레코드가 쌓이는 압축 전 payload
//	frameBuf   블록 헤더 자리(56B)를 미리 비워 둔 압축 결과 + 패딩
//	zeroPad    패딩용 0 바이트
//
// frameBuf에 헤더 자리를 미리 두는 이유: 블록 하나를 **WriteAt 한 번**으로 쓰려면
// 헤더·payload·패딩이 한 버퍼에 연속으로 있어야 한다. 정렬된 크기의 한 번 쓰기여야
// RAID 5의 read-modify-write 패널티를 피한다 (docs/architecture.md §4.3).
package journal

import (
	"fmt"
	"log/slog"
	"math"
	"sync"
	"time"

	"github.com/life-coding/clips/journal/go/format"
	"google.golang.org/protobuf/proto"
)

// StreamWriter는 스트림 디렉터리 하나에 레코드를 append한다.
//
// # 동시성
//
// 프로세스 안에서는 여러 고루틴이 동시에 불러도 안전하다(내부 잠금).
//
// 스트림 하나에 writer는 하나다 (streams.md §1). OpenWriter가 <root>/<stream>/writer.lock에
// OS 파일 잠금을 잡고 Close가 푼다. Java JournalWriter와 같은 파일·같은 잠금이라 같은
// 프로세스의 두 번째 writer, 다른 Go 프로세스, Java writer 어느 쪽이든 늦게 연 쪽이
// ErrLocked로 실패한다 (writerlock.go).
//
// # 자원
//
// 반드시 Close를 부르고 **그 오류를 확인해야 한다.** Close가 마지막 commit을 하므로
// 오류를 버리면 append가 성공했다고 믿은 레코드를 잃을 수 있다.
type StreamWriter struct {
	cfg     Config
	lay     layout
	offsets offsetStore
	log     *slog.Logger
	warner  logWarner

	// generation은 이 스트림의 세대 ID다(segment-format.md §8.1). 열 때 정하고 바꾸지 않는다.
	generation format.Generation

	// lock은 writer 잠금이다. Close가 세그먼트를 닫은 **뒤에** 푼다. 먼저 풀면 다음
	// writer가 아직 쓰는 중인 세그먼트를 복구(잘라내기)할 수 있다.
	lock *writerLock

	// primarySpace·spillSpace는 spill과 강제 삭제의 판단 근거다.
	primarySpace spaceSource
	spillSpace   spaceSource

	// appendMu는 append끼리만 줄 세운다(Append·AppendBatch·AppendRaw가 mu보다 먼저 잡는다).
	// append는 역압·세그먼트 전환 때 mu를 놓고 기다리는데(waitForAppendRoomLocked), 그 사이 다른 append가
	// 끼어들면 AppendBatch의 offset이 연속이 아니게 된다. commit·지표·보관은 이것을 잡지 않으므로 막히지 않는다.
	appendMu sync.Mutex

	// retentionMu는 주기 보관(RunRetention)끼리, 그리고 Close와 줄 세운다. 잠금 순서는 retentionMu → mu다. 주기 보관은
	// spill 복사 동안 mu를 놓으므로(spillSegmentUnlocked) 두 보관이 같은 세그먼트를 같이 옮기거나, Close가 writer 잠금을
	// 푼 뒤에 옮기기를 마치지 않게 한다. append 경로(ensureSpaceLocked)는 이것을 잡지 않는다.
	retentionMu sync.Mutex

	// mu가 아래 전부를 보호한다. 보관 고루틴과 호출자 고루틴이 같이 들어온다.
	mu     sync.Mutex
	closed bool

	// spilling·spillingBase는 주기 보관이 mu를 놓고 복사 중인 세그먼트다. spillCancelled는 그 사이 그 세그먼트가
	// 지워졌다는 뜻이다(append 경로의 보관·보류 해제가 지웠다) — 복사본을 공개하지 않고 버린다.
	spilling       bool
	spillingBase   uint64
	spillCancelled bool

	seg   *segmentFile
	index *indexWriter

	// nextOffset은 다음 append가 받을 offset이다. 아직 지속되지 않은 위치다.
	nextOffset uint64

	// --- 쓰다 만 블록 ---
	blockBuf         []byte
	blockRecords     uint32
	blockFirstOffset uint64
	blockMinEventUS  int64
	blockMaxEventUS  int64

	// --- 재사용 버퍼 ---
	recordBuf    []byte
	frameBuf     []byte
	zeroPad      []byte
	compressor   blockCompressor
	pendingIndex []format.IndexEntry

	// --- group commit ---
	//
	// commit은 sync(세그먼트·색인·head)를 **mu 밖에서** 한다(commitLocked). fsync가 튀는 디스크에서
	// sync를 mu 안에서 기다리면 append가 그 시간만큼 통째로 멈춘다 — I1 D1에서 commit 하나가 3초 걸려
	// journal_append p99가 수 초까지 튀었다. 아래 필드가 그 경계를 지킨다.

	// unsyncedBytes는 세그먼트에 쓰였지만 아직 어떤 commit에도 들어가지 않은 양이다.
	// inflightBytes는 지금 도는 commit이 sync하는 중인 양이다. 둘의 합이 전원 장애 때 잃을 수 있는 양이다.
	unsyncedBytes int64
	inflightBytes int64

	// committing은 commit 하나가 mu를 놓고 sync하는 중이라는 뜻이다. commit은 한 번에 하나다.
	// 그동안 세그먼트 전환·Close는 기다린다(commit이 쥔 seg·index를 닫으면 안 된다).
	// commitIdle은 committing이 풀릴 때 깨운다(L = &mu).
	committing bool
	commitIdle *sync.Cond

	// syncIndex는 commit이 mu 밖에서 .idx에 쓰는 항목이다. pendingIndex와 버퍼를 맞바꿔 쓴다
	// (commit마다 할당하지 않으려고).
	syncIndex []format.IndexEntry

	// commitKick은 append가 commit_bytes를 넘었다고 백그라운드 고루틴에 알린다(용량 1, 막지 않는다).
	// append가 직접 sync를 기다리지 않게 하려는 것이다.
	commitKick chan struct{}

	// head는 마지막으로 공개한 위치다.
	head format.Head

	// written은 쓰인 위치(segment-format.md §8.2)를 공개하는 파일이다. 복구를 마친 뒤 열고 Close가 닫는다.
	written *writtenPublisher

	// summaries는 sealed 세그먼트 요약 캐시다. sealed 세그먼트는 변하지 않으므로
	// 캐시가 안전하고, 보관 판단이 매번 꼬리를 읽지 않아도 된다.
	summaries map[uint64]segmentSummary

	stats writerStats

	// stopCh·doneCh로 백그라운드 고루틴을 끝낸다. 닫는 쪽은 Close뿐이다.
	// flushDoneCh는 쓰다 만 블록을 내보내는 고루틴(flushLoop)의 끝이다.
	stopCh      chan struct{}
	doneCh      chan struct{}
	flushDoneCh chan struct{}
}

// writerStats는 운영 지표의 원천이다. 이름 대응은 metrics.go에 있다.
type writerStats struct {
	appendedRecords      uint64
	appendedBytes        uint64
	compressedBytes      uint64
	segmentsDeleted      uint64
	segmentsForceDeleted uint64
	spillEvents          uint64
	spillBytes           uint64

	// 지운 분량과 보류(streams.md §3.2 G2, §3.4, §5.1 S4).
	deletedBytes                  uint64
	forceDeletedBytes             uint64
	forceDeletedUnconsumedRecords uint64
	holdBytes                     int64
	holdLimitBytes                int64
	// holdReleased는 보류 해제 횟수다(소비자·이유별). 처음 해제할 때 만든다 — 보류가 없는 스트림은 할당하지 않는다.
	holdReleased map[holdReleaseKey]uint64
}

// OpenWriter는 스트림의 writer를 연다.
//
// 열면서 복구를 끝낸다 (segment-format.md §6): 마지막 세그먼트의 잘린 꼬리를
// 잘라내고, 색인을 맞추고, head와 소비자 offset이 복구된 next_offset보다 앞서
// 있으면 되돌린다. 되돌림은 유실이 있었다는 뜻이므로 경고를 남긴다.
//
// 백그라운드 고루틴 하나를 띄운다(group commit 타이머 + 보관). Close가 끝낸다.
//
// 다른 writer가 이 스트림을 잡고 있으면 ErrLocked로 감싼 오류다. 잠금은 복구 **전에**
// 잡는다. 복구가 세그먼트 꼬리를 잘라내므로 다른 writer가 쓰는 중에 돌면 데이터를 지운다.
func OpenWriter(cfg Config) (w *StreamWriter, err error) {
	cfg, err = cfg.prepared()
	if err != nil {
		return nil, err
	}
	lay := newLayout(cfg)
	if err = lay.ensureDirs(); err != nil {
		return nil, err
	}
	lock, err := acquireWriterLock(lay.primaryDir)
	if err != nil {
		return nil, err
	}
	defer func() {
		if err != nil {
			// 열기 실패: 잠금을 돌려준다. 원인 오류를 덮지 않게 해제 오류는 버린다.
			_ = lock.release() //nolint:errcheck // 실패 정리. 원인 오류를 이미 돌려준다
		}
	}()

	logger := cfg.Logger.With("stream", cfg.Stream)
	w = &StreamWriter{
		lock:        lock,
		cfg:         cfg,
		lay:         lay,
		offsets:     offsetStore{lay: lay},
		log:         logger,
		warner:      slogWarner{log: logger},
		summaries:   make(map[uint64]segmentSummary),
		stopCh:      make(chan struct{}),
		doneCh:      make(chan struct{}),
		flushDoneCh: make(chan struct{}),
		commitKick:  make(chan struct{}, 1),
	}
	w.commitIdle = sync.NewCond(&w.mu)
	w.primarySpace = newSpaceSource(cfg.PrimaryMaxBytes, lay.primaryDir)
	if lay.spillDir != "" {
		w.spillSpace = newSpaceSource(cfg.SpillMaxBytes, lay.spillDir)
	}

	// 버퍼를 미리 잡아 둔다. 첫 블록부터 할당 없이 돌게 하려는 것이다.
	maxPayload := cfg.maxBlockPayload()
	w.blockBuf = make([]byte, 0, maxPayload)
	w.recordBuf = make([]byte, 0, cfg.MaxRecordBytes)
	// 압축 결과는 최악의 경우 입력보다 커진다. 헤더 자리와 패딩까지 더해 잡는다.
	w.frameBuf = make([]byte, 0, format.BlockHeaderLen+compressWorstCase(maxPayload)+int(cfg.WriteAlignBytes))
	w.zeroPad = make([]byte, cfg.WriteAlignBytes)
	w.resetBlock()

	if err = w.recoverAndOpen(); err != nil {
		return nil, err
	}

	go w.loop()
	go w.flushLoop()
	return w, nil
}

// compressWorstCase는 LZ4 raw block이 커질 수 있는 최악 크기의 여유를 둔다.
// LZ4의 상한은 입력 + 입력/255 + 16이다. 넉넉하게 입력의 1/64 + 64바이트를 더한다.
func compressWorstCase(n int) int { return n + n/64 + 64 }

// recoverAndOpen은 복구하고 이어 쓸 세그먼트를 연다.
func (w *StreamWriter) recoverAndOpen() error {
	opts := scanOptions{
		maxRecordBytes: w.cfg.MaxRecordBytes,
		// 프레이밍까지 검사한다. 블록 CRC는 맞는데 프레이밍이 깨진 세그먼트에
		// 이어 쓰면 그 블록을 읽는 소비자가 전부 막힌다.
		verifyFraming: true,
	}
	// 지속 위치를 잃었는지는 복구가 head를 건드리기 전에 본다(segment-format.md §9.2): 세대는 있는데 head가 없다.
	// writer는 열 때마다 head를 쓰므로, 이것은 앞 writer의 head를 잃었다는 뜻이다(tmpfs가 비었다, 모드를 바꾸며 head를 옮기지 않았다).
	prevHead, headFound, headErr := w.offsets.readHead()
	lost := headErr == nil && !headFound && generationExists(w.lay)

	recovery, err := recoverStream(w.lay, opts, w.warner)
	if err != nil {
		return err
	}
	// 복구가 head보다 앞에서 잘랐다: 지속된 블록이 손상돼 지속된 레코드를 버렸다(segment-format.md §6 9번). 잘라낸 구간의
	// offset이 새 레코드에 다시 붙는데, reader는 손상 블록만 건너뛰고 그 뒤 블록을 이미 넘겼을 수 있다. 세대가 같으면 저장소가
	// 새 레코드를 이미 저장한 것으로 거른다.
	durableCut := headErr == nil && headFound && prevHead.NextOffset > recovery.nextOffset
	if durableCut {
		w.log.Warn("복구가 지속된 위치(head)보다 앞에서 잘랐다. 새 세대로 연다",
			"head_next_offset", prevHead.NextOffset, "recovered_next_offset", recovery.nextOffset)
	}
	// 세대는 세그먼트를 쓰기 전에 정한다(segment-format.md §8.1). 소비자가 멱등 키 (stream, generation, offset)로
	// 이 Journal의 레코드를 옛 Journal의 같은 offset과 가른다(C7). 지속 위치를 잃었거나(§9.2 2번) 복구가 head보다 앞에서
	// 잘랐으면(§6 9번) 새 세대다.
	w.generation, err = ensureGeneration(w.lay, len(recovery.segments) > 0, lost || durableCut, w.cfg.GenerationRand, w.log.Warn)
	if err != nil {
		return err
	}
	if lost {
		// 소비자 위치 사본을 되살린다(§9.2 3번). 아래 reconcileDurablePositions가 복구된 next_offset보다 앞선 위치를
		// 되돌린다(4번). durable 모드에는 사본이 없다(원본이 디스크에 그대로 있다).
		restored, rerr := w.offsets.restoreConsumerCopies(w.log.Warn)
		if rerr != nil {
			return rerr
		}
		w.log.Warn("지속 위치를 잃은 스트림을 열었다. 소비자 위치를 사본에서 되살렸다",
			"recovered_next_offset", recovery.nextOffset, "restored_consumers", restored)
	}
	w.nextOffset = recovery.nextOffset

	if recovery.active != nil {
		// 쓰다 말고 죽은 세그먼트가 있다. 논리적 끝부터 이어 쓴다.
		w.seg, err = openSegmentForAppend(recovery.activeInfo.path, recovery.active)
		if err != nil {
			return err
		}
		index := recovery.rebuiltIndexes[recovery.activeInfo.baseOffset]
		w.index, err = createIndexWriter(recovery.activeInfo.indexPath, recovery.activeInfo.baseOffset, index.entries)
		if err != nil {
			// 색인을 못 만들었으니 writer를 열 수 없다. 방금 연 세그먼트를
			// 닫는다. 아직 아무것도 쓰지 않았으므로 close가 내보낼 것이 없고,
			// 이미 err로 실패를 보고하는 중이라 원인 오류를 덮지 않는다.
			_ = w.seg.close() //nolint:errcheck // 실패 정리. 쓴 것이 없고 원인 오류를 덮지 않는다
			return err
		}
	} else if err := w.createSegmentLocked(w.nextOffset); err != nil {
		// 세그먼트가 없거나 마지막이 sealed다. 새로 만든다.
		return err
	}

	// sealed 세그먼트 요약을 캐시에 채운다. 보관 판단이 바로 돌 수 있게 한다.
	for _, info := range recovery.segments {
		if w.seg != nil && info.baseOffset == w.seg.header.BaseOffset {
			continue
		}
		if index, ok := recovery.rebuiltIndexes[info.baseOffset]; ok {
			if summary, ok := summaryFromIndex(info, index, w.cfg.WriteAlignBytes); ok {
				w.summaries[info.baseOffset] = summary
			}
		}
	}

	return w.reconcileDurablePositions()
}

// reconcileDurablePositions는 head와 소비자 offset을 복구된 next_offset에 맞춘다
// (segment-format.md §6 7번).
//
// 둘 중 하나라도 복구값보다 크면 **유실이 있었다**는 뜻이다. performance 모드의
// 전원·OS 장애에서 일어날 수 있다. 조용히 되돌리면 아무도 모르므로 경고를 남긴다.
func (w *StreamWriter) reconcileDurablePositions() error {
	head, found, err := w.offsets.readHead()
	if err != nil {
		// head를 못 읽는다고 스트림을 못 열면 복구할 방법이 없다. 복구값으로 새로 쓴다.
		w.log.Warn("head를 읽을 수 없어 복구값으로 다시 쓴다", "error", err)
		found = false
	}
	if found && head.NextOffset > w.nextOffset {
		w.log.Warn("head가 복구된 next_offset보다 앞서 있다. 되돌린다(유실 발생)",
			"head_next_offset", head.NextOffset, "recovered_next_offset", w.nextOffset)
	}

	w.head = format.Head{
		NextOffset:        w.nextOffset,
		SegmentBaseOffset: w.seg.header.BaseOffset,
		DataEnd:           uint64(w.seg.dataEnd),
		UpdatedTimeUS:     w.nowUS(),
	}
	if err = w.offsets.writeHead(w.head); err != nil {
		return err
	}
	// written을 복구된 head로 덮어쓴다(segment-format.md §6 8번). 장애 전 written은 지속되지 않은 블록을 가리킬 수 있다.
	// append를 받기 전(OpenWriter가 돌아오기 전)이다.
	if w.written, err = openWrittenPublisher(w.lay.writtenPath(), w.head); err != nil {
		return err
	}

	consumers, err := w.offsets.listConsumers()
	if err != nil {
		return err
	}
	for _, consumer := range consumers {
		offset, found, err := w.offsets.readConsumer(consumer)
		if err != nil {
			// 깨진 offset 파일을 조용히 0으로 되돌리면 소비자가 전부 재처리한다.
			// 경고만 남기고 그대로 둔다. 운영자가 journal-cli offset으로 고친다.
			w.log.Warn("소비자 offset을 읽을 수 없다. 그대로 둔다",
				"consumer", consumer, "error", err)
			continue
		}
		if !found || offset.CommittedNextOffset <= w.nextOffset {
			continue
		}
		w.log.Warn("소비자 offset이 복구된 next_offset보다 앞서 있다. 되돌린다(유실 발생)",
			"consumer", consumer,
			"committed_next_offset", offset.CommittedNextOffset,
			"recovered_next_offset", w.nextOffset)
		offset.CommittedNextOffset = w.nextOffset
		offset.CommitTimeUS = w.nowUS()
		if err := w.offsets.writeConsumer(consumer, offset); err != nil {
			return err
		}
	}
	// 사본도 같이 되돌린다(segment-format.md §9.1 "사본은 원본과 같거나 뒤처진다"). 원본만 되돌리면 tmpfs를 한 번 더 잃었을 때
	// 앞선 사본이 되살아나, 되돌린 뒤 같은 offset으로 새로 쓰인 구간을 소비자가 조용히 건너뛴다. 원본을 먼저 바꿨다.
	return w.offsets.rewindConsumerCopies(w.nextOffset, w.nowUS(), w.log.Warn)
}

// createSegmentLocked은 baseOffset으로 시작하는 세그먼트와 색인을 만든다.
func (w *StreamWriter) createSegmentLocked(baseOffset uint64) error {
	// 세그먼트는 사전 할당되므로 생성 시점에 공간을 전부 쓴다. 여기서 막지 않으면
	// 사전 할당 자체가 ENOSPC로 실패한다.
	if err := w.ensureSpaceLocked(w.cfg.SegmentBytes); err != nil {
		return fmt.Errorf("세그먼트 base_offset=%d 생성 공간 확보 실패: %w", baseOffset, err)
	}
	header := format.SegmentHeader{
		BlockBytesTarget:   uint32(w.cfg.BlockBytes),
		BaseOffset:         baseOffset,
		CreatedTimeUS:      w.nowUS(),
		CompressionDefault: w.cfg.Compression,
		WriteAlignBytes:    w.cfg.WriteAlignBytes,
		FileSizeTarget:     uint64(w.cfg.SegmentBytes),
	}
	seg, err := createSegment(w.lay.segmentPath(locationPrimary, baseOffset), header)
	if err != nil {
		return err
	}
	index, err := createIndexWriter(w.lay.indexPath(locationPrimary, baseOffset), baseOffset, nil)
	if err != nil {
		// 색인 없이는 쓸 수 없다. 방금 만든 세그먼트를 닫는다. 헤더만 쓰고
		// datasync까지 끝낸 상태라 close가 내보낼 블록이 없다.
		_ = seg.close() //nolint:errcheck // 실패 정리. 쓴 블록이 없고 원인 오류를 덮지 않는다
		return err
	}
	w.seg = seg
	w.index = index
	return nil
}

func (w *StreamWriter) nowUS() int64 { return w.cfg.Now().UnixMicro() }

// resetBlock은 쓰다 만 블록 상태를 비운다. 센티넬을 쓰는 이유는 레코드가
// 시간순이라고 가정하지 않기 때문이다.
func (w *StreamWriter) resetBlock() {
	w.blockBuf = w.blockBuf[:0]
	w.blockRecords = 0
	w.blockFirstOffset = 0
	w.blockMinEventUS = math.MaxInt64
	w.blockMaxEventUS = math.MinInt64
}

// Append는 Writer 인터페이스를 만족한다. 계약은 Writer.Append를 본다.
func (w *StreamWriter) Append(rec *Record) (uint64, error) {
	w.appendMu.Lock()
	defer w.appendMu.Unlock()
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.appendLocked(rec)
}

// AppendBatch는 Writer 인터페이스를 만족한다. 계약은 Writer.AppendBatch를 본다.
//
// 잠금을 한 번만 잡는다. 배치 하나가 잠금 경쟁 없이 들어가는 것이 이 API의 목적이다.
func (w *StreamWriter) AppendBatch(recs []*Record) (uint64, error) {
	if len(recs) == 0 {
		return w.NextOffset(), nil
	}
	w.appendMu.Lock()
	defer w.appendMu.Unlock()
	w.mu.Lock()
	defer w.mu.Unlock()

	firstOffset := w.nextOffset
	for i, rec := range recs {
		if _, err := w.appendLocked(rec); err != nil {
			// 부분 성공이다. 몇 건이 들어갔는지 오류에 적어 호출자가 역압을
			// 어디서부터 다시 보낼지 알 수 있게 한다.
			return firstOffset, fmt.Errorf("배치 %d건 중 %d번째 레코드 append 실패: %w", len(recs), i, err)
		}
	}
	return firstOffset, nil
}

// AppendRaw는 Writer 인터페이스를 만족한다. 계약은 Writer.AppendRaw를 본다.
func (w *StreamWriter) AppendRaw(rec []byte, eventTimeUS int64) (uint64, error) {
	w.appendMu.Lock()
	defer w.appendMu.Unlock()
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.closed {
		return 0, ErrClosed
	}
	return w.appendBytesLocked(rec, eventTimeUS)
}

func (w *StreamWriter) appendLocked(rec *Record) (uint64, error) {
	if w.closed {
		return 0, ErrClosed
	}
	if rec == nil {
		return 0, fmt.Errorf("journal: nil 레코드는 append할 수 없다")
	}
	// MarshalAppend로 재사용 버퍼에 직렬화한다. proto.Marshal은 호출마다 새
	// 슬라이스를 만들므로 레코드마다 할당이 생긴다.
	buf, err := proto.MarshalOptions{}.MarshalAppend(w.recordBuf[:0], rec)
	if err != nil {
		return 0, fmt.Errorf("레코드 직렬화 실패: %w", err)
	}
	w.recordBuf = buf
	return w.appendBytesLocked(buf, rec.GetEventTimeUs())
}

// appendBytesLocked는 직렬화된 레코드 하나를 쓰다 만 블록에 넣는다.
//
// 블록이 목표 크기를 넘으면 먼저 내보낸다. 목표보다 큰 레코드는 혼자 블록을
// 차지한다 — 레코드를 쪼개지 않는다 (segment-format.md §4.3).
func (w *StreamWriter) appendBytesLocked(rec []byte, eventTimeUS int64) (uint64, error) {
	if len(rec) == 0 {
		return 0, fmt.Errorf("journal: 빈 레코드는 append할 수 없다(record_len 최소 1)")
	}
	if len(rec) > w.cfg.MaxRecordBytes {
		return 0, fmt.Errorf("%w: %d바이트 > %s=%d",
			ErrRecordTooLarge, len(rec), KeyMaxRecordBytes, w.cfg.MaxRecordBytes)
	}

	need := format.RecordFrameLen + len(rec)
	if err := w.waitForAppendRoomLocked(need); err != nil {
		return 0, err
	}
	if w.blockRecords > 0 && len(w.blockBuf)+need > w.cfg.BlockBytes {
		if err := w.flushBlockLocked(); err != nil {
			return 0, err
		}
	}

	if w.blockRecords == 0 {
		w.blockFirstOffset = w.nextOffset
	}
	w.blockBuf = format.AppendRecordFrame(w.blockBuf, rec)
	w.blockRecords++
	if eventTimeUS < w.blockMinEventUS {
		w.blockMinEventUS = eventTimeUS
	}
	if eventTimeUS > w.blockMaxEventUS {
		w.blockMaxEventUS = eventTimeUS
	}

	offset := w.nextOffset
	w.nextOffset++
	w.stats.appendedRecords++
	w.stats.appendedBytes += uint64(need)

	// 목표 크기를 채웠으면 바로 내보낸다. 블록이 목표보다 커지지 않게 한다.
	//
	// 여기서 실패해도 **이 레코드는 성공이다**: 이미 offset을 받아 블록 버퍼에 들어 있고, 실패한 내보내기는 버퍼를 그대로
	// 둔다. 오류를 돌려주면 호출자는 offset을 받지 않은 것으로 보고(Writer.Append 계약) 다시 넣어 같은 레코드가 두 번
	// 저장된다. 실패는 다음 호출이 보고한다 — 블록이 이미 목표 크기라 다음 append가 넣기 전에 다시 내보내고, Commit도
	// 먼저 내보낸다.
	if len(w.blockBuf) >= w.cfg.BlockBytes {
		if err := w.flushBlockLocked(); err != nil {
			w.log.Warn("레코드를 넣은 뒤 블록 내보내기가 실패했다. 다음 append·commit이 다시 시도한다",
				"offset", offset, "error", err)
		}
	}
	// 지속되지 않은 양이 한도를 넘으면 commit을 당긴다. 간격을 기다리면 commit 하나가 너무 커져
	// fsync 지연이 튄다. 여기서 직접 commit하지 않고 백그라운드 고루틴을 깨운다 — append가 sync를
	// 기다리지 않게 하려는 것이다. 백그라운드가 못 따라오면 다음 append의 waitForAppendRoomLocked가 막는다.
	if w.unsyncedBytes >= w.cfg.CommitBytes {
		select {
		case w.commitKick <- struct{}{}:
		default: // 이미 깨워 두었다
		}
	}
	return offset, nil
}

// maxUnsyncedCommits는 지속되지 않은 양의 상한을 commit_bytes의 배수로 정한다.
//
// 상한이 없으면 sync가 멈춘 디스크에서 append가 끝없이 앞서 나가, 전원 장애 때 잃는 양이 "fsync 간격
// 이내"(docs/architecture.md §4.3 durable)를 크게 넘는다. 2배면 sync 중인 commit 하나 + 다음 commit
// 하나만큼은 막히지 않고 받는다 — 기본값(8MiB)으로 압축 후 16MiB, I1 D1 정속(초당 수 MB)에서 몇 초다.
const maxUnsyncedCommits = 2

// waitForAppendRoomLocked는 레코드 하나(need바이트)를 넣기 전에 필요한 만큼 기다린다. mu를 잡고 부르고,
// 기다리는 동안 mu를 놓는다. 돌아오면 mu를 다시 잡은 상태이고, 그 뒤로 블록 상태를 처음부터 다시 본다.
//
// 기다리는 경우는 둘뿐이다:
//   - 지속되지 않은 양(sync 중인 commit 몫 포함)이 상한(maxUnsyncedCommits × commit_bytes)을 넘었다 — 역압. 진행 중인 commit이
//     없으면 직접 commit한다(백그라운드가 다른 일로 늦어도 멈추지 않게).
//   - 이번 append가 세그먼트 전환을 일으킬 수 있는데 commit이 sync 중이다 — 전환은 그 commit이 쥔
//     세그먼트를 닫으므로 끝나기를 기다린다. 세그먼트 끝에서만 일어난다.
//
// 기다리는 중에 Close가 시작됐으면 ErrClosed다. 넘치는 양은 블록 하나(append 한 번이 내보내는 양)까지다.
func (w *StreamWriter) waitForAppendRoomLocked(need int) error {
	limit := maxUnsyncedCommits * w.cfg.CommitBytes
	for {
		if w.closed {
			// 기다리는 사이 Close가 시작됐다. 여기서 넣으면 Close의 마지막 commit 뒤에 들어가
			// 성공이라 믿은 레코드를 잃는다. offset을 주지 않고 실패한다.
			return ErrClosed
		}
		switch {
		case w.committing && (w.unsyncedBytes+w.inflightBytes >= limit || w.mayRollLocked(need)):
			w.commitIdle.Wait()
		case !w.committing && w.unsyncedBytes >= limit:
			if err := w.commitLocked(); err != nil {
				return err
			}
		default:
			return nil
		}
	}
}

// mayRollLocked는 쓰다 만 블록에 need바이트를 더해 내보낼 때 세그먼트가 모자랄 수 있는지 본다.
// 압축 결과를 모르므로 최악 크기로 본다(세그먼트 끝 근처에서만 참이 된다).
func (w *StreamWriter) mayRollLocked(need int) bool {
	if w.seg == nil {
		return false
	}
	return !w.seg.hasRoomFor(compressWorstCase(len(w.blockBuf) + need))
}

// flushBlockLocked는 쓰다 만 블록을 압축해 세그먼트에 쓴다.
//
// 여기서 sync하지 않는다. group commit이 묶어서 처리한다 — 블록마다 fsync하면
// SATA HDD RAID 5에서 처리량이 무너진다 (docs/architecture.md §4.3).
//
// 색인 항목도 여기서 파일에 쓰지 않고 pendingIndex에 모은다. .idx는 블록이
// **지속된 뒤** 추가해야 하므로(segment-format.md §5) commit이 쓴다.
func (w *StreamWriter) flushBlockLocked() error {
	if w.blockRecords == 0 {
		return nil
	}
	// 직전 세그먼트 생성이 ErrNoSpace로 실패했으면 w.seg가 비어 있다. 다시
	// 시도한다 — 그 사이 소비자가 따라잡아 보관 삭제로 공간이 생겼을 수 있다.
	// 여기서 복구하지 않으면 writer가 영구히 멈추고, 쓰다 만 블록도 잃는다.
	if w.seg == nil {
		if err := w.createSegmentLocked(w.blockFirstOffset); err != nil {
			return err
		}
	}

	// 1. 헤더 자리를 비워 두고 그 뒤에 압축한다. 한 버퍼 = 한 번의 WriteAt.
	w.frameBuf = growTo(w.frameBuf, format.BlockHeaderLen)
	frame, codec, err := w.compressor.compress(w.frameBuf, w.blockBuf, w.cfg.Compression)
	if err != nil {
		return err
	}
	w.frameBuf = frame
	compressedLen := len(frame) - format.BlockHeaderLen

	// 2. 이 블록과 그 뒤의 꼬리까지 들어가지 않으면 세그먼트를 바꾼다.
	//    꼬리 자리를 남겨 두지 않으면 seal을 못 해 세그먼트가 영원히 열려 있다.
	if !w.seg.hasRoomFor(compressedLen) {
		if err := w.rollSegmentLocked(); err != nil {
			return err
		}
	}

	// 3. 패딩으로 정렬 크기까지 채운다. 패딩까지 한 번에 써야 정렬된 쓰기가 된다.
	frameEnd := w.seg.frameEnd(compressedLen)
	padding := frameEnd - w.seg.dataEnd - int64(format.BlockHeaderLen) - int64(compressedLen)
	if padding > 0 {
		w.frameBuf = append(w.frameBuf, w.zeroPad[:padding]...)
	}

	// 4. 공간을 확인한다. 희소 파일이면 블록을 쓸 때 실제 공간이 줄어든다.
	if err := w.ensureSpaceLocked(int64(len(w.frameBuf))); err != nil {
		return err
	}

	header := format.BlockHeader{
		Compression:     codec,
		CompressedLen:   uint32(compressedLen),
		UncompressedLen: uint32(len(w.blockBuf)),
		RecordCount:     w.blockRecords,
		FirstOffset:     w.blockFirstOffset,
		MinEventTimeUS:  w.blockMinEventUS,
		MaxEventTimeUS:  w.blockMaxEventUS,
		PayloadCRC32C:   format.CRC32C(w.frameBuf[format.BlockHeaderLen : format.BlockHeaderLen+compressedLen]),
	}
	if err := header.Marshal(w.frameBuf[:format.BlockHeaderLen]); err != nil {
		return fmt.Errorf("블록 헤더 인코딩 실패: %w", err)
	}

	filePos := w.seg.dataEnd
	if err := w.seg.writeFrame(w.frameBuf, header); err != nil {
		return err
	}
	w.pendingIndex = append(w.pendingIndex, format.IndexEntry{
		FirstOffset:    header.FirstOffset,
		FilePos:        uint64(filePos),
		MinEventTimeUS: header.MinEventTimeUS,
		MaxEventTimeUS: header.MaxEventTimeUS,
		RecordCount:    header.RecordCount,
		CompressedLen:  header.CompressedLen,
	})
	w.unsyncedBytes += int64(len(w.frameBuf))
	w.stats.compressedBytes += uint64(compressedLen)
	w.resetBlock()
	// 블록을 끝까지 쓴 뒤에 공개한다(§8.2 "반쯤 쓴 블록을 가리키면 안 된다"). fsync를 기다리지 않는다.
	w.publishWrittenLocked()
	return nil
}

// rollSegmentLocked는 지금 세그먼트를 seal하고 새 세그먼트를 연다.
//
// 쓰다 만 블록은 아직 블록 버퍼에 있으므로, 새 세그먼트의 base_offset은 그 블록의
// 첫 offset이다. 즉 이전 세그먼트에 들어간 레코드는 전부 그보다 앞이다.
func (w *StreamWriter) rollSegmentLocked() error {
	if w.committing {
		// 호출자가 commit이 끝나기를 기다렸어야 한다(waitForAppendRoomLocked, commitLocked, Rotate).
		// 여기서 기다리면 쓰다 만 블록을 내보내는 도중에 mu를 놓게 되어 다른 append가 끼어든다.
		// sync 중인 commit의 세그먼트를 닫는 것보다 실패가 낫다.
		return fmt.Errorf("journal: 내부 오류 — commit이 sync하는 중에 세그먼트를 전환하려 했다")
	}
	// 1. 지금까지 쓴 블록을 지속시키고 색인을 맞춘다. seal 전에 해야 꼬리가
	//    가리키는 블록이 전부 디스크에 있다.
	if err := w.seg.sync(); err != nil {
		return err
	}
	if err := w.index.append(w.pendingIndex); err != nil {
		return err
	}
	w.pendingIndex = w.pendingIndex[:0]

	sealedTimeUS := w.nowUS()
	if err := w.seg.seal(sealedTimeUS); err != nil {
		return err
	}

	// 2. head를 갱신한다. 이 세그먼트의 모든 레코드가 지속됐다.
	w.head = format.Head{
		NextOffset:        w.seg.nextOffset,
		SegmentBaseOffset: w.seg.header.BaseOffset,
		DataEnd:           uint64(w.seg.dataEnd),
		UpdatedTimeUS:     sealedTimeUS,
	}
	if err := w.offsets.writeHead(w.head); err != nil {
		return err
	}

	// 3. 보관 판단용 요약을 캐시에 넣는다. sealed 세그먼트는 변하지 않는다.
	w.summaries[w.seg.header.BaseOffset] = segmentSummary{
		baseOffset:     w.seg.header.BaseOffset,
		sealed:         true,
		nextOffset:     w.seg.nextOffset,
		dataEnd:        w.seg.dataEnd,
		minEventTimeUS: w.seg.minEventTimeUS,
		maxEventTimeUS: w.seg.maxEventTimeUS,
		sealedTimeUS:   sealedTimeUS,
	}

	// 4. 닫는다. 쓰기 경로이므로 Close 오류도 확인한다.
	if err := w.index.close(); err != nil {
		return err
	}
	if err := w.seg.close(); err != nil {
		return err
	}
	w.index = nil
	w.seg = nil

	// 5. 새 세그먼트. 쓰다 만 블록의 첫 offset이 base_offset이다.
	base := w.blockFirstOffset
	if w.blockRecords == 0 {
		base = w.nextOffset
	}
	w.unsyncedBytes = 0
	return w.createSegmentLocked(base)
}

// Commit은 Writer 인터페이스를 만족한다. 계약은 Writer.Commit을 본다.
func (w *StreamWriter) Commit() error {
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.commitLocked()
}

// commitLocked는 group commit 한 번이다. mu를 잡고 부르고, **sync하는 동안 mu를 놓는다.**
// 돌아오면 mu를 다시 잡은 상태이고, 이 호출 **전에** append한 레코드는 모두 지속되어 head로 공개됐다
// (Writer.Commit의 계약). 그 사이 다른 고루틴이 append한 레코드는 다음 commit 몫이다.
//
// 순서가 명세로 정해져 있다: 블록 쓰기 → fdatasync → .idx 추가 → head 교체
// (segment-format.md §5, §8). .idx가 .seg보다 앞서가면 안 되고, head는 데이터가
// 지속된 뒤에 움직여야 한다. 그 순서는 그대로이고, 바뀐 것은 sync를 기다리는 동안 mu를 놓는다는 것뿐이다:
//
//  1. mu 안: 앞 commit이 끝나기를 기다린다(commit은 한 번에 하나) → 쓰다 만 블록을 내보낸다 →
//     공개할 위치(head)와 .idx 항목을 떼어 둔다 → committing을 세운다.
//  2. mu 밖: 세그먼트 fdatasync → .idx 추가 → head 교체. 이 동안 append는 같은 세그먼트의 **뒤쪽**에
//     블록을 계속 쓴다. 떼어 둔 head는 그 블록들을 가리키지 않으므로 reader에게 보이지 않는다.
//  3. mu 안: 공개한 head를 기록하고 committing을 내리고 기다리는 쪽을 깨운다.
//
// 세그먼트 전환·Close는 committing이 내려가기를 기다리므로, 2 동안 seg·index를 닫지 않는다.
func (w *StreamWriter) commitLocked() error {
	for w.committing {
		w.commitIdle.Wait()
	}
	if err := w.flushBlockLocked(); err != nil {
		return err
	}
	if w.seg == nil {
		// 쓰다 만 블록이 없고 세그먼트도 아직(또는 더 이상) 없다. 공개할 것이 없다.
		// flushBlockLocked가 필요하면 세그먼트를 만들므로 여기서는 만들지 않는다.
		return nil
	}
	if w.unsyncedBytes == 0 && len(w.pendingIndex) == 0 && w.head.NextOffset == w.nextOffset {
		return nil // 바뀐 것이 없다
	}

	// 1. 떼어 두기. 블록을 방금 내보냈으므로 seg.nextOffset == w.nextOffset이다.
	seg, index := w.seg, w.index
	head := format.Head{
		NextOffset:        seg.nextOffset,
		SegmentBaseOffset: seg.header.BaseOffset,
		DataEnd:           uint64(seg.dataEnd),
		UpdatedTimeUS:     w.nowUS(),
	}
	entries := w.pendingIndex
	w.pendingIndex = w.syncIndex[:0]
	w.syncIndex = nil
	w.inflightBytes = w.unsyncedBytes
	w.unsyncedBytes = 0
	w.committing = true

	// 2. sync. seg.sync는 파일 핸들만 쓰고(append의 WriteAt과 같이 불러도 안전하다), index와 head
	// 파일은 committing 동안 이 commit만 만진다.
	w.mu.Unlock()
	indexWritten := false
	err := seg.sync()
	if err == nil {
		err = index.append(entries)
		indexWritten = err == nil
	}
	if err == nil {
		err = w.offsets.writeHead(head)
	}
	w.mu.Lock()

	// 3. 결과 반영.
	w.committing = false
	w.commitIdle.Broadcast()
	if err != nil {
		// 실패: 다음 commit이 다시 하게 되돌린다(고치기 전과 같은 재시도 의미). .idx를 이미 썼으면
		// 그 항목은 다시 쓰지 않는다 — 같은 항목이 두 번 들어간다. head만 다음 commit이 다시 쓴다.
		if !indexWritten {
			w.pendingIndex = append(entries, w.pendingIndex...)
		} else {
			w.syncIndex = entries[:0]
		}
		w.unsyncedBytes += w.inflightBytes
		w.inflightBytes = 0
		return err
	}
	w.syncIndex = entries[:0]
	w.inflightBytes = 0
	w.head = head
	return nil
}

// NextOffset은 Writer 인터페이스를 만족한다. 계약은 Writer.NextOffset을 본다.
func (w *StreamWriter) NextOffset() uint64 {
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.nextOffset
}

// Rotate는 지금 세그먼트를 seal하고 새 세그먼트를 연다.
//
// 보통은 세그먼트가 차면 자동으로 일어난다. 운영·테스트에서 "지금 닫아라"가
// 필요할 때 쓴다(아카이브가 닫힌 세그먼트만 옮기기 때문이다, streams.md §3.1).
// 블록이 하나도 없으면 아무것도 하지 않는다 — 빈 세그먼트를 닫을 수는 없다.
func (w *StreamWriter) Rotate() error {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.closed {
		return ErrClosed
	}
	// 전환은 sync 중인 commit의 세그먼트를 닫으므로 그 commit이 끝나기를 먼저 기다린다.
	for w.committing {
		w.commitIdle.Wait()
	}
	if w.closed {
		return ErrClosed
	}
	if err := w.flushBlockLocked(); err != nil {
		return err
	}
	if w.seg == nil || w.seg.blockCount == 0 {
		// 빈 세그먼트는 seal할 수 없다(꼬리의 min/max event_time이 정의되지 않는다).
		return nil
	}
	return w.rollSegmentLocked()
}

// Close는 Writer 인터페이스를 만족한다. 계약은 Writer.Close를 본다.
//
// 두 번 불러도 안전하다(두 번째는 nil).
func (w *StreamWriter) Close() error {
	w.mu.Lock()
	if w.closed {
		w.mu.Unlock()
		return nil
	}
	w.closed = true
	w.mu.Unlock()

	// 백그라운드 고루틴을 먼저 끝낸다. 그러지 않으면 닫은 파일에 commit한다.
	close(w.stopCh)
	<-w.doneCh
	<-w.flushDoneCh

	// 다른 고루틴의 RunRetention이 mu를 놓고 spill 복사 중이면 끝나기를 기다린다. 파일을 닫고 writer 잠금을 푼 뒤에
	// 옮기기를 마치면 다음 writer와 겹친다.
	w.retentionMu.Lock()
	defer w.retentionMu.Unlock()

	w.mu.Lock()
	defer w.mu.Unlock()

	// commitLocked는 closed를 보지 않는다. 마지막 commit이 반드시 돌아야 한다.
	// 다른 고루틴의 commit이 sync 중이면 commitLocked가 먼저 기다린다. 그 뒤 아래에서 파일을 닫을 때는
	// mu를 놓지 않으므로 새 commit이 끼어들지 않는다.
	err := w.commitLocked()
	if w.index != nil {
		if cerr := w.index.close(); cerr != nil && err == nil {
			err = cerr
		}
	}
	if w.seg != nil {
		if cerr := w.seg.close(); cerr != nil && err == nil {
			err = cerr
		}
	}
	w.index = nil
	w.seg = nil
	if w.written != nil {
		if cerr := w.written.close(); cerr != nil && err == nil {
			err = cerr
		}
		w.written = nil
	}
	// 세그먼트·색인을 닫은 뒤에 푼다(lock 필드 주석). commit이 실패했어도 푼다 — 붙잡아 두면
	// 이 프로세스가 살아 있는 동안 아무도 복구를 돌릴 수 없다.
	if cerr := w.lock.release(); cerr != nil && err == nil {
		err = cerr
	}
	if err != nil {
		return fmt.Errorf("writer 닫기 실패: %w", err)
	}
	return nil
}

// loop는 group commit 타이머와 보관을 돌리는 백그라운드 고루틴이다.
// **Close만 이 고루틴을 끝낸다**(stopCh를 닫는다).
func (w *StreamWriter) loop() {
	defer close(w.doneCh)

	commitTicker := time.NewTicker(w.cfg.CommitInterval)
	defer commitTicker.Stop()
	retentionTicker := time.NewTicker(w.cfg.RetentionInterval)
	defer retentionTicker.Stop()

	for {
		select {
		case <-w.stopCh:
			return
		case <-commitTicker.C:
			// commit 실패를 삼키지 않는다. 다음 틱에서 다시 시도하되, 운영자가
			// 볼 수 있게 남긴다(디스크 가득 등은 여기서 먼저 보인다).
			if err := w.Commit(); err != nil {
				w.log.Error("group commit 실패", "error", err)
			}
		case <-w.commitKick:
			// append가 commit_bytes를 넘겼다. append 대신 여기서 sync를 기다린다.
			if err := w.Commit(); err != nil {
				w.log.Error("group commit(commit_bytes) 실패", "error", err)
			}
		case <-retentionTicker.C:
			if _, err := w.RunRetention(); err != nil {
				w.log.Error("보관(spill·삭제) 실패", "error", err)
			}
		}
	}
}

// flushLoop는 쓰다 만 블록을 commit과 **따로** 내보내는 백그라운드 고루틴이다. **Close만 끝낸다**(stopCh).
//
// 왜 따로: 덜 찬 블록은 보통 commit이 내보내는데, commit은 loop 고루틴에서 fsync를 기다린다. fsync가 멈추면(durable 모드
// 1초~33초 기록) loop도 멈춰 덜 찬 블록이 WriteAt되지 않고, written도 움직이지 않아 realtime이 멈춘다. segment-format.md §8.2는
// "덜 찬 블록을 commit 때만 내보내는 구현이라면 fsync와 별개로 내보내야 한다"고 정한다.
//
// commit_interval마다 보고, **한 틱 내내 그대로 남은** 블록(같은 첫 offset)만 내보낸다. 평소에는 commit 틱이 먼저 내보내므로
// 여기서 블록을 더 잘게 쪼개지 않는다. 그래서 덜 찬 블록도 최대 commit 간격의 두 배 안에 written으로 공개된다.
func (w *StreamWriter) flushLoop() {
	defer close(w.flushDoneCh)
	ticker := time.NewTicker(w.cfg.CommitInterval)
	defer ticker.Stop()
	var seenFirst uint64
	seen := false
	for {
		select {
		case <-w.stopCh:
			return
		case <-ticker.C:
			seenFirst, seen = w.flushStaleBlock(seenFirst, seen)
		}
	}
}

// flushStaleBlock은 flushLoop의 한 틱이다. 지난 틱에 본 블록이 그대로면 내보낸다. 다음 틱에 넘길 (첫 offset, 봤음)을 돌려준다.
func (w *StreamWriter) flushStaleBlock(seenFirst uint64, seen bool) (uint64, bool) {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.closed || w.blockRecords == 0 {
		return 0, false
	}
	if !seen || seenFirst != w.blockFirstOffset {
		return w.blockFirstOffset, true
	}
	// sync 중인 commit의 세그먼트를 닫으면 안 된다(rollSegmentLocked). 세그먼트 끝 근처에서만 걸리고, 그때는 commit이 끝나면
	// 그 commit 다음 틱이 내보낸다.
	if w.committing && w.mayRollLocked(0) {
		return seenFirst, true
	}
	if err := w.flushBlockLocked(); err != nil {
		w.log.Error("쓰다 만 블록 내보내기 실패. 다음 commit이 다시 한다", "error", err)
	}
	return 0, false
}

// slogWarner는 logWarner를 slog로 잇는다.
type slogWarner struct{ log *slog.Logger }

func (s slogWarner) warn(msg string, args ...any) { s.log.Warn(msg, args...) }
