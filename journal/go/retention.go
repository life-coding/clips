// 세그먼트 보관: spill(tmpfs -> 디스크), 일반 삭제, 강제 삭제.
// 기준: spec/journal/streams.md §3 · spec/journal/segment-format.md §2.1
//
// 일반 삭제가 기본이고 강제 삭제는 디스크·tmpfs를 지키는 안전장치다. 강제 삭제는
// **유실을 만들 수 있으므로** 반드시 경고 로그와 지표에 남긴다 (streams.md §3.2).
package journal

import (
	"fmt"
	"io"
	"os"
	"time"

	"github.com/life-coding/clips/journal/go/format"
)

// spillCopyBufferBytes는 세그먼트를 spill로 복사할 때 쓰는 버퍼 크기다.
// 세그먼트는 기본 256MiB이므로 통째로 메모리에 올리지 않는다.
const spillCopyBufferBytes = 1 << 20

// segmentSummary는 보관 판단에 필요한 세그먼트 하나의 요약이다.
//
// sealed 세그먼트는 변하지 않으므로 캐시할 수 있다. 그래서 보관이 돌 때마다
// 꼬리를 다시 읽지 않는다.
type segmentSummary struct {
	baseOffset uint64
	sealed     bool
	// nextOffset은 마지막 레코드 offset + 1이다.
	nextOffset     uint64
	dataEnd        int64
	minEventTimeUS int64
	maxEventTimeUS int64
	sealedTimeUS   int64
}

// lastOffset은 이 세그먼트의 마지막 레코드 offset이다.
// 빈 세그먼트(nextOffset == baseOffset)에는 의미가 없고, 보관은 빈 세그먼트를
// 다루지 않는다(seal되지 않기 때문이다).
func (s segmentSummary) lastOffset() uint64 { return s.nextOffset - 1 }

// summaryFromIndex는 .idx가 가리키는 자리에서 꼬리를 읽어 요약을 만든다.
//
// 꼬리를 못 읽으면 (zero, false)다. 그 경우 호출자는 **sealed가 아닌 것으로
// 다루므로 삭제 대상이 되지 않는다** — 모르는 세그먼트를 지우지 않는 쪽이 안전하다.
func summaryFromIndex(info segmentInfo, index *segmentIndex, writeAlignBytes uint32) (segmentSummary, bool) {
	if index == nil || len(index.entries) == 0 {
		return segmentSummary{}, false
	}
	file, err := openFile(info.path, os.O_RDONLY, 0)
	if err != nil {
		return segmentSummary{}, false
	}
	// 꼬리만 읽는다. 쓴 것이 없으므로 Close가 알려줄 오류가 없다.
	defer file.Close() //nolint:errcheck // 읽기 전용 핸들. 내보낼 버퍼가 없어 Close가 알려줄 오류가 없다

	dataEnd := index.dataEnd(writeAlignBytes)
	var footerBuf [format.SegmentFooterLen]byte
	if _, err := readFullAt(file, footerBuf[:], dataEnd); err != nil {
		return segmentSummary{}, false
	}
	var footer format.SegmentFooter
	if err := footer.Unmarshal(footerBuf[:]); err != nil {
		return segmentSummary{}, false
	}
	if footer.DataEnd != uint64(dataEnd) {
		return segmentSummary{}, false
	}
	return segmentSummary{
		baseOffset:     info.baseOffset,
		sealed:         true,
		nextOffset:     footer.NextOffset,
		dataEnd:        dataEnd,
		minEventTimeUS: footer.MinEventTimeUS,
		maxEventTimeUS: footer.MaxEventTimeUS,
		sealedTimeUS:   footer.SealedTimeUS,
	}, true
}

// RetentionReport는 보관 한 번의 결과다. journal-cli와 테스트가 읽는다.
type RetentionReport struct {
	// Spilled·Deleted·ForceDeleted는 대상 세그먼트의 base_offset이다.
	Spilled      []uint64
	Deleted      []uint64
	ForceDeleted []uint64
	// HoldReleased는 보류 소비자가 아직 지나가지 않았는데 지운 세그먼트의 base_offset이다(이유는 경고 로그·지표).
	// 일반 삭제(Deleted)나 강제 삭제(ForceDeleted)에도 함께 들어 있다.
	HoldReleased []uint64

	// HoldBytes는 이번 보관 뒤 보류 소비자 때문에만 남아 있는 세그먼트의 바이트, HoldLimitBytes는 그 한도다(streams.md §3.4).
	HoldBytes      int64
	HoldLimitBytes int64

	PrimaryUsedBytes     int64
	PrimaryCapacityBytes int64
	SpillUsedBytes       int64
	SpillCapacityBytes   int64
}

