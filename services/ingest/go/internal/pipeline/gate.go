package pipeline

import "sync"

// defaultBatchLines는 MaxQueuedRecords를 정하지 않았을 때 배치 하나를 몇 레코드로 볼지다(config batch_max_lines 기본값).
const defaultBatchLines = 512

// recordGate는 파싱을 마치고 append를 기다리는 레코드 수를 묶는다(spec/journal/expand.md §5 "역압은 레코드 수로").
//
// 왜 필요한가: append 큐(appendQ)는 배치 수로만 길이가 정해져 있다. 펼치기 모듈의 줄은 레코드 최대 64개가 되므로
// 카운터 로그만 보내는 송신자는 같은 큐 길이에 64배의 레코드(메모리·Journal 쓰기)를 쌓을 수 있다. 게이트가 레코드 수로
// 파싱 일꾼을 세우면 파싱 큐가 차고 Submit이 막혀 수신이 멈춘다 — 기존 역압 사슬을 레코드 기준으로 잇는다.
//
// 잡는 단위는 배치다(레코드마다 잠그지 않는다, AGENTS.md §5.6). 배치 하나가 상한보다 커도 비어 있을 때는 들여보낸다
// — 그러지 않으면 그 배치가 영원히 못 들어간다.
type recordGate struct {
	mu       sync.Mutex
	cond     *sync.Cond
	inflight int
	limit    int
}

func (g *recordGate) init(limit int) {
	g.limit = limit
	g.cond = sync.NewCond(&g.mu)
}

// tryAcquire는 기다리지 않고 n을 잡아 본다.
func (g *recordGate) tryAcquire(n int) bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.inflight > 0 && g.inflight+n > g.limit {
		return false
	}
	g.inflight += n
	return true
}

// acquire는 n을 잡을 수 있을 때까지 기다린다. append 고루틴이 Close까지 큐를 다 비우며 release하므로 반드시 깨어난다.
func (g *recordGate) acquire(n int) {
	g.mu.Lock()
	for g.inflight > 0 && g.inflight+n > g.limit {
		g.cond.Wait()
	}
	g.inflight += n
	g.mu.Unlock()
}

// release는 append가 끝난 배치의 n을 돌려준다.
func (g *recordGate) release(n int) {
	if n == 0 {
		return
	}
	g.mu.Lock()
	g.inflight -= n
	g.mu.Unlock()
	g.cond.Broadcast()
}
