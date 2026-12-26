// 운영용 읽기 전용 조회와 offset 조정. journal-cli가 쓴다.
// 기준: spec/journal/segment-format.md §5.1, §9 · spec/journal/streams.md §3.3
//
// writer를 열지 않고 동작한다. 운영자가 돌고 있는 ingest를 멈추지 않고
// 상태를 보거나, 멈춘 뒤 offset을 되돌리기 위한 것이다.
package journal

import (
	"fmt"
	"time"

	"github.com/life-coding/clips/journal/go/format"
)

// EarliestOffset은 현존하는 가장 오래된 레코드 offset이다.
//
// 세그먼트가 없으면 head의 next_offset을 돌려준다(아직 아무것도 없으므로
// 가장 오래된 것과 가장 새것이 같다).
func EarliestOffset(cfg Config) (uint64, error) {
	cfg, err := cfg.prepared()
	if err != nil {
		return 0, err
	}
	lay := newLayout(cfg)
	segments, err := lay.listSegments()
	if err != nil {
		return 0, err
	}
	if len(segments) == 0 {
		head, _, err := (offsetStore{lay: lay}).readHead()
		if err != nil {
			return 0, err
		}
		return head.NextOffset, nil
	}
	return segments[0].baseOffset, nil
}

// LatestOffset은 writer가 공개한 next_offset이다(배타적 경계).
func LatestOffset(cfg Config) (uint64, error) {
	cfg, err := cfg.prepared()
	if err != nil {
		return 0, err
	}
	head, _, err := (offsetStore{lay: newLayout(cfg)}).readHead()
	if err != nil {
		return 0, err
	}
	return head.NextOffset, nil
}

// ResolveOffsetForTime은 event_time_us가 timeUS 이후인 레코드가 나올 수 있는
// 첫 블록의 첫 offset을 돌려준다 (segment-format.md §5.1 시간으로 찾기).
//
// **정확한 위치가 아니다.** 레코드가 시간순이라고 가정할 수 없으므로
// (장비 시계 오차, 늦게 도착한 로그) min/max가 겹치는 블록을 모두 포함하도록
// 넉넉한 쪽으로 돌려준다. 최종 판정은 읽은 레코드의 event_time_us로 호출자가 한다.
//
// timeUS보다 새로운 레코드가 없으면 head의 next_offset을 돌려준다.
func ResolveOffsetForTime(cfg Config, timeUS int64) (uint64, error) {
	cfg, err := cfg.prepared()
	if err != nil {
		return 0, err
	}
	lay := newLayout(cfg)
	segments, err := lay.listSegments()
	if err != nil {
		return 0, err
	}
	for _, info := range segments {
		index, idxErr := readIndex(info.indexPath, info.baseOffset)
		if idxErr != nil {
			// 색인이 없다. 이 세그먼트는 시간으로 좁힐 수 없으므로 처음부터 읽게 한다.
			// 넉넉한 쪽으로 틀리는 편이 안전하다(놓치는 것보다 더 읽는 것이 낫다).
			return info.baseOffset, nil
		}
		block := index.findBlockForTime(timeUS)
		if block < len(index.entries) {
			return index.entries[block].FirstOffset, nil
		}
	}
	head, _, err := (offsetStore{lay: lay}).readHead()
	if err != nil {
		return 0, err
	}
	return head.NextOffset, nil
}

// ReadConsumerOffset은 소비자 offset 파일을 읽는다.
// 파일이 없으면 두 번째 반환값이 false다.
func ReadConsumerOffset(cfg Config, consumer string) (format.ConsumerOffset, bool, error) {
	cfg, err := cfg.prepared()
	if err != nil {
		return format.ConsumerOffset{}, false, err
	}
	return (offsetStore{lay: newLayout(cfg)}).readConsumer(consumer)
}