// RunRetention은 spill과 삭제를 한 번 돌린다.
//
// 보통은 writer의 백그라운드 고루틴이 RetentionInterval마다 부른다. 운영·테스트에서
// "지금 돌려라"가 필요할 때 직접 부를 수 있다.
//
// 여러 고루틴에서 동시에 불러도 안전하다(writer의 잠금을 쓴다).
//
// spill은 세그먼트를 복사·fdatasync하는 동안 writer 잠금을 놓는다(spillSegmentUnlocked). 세그먼트 하나가 수 초 걸려도
// Append·Commit이 그동안 막히지 않는다.
func (w *StreamWriter) RunRetention() (RetentionReport, error) {
	w.retentionMu.Lock()
	defer w.retentionMu.Unlock()
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.closed {
		return RetentionReport{}, ErrClosed
	}
	// 예약량 0: "지금 쓴 만큼"을 기준으로 임계값을 본다. 주기 실행은 이쪽이다.
	return w.runRetentionLocked(0, true)
}

// runRetentionLocked는 streams.md §3의 순서를 따른다.
//
//  1. 일반 삭제: sealed + 모든 필수 소비자 통과 + min_retention 경과
//  2. spill: primary 사용률이 상한을 넘으면 하한까지 sealed 세그먼트를 디스크로
//  3. 강제 삭제: 그래도 넘으면 오래된 sealed 세그먼트부터 지운다(경고)
//
// reserveBytes는 "곧 쓸 바이트"다. 임계값을 used가 아니라 **used + reserve**로
// 보기 위해 받는다. 그러지 않으면 사용률이 상한(70%)과 100% 사이에 있을 때
// spill도 강제 삭제도 돌지 않아, 공간을 만들 수 있는데도 쓰기가 실패한다.
// 주기 실행은 0을 넘겨 "지금" 기준으로 70%를 유지한다.
//
// unlockForCopy면 spill 복사 동안 mu를 놓는다(주기 보관). append 경로(ensureSpaceLocked)는 false다 — 쓰다 만 블록을
// 내보내는 도중이라 mu를 놓을 수 없고, 어차피 그 append는 공간이 생겨야 진행한다.
//
// ensureSpaceLocked를 부르지 않는다. 그쪽이 이쪽을 부르므로 재귀가 된다.
func (w *StreamWriter) runRetentionLocked(reserveBytes int64, unlockForCopy bool) (RetentionReport, error) {
	var report RetentionReport

	candidates, err := w.sealedCandidatesLocked()
	if err != nil {
		return report, err
	}
	committed, err := w.requiredConsumerFloorLocked()
	if err != nil {
		return report, err
	}
	holds, err := w.holdConsumersLocked()
	if err != nil {
		return report, err
	}

	// 1. 일반 삭제 (streams.md §3.1, 조건 4는 보류 소비자 §3.4)
	if candidates, err = w.normalDeleteLocked(candidates, committed, holds, &report); err != nil {
		return report, err
	}

	// 2. spill (streams.md §3.2 ①). performance 모드에서만 할 일이 있다.
	if w.spillSpace != nil {
		candidates, err = w.spillLocked(candidates, reserveBytes, unlockForCopy, &report)
		if err != nil {
			return report, err
		}
	}

	// 3. 강제 삭제 (streams.md §3.2 ②). 보류를 보지 않는다.
	if err = w.forceDeleteLocked(candidates, committed, holds, reserveBytes, &report); err != nil {
		return report, err
	}

	report.PrimaryUsedBytes, report.PrimaryCapacityBytes, err = w.primarySpace.usage()
	if err != nil {
		return report, err
	}
	if w.spillSpace != nil {
		report.SpillUsedBytes, report.SpillCapacityBytes, err = w.spillSpace.usage()
		if err != nil {
			return report, err
		}
	}
	return report, nil
}

// retentionCandidate는 보관이 다룰 수 있는 세그먼트 하나다.
type retentionCandidate struct {
	info    segmentInfo
	summary segmentSummary
}

// sealedCandidatesLocked는 sealed 세그먼트를 오래된 것부터 모은다.
//
// 쓰고 있는 세그먼트는 제외한다. sealed가 아닌 세그먼트는 **삭제도 spill도 하지
// 않는다** (streams.md §3.1 1번, segment-format.md §2.1 이동 대상).
func (w *StreamWriter) sealedCandidatesLocked() ([]retentionCandidate, error) {
	segments, err := w.lay.listSegments()
	if err != nil {
		return nil, err
	}
	activeBase, hasActive := w.activeBaseLocked()

	candidates := make([]retentionCandidate, 0, len(segments))
	for _, info := range segments {
		if hasActive && info.baseOffset == activeBase {
			continue
		}
		summary, ok := w.summaries[info.baseOffset]
		if !ok {
			// 캐시에 없다. 꼬리를 읽어 본다(복구 직후나 다른 writer가 남긴 것).
			index, err := readIndex(info.indexPath, info.baseOffset)
			if err != nil {
				continue // 색인을 못 읽으면 요약을 못 만든다. 건드리지 않는다.
			}
			summary, ok = summaryFromIndex(info, index, w.cfg.WriteAlignBytes)
			if !ok {
				continue
			}
			w.summaries[info.baseOffset] = summary
		}
		if !summary.sealed {
			continue
		}
		candidates = append(candidates, retentionCandidate{info: info, summary: summary})
	}
	return candidates, nil
}

