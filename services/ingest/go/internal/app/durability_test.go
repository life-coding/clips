package app

import (
	"bytes"
	"net"
	"path/filepath"
	"testing"
)

// TestGracefulStopDrainsSocketBuffers는 ST-K3(정상 종료 유실 0)이다: 송신자가 다 보낸 뒤(커널이 받은 뒤) 바로 정상 종료해도,
// 커널 수신 버퍼에 남아 있던 TCP·UDP 메시지가 모두 Journal에 들어가야 한다. C8 측정에서는 정상 종료 때 TCP 약 400건이 빠졌다
// (docs/poc/journal-mode-compare.md §4.1) — 닫을 때 연결 읽기를 바로 끊어 커널 버퍼를 버렸기 때문이다.
//
// 파싱 일꾼 하나·큐 하나로 줄여 종료 순간에 TCP 연결 고루틴이 역압으로 막혀 있게 한다(커널 버퍼에 데이터가 남는다).
func TestGracefulStopDrainsSocketBuffers(t *testing.T) {
	a := startApp(t, map[string]string{"data.ingest.parse_workers": "1", "data.ingest.queue_batches": "1"}, "")
	const tcpLines = 20000
	// UDP는 역압이 없어 수신 버퍼(리눅스 기본 rmem_max 약 208 KiB로 깎일 수 있다)를 넘기면 커널이 버린다. 그 안에 들어가는 수만 보낸다.
	const udpDatagrams = 300

	tcp, err := net.Dial("tcp", a.addr("ddos-tcp"))
	if err != nil {
		t.Fatal(err)
	}
	dpx := goldenLine(t, "dpxIps")
	var stream bytes.Buffer
	for range tcpLines {
		stream.Write(dpx)
		stream.WriteByte('\n')
	}
	// Write는 커널 버퍼(송신·수신)에 다 들어가야 돌아온다. 연결은 열어 둔다 — EOF로 끝내면 비우기 없이도 다 읽힌다.
	writeDone := make(chan error, 1)
	go func() { _, werr := tcp.Write(stream.Bytes()); writeDone <- werr }()

	udp, err := net.Dial("udp", a.addr("ngfw-udp"))
	if err != nil {
		t.Fatal(err)
	}
	xtg := append(goldenLine(t, "traffic_allow"), '\n')
	for range udpDatagrams {
		if _, werr := udp.Write(xtg); werr != nil {
			t.Fatal(werr)
		}
	}
	// TCP 송신이 끝나기를 기다린다. 받는 쪽이 읽어야 끝나므로 파이프라인이 도는 한 반드시 끝난다(상한: 테스트 시간 제한).
	if werr := <-writeDone; werr != nil {
		t.Fatal(werr)
	}

	recs := a.stopAndRead()
	_ = tcp.Close()
	_ = udp.Close()
	got := countBy(recs)
	if got[3020] != tcpLines || got[2101] != udpDatagrams {
		t.Fatalf("정상 종료 뒤 Journal: TCP %d/%d, UDP %d/%d — 소켓 버퍼에 남은 것을 버렸다",
			got[3020], tcpLines, got[2101], udpDatagrams)
	}
}

// TestStartsWhileStoreDown은 ST-K4의 기동 쪽이다: ClickHouse가 아직 안 떴어도(전원 복구 뒤 DB가 늦게 뜨는 경우) ingest는 떠서
// 수신·Journal을 계속하고, 저장 소비자는 스키마 적용부터 다시 시도한다. 예전에는 create_ddl이 있으면 기동이 실패했다.
func TestStartsWhileStoreDown(t *testing.T) {
	// 닫힌 포트: 연결이 바로 거절된다.
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	down := "http://" + ln.Addr().String()
	_ = ln.Close()
	a := startApp(t, map[string]string{
		"data.store.clickhouse.url":        down,
		"data.store.clickhouse.database":   "clips_d",
		"data.store.clickhouse.create_ddl": filepath.Join(repoRoot(t), "schema", "ddl", "clickhouse", "create.sql"),
		"data.store.clickhouse.timeout":    "1s",
	}, "")
	tcp, err := net.Dial("tcp", a.addr("ddos-tcp"))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := tcp.Write(append(goldenLine(t, "dpxIps"), '\n')); err != nil {
		t.Fatal(err)
	}
	_ = tcp.Close()
	waitFor(t, "Journal 기록", func() bool { return a.Registry().Append.Events.Load() >= 1 })
	// 감독의 첫 재시도 기다림은 1초다(storesup.DefaultRestartBackoffInitial).
	waitFor(t, "저장 소비자 재시도", func() bool { return a.StoreRestarts() >= 1 })
	if m, ok := a.StoreMetrics(); ok {
		t.Fatalf("스키마를 적용하지 못했는데 런너가 떴다: %+v", m)
	}
}
