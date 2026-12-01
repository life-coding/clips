# tools — clips-tools

PoC의 측정 도구 (Go). 작업 문서: [docs/plan/tasks/B1.md](../docs/plan/tasks/B1.md).

| 도구 | 내용 | 흐름 |
|---|---|---|
| [`loggen`](#loggen) | 스키마 기반 로그 생성·전송 | B |
| [`logsink`](#logsink) | 수신·측정 (건수·EPS·유실·지연) | B |
| [`bench`](#bench) | 선언형 시나리오 → JSON·Markdown 리포트 | B(골격), I |
| `journal-cli` | Journal 세그먼트 조회 | **C** |

**PoC 전용이다.** 운영 배포물이 아니다. 제어 API는 루프백에만 열리고 인증이 없다.

## 빌드

```bash
go build -o bin/ ./tools/loggen ./tools/logsink ./tools/bench
```

`--schema`를 주지 않으면 상위 디렉터리를 거슬러 올라가 `schema/log-schema.json`을
찾는다. 저장소 안에서 돌리면 경로를 줄 필요가 없다.

---

## loggen

`schema/log-schema.json`을 읽어 **장비 포맷 그대로** 로그를 만들어 보낸다.
CSV(백틱 구분자), LEEF 2.0(Tab, key=value), Syslog RFC 5424 헤더를 지원한다.

PoC 대상 모듈 10개(A1): `traffic_allow`, `traffic_deny`, `security_ips`,
`dpxIps`, `Attack_Start`, `Attack_End`, `tgFirewallAllow`, `tgFirewallBlock`,
`tgIps`, `Aips_Event`.

### 먼저 해 볼 것 — 포맷 눈으로 확인

```bash
loggen --print-one                      # 모듈마다 한 줄씩 표준출력에
loggen --print-one --mix tgIps=1
```

### 보내기

```bash
# UDP로 1만 eps, 30초 (RFC 5426)
loggen --proto udp --addr 127.0.0.1:5514 --eps 10000 --duration 30s

# TCP octet-counting (RFC 6587 §3.4.1, 권장) / 줄바꿈 (§3.4.2)
loggen --proto tcp --addr 127.0.0.1:5515 --eps 50000 --duration 30s
loggen --proto tcp --tcp-framing newline --addr 127.0.0.1:5515 --eps 50000

# TLS (RFC 5425). 대상 인증서를 검증한다 — 끄는 옵션은 없다
loggen --proto tls --addr 127.0.0.1:6514 --tls-ca sink.pem --eps 10000

# HTTP NDJSON
loggen --proto http --addr 127.0.0.1:8080 --http-path /api/v1/logs --eps 10000

# 속도 제한 없이 상한까지 (--eps를 주지 않으면 제한 없음)
loggen --proto tcp --addr 127.0.0.1:5515 --duration 10s --workers 4 --json
```

### 모듈 구성과 분포

```bash
loggen --module traffic_allow,tgIps                        # 같은 비율
loggen --mix traffic_allow=60,security_ips=30,dpxIps=10    # 비율 지정

# 카디널리티·분포. 저장소 비교에서 중요한 것은 고유값 수다
loggen --ip-cardinality 50000 --zipf-s 1.2 \
       --user-cardinality 5000 --domain-cardinality 2000 \
       --ports 443=40,80=20,445=10 --countries KR=50,US=20,CN=10 \
       --actions 3=70,2=30 --port-random-ratio 0.3
```

생성 데이터는 **예약 대역만** 쓴다: `192.0.2.0/24`·`198.51.100.0/24`·
`203.0.113.0/24`(RFC 5737), `100.64.0.0/10`(RFC 6598), RFC 1918 사설,
도메인은 `*.example.com`(RFC 2606). `log-schema.json`의 `example`에 섞여 있는
공인 IP와 실제 도메인은 생성 시작 때 한 번 걷어낸다 (docs/coding-rules.md §3.5).

### 과거 구간 채우기 (30일·90일 데이터셋)

`--start`/`--end` 구간에 `--count`건을 시간순으로 고르게 편다.

```bash
loggen --out dataset-30d.log --count 50000000 \
       --start 2026-11-01T00:00:00Z --end 2026-12-01T00:00:00Z
```

### 재현성

`--seed`가 같고 `--workers`가 같으면 같은 데이터가 나온다. 파일 출력은
워커 하나만 쓰므로(줄이 섞이지 않게) 파일 데이터셋은 항상 재현된다.
실시간 모드의 `event_time`에는 현재 시각이 들어가므로 바이트 단위로 같게
만들려면 `--start`/`--end`를 쓴다.

```bash
loggen --out a.log --count 1000 --seed 7 --start 2026-11-01T00:00:00Z --end 2026-11-02T00:00:00Z
loggen --out b.log --count 1000 --seed 7 --start 2026-11-01T00:00:00Z --end 2026-11-02T00:00:00Z
cmp a.log b.log    # 같다
```

### 유실·지연을 재려면 — `--probe-trailer`

줄 끝에 ` #clipsgen seq=<순번> ts=<epoch 마이크로초>`를 붙인다. logsink가
이것을 읽어 유실(순번 누락)과 지연을 센다. **없으면 유실은 "모름"이다**
(0이 아니다). 부하 대상이 파서라면 꼬리표가 필드 값에 섞이므로, 파서를
시험할 때는 끄고 전송·저장을 시험할 때만 켠다.

### 제어 API (PoC 콘솔용, 기본 꺼짐)

`--control-addr`를 줄 때만 열린다. **루프백에만 바인딩한다** — 인증이 없다.
형식은 [`spec/openapi/ops-metrics.yaml`](../spec/openapi/ops-metrics.yaml)의
`/api/v1/ops/loadgen`을 그대로 쓴다.

```bash
# --eps 없이 띄우면 start를 받을 때까지 생성하지 않는다
loggen --control-addr 127.0.0.1:9900 --proto udp --addr 127.0.0.1:5514

curl -s 127.0.0.1:9900/api/v1/ops/loadgen | jq            # 상태
curl -s -XPUT 127.0.0.1:9900/api/v1/ops/loadgen \
  -d '{"action":"start","target_eps":5000,"modules":[{"module_id":2101,"weight":1}]}'
curl -s -XPUT 127.0.0.1:9900/api/v1/ops/loadgen -d '{"action":"update","target_eps":20000}'
curl -s -XPUT 127.0.0.1:9900/api/v1/ops/loadgen -d '{"action":"stop"}'
```

| 알아 둘 것 | 내용 |
|---|---|
| `module_id`는 **숫자**다 | 명세가 integer로 못박았다. `Aips_Event`(logId `"event"`)는 이 API로 지정할 수 없다. 그 모듈이 섞인 구성으로 `--control-addr`를 주면 **시작할 때 거절한다** |
| `device_type` | 코드 사전의 주인이 흐름 A다. 아직 없으므로 값을 주면 422다 |
| `update` | 멈춰 있으면 400이다. `modules`나 `target`을 바꾸면 정지 후 재시작이므로 누적 카운터가 초기화된다 |
| `stop` | 멱등이다. 멈춰 있어도 200이다 |
| 모르는 필드 | 400이다. 오타가 조용히 묻히지 않게 한다 |
| `null` | "모른다"다. 0이 아니다 (common.yaml §6) |

### 종료 요약

```bash
loggen --proto udp --addr 127.0.0.1:5514 --duration 30s --progress 1s --json
```

`--json`은 표준출력에 요약을 쓴다(`actual_eps`, `generated_events_total`,
`send_errors_total`, `bytes_per_event`). `--progress`는 표준오류에 주기적으로
진행 상황을 쓴다. Ctrl+C로 끊어도 그때까지의 요약이 나온다.

---

## logsink

받아서 센다. loggen → logsink 왕복으로 **loggen 자체의 상한**을 먼저 잡는다.

```bash
logsink --proto udp  --addr 127.0.0.1:5514
logsink --proto tcp  --addr 127.0.0.1:5515 --tcp-framing auto   # 첫 바이트로 판별
logsink --proto http --addr 127.0.0.1:8080 --http-path /api/v1/logs

# TLS: 인증서를 주지 않으면 자체 서명 인증서를 만든다. 보내는 쪽이 --tls-ca로 쓴다
logsink --proto tls --addr 127.0.0.1:6514 --tls-cert-out sink.pem

# forwarder 시험: 느린 대상·실패하는 대상 흉내
logsink --proto tcp --addr 127.0.0.1:5515 --delay 50ms --fail-rate 0.1

logsink --proto udp --addr 127.0.0.1:5514 --duration 30s --json
```

`--json` 요약에는 `frames_total`, `average_eps`, `lost_frames_total`,
`loss_ratio`, `latency_p50/p95/p99_ms`, `malformed_total`, `rejected_total`가
들어간다. 유실과 지연은 보내는 쪽이 `--probe-trailer`를 켰을 때만 나온다.

**들어오는 입력은 신뢰하지 않는다.** 프레임 상한 1MB, 길이를 확인한 뒤에만
슬라이싱, 깨진 프레임은 그 건만 거절하고 센다. 받은 내용을 로그에 그대로
쓰지 않는다 (docs/coding-rules.md §3.1, §3.2).

### 왕복 한 번

```bash
logsink --proto tcp --addr 127.0.0.1:5515 --duration 15s --json > sink.json &
sleep 1
loggen --proto tcp --addr 127.0.0.1:5515 --duration 10s --probe-trailer --json > gen.json
```

---

## bench

시나리오 파일 하나로 부하를 걸고 리포트를 떨어뜨린다. 수신기를 함께 띄울 수
있어서 유실·지연까지 한 번에 잡힌다.

```bash
bench run -scenario tools/bench/scenarios/udp-10k.json -out bench-out
bench run -scenario tools/bench/scenarios/tcp-max.json -out bench-out
bench compare bench-out/udp-10k.json bench-out/tcp-max.json   # 비교 표를 표준출력에
```

시나리오 예시는 [`scenarios/`](bench/scenarios)에 있다. 모르는 필드는 **오류**다 —
오타가 조용히 무시되면 측정 조건이 달라진 것을 모르고 비교하게 된다.

리포트는 같은 내용을 JSON(기계용)과 Markdown(사람용)으로 쓴다. 형식 버전은
`schema_version`이고, 버전이 다른 리포트를 섞어 비교하면 오류다.

| 수집 | 상태 |
|---|---|
| EPS, 유실률, 지연 p50/p95/p99 | 된다 (수신기를 띄운 시나리오에서) |
| CPU 시간, 최대 RSS, 힙, GC 멈춤 | 된다. **측정 대상은 bench 자신**이다(생성기 비용) |
| 디스크 쓰기량 | 리눅스의 `/proc/self/io`에만 있다. macOS에서는 `null`이다 |
| 쿼리 세트 Q1~Q12 | **인터페이스만 있다.** 실행은 흐름 I가 채운다 (`internal/queryset`) |

`sink.enabled`를 false로 두면 수신기를 띄우지 않는다. ingest가 이미 그 포트를
받고 있을 때 쓴다.

---

## 측정할 때

- **다른 흐름이 같은 머신에서 동시에 돈다.** 부하 측정은 짧게(수십 초) 하고,
  `unlimited` 시나리오를 다른 흐름과 같은 시간에 돌리지 않는다 (AGENTS.md §6).
- 로컬에서 잰 값은 [B1.md의 결과 절](../docs/plan/tasks/B1.md#결과-작업자가-작성)에 있다.
- 포맷별 생성 비용(전송 제외)은 벤치마크로 잰다. `allocs/op`가 0이 아니면
  데이터 경로 규칙(AGENTS.md §5.6)을 어긴 것이다.

```bash
go test -run '^$' -bench . -benchmem ./tools/internal/gen/
```

## 구조

| 디렉터리 | 내용 |
|---|---|
| `loggen/`, `logsink/`, `bench/` | 명령 하나씩 |
| `internal/logschema` | `log-schema.json`을 생성에 필요한 만큼만 읽는다. **흐름 A의 파서 정의가 나오면 교체한다** |
| `internal/gen` | 줄 생성. 생성 계획을 미리 세우고 이벤트마다 할당하지 않는다 |
| `internal/send`, `internal/recv` | 전송·수신 (UDP/TCP/TLS/HTTP, 파일) |
| `internal/loadgen` | 생성+전송을 묶어 목표 EPS로 돌린다. 제어 API도 여기 있다 |
| `internal/opsapi` | `spec/openapi/ops-metrics.yaml`의 Loadgen* 스키마. **명세를 따라간다** |
| `internal/metrics`, `internal/report` | 카운터·분위수, 리포트 형식 |
| `internal/cli`, `internal/safepath` | 두 도구가 함께 쓰는 설정 해석, 경로 검증 |
| `internal/queryset` | Q1~Q12의 자리 (흐름 I) |

## 아직 없는 것

| 항목 | 누가 |
|---|---|
| 공격 시나리오 생성기, `replay`, `diag` | B 후속 작업 |
| Q1~Q12 실행과 저장소 비교 리포트 | 흐름 I |
| 흐름 A의 파서 정의·생성 코드와 연결 (`internal/logschema` 교체) | A1 병합 후 후속 작업 |
| HTTP 수집 API 본문 계약 | `spec/openapi`에 생기면 `send.BodyRawNDJSON`을 그 스키마로 바꾼다 |