// SetConsumerOffset은 소비자 offset을 지정한 위치로 바꾼다.
//
// **운영자용이다.** 돌고 있는 소비자가 있으면 그 소비자가 다음 커밋에서 자기
// 위치로 덮어쓴다 — 소비자를 멈춘 뒤에 쓴다 (streams.md §2: 같은 이름으로 둘
// 이상 돌릴 수 없다).
//
// 범위를 벗어난 offset은 거절한다. 되돌릴 수 있는 범위는 현존하는 세그먼트까지다
// (streams.md §3.3). head보다 큰 값도 거절한다 — 아직 없는 레코드를 가리키면
// 그 소비자는 영원히 기다린다.
func SetConsumerOffset(cfg Config, consumer string, offset uint64) error {
	cfg, err := cfg.prepared()
	if err != nil {
		return err
	}
	if err = format.ValidateConsumerName(consumer); err != nil {
		return err
	}
	earliest, err := EarliestOffset(cfg)
	if err != nil {
		return err
	}
	latest, err := LatestOffset(cfg)
	if err != nil {
		return err
	}
	if offset < earliest {
		return fmt.Errorf("%w: offset %d < 가장 오래된 offset %d", ErrOffsetOutOfRange, offset, earliest)
	}
	if offset > latest {
		return fmt.Errorf("journal: offset %d이 head의 next_offset %d보다 크다", offset, latest)
	}

	store := offsetStore{lay: newLayout(cfg)}
	// 기존 last_event_time_us는 더 이상 맞지 않으므로 0으로 둔다("모르면 0",
	// segment-format.md §9). 다음 커밋에서 소비자가 채운다.
	value := format.ConsumerOffset{
		CommittedNextOffset: offset,
		CommitTimeUS:        cfg.Now().UnixMicro(),
		LastEventTimeUS:     0,
	}
	if err := store.writeConsumer(consumer, value); err != nil {
		return err
	}
	// performance 모드면 사본도 맞춘다(segment-format.md §9.1). 그러지 않으면 전원 장애 뒤 운영자가 고치기 전 위치로 돌아간다.
	if err := store.ensureConsumerCopyDir(); err != nil {
		return err
	}
	return store.writeConsumerCopy(consumer, value)
}

// DeleteConsumerOffset은 소비자의 offset 파일과 performance 모드의 사본을 둘 다 지운다(segment-format.md §9 파일 지우기).
//
// 지운 전송 규칙처럼 소비자를 없앨 때 쓴다. 원본만 지우면 전원 장애 뒤 writer가 사본에서 그 소비자를 되살려(§9.2) 보류
// 소비자로 다시 잡힌다(streams.md §3.4). 돌고 있는 reader가 있으면 다음 커밋이 다시 만든다 — 소비자를 멈춘 뒤에 부른다.
// 파일이 없으면 오류가 아니다.
func DeleteConsumerOffset(cfg Config, consumer string) error {
	cfg, err := cfg.prepared()
	if err != nil {
		return err
	}
	return (offsetStore{lay: newLayout(cfg)}).deleteConsumer(consumer)
}

// SegmentView는 journal-cli ls가 보여주는 세그먼트 하나의 상태다.
type SegmentView struct {
	BaseOffset uint64
	// Location은 "primary"(tmpfs) 또는 "spill"(디스크)이다.
	Location  string
	Path      string
	FileBytes int64
	// DataBytes는 실제로 쓴 블록 영역의 크기다. 사전 할당분을 뺀 값이다.
	DataBytes  int64
	Sealed     bool
	Blocks     uint32
	NextOffset uint64
	// MinEventTimeUS·MaxEventTimeUS는 세그먼트가 담은 event_time 범위다.
	MinEventTimeUS int64
	MaxEventTimeUS int64
	Compression    string
	// IndexEntries는 .idx가 아는 블록 수다. Blocks와 다르면 색인이 뒤처진 것이다.
	IndexEntries int
	// Note는 꼬리를 못 읽는 등 사람이 알아야 할 사정이다. 없으면 빈 문자열이다.
	Note string
}

