// 보류 소비자(forward-*)와 일반 삭제.
// 기준: spec/journal/streams.md §3.1 조건 4, §3.4 (S23, FW-D1)
//
// 왜: store가 지나가고 min_retention이 지나면 세그먼트를 지울 수 있는데, 전송 대상이 그보다 오래 끊기면 그 사이 로그를 끝내
// 못 보낸다. 보류는 전송 소비자를 **한도(시간·크기) 안에서만** 기다린다. 강제 삭제는 보류를 보지 않는다 — 전송 끊김이
// 수신을 멈추면 안 된다(G2).
package journal

import (
	"os"
	"time"
)

// 보류 해제 이유(streams.md §3.4 보류 해제 경고, §5.1 S4 지표 라벨 reason).
const (
	holdReasonMaxAge   = "hold_max_age"
	holdReasonMaxBytes = "hold_max_bytes"
	holdReasonForced   = "forced"
)

// holdConsumer는 보류 소비자 하나의 커밋 위치다.
type holdConsumer struct {
	name      string
	committed uint64
}

// holdReleaseKey는 보류 해제 지표(data.journal.hold.released_total)의 라벨 묶음이다.
type holdReleaseKey struct {
	Consumer string
	Reason   string
}

// holdConsumersLocked는 offset 파일이 있는 forward-* 소비자다(streams.md §3.4: 설정 목록 없이 이름으로 정한다).
// offset 파일을 못 읽으면 가장 오래된 위치(0)에 있다고 보고 경고한다 — 덜 지우는 쪽이고, 한도가 디스크를 지킨다.
func (w *StreamWriter) holdConsumersLocked() ([]holdConsumer, error) {
	names, err := w.offsets.listConsumers()
	if err != nil {
		return nil, err
	}
	var holds []holdConsumer
	for _, name := range names {
		if !isForwardConsumer(name) {
			continue
		}
		offset, found, err := w.offsets.readConsumer(name)
		switch {
		case err != nil:
			w.log.Warn("보류 소비자 offset을 읽을 수 없다. 가장 오래된 위치로 본다", "consumer", name, "error", err)
			holds = append(holds, holdConsumer{name: name})
		case found:
			holds = append(holds, holdConsumer{name: name, committed: offset.CommittedNextOffset})
		}
	}
	return holds, nil
}

// holdPassed는 모든 보류 소비자가 lastOffset을 지나갔는지 본다(streams.md §3.1 조건 4, 조건 2와 같은 비교).
func holdPassed(holds []holdConsumer, lastOffset uint64) bool {
	for _, h := range holds {
		if h.committed <= lastOffset {
			return false
		}
	}
	return true
}

// holdLimitBytesLocked는 보류 크기 한도다(streams.md §3.4). 설정값이 없으면 보류 세그먼트가 놓이는 위치(performance: spill,
// durable: primary)의 바이트 한도 — 0이면 그 파일시스템 용량 — 의 50%다. 용량을 모르면 0(크기로 풀지 않는다, 시간 한도만).
func (w *StreamWriter) holdLimitBytesLocked() (int64, error) {
	if w.cfg.HoldMaxBytes > 0 {
		return w.cfg.HoldMaxBytes, nil
	}
	source := w.primarySpace
	if w.spillSpace != nil {
		source = w.spillSpace
	}
	_, capacity, err := source.usage()
	if err != nil {
		return 0, err
	}
	if capacity <= 0 {
		return 0, nil
	}
	return int64(float64(capacity) * DefaultHoldBytesRatio), nil
}