func (w *StreamWriter) activeBaseLocked() (uint64, bool) {
	if w.seg == nil {
		return 0, false
	}
	return w.seg.header.BaseOffset, true
}

// requiredConsumerFloorLocked는 필수 소비자들의 committed_next_offset 중 최솟값이다.
//
// 세그먼트는 **모든** 필수 소비자가 지나간 뒤에만 일반 삭제된다. 따라서 가장
// 뒤처진 필수 소비자가 기준이다 (streams.md §3.1 2번).
//
// offset 파일이 아직 없는 필수 소비자는 0으로 본다. "아직 아무것도 처리하지
// 않았다"는 뜻이므로 삭제를 막아야 한다 — 선택 소비자와 달리 필수 소비자는
// 기다려 준다.
//
// **예외: archive는 offset 파일이 없으면 뺀다**(streams.md §3.1 조건 2, C9). 아카이브는 아직 구현되지 않았고(§5 S1),
// 아무도 돌리지 않는 소비자를 필수로 두면 일반 삭제가 영원히 멈춰 Journal이 강제 삭제로만 비워진다 — 평소에도 한도까지
// 차 있다가 저장이 밀리면 곧바로 미저장분을 잃는다(D7 할 일 3에서 확인). 아카이브가 붙어 offset 파일을 만들면 그 순간부터 막는다.
func (w *StreamWriter) requiredConsumerFloorLocked() (uint64, error) {
	floor := ^uint64(0)
	for _, consumer := range w.cfg.RequiredConsumers {
		offset, found, err := w.offsets.readConsumer(consumer)
		if err != nil {
			// 깨진 offset 파일을 "다 지나갔다"로 읽으면 데이터를 잃는다.
			// 가장 보수적인 0으로 본다.
			w.log.Warn("필수 소비자 offset을 읽을 수 없다. 삭제를 막는다",
				"consumer", consumer, "error", err)
			return 0, nil
		}
		if !found {
			if consumer == format.ConsumerArchive {
				continue
			}
			return 0, nil
		}
		if offset.CommittedNextOffset < floor {
			floor = offset.CommittedNextOffset
		}
	}
	if floor == ^uint64(0) {
		// 필수 소비자가 없다. 삭제를 막을 것이 없다.
		return ^uint64(0), nil
	}
	return floor, nil
}

// normalDeletable은 일반 삭제의 세 조건을 본다 (streams.md §3.1).
func (w *StreamWriter) normalDeletable(c retentionCandidate, committedFloor uint64, now time.Time) bool {
	// 2번: 모든 필수 소비자가 이 세그먼트의 마지막 레코드를 지나갔다.
	if committedFloor <= c.summary.lastOffset() {
		return false
	}
	// 3번: 최소 보관 시간(min_retention)을 넘겼다. 미결정 S3의 기본값은
	// MinRetentionFor가 정한다.
	age := now.Sub(time.UnixMicro(c.summary.sealedTimeUS))
	return age >= w.cfg.MinRetention
}

