package quarantine

import (
	"context"
	"errors"
	"fmt"
	"path/filepath"
	"time"

	"github.com/life-coding/clips/services/ingest/go/internal/unmatched"
)

// 재처리 상태 (ingest-config.yaml ReprocessState.state).
const (
	StateNone    = "none"
	StateRunning = "running"
	StateDone    = "done"
	StateFailed  = "failed"
)

// ErrBusy는 그 후보의 재처리가 이미 돌고 있다는 뜻이다(409 data.ingest.reprocess-busy).
var ErrBusy = errors.New("그 후보의 재처리가 이미 돌고 있다")

// ReprocessState는 후보 하나의 재처리 상태다. 메모리에만 둔다 — 재기동하면 none으로 돌아간다(남은 격리분은 다시 시킬 수 있다).
type ReprocessState struct {
	State          string
	Revision       uint64
	LinesTotal     int64
	LinesDone      int64
	LinesUnmatched int64
	StartedAt      time.Time
	FinishedAt     time.Time
	Error          string
}

// Reprocessor는 격리 원본 묶음을 다시 처리한다. 돌려준 unmatched는 entries 안에서 다시 읽어도 맞는 모듈이 없어 격리에 남길
// 줄의 번호다(lead 결정 2026-12-07: 격리에 남기고 lines_unmatched로 센다). 오류면 그 묶음의 어느 줄도 지우지 않는다.
type Reprocessor func(ctx context.Context, entries []Entry) (unmatched []int, err error)

// State는 후보의 재처리 상태다. 시작한 적 없으면 none.
func (s *Store) State(id unmatched.ID) ReprocessState {
	s.stateMu.Lock()
	defer s.stateMu.Unlock()
	if st := s.states[id]; st != nil {
		return *st
	}
	return ReprocessState{State: StateNone}
}

// StartReprocess는 후보 하나의 재처리를 시작한다(IC-R18). 시작했거나 할 것이 없으면 그때의 상태를 돌려준다.
//
// done이면 다시 하지 않고 그 상태를 그대로 돌려준다(후보당 한 번, ReprocessState). running이면 ErrBusy. failed면 남은 격리분부터
// 다시 한다. 재처리는 시작한 순간 있던 파일만 다룬다 — 세대를 올려 그 뒤 새로 오는 줄은 새 파일로 간다.
//
// run은 백그라운드 고루틴에서 돈다. ctx가 끝나면 멈추고 failed가 된다(남은 파일은 그대로).
func (s *Store) StartReprocess(ctx context.Context, id unmatched.ID, revision uint64, run Reprocessor) (ReprocessState, error) {
	s.stateMu.Lock()
	if st := s.states[id]; st != nil {
		switch st.State {
		case StateRunning:
			s.stateMu.Unlock()
			return *st, ErrBusy
		case StateDone:
			s.stateMu.Unlock()
			return *st, nil
		}
	}
	s.mu.Lock()
	var claimed []*fileInfo
	var total int64
	if cs := s.cands[id]; cs != nil {
		claimed = append(claimed, cs.files...)
		for _, f := range claimed {
			total += f.lines
		}
		cs.gen++ // 새 줄은 새 세대 파일로
	}
	now := time.Now().UTC()
	st := &ReprocessState{State: StateRunning, Revision: revision, LinesTotal: total, StartedAt: now}
	if len(claimed) == 0 {
		st.State, st.FinishedAt = StateDone, now
	} else {
		s.busy[id] = true
	}
	s.mu.Unlock()
	s.states[id] = st
	out := *st
	s.stateMu.Unlock()
	if st.State == StateDone {
		return out, nil
	}
	go s.reprocess(ctx, id, claimed, run)
	return out, nil
}

// reprocessBatch는 재처리기에 한 번에 넘기는 줄 수다. 파이프라인 배치 크기와 비슷하게 둔다.
const reprocessBatch = 512