// ListSegments는 현존하는 세그먼트를 오래된 것부터 돌려준다.
//
// 전체 스캔을 하지 않는다. .idx와 꼬리만 읽으므로 256MiB 세그먼트가 많아도 빠르다.
// 꼬리를 못 읽는 세그먼트는 Sealed=false에 Note를 채워 돌려준다 — 조용히
// 빠뜨리지 않는다.
func ListSegments(cfg Config) ([]SegmentView, error) {
	cfg, err := cfg.prepared()
	if err != nil {
		return nil, err
	}
	lay := newLayout(cfg)
	segments, err := lay.listSegments()
	if err != nil {
		return nil, err
	}

	views := make([]SegmentView, 0, len(segments))
	for _, info := range segments {
		view := SegmentView{
			BaseOffset: info.baseOffset,
			Location:   info.loc.String(),
			Path:       info.path,
			FileBytes:  info.size,
			NextOffset: info.baseOffset,
		}
		index, ierr := readIndex(info.indexPath, info.baseOffset)
		if ierr != nil {
			view.Note = fmt.Sprintf("색인을 읽을 수 없다: %v", ierr)
			views = append(views, view)
			continue
		}
		view.IndexEntries = len(index.entries)
		view.NextOffset = index.nextOffset()

		if summary, ok := summaryFromIndex(info, index, cfg.WriteAlignBytes); ok {
			view.Sealed = true
			view.Blocks = uint32(len(index.entries))
			view.DataBytes = summary.dataEnd - format.SegmentHeaderLen
			view.NextOffset = summary.nextOffset
			view.MinEventTimeUS = summary.minEventTimeUS
			view.MaxEventTimeUS = summary.maxEventTimeUS
		} else {
			view.Blocks = uint32(len(index.entries))
			view.DataBytes = index.dataEnd(cfg.WriteAlignBytes) - format.SegmentHeaderLen
			if len(index.entries) > 0 {
				view.MinEventTimeUS = index.entries[0].MinEventTimeUS
				view.MaxEventTimeUS = index.entries[0].MaxEventTimeUS
				for _, entry := range index.entries {
					if entry.MinEventTimeUS < view.MinEventTimeUS {
						view.MinEventTimeUS = entry.MinEventTimeUS
					}
					if entry.MaxEventTimeUS > view.MaxEventTimeUS {
						view.MaxEventTimeUS = entry.MaxEventTimeUS
					}
				}
			}
		}

		// 압축 기본값은 세그먼트 헤더에 있다. 블록마다 다를 수 있으므로
		// "이 세그먼트를 쓴 writer의 설정"으로만 읽어야 한다.
		if header, herr := readSegmentHeader(info.path); herr == nil {
			view.Compression = header.CompressionDefault.String()
		}
		views = append(views, view)
	}
	return views, nil
}

// readSegmentHeader는 세그먼트 헤더만 읽는다.
func readSegmentHeader(path string) (format.SegmentHeader, error) {
	file, err := openForRead(path)
	if err != nil {
		return format.SegmentHeader{}, err
	}
	// 검사용으로 읽기 전용으로 열었다. 쓴 것이 없으므로 Close가 늦게 알려줄
	// 오류가 없다. 읽기 오류는 아래에서 그대로 올린다.
	defer file.Close() //nolint:errcheck // 읽기 전용 핸들. 내보낼 버퍼가 없어 Close가 알려줄 오류가 없다

	var buf [format.SegmentHeaderLen]byte
	if _, err := readFullAt(file, buf[:], 0); err != nil {
		return format.SegmentHeader{}, fmt.Errorf("세그먼트 %s 헤더 읽기 실패: %w", path, err)
	}
	var header format.SegmentHeader
	if err := header.Unmarshal(buf[:]); err != nil {
		return format.SegmentHeader{}, fmt.Errorf("세그먼트 %s 헤더 해석 실패: %w", path, err)
	}
	return header, nil
}

// VerifyReport는 journal-cli verify의 결과다.
type VerifyReport struct {
	Segments []SegmentVerifyResult
	// OK는 손상이 하나도 없었는지다.
	OK bool
}