// spillLocked는 primary 사용률이 상한을 넘으면 하한까지 sealed 세그먼트를 디스크로 옮긴다.
//
// 돌려주는 슬라이스는 **아직 primary에 남아 있는** 후보다. spill된 세그먼트는
// 디스크 쪽 후보로 바뀌므로 강제 삭제 단계에서 다시 평가된다.
//
// 세그먼트 하나를 옮길 때마다 후보를 다시 모은다. unlockForCopy면 복사 동안 mu를 놓으므로 그 사이 append 경로의 보관이
// 다른 세그먼트를 지우거나 옮겼을 수 있다.
func (w *StreamWriter) spillLocked(candidates []retentionCandidate, reserveBytes int64, unlockForCopy bool, report *RetentionReport) ([]retentionCandidate, error) {
	used, capacity, err := w.primarySpace.usage()
	if err != nil {
		return candidates, err
	}
	if capacity <= 0 {
		// 용량을 모르면 비율 판단을 할 수 없다. spill하지 않는다.
		return candidates, nil
	}
	if usedRatio(used+reserveBytes, capacity) <= w.cfg.SpillHighRatio {
		return candidates, nil
	}

	for usedRatio(used+reserveBytes, capacity) > w.cfg.SpillLowRatio {
		c, ok := w.nextSpillCandidateLocked(candidates)
		if !ok {
			break
		}
		// spill 위치에 들어갈 자리가 없으면 옮기지 않는다. 옮기면 디스크 한도를
		// 넘기고, 그 결과 디스크 쪽에서 강제 삭제가 돌아 더 많은 데이터를 잃는다.
		// 자리가 없으면 아래 강제 삭제 단계가 primary에서 처리한다.
		if room, rerr := w.spillHasRoomLocked(c.info.size); rerr != nil {
			return candidates, rerr
		} else if !room {
			break
		}
		var moved int64
		spilled := true
		if unlockForCopy {
			moved, spilled, err = w.spillSegmentUnlocked(c)
		} else {
			moved, err = w.spillSegmentLocked(c)
		}
		if err != nil {
			return candidates, err
		}
		if spilled {
			report.Spilled = append(report.Spilled, c.summary.baseOffset)
			w.stats.spillEvents++
			w.stats.spillBytes += uint64(moved)
		}
		if candidates, err = w.sealedCandidatesLocked(); err != nil {
			return candidates, err
		}

		used, capacity, err = w.primarySpace.usage()
		if err != nil {
			return candidates, err
		}
		if capacity <= 0 {
			break
		}
	}
	return candidates, nil
}

// nextSpillCandidateLocked는 옮길 다음 세그먼트다: primary에 있는 가장 오래된 sealed 세그먼트. 주기 보관이 mu를 놓고
// 복사 중인 세그먼트는 건너뛴다(append 경로의 보관이 같은 임시 파일에 겹쳐 쓰지 않게).
func (w *StreamWriter) nextSpillCandidateLocked(candidates []retentionCandidate) (retentionCandidate, bool) {
	for _, c := range candidates {
		if c.info.loc != locationPrimary {
			continue
		}
		if w.spilling && c.summary.baseOffset == w.spillingBase {
			continue
		}
		return c, true
	}
	return retentionCandidate{}, false
}

// spillCopyHook은 시험이 spill 복사 직전에 끼어드는 자리다(복사하는 동안 append가 막히지 않는지 본다). 운영에서는 nil이다.
var spillCopyHook func(base uint64)

// spillPaths는 세그먼트 하나를 옮길 때의 원본·대상 경로다.
type spillPaths struct{ segSrc, segDst, idxSrc, idxDst string }

func (w *StreamWriter) spillPathsFor(base uint64) spillPaths {
	return spillPaths{
		segSrc: w.lay.segmentPath(locationPrimary, base),
		segDst: w.lay.segmentPath(locationSpill, base),
		idxSrc: w.lay.indexPath(locationPrimary, base),
		idxDst: w.lay.indexPath(locationSpill, base),
	}
}

// spillSegmentLocked는 세그먼트 하나를 디스크로 옮긴다. mu를 쥔 채 복사한다(append 경로 전용, runRetentionLocked).
//
// 절차는 명세가 정한다 (segment-format.md §2.1 이동 절차):
// 임시 이름으로 복사 → fdatasync → 최종 이름으로 rename → 원본 삭제.
// 어느 시점에도 **최소 한 곳에 온전한 파일이 있다.** 그래서 읽던 reader가
// ENOENT를 만나면 같은 base_offset을 다른 위치에서 다시 찾으면 된다.
//
// .idx도 함께 옮긴다. 파생 파일이지만 spill 위치에서도 시간 기준 탐색이 되어야 한다.
func (w *StreamWriter) spillSegmentLocked(c retentionCandidate) (int64, error) {
	base := c.summary.baseOffset
	p := w.spillPathsFor(base)
	if spillCopyHook != nil {
		spillCopyHook(base)
	}
	segTmp, moved, err := copyToTemp(p.segSrc, p.segDst)
	if err != nil {
		return 0, fmt.Errorf("세그먼트 %d spill 실패: %w", base, err)
	}
	idxTmp, _, idxErr := copyToTemp(p.idxSrc, p.idxDst)
	return moved, w.finishSpillLocked(base, p, segTmp, idxTmp, idxErr, moved)
}

