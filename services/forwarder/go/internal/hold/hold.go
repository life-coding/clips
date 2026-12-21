// Package hold는 전송 규칙 소비자(forward-<id>)의 보류 한도 사용률(hold_ratio)을 Journal 디스크 상태에서 잰다.
//
// 기준: spec/journal/streams.md §3.4(보류 소비자·시간·크기 한도), forwarding.md §4.5·§4.12(hold_ratio = 시간·크기 중 큰 쪽, FW-D1),
// spec/openapi/ops-metrics.yaml ForwardRuleMetrics.hold_ratio.
//
// 왜 forwarder가 직접 재나: 보류 바이트(journal.WriterMetrics.HoldBytes)는 writer(ingest 프로세스) 메모리에만 있고 스트림 전체 값이다.
// forwarder는 다른 프로세스이고 규칙(소비자)마다 값이 필요하다. 그래서 writer와 같은 한도 규칙을 Journal의 읽기 전용 API
// (ListSegments·Stat·ReadConsumerOffset)와 세그먼트 꼬리(segment-format.md §4.5 sealed_time_us)로 다시 계산한다.
package hold

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sync"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/journal/go/format"
)

// snapshotTTL은 스트림 상태(세그먼트 목록·한도)를 다시 읽는 간격이다. 지표 수집(5초 주기)이 규칙마다 HoldRatio를 부르므로,
// 한 번 수집하는 동안 규칙 64개가 세그먼트 목록을 64번 읽지 않게 묶는다. 수집 주기보다 짧아 값이 한 주기 넘게 낡지 않는다.
const snapshotTTL = 2 * time.Second

// Source는 rule.HoldSource를 Journal 값으로 구현한다.
//
// 값의 뜻(소비자 c 하나에 대해):
//   - 크기 = c가 아직 지나가지 않은 sealed 세그먼트(.seg + .idx) 바이트 합 ÷ 보류 크기 한도
//   - 시간 = c가 아직 지나가지 않은 가장 오래된 sealed 세그먼트의 sealed 뒤 경과 ÷ hold_max_age
//   - hold_ratio = 둘 중 큰 쪽, 1에서 자른다(1 = 한도에 닿아 가장 오래된 보류분부터 지워진다)
//
// writer의 보류 바이트는 조건 1~3(store가 지나감·min_retention 등)을 채운 세그먼트만 세는데 여기서는 그 조건을 보지 않는다 —
// 그래서 **상한**(조금 크게 나올 수 있다)이다. store가 뒤처진 드문 때에만 차이가 나고, 그때 알람이 일찍 울리는 쪽이라 안전하다.
// 크기 한도는 스트림 전체 보류 바이트에 걸리고 전체 보류 바이트는 가장 뒤처진 보류 소비자가 정하므로, 소비자별 "안 지나간 바이트
// ÷ 한도"가 그 소비자의 잃을 위험을 그대로 보인다.
//
// 동시성: 여러 고루틴에서 불러도 안전하다(mu).
type Source struct {
	config func(stream string) (journal.Config, error)
	now    func() time.Time

	mu      sync.Mutex
	streams map[string]*streamState
}

// streamState는 스트림 하나의 읽어 둔 상태다.
type streamState struct {
	at         time.Time
	cfg        journal.Config
	segments   []segment // sealed만, 오래된 순서
	limitBytes int64     // 0이면 크기 한도를 모른다(시간 한도만)
	maxAge     time.Duration
	err        error
}

type segment struct {
	path       string
	baseOffset uint64
	nextOffset uint64
	dataBytes  int64
	bytes      int64 // .seg + .idx
	sealedUS   int64 // 0이면 아직 안 읽었다, -1이면 못 읽는다
}

// New는 Source를 만든다. config는 스트림의 Journal 설정을 준다(규칙 러너와 같은 것).
func New(config func(stream string) (journal.Config, error)) *Source {
	return &Source{config: config, now: time.Now, streams: map[string]*streamState{}}
}

// HoldRatio는 소비자의 보류 한도 사용률이다. 소비자의 offset 파일이 없거나 Journal을 읽지 못하면 (0, false) — 화면은 null(모름).
func (s *Source) HoldRatio(stream, consumer string) (float64, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.state(stream)
	if st.err != nil {
		return 0, false
	}
	off, found, err := journal.ReadConsumerOffset(st.cfg, consumer)
	if err != nil || !found {
		return 0, false
	}
	committed := off.CommittedNextOffset
	var heldBytes int64
	oldest := -1
	for i := range st.segments {
		// streams.md §3.1 조건 2와 같은 비교: 소비자가 세그먼트 마지막 레코드를 지나갔으면(committed > last) 보류하지 않는다.
		if committed >= st.segments[i].nextOffset {
			continue
		}
		heldBytes += st.segments[i].bytes
		if oldest < 0 {
			oldest = i
		}
	}
	ratio, known := 0.0, false
	if st.limitBytes > 0 {
		ratio, known = float64(heldBytes)/float64(st.limitBytes), true
	}
	if oldest >= 0 && st.maxAge > 0 {
		if sealed := st.sealedTimeUS(oldest); sealed > 0 {
			age := s.now().Sub(time.UnixMicro(sealed))
			ratio, known = max(ratio, age.Seconds()/st.maxAge.Seconds()), true
		}
	} else if st.maxAge > 0 {
		known = true // 붙잡은 sealed 세그먼트가 없다: 시간 쪽은 0이다
	}
	if !known {
		return 0, false
	}
	return min(max(ratio, 0), 1), true
}