// SegmentVerifyResult는 세그먼트 하나의 검사 결과다.
type SegmentVerifyResult struct {
	BaseOffset uint64
	Path       string
	Location   string
	Blocks     uint32
	Records    uint64
	Sealed     bool
	ValidEnd   int64
	// EndReason은 블록 영역이 끝난 이유다: block, sealed, zero, corrupt.
	EndReason string
	// Corrupt가 true면 ValidEnd 뒤를 버려야 한다.
	Corrupt       bool
	CorruptReason string
	CorruptPos    int64
	// DiscardedRecordsAtLeast는 손상 지점 뒤에서 세어 낸 레코드 수의 **최소값**이다.
	DiscardedRecordsAtLeast uint64
	DiscardedBytes          int64
}

// Verify는 모든 세그먼트의 블록 CRC와 레코드 CRC를 검사한다
// (C1 산출물 §3 verify: 블록·레코드 CRC 검사, 꼬리 손상 보고).
//
// 전체를 읽으므로 느리다. 운영 중에 돌리면 I/O를 쓴다.
func Verify(cfg Config) (VerifyReport, error) {
	cfg, err := cfg.prepared()
	if err != nil {
		return VerifyReport{}, err
	}
	lay := newLayout(cfg)
	segments, err := lay.listSegments()
	if err != nil {
		return VerifyReport{}, err
	}
	opts := scanOptions{
		maxRecordBytes:  cfg.MaxRecordBytes,
		verifyFraming:   true,
		verifyRecordCRC: true,
	}

	report := VerifyReport{OK: true, Segments: make([]SegmentVerifyResult, 0, len(segments))}
	for _, info := range segments {
		file, err := openForRead(info.path)
		if err != nil {
			return report, err
		}
		// 세그먼트마다 닫는다. 전부 열어 두면 fd가 모자랄 수 있다.
		// 읽기 전용이므로 Close 오류는 검사 결과를 바꾸지 않는다.
		scan, serr := scanSegment(file, info.path, info.baseOffset, opts)
		_ = file.Close() //nolint:errcheck // 읽기 전용 핸들. 내보낼 버퍼가 없어 Close가 알려줄 오류가 없다
		if serr != nil {
			return report, serr
		}

		var records uint64
		for _, entry := range scan.entries {
			records += uint64(entry.RecordCount)
		}
		result := SegmentVerifyResult{
			BaseOffset:              info.baseOffset,
			Path:                    info.path,
			Location:                info.loc.String(),
			Blocks:                  scan.blockCount,
			Records:                 records,
			Sealed:                  scan.sealed,
			ValidEnd:                scan.validEnd,
			EndReason:               scan.endMarker.String(),
			Corrupt:                 scan.corrupt,
			CorruptReason:           scan.corruptReason,
			CorruptPos:              scan.corruptPos,
			DiscardedRecordsAtLeast: scan.discardedRecords,
			DiscardedBytes:          scan.discardedBytes,
		}
		if scan.corrupt {
			report.OK = false
		}
		report.Segments = append(report.Segments, result)
	}
	return report, nil
}

// StreamStats는 스트림 하나의 상태다. 필드 이름은
// spec/openapi/ops-metrics.yaml의 JournalStream과 1:1로 맞춘다.
type StreamStats struct {
	Stream         string
	HeadNextOffset uint64
	EarliestOffset uint64
	Segments       int
	BytesUsed      int64
	// PrimaryUsedBytes·PrimaryCapacityBytes는 tmpfs 사용량이다
	// (io.tmpfs_used_bytes, io.tmpfs_used_ratio의 원천).
	PrimaryUsedBytes     int64
	PrimaryCapacityBytes int64
	SpillUsedBytes       int64
	SpillCapacityBytes   int64
	SpillSegments        int
}