// spillSegmentUnlocked는 spillSegmentLocked와 같은 절차인데 **복사·fdatasync 동안 mu를 놓는다**(주기 보관). 세그먼트는
// 기본 256MiB라 HDD로 복사하는 데 수 초가 걸리고, 그동안 mu를 쥐면 모든 Append가 막혀 UDP 수신 큐가 넘친다. 공개
// (rename)와 원본 삭제는 mu를 다시 잡고 한다.
//
// sealed 세그먼트는 바뀌지 않으므로 mu 없이 읽어도 된다. 그 사이 append 경로의 보관이 이 세그먼트를 지웠으면
// (deleteSegmentLocked가 spillCancelled를 세운다) 복사본을 공개하지 않고 버린다 — 공개하면 지운 세그먼트가 spill에서
// 되살아나 강제 삭제가 지켜야 할 "앞쪽 접두사" 규칙이 깨진다. 그때는 (0, false, nil)이다.
func (w *StreamWriter) spillSegmentUnlocked(c retentionCandidate) (int64, bool, error) {
	base := c.summary.baseOffset
	p := w.spillPathsFor(base)
	w.spilling, w.spillingBase, w.spillCancelled = true, base, false
	w.mu.Unlock()

	if spillCopyHook != nil {
		spillCopyHook(base)
	}
	segTmp, moved, err := copyToTemp(p.segSrc, p.segDst)
	idxTmp, idxErr := "", error(nil)
	if err == nil {
		idxTmp, _, idxErr = copyToTemp(p.idxSrc, p.idxDst)
	}

	w.mu.Lock()
	canceled := w.spillCancelled
	w.spilling, w.spillCancelled = false, false
	if canceled {
		removeTemp(segTmp)
		removeTemp(idxTmp)
		w.log.Info("옮기는 사이 세그먼트가 지워졌다. 복사본을 버린다", "base_offset", base)
		return 0, false, nil
	}
	if err != nil {
		removeTemp(idxTmp)
		return 0, false, fmt.Errorf("세그먼트 %d spill 실패: %w", base, err)
	}
	if err := w.finishSpillLocked(base, p, segTmp, idxTmp, idxErr, moved); err != nil {
		return moved, true, err
	}
	return moved, true, nil
}

// finishSpillLocked는 다 복사한 임시 파일을 공개하고(rename) 원본을 지운다. mu를 쥐고 부른다.
func (w *StreamWriter) finishSpillLocked(base uint64, p spillPaths, segTmp, idxTmp string, idxErr error, moved int64) error {
	if err := publishTemp(segTmp, p.segDst); err != nil {
		removeTemp(idxTmp)
		return fmt.Errorf("세그먼트 %d spill 실패: %w", base, err)
	}
	if idxErr == nil {
		idxErr = publishTemp(idxTmp, p.idxDst)
	} else {
		removeTemp(idxTmp)
	}
	if idxErr != nil {
		// 세그먼트는 이미 옮겼다. 색인은 재생성 가능하므로 경고만 남기고 계속한다.
		w.log.Warn("spill 중 색인 복사 실패. 필요할 때 재생성한다",
			"base_offset", base, "error", idxErr)
	}
	segSrc, idxSrc := p.segSrc, p.idxSrc

	// 양쪽에 온전한 파일이 있는 지금 원본을 지운다.
	if err := os.Remove(segSrc); err != nil && !errIsNotExist(err) { //nolint:gosec // 세그먼트·색인 경로는 base_offset(숫자)으로 조립된다
		return fmt.Errorf("spill 후 원본 %s 삭제 실패: %w", segSrc, err)
	}
	if err := os.Remove(idxSrc); err != nil && !errIsNotExist(err) { //nolint:gosec // 세그먼트·색인 경로는 base_offset(숫자)으로 조립된다
		return fmt.Errorf("spill 후 원본 색인 %s 삭제 실패: %w", idxSrc, err)
	}
	if err := syncDir(w.lay.segmentsDir(locationPrimary)); err != nil {
		return err
	}

	w.log.Info("세그먼트를 디스크로 옮겼다(spill)",
		"base_offset", base, "bytes", moved,
		"from", locationPrimary.String(), "to", locationSpill.String())
	return nil
}