// state는 스트림 상태를 돌려준다. snapshotTTL이 지났으면 다시 읽는다. mu를 잡고 부른다.
func (s *Source) state(stream string) *streamState {
	now := s.now()
	if st, ok := s.streams[stream]; ok && now.Sub(st.at) < snapshotTTL {
		return st
	}
	st := &streamState{at: now}
	st.err = st.load(s.config, stream)
	s.streams[stream] = st
	return st
}

func (st *streamState) load(config func(string) (journal.Config, error), stream string) error {
	cfg, err := config(stream)
	if err != nil {
		return err
	}
	st.cfg = cfg
	st.maxAge = cfg.HoldMaxAge
	if st.maxAge == 0 {
		st.maxAge = journal.DefaultHoldMaxAge
	}
	stats, _, err := journal.Stat(cfg)
	if err != nil {
		return err
	}
	st.limitBytes = limitBytes(cfg, stats)
	views, err := journal.ListSegments(cfg)
	if err != nil {
		return err
	}
	for _, v := range views {
		if !v.Sealed {
			continue // 쓰는 중인 세그먼트는 지울 후보가 아니다(streams.md §3.1 조건 1)
		}
		seg := segment{path: v.Path, baseOffset: v.BaseOffset, nextOffset: v.NextOffset, dataBytes: v.DataBytes, bytes: v.FileBytes}
		// 보류 바이트는 .seg + .idx다(streams.md §3.4). .idx를 못 읽으면 .seg만 센다(writer와 같다).
		if info, err := os.Stat(filepath.Join(filepath.Dir(v.Path), format.IndexFileName(v.BaseOffset))); err == nil {
			seg.bytes += info.Size()
		}
		st.segments = append(st.segments, seg)
	}
	return nil
}

// limitBytes는 보류 크기 한도다(streams.md §3.4, journal hold.go holdLimitBytesLocked와 같은 규칙): 설정값, 없으면 보류
// 세그먼트가 놓이는 위치(performance: spill, durable: primary)의 바이트 한도(0이면 파일시스템 용량)의 50%. 모르면 0.
func limitBytes(cfg journal.Config, stats journal.StreamStats) int64 {
	if cfg.HoldMaxBytes > 0 {
		return cfg.HoldMaxBytes
	}
	capacity := stats.PrimaryCapacityBytes
	if cfg.Mode != journal.ModeDurable { // 빈 Mode는 performance다(journal Config 기본값)
		capacity = stats.SpillCapacityBytes
	}
	if capacity <= 0 {
		return 0
	}
	return int64(float64(capacity) * journal.DefaultHoldBytesRatio)
}

// sealedTimeUS는 세그먼트 i의 sealed_time_us다(꼬리, segment-format.md §4.5). 처음 물을 때 한 번 읽어 둔다. 못 읽으면 0.
func (st *streamState) sealedTimeUS(i int) int64 {
	seg := &st.segments[i]
	if seg.sealedUS == 0 {
		us, err := readSealedTimeUS(seg.path, int64(format.SegmentHeaderLen)+seg.dataBytes)
		if err != nil || us <= 0 {
			seg.sealedUS = -1
		} else {
			seg.sealedUS = us
		}
	}
	return max(seg.sealedUS, 0)
}

// errFooterMismatch는 꼬리 자리에서 읽은 것이 그 세그먼트의 꼬리가 아니라는 뜻이다(사이에 spill·삭제됐다).
var errFooterMismatch = errors.New("세그먼트 꼬리가 맞지 않다")

// readSealedTimeUS는 dataEnd에 있는 꼬리를 읽어 sealed_time_us를 돌려준다. path는 journal.ListSegments가 준 경로다
// (세그먼트 파일명은 숫자로 생성·검증된다 — 외부 입력이 아니다).
func readSealedTimeUS(path string, dataEnd int64) (int64, error) {
	file, err := os.Open(path) //nolint:gosec // journal.ListSegments가 만든 경로다(외부 입력이 아니다)
	if err != nil {
		return 0, err
	}
	// 읽기 전용 핸들이다. 쓴 것이 없어 Close가 알려줄 오류가 없다.
	defer file.Close() //nolint:errcheck // 읽기 전용 핸들
	var buf [format.SegmentFooterLen]byte
	if _, err := file.ReadAt(buf[:], dataEnd); err != nil {
		return 0, fmt.Errorf("세그먼트 꼬리 읽기: %w", err) // 꼬리 전체를 못 읽으면(io.EOF 포함) 모른다
	}
	var footer format.SegmentFooter
	if err := footer.Unmarshal(buf[:]); err != nil {
		return 0, fmt.Errorf("세그먼트 꼬리 읽기: %w", err)
	}
	if footer.DataEnd != uint64(dataEnd) { //nolint:gosec // dataEnd는 음수가 아니다(헤더 길이 + 0 이상)
		return 0, errFooterMismatch
	}
	return footer.SealedTimeUS, nil
}
