# forwarder (Go) — 최소판 (작업 K1)

Journal을 읽어 전송 규칙대로 외부(SIEM 등)에 로그를 보낸다. 명세: [docs/spec/forwarding.md](../../../docs/spec/forwarding.md) 확정 v1,
계약: [spec/openapi/forwarding.yaml](../../../spec/openapi/forwarding.yaml)(내부 API), [ops-metrics.yaml](../../../spec/openapi/ops-metrics.yaml) `ForwarderMetrics`.

```
server ─(GET /internal/forwarding/snapshot long-poll)─▶ forwarder ─(POST …/applied)─▶ server
Journal(received) ─▶ 규칙마다 소비자 forward-<rule_id> ─▶ 범위(IR) ─▶ 형식 ─▶ UDP·TCP·TLS ─▶ 대상
```

## 실행

```bash
go build -o bin/forwarder ./services/forwarder/go/cmd/forwarder
bin/forwarder -config services/forwarder/go/forwarder.example.json
```

| 설정 키 | 기본값 | 뜻 |
|---|---|---|
| `data.forwarding.server_url` | (없음) | server 내부 포트. 비면 로컬 스냅샷만 쓴다 |
| `data.forwarding.metrics_addr` | `127.0.0.1:9401` | 내부 API(지표·미리 보기·테스트). **루프백만** 받는다 |
| `data.forwarding.config.dir` | Journal 옆 `forwarder-config` | 마지막 스냅샷(0600, 클라이언트 키 포함) |
| `data.forwarding.config.wait` | `30s` | long-poll 대기(0~60s) |
| `data.forwarding.config.max_snapshot_bytes` | 16 MiB | 스냅샷 본문 상한 |
| `data.forwarding.instance` | (없음) | 같은 역할 여럿일 때 구분 |
| `data.journal.*` | – | ingest와 같은 Journal 위치(journal.LoadConfig) |

설정을 모르면(server·로컬 스냅샷 둘 다 없음) **아무것도 보내지 않는다**(§4.9).

## 내부 API

| 경로 | 뜻 |
|---|---|
| `GET /internal/metrics` | `ProcessMetrics`(`forwarding`, `consumers`). 5초마다 미리 계산 |
| `POST /internal/forwarding/preview` | 초안 미리 보기: Journal 꼬리 최근 60초·10만 건, 샘플 ≤ 3, 예상 EPS. 위치를 확정하지 않는다 |
| `POST /internal/forwarding/test` | 초안 대상에 새로 연결해 `forward test rule=<이름>` + 메시지 ≤ 10. 동시에 하나(겹치면 409) |
| `GET /health`, `GET /ready` | 생존 / 설정 적용 여부 |

## 동작 요약

| 항목 | 구현 |
|---|---|
| 시작 위치 | offset 파일이 없으면 latest를 바로 확정해 파일을 만든다(FW-D6, 보류 소비자로 잡힘) |
| 확정 | TCP·TLS: 소켓에 쓴 뒤 다음 1초 확정 시점까지 연결이 건강하면 확정(최소 1회). UDP: 1초마다 확정(최선 노력) |
| 재연결 | 1초 → 2 → … 30초, ±20% 흔들기. 끊기면 마지막 확정 위치부터 다시 보낸다 |
| 중복 식별자 | JSON `metadata.uid = "<stream>:<offset>"`, syslog 5424 `[fwd@0 off="<offset>"]` |
| 범위 | IR 필터 부분 집합(FW-D8): and·or·not, eq·ne·in·lt·lte·gt·gte·range·exists. 정규식·와일드카드·contains 거절 |
| 형식 | raw / json(OCSF 경로 중첩) / syslog(5424·3164) |
| 경계 | LF 구분이면 원본 안 CR·LF → 공백(센다), `max_message_bytes`에서 자른다(센다) |
| 데이터 경로 | 레코드 와이어 바이트를 직접 읽고(protowire) 버퍼를 재사용한다. 범위 평가·형식·프레이밍 할당 0(시험이 지킨다) |

## 시험

```bash
go test ./services/forwarder/go/...
# tools/logsink 왕복(UDP·TCP·TCP 재연결·TLS). 다른 프로세스를 빌드·실행하므로 따로 켠다
FORWARDER_LOGSINK_TEST=1 go test ./services/forwarder/go/internal/rule/ -run Logsink -v
```