// forceDeleteLocked는 한도를 넘은 만큼 오래된 sealed 세그먼트를 지운다.
//
// **일반 삭제의 조건 2(소비자 통과)를 무시한다.** 그래서 뒤처진 소비자는 구간을
// 잃고, 다음 읽기에서 ErrOffsetOutOfRange를 받는다(자동으로 건너뛰지 않는다).
// 유실이므로 삭제한 offset 범위와 뒤처진 소비자를 경고로 남긴다 (streams.md §3.2).
//
// candidates는 **스트림 전체에서 오래된 순서**이고(위치를 섞어서 정렬했다),
// 삭제는 반드시 그 순서를 지킨다. 어느 한 위치만 한도를 넘었다고 그 위치의
// 세그먼트만 골라 지우면 스트림 **중간**에 구멍이 생긴다. 예를 들어 오래된
// 세그먼트가 spill에 있고 primary만 한도를 넘었을 때 primary 것만 지우면,
// 소비자는 spill의 과거 구간을 읽은 뒤 사라진 구간을 조용히 건너뛰게 된다.
// journal은 append-only 로그이므로 삭제는 **항상 앞쪽 접두사**여야 하고,
// 그래야 추월당한 소비자가 ErrOffsetOutOfRange로 유실을 알아챌 수 있다
// (segment-format.md §9 범위를 벗어난 offset).
//
// 그래서 판단은 "이 세그먼트가 있는 위치"가 아니라 "**어느 위치든** 한도를
// 넘었는가"로 한다. 오래된 쪽이 spill에 있으면 primary 압박을 바로 풀지는
// 못하지만, spill 자리가 비므로 다음 보관에서 primary의 오래된 세그먼트를
// 지우는 대신 spill로 옮길 수 있다(유실이 줄어든다). 활성 세그먼트는 후보에
// 없으므로 루프는 끝난다.
//
// G2(수신 우선): 필수 소비자는 offset 순서로 읽으므로 접두사 삭제는 **저장이 끝난 세그먼트를 먼저** 지우고, 그래도 넘으면
// 미저장분을 지운다. 지운 바이트와 필수 소비자가 지나가지 않은 채 지운 레코드 수(미저장 유실)를 지표로 남긴다(streams.md §3.2).
// 보류 소비자가 지나가지 않은 세그먼트면 보류 해제 경고(이유 forced)도 남긴다(§3.4).
func (w *StreamWriter) forceDeleteLocked(candidates []retentionCandidate, committedFloor uint64, holds []holdConsumer, reserveBytes int64, report *RetentionReport) error {
	for _, candidate := range candidates {
		over, err := w.anyOverLimitLocked(reserveBytes)
		if err != nil {
			return err
		}
		if !over {
			// 더 지울 이유가 없다. 뒤의 후보는 더 최신이므로 멈춘다.
			break
		}
		lagging := committedFloor <= candidate.summary.lastOffset()
		if w.releaseHoldLocked(candidate, holds, holdReasonForced) {
			report.HoldReleased = append(report.HoldReleased, candidate.summary.baseOffset)
		}
		removed, err := w.deleteSegmentLocked(candidate)
		if err != nil {
			return err
		}
		report.ForceDeleted = append(report.ForceDeleted, candidate.summary.baseOffset)
		w.stats.segmentsForceDeleted++
		w.stats.forceDeletedBytes += uint64(removed)
		if lagging {
			// 필수 소비자가 이 세그먼트의 [max(floor, base), last]를 아직 처리하지 않았다 — 미저장 유실이다.
			first := max(committedFloor, candidate.summary.baseOffset)
			w.stats.forceDeletedUnconsumedRecords += candidate.summary.nextOffset - first
		}

		if lagging {
			laggards, err := w.laggingConsumersLocked(candidate.summary.lastOffset())
			if err != nil {
				return err
			}
			w.log.Warn("한도 초과로 세그먼트를 강제 삭제했다(유실 발생)",
				"base_offset", candidate.summary.baseOffset,
				"offset_range_first", candidate.summary.baseOffset,
				"offset_range_last", candidate.summary.lastOffset(),
				"location", candidate.info.loc.String(),
				"lagging_consumers", laggards)
		} else {
			w.log.Info("한도 초과로 세그먼트를 강제 삭제했다(모든 필수 소비자는 통과)",
				"base_offset", candidate.summary.baseOffset,
				"location", candidate.info.loc.String())
		}
	}
	return nil
}

// anyOverLimitLocked는 primary와 spill 중 **하나라도** 한도를 넘었는지 본다.
// 강제 삭제가 접두사 순서를 지키기 위한 판단이다(forceDeleteLocked 주석).
func (w *StreamWriter) anyOverLimitLocked(reserveBytes int64) (bool, error) {
	for _, loc := range [...]location{locationPrimary, locationSpill} {
		over, err := w.overLimitLocked(loc, reserveBytes)
		if err != nil {
			return false, err
		}
		if over {
			return true, nil
		}
	}
	return false, nil
}

// overLimitLocked는 한 위치가 한도를 넘었는지 본다.
//
// primary는 **상한 비율**을 기준으로 본다(performance 모드의 tmpfs 70%).
// spill 위치는 설정된 총 바이트 한도를 기준으로 본다 (streams.md §3.2 판단 기준).
func (w *StreamWriter) overLimitLocked(loc location, reserveBytes int64) (bool, error) {
	source := w.primarySpace
	threshold := w.cfg.SpillHighRatio
	reserve := reserveBytes
	if loc == locationSpill {
		if w.spillSpace == nil {
			return false, nil
		}
		source = w.spillSpace
		// spill 위치는 디스크다. 비율이 아니라 한도 자체가 기준이므로 1.0을 쓴다.
		threshold = 1.0
		// 곧 쓸 바이트는 primary에 쓴다. 디스크 한도 판단에 더하지 않는다.
		reserve = 0
	}
	used, capacity, err := source.usage()
	if err != nil {
		return false, err
	}
	if capacity <= 0 {
		return false, nil // 용량을 모르면 강제 삭제하지 않는다
	}
	return usedRatio(used+reserve, capacity) > threshold, nil
}