func (s *Store) reprocess(ctx context.Context, id unmatched.ID, files []*fileInfo, run Reprocessor) {
	var err error
	defer func() {
		s.mu.Lock()
		delete(s.busy, id)
		if cs := s.cands[id]; cs != nil && len(cs.files) == 0 {
			delete(s.cands, id)
		}
		s.mu.Unlock()
		s.stateMu.Lock()
		st := s.states[id]
		st.FinishedAt = time.Now().UTC()
		if err != nil {
			st.State, st.Error = StateFailed, clipErr(err)
		} else {
			st.State = StateDone
		}
		s.stateMu.Unlock()
	}()
	dir := filepath.Join(s.cfg.Dir, id.String())
	for _, f := range files {
		if err = s.reprocessFile(ctx, id, dir, f, run); err != nil {
			s.log.Error("격리분 재처리가 멈췄다", "candidate", id.String(), "file", f.name, "err", err)
			return
		}
	}
}

// reprocessFile은 파일 하나를 다시 처리한다. 다 처리하면 맞지 않은 줄만 새 세대 파일에 되돌려 쓰고 원래 파일을 지운다.
// 중간에 실패하면 원래 파일을 그대로 둔다 — 이미 Journal에 쓴 줄은 다음 재처리에서 한 번 더 쓰인다(최소 1회).
func (s *Store) reprocessFile(ctx context.Context, id unmatched.ID, dir string, f *fileInfo, run Reprocessor) error {
	var entries []Entry
	if err := scanFile(filepath.Join(dir, f.name), func(e *Entry) bool {
		entries = append(entries, *e)
		return true
	}, true); err != nil {
		return err
	}
	var keep Batch
	for from := 0; from < len(entries); from += reprocessBatch {
		if err := ctx.Err(); err != nil {
			return err
		}
		part := entries[from:min(from+reprocessBatch, len(entries))]
		um, err := run(ctx, part)
		if err != nil {
			return err
		}
		for _, i := range um {
			if i < 0 || i >= len(part) {
				return fmt.Errorf("재처리기가 범위 밖 줄 번호 %d를 돌려줬다", i)
			}
			e := part[i]
			keep.Add(id, e.RecvUS, e.DeviceID, e.Listener, e.Addr, e.Raw)
		}
		done := int64(len(part) - len(um))
		s.reprocessed.Add(uint64(done))
		s.stateMu.Lock()
		st := s.states[id]
		st.LinesDone += done
		st.LinesUnmatched += int64(len(um))
		s.stateMu.Unlock()
	}
	// 맞지 않은 줄을 먼저 되돌려 쓰고 원래 파일을 지운다. 순서가 반대면 그사이 죽을 때 그 줄을 잃는다.
	if keep.Len() > 0 {
		s.writeKept(id, &keep)
	}
	s.deleteFiles([]victim{{id, f}}, false)
	return nil
}

// writeKept는 재처리에서 남긴 줄을 새 세대 파일에 쓴다. 쓰기 고루틴과 같은 파일을 쓰지 않게 그 세대를 따로 잡는다.
func (s *Store) writeKept(id unmatched.ID, b *Batch) {
	s.mu.Lock()
	cs := s.cands[id]
	if cs == nil {
		cs = &candState{}
		s.cands[id] = cs
	}
	gen := cs.gen
	cs.gen++ // 쓰기 고루틴은 다음 세대에 쓴다
	s.mu.Unlock()
	groups := map[int64][]int{}
	var hours []int64
	for i := range b.recs {
		h := hourOf(b.recs[i].recvUS)
		if _, ok := groups[h]; !ok {
			hours = append(hours, h)
		}
		groups[h] = append(groups[h], i)
	}
	for _, h := range hours {
		var chunk []byte
		var lines, oldest, newest int64
		for _, i := range groups[h] {
			r := b.recs[i]
			chunk = append(chunk, b.buf[r.start:r.end]...)
			lines++
			if oldest == 0 || r.recvUS < oldest {
				oldest = r.recvUS
			}
			newest = max(newest, r.recvUS)
		}
		if err := s.appendChunk(groupKey{id: id, hour: h}, chunk, lines, oldest, newest, int64(gen)); err != nil {
			s.dropped.Add(uint64(lines))
			s.log.Error("재처리에서 남긴 줄을 다시 쓰지 못했다", "candidate", id.String(), "lines", lines, "err", err)
		}
	}
}

func clipErr(err error) string {
	msg := err.Error()
	if len(msg) > 512 {
		msg = msg[:512]
	}
	return msg
}