// ConsumerLag는 소비자 하나의 적체다. 필드 이름은 ops-metrics.yaml의
// ConsumerLag와 1:1로 맞춘다.
type ConsumerLag struct {
	Stream              string
	Consumer            string
	Required            bool
	CommittedNextOffset uint64
	HeadNextOffset      uint64
	LagRecords          uint64
	// LagSeconds는 마지막으로 커밋한 레코드의 event_time과 지금의 차이(초)다.
	// last_event_time_us가 0(모름)이면 nil이다 — 0초와 "모름"은 다르다.
	LagSeconds *float64
	// OutOfRange가 true면 이 소비자는 강제 삭제에 추월당했다(유실).
	OutOfRange bool
}

// Stat은 스트림 상태와 소비자별 적체를 돌려준다 (journal-cli stat).
//
// 읽기 전용이다. 돌고 있는 writer를 방해하지 않는다.
func Stat(cfg Config) (StreamStats, []ConsumerLag, error) {
	cfg, err := cfg.prepared()
	if err != nil {
		return StreamStats{}, nil, err
	}
	lay := newLayout(cfg)
	store := offsetStore{lay: lay}

	head, _, err := store.readHead()
	if err != nil {
		return StreamStats{}, nil, err
	}
	segments, err := lay.listSegments()
	if err != nil {
		return StreamStats{}, nil, err
	}

	stats := StreamStats{
		Stream:         cfg.Stream,
		HeadNextOffset: head.NextOffset,
		EarliestOffset: head.NextOffset,
		Segments:       len(segments),
	}
	if len(segments) > 0 {
		stats.EarliestOffset = segments[0].baseOffset
	}
	for _, info := range segments {
		stats.BytesUsed += info.size
		if info.loc == locationSpill {
			stats.SpillSegments++
		}
	}

	primary := newSpaceSource(cfg.PrimaryMaxBytes, lay.primaryDir)
	stats.PrimaryUsedBytes, stats.PrimaryCapacityBytes, err = primary.usage()
	if err != nil {
		return stats, nil, err
	}
	if lay.spillDir != "" {
		spill := newSpaceSource(cfg.SpillMaxBytes, lay.spillDir)
		stats.SpillUsedBytes, stats.SpillCapacityBytes, err = spill.usage()
		if err != nil {
			return stats, nil, err
		}
	}

	required := make(map[string]bool, len(cfg.RequiredConsumers))
	for _, name := range cfg.RequiredConsumers {
		required[name] = true
	}
	// offset 파일이 아직 없는 필수 소비자도 보여준다. 안 보이면 "설정은 했는데
	// 안 돌고 있다"를 알 수 없다.
	names, err := store.listConsumers()
	if err != nil {
		return stats, nil, err
	}
	seen := make(map[string]bool, len(names))
	for _, name := range names {
		seen[name] = true
	}
	for _, name := range cfg.RequiredConsumers {
		if !seen[name] {
			names = append(names, name)
		}
	}

	now := cfg.Now().UnixMicro()
	lags := make([]ConsumerLag, 0, len(names))
	for _, name := range names {
		lag := ConsumerLag{
			Stream:         cfg.Stream,
			Consumer:       name,
			Required:       required[name],
			HeadNextOffset: head.NextOffset,
		}
		offset, found, err := store.readConsumer(name)
		if err != nil {
			// 깨진 offset 파일을 숨기지 않는다. 커밋 위치를 모르는 상태로 보인다.
			lag.LagRecords = head.NextOffset
			lags = append(lags, lag)
			continue
		}
		if found {
			lag.CommittedNextOffset = offset.CommittedNextOffset
			if head.NextOffset > offset.CommittedNextOffset {
				lag.LagRecords = head.NextOffset - offset.CommittedNextOffset
			}
			lag.OutOfRange = offset.CommittedNextOffset < stats.EarliestOffset
			if offset.LastEventTimeUS > 0 {
				seconds := float64(now-offset.LastEventTimeUS) / float64(time.Second/time.Microsecond)
				if seconds < 0 {
					seconds = 0
				}
				lag.LagSeconds = &seconds
			}
		} else {
			lag.LagRecords = head.NextOffset
		}
		lags = append(lags, lag)
	}
	return stats, lags, nil
}