// spillHasRoomLocked는 spill 위치가 bytes만큼을 더 받을 수 있는지 본다.
func (w *StreamWriter) spillHasRoomLocked(bytes int64) (bool, error) {
	if w.spillSpace == nil {
		return false, nil
	}
	used, capacity, err := w.spillSpace.usage()
	if err != nil {
		return false, err
	}
	if capacity <= 0 {
		return true, nil // 용량을 모르면 막지 않는다
	}
	return used+bytes <= capacity, nil
}

// laggingConsumersLocked는 lastOffset을 아직 지나지 않은 소비자 이름들이다.
// 필수·선택을 가리지 않는다. 경고를 보는 운영자에게는 둘 다 정보다.
func (w *StreamWriter) laggingConsumersLocked(lastOffset uint64) ([]string, error) {
	consumers, err := w.offsets.listConsumers()
	if err != nil {
		return nil, err
	}
	laggards := make([]string, 0, len(consumers))
	for _, consumer := range consumers {
		offset, found, err := w.offsets.readConsumer(consumer)
		if err != nil || !found {
			continue
		}
		if offset.CommittedNextOffset <= lastOffset {
			laggards = append(laggards, consumer)
		}
	}
	return laggards, nil
}

// deleteSegmentLocked는 .seg와 .idx를 함께 지운다 (streams.md §3.1). 지운 바이트(파일 크기 합)를 돌려준다 — 지운 분량
// 지표(streams.md §3.2, §5.1 S4)의 원천이다.
// 양쪽 위치에서 지운다. spill 중에 죽어 둘 다 남아 있을 수 있다.
func (w *StreamWriter) deleteSegmentLocked(c retentionCandidate) (int64, error) {
	base := c.summary.baseOffset
	if w.spilling && w.spillingBase == base {
		// 주기 보관이 mu 밖에서 이 세그먼트를 복사하는 중이다. 복사본을 공개하지 않게 알린다(spillSegmentUnlocked).
		w.spillCancelled = true
	}
	var removed int64
	for _, loc := range []location{locationPrimary, locationSpill} {
		if w.lay.dir(loc) == "" {
			continue
		}
		for _, path := range []string{w.lay.segmentPath(loc, base), w.lay.indexPath(loc, base)} {
			if info, err := os.Stat(path); err == nil { //nolint:gosec // 세그먼트·색인 경로는 base_offset(숫자)으로 조립된다
				removed += info.Size()
			}
			if err := os.Remove(path); err != nil && !errIsNotExist(err) { //nolint:gosec // 세그먼트·색인 경로는 base_offset(숫자)으로 조립된다
				return removed, fmt.Errorf("세그먼트 파일 %s 삭제 실패: %w", path, err)
			}
		}
		if err := syncDir(w.lay.segmentsDir(loc)); err != nil {
			return removed, err
		}
	}
	delete(w.summaries, base)
	return removed, nil
}

// ensureSpaceLocked는 need바이트를 쓸 공간이 있는지 확인하고, 없으면 보관을
// 돌려 만들어 본다. 그래도 없으면 ErrNoSpace다.
//
// writer는 **조용히 버리지 않고 실패한다.** ingest가 역압으로 대응한다
// (streams.md §3.2 쓰기 실패, docs/architecture.md §4.1).
func (w *StreamWriter) ensureSpaceLocked(need int64) error {
	ok, _, _, err := w.hasSpaceLocked(need)
	if err != nil {
		return err
	}
	if ok {
		return nil
	}

	// 공간을 만들어 본다. 여기가 강제 삭제가 실제로 돌아야 하는 지점이다.
	// need를 예약량으로 넘겨야 "곧 쓸 양까지 포함해" 임계값을 넘는지 보고 움직인다.
	if _, rerr := w.runRetentionLocked(need, false); rerr != nil {
		return rerr
	}
	// 보관을 돌린 **뒤**의 사용량을 오류 메시지에 담는다. 운영자가 보는 값은
	// "치우고도 이만큼 차 있다"여야 무엇을 늘릴지 판단할 수 있다.
	ok, used, capacity, err := w.hasSpaceLocked(need)
	if err != nil {
		return err
	}
	if ok {
		return nil
	}
	return fmt.Errorf("%w: %s에 %d바이트가 필요하나 %d/%d 사용 중이다",
		ErrNoSpace, w.primarySpace.describe(), need, used, capacity)
}