// normalDeleteLocked는 일반 삭제를 한다(streams.md §3.1 조건 1~4). 남은 후보를 오래된 순서 그대로 돌려준다.
//
// 조건 1~3을 만족한 세그먼트 가운데:
//   - 보류 소비자가 모두 지나갔으면 지운다.
//   - sealed된 지 hold_max_age가 지났으면 보류를 무시하고 지운다(보류 해제 경고, hold_max_age).
//   - 남은 것(보류 바이트)이 hold_max_bytes를 넘으면 가장 오래된 것부터 한도 아래가 될 때까지 지운다(hold_max_bytes).
//
// 삭제는 언제나 앞쪽 접두사다: 필수·보류 소비자 위치는 offset 순서이고, sealed 시각도 offset 순서라 조건 1~4를 만족하는
// 세그먼트는 앞쪽에 몰린다. 그래서 보류 해제도 오래된 것부터다.
func (w *StreamWriter) normalDeleteLocked(candidates []retentionCandidate, committed uint64, holds []holdConsumer, report *RetentionReport) ([]retentionCandidate, error) {
	now := w.cfg.Now()
	kept := candidates[:0:0]
	var held []retentionCandidate
	var heldBytes int64
	for _, c := range candidates {
		if !w.normalDeletable(c, committed, now) {
			kept = append(kept, c)
			continue
		}
		if !holdPassed(holds, c.summary.lastOffset()) {
			if now.Sub(time.UnixMicro(c.summary.sealedTimeUS)) < w.cfg.HoldMaxAge {
				held = append(held, c)
				heldBytes += segmentFileBytes(c)
				continue
			}
			if w.releaseHoldLocked(c, holds, holdReasonMaxAge) {
				report.HoldReleased = append(report.HoldReleased, c.summary.baseOffset)
			}
		}
		if err := w.normalDeleteOneLocked(c, report); err != nil {
			return candidates, err
		}
	}

	limit, err := w.holdLimitBytesLocked()
	if err != nil {
		return candidates, err
	}
	for limit > 0 && heldBytes > limit && len(held) > 0 {
		c := held[0]
		held = held[1:]
		heldBytes -= segmentFileBytes(c)
		if w.releaseHoldLocked(c, holds, holdReasonMaxBytes) {
			report.HoldReleased = append(report.HoldReleased, c.summary.baseOffset)
		}
		if err := w.normalDeleteOneLocked(c, report); err != nil {
			return candidates, err
		}
	}
	w.stats.holdBytes, w.stats.holdLimitBytes = heldBytes, limit
	report.HoldBytes, report.HoldLimitBytes = heldBytes, limit

	// 보류된 것이 남은 것보다 오래되었다(위 주석). 순서를 지켜 앞에 둔다 — spill·강제 삭제가 오래된 순서를 믿는다.
	return append(held, kept...), nil
}

func (w *StreamWriter) normalDeleteOneLocked(c retentionCandidate, report *RetentionReport) error {
	removed, err := w.deleteSegmentLocked(c)
	if err != nil {
		return err
	}
	report.Deleted = append(report.Deleted, c.summary.baseOffset)
	w.stats.segmentsDeleted++
	w.stats.deletedBytes += uint64(removed)
	return nil
}

// segmentFileBytes는 세그먼트의 .seg + .idx 바이트다(보류 바이트, streams.md §3.4). .idx를 못 읽으면 .seg만 센다.
func segmentFileBytes(c retentionCandidate) int64 {
	n := c.info.size
	if info, err := os.Stat(c.info.indexPath); err == nil {
		n += info.Size()
	}
	return n
}

// releaseHoldLocked는 c를 지우기 **전에** 아직 지나가지 않은 보류 소비자마다 보류 해제 경고를 남기고 지표를 센다
// (streams.md §3.4 보류 해제 경고). 해제한 소비자가 있으면 true다.
//
// 시각은 sealed 세그먼트 꼬리의 min/max_event_time_us다 — .idx 항목들의 최소·최대와 같은 값이다(꼬리가 블록 헤더를 모은다,
// segment-format.md §4.5). 지우면 알 수 없으므로 지우기 전에 남긴다.
func (w *StreamWriter) releaseHoldLocked(c retentionCandidate, holds []holdConsumer, reason string) bool {
	released := false
	for _, h := range holds {
		if h.committed > c.summary.lastOffset() {
			continue
		}
		released = true
		if w.stats.holdReleased == nil {
			w.stats.holdReleased = make(map[holdReleaseKey]uint64)
		}
		w.stats.holdReleased[holdReleaseKey{Consumer: h.name, Reason: reason}]++
		w.log.Warn("보류 소비자가 지나가지 않은 세그먼트를 지운다(보류 해제)",
			"consumer", h.name, "reason", reason,
			"offset_range_first", c.summary.baseOffset, "offset_range_last", c.summary.lastOffset(),
			"min_event_time_us", c.summary.minEventTimeUS, "max_event_time_us", c.summary.maxEventTimeUS,
			"committed_next_offset", h.committed)
	}
	return released
}