// hasSpaceLocked는 need바이트가 primary에 들어가는지 본다.
// 용량을 알 수 없으면(capacity <= 0) 판단하지 않고 허용한다.
func (w *StreamWriter) hasSpaceLocked(need int64) (ok bool, used, capacity int64, err error) {
	used, capacity, err = w.primarySpace.usage()
	if err != nil {
		return false, 0, 0, err
	}
	if capacity <= 0 {
		return true, used, capacity, nil
	}
	return used+need <= capacity, used, capacity, nil
}

// copyFileAtomic은 src를 dst로 복사한다. 임시 이름 → fdatasync → rename이다.
// 돌려주는 값은 복사한 바이트 수다.
//
// dst가 보이는 순간 그 파일은 **완전하다.** 그래서 reader가 spill 중의 반쪽
// 파일을 읽을 수 없다 (segment-format.md §2.1).
func copyFileAtomic(src, dst string) (int64, error) {
	tmp, written, err := copyToTemp(src, dst)
	if err != nil {
		return 0, err
	}
	if err := publishTemp(tmp, dst); err != nil {
		return 0, err
	}
	return written, nil
}

// copyToTemp는 src를 dst 옆의 임시 이름(dst + ".tmp")으로 복사하고 fdatasync한다. 임시 파일 경로와 바이트 수를 돌려준다.
// 공개(rename)는 publishTemp가 한다 — 둘을 나눈 것은 오래 걸리는 복사를 writer 잠금 밖에서 하고 공개만 잠금 안에서 하기
// 위해서다(spillSegmentUnlocked). 실패하면 임시 파일을 치운다.
func copyToTemp(src, dst string) (string, int64, error) {
	// src·dst는 layout이 base_offset(숫자)으로 만든 경로다.
	in, err := openFile(src, os.O_RDONLY, 0) //nolint:gosec // 세그먼트 파일명은 숫자로 생성·검증됨
	if err != nil {
		return "", 0, fmt.Errorf("%s 열기 실패: %w", src, err)
	}
	// 원본은 읽기만 한다. 쓴 것이 없으므로 Close가 알려줄 오류가 없다.
	// 복사본의 지속성은 아래 datasync + Close 확인이 책임진다.
	defer in.Close() //nolint:errcheck // 읽기 전용 핸들. 복사본의 지속성과 무관하다

	tmp := dst + ".tmp"
	out, err := openFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o640) //nolint:gosec // 같음
	if err != nil {
		return "", 0, fmt.Errorf("임시 파일 %s 열기 실패: %w", tmp, err)
	}
	// 실패 정리. 이미 cause로 실패를 보고하는 중이므로 치우다 난 오류로
	// **원인 오류를 덮지 않는다.** 임시 파일이 남아도 다음 복사가 O_TRUNC로 덮는다.
	cleanup := func(cause error) (string, int64, error) {
		_ = out.Close() //nolint:errcheck // 실패 정리. 원인 오류를 덮지 않는다
		removeTemp(tmp)
		return "", 0, cause
	}

	buf := make([]byte, spillCopyBufferBytes)
	written, err := io.CopyBuffer(out, in, buf)
	if err != nil {
		return cleanup(fmt.Errorf("%s -> %s 복사 실패: %w", src, tmp, err))
	}
	if err := datasync(out); err != nil {
		return cleanup(fmt.Errorf("%s sync 실패: %w", tmp, err))
	}
	// 쓰기 경로이므로 Close 오류도 확인한다. 여기서 실패하면 복사본이 온전하지
	// 않으므로 공개하지 않는다 — 원본은 아직 그대로 있다.
	if err := out.Close(); err != nil {
		removeTemp(tmp)
		return "", 0, fmt.Errorf("%s 닫기 실패: %w", tmp, err)
	}
	return tmp, written, nil
}

// publishTemp는 copyToTemp가 만든 임시 파일을 dst로 rename하고 디렉터리를 sync한다. rename이 실패하면 임시 파일을 치운다.
func publishTemp(tmp, dst string) error {
	if err := replaceFile(tmp, dst); err != nil {
		removeTemp(tmp)
		return fmt.Errorf("%s -> %s rename 실패: %w", tmp, dst, err)
	}
	return syncDir(filepathDir(dst))
}

// removeTemp는 실패·취소 정리로 임시 파일을 지운다. 빈 경로는 무시한다. 정리 중의 오류는 원인 오류를 덮지 않으려고
// 버린다 — 남은 임시 파일은 다음 복사가 O_TRUNC로 덮는다.
func removeTemp(tmp string) {
	if tmp == "" {
		return
	}
	_ = os.Remove(tmp) //nolint:errcheck,gosec // 실패 정리. 경로는 layout이 숫자로 조립한다
}
