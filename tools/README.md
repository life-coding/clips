# tools — clips-tools

PoC의 측정 도구 (Go). 작업 문서: [docs/plan/tasks/B1.md](../docs/plan/tasks/B1.md).

| 도구 | 내용 | 흐름 |
|---|---|---|
| [`loggen`](#loggen) | 스키마 기반 로그 생성·전송. `loggen serve`는 웹 화면이 있는 단독 도구([아래](#loggen-serve--웹-화면이-있는-단독-도구-b3)) | B |
| [`logsink`](#logsink) | 수신·측정 (건수·EPS·유실·지연) | B |
| [`bench`](#bench) | 선언형 시나리오 → JSON·Markdown 리포트 | B(골격), I |
| `journal-cli` | Journal 세그먼트 조회 | **C** |

**PoC 전용이다.** 운영 배포물이 아니다. B1의 제어 API(`--control-addr`)는 루프백에만 열리고 인증이 없다.
`loggen serve`(B3)는 토큰·TLS·허용 대상을 갖춘 별도 API다.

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

PoC 대상 모듈 7개(A1, A8에서 TG 3개를 지웠다): `traffic_allow`, `traffic_deny`, `security_ips`,
`dpxIps`, `Attack_Start`, `Attack_End`, `Aips_Event`.

### 먼저 해 볼 것 — 포맷 눈으로 확인

```bash
loggen --print-one                      # 모듈마다 한 줄씩 표준출력에
loggen --print-one --mix dpxIps=1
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

# HTTP 수집 API (POST /api/v1/ingest/raw, NDJSON). 아래 "HTTP 전송" 절을 본다
loggen --proto http --addr 127.0.0.1:8080 --eps 10000

# --burst: 기본 -1(자동, 목표 속도의 100ms 분량까지 밀린 전송을 따라잡는다).
#          0은 2026-12-06 전 기본값(버스트 없음) — 옛 측정을 재현할 때만. 높은 EPS에서 목표를 못 채운다(B1 결과 §8)
loggen --proto tcp --addr 127.0.0.1:5515 --eps 20000 --burst 0     # 옛 동작 그대로

# 속도 제한 없이 상한까지 (--eps를 주지 않으면 제한 없음)
loggen --proto tcp --addr 127.0.0.1:5515 --duration 10s --workers 4 --json
```

### HTTP 전송 — 계약은 [`spec/openapi/ingest.yaml`](../spec/openapi/ingest.yaml)

`--proto http`는 `POST /api/v1/ingest/raw`로 보낸다(`--http-path` 기본값). 본문은
`application/x-ndjson`이고 한 줄이 `{"raw":"<장비 로그 한 줄>"}`이다. `--http-gzip`이면
`Content-Encoding: gzip`으로 압축한다.

```bash
loggen --proto http --addr 127.0.0.1:8080 --eps 10000 --duration 30s --json
loggen --proto http --addr 127.0.0.1:8080 --http-gzip --eps 10000

# 대상의 상한이 기본값과 다르면 맞춰 준다 (안 맞추면 413을 받고 그 줄들은 버린다)
loggen --proto http --addr 127.0.0.1:8080 --http-max-lines 1000 --http-max-request-bytes 1048576
```

| 계약 | loggen이 하는 일 |
|---|---|
| 상한: 본문 8 MiB, 10,000줄, 줄 하나 256 KiB | 요청 하나가 넘지 않게 자른다(`--http-max-request-bytes`·`--http-max-lines`). 줄 길이 상한(`--http-max-line-bytes`)을 넘는 줄은 **보내지 않고** `oversize_dropped_total`로 센다 |
| `200` | `accepted`·`rejected`·사유별 수를 모아 종료 요약에 낸다. 거절된 줄은 다시 보내지 않는다 |
| `200` + `unprocessed_from_line` | **그 줄부터만** `Retry-After` 뒤에 다시 보낸다. 앞 줄을 다시 보내면 중복이다 |
| `429`·`503` | `Retry-After`(초) 뒤에 같은 줄을 다시 보낸다. 없으면 1초부터 최대 60초 지수 백오프 + 흔들림 |
| `400`·`413`·`415` | 다시 보내지 않는다. `not_retried_total`로 세고 전송 실패로 센다. 계약 표에 없는 상태(401·403·500 등)도 같다 |
| 연결 실패·시간 초과 | 백오프 뒤 다시 보낸다. 처리 여부를 모르므로 **중복이 생길 수 있다**(at-least-once) |

**재시도 버퍼에는 상한이 있다**(`--http-retry-buffer`, 워커당 기본 32 MiB). `Retry-After`를
기다리는 동안에도 생성은 멈추지 않고(장비처럼) 버퍼에 쌓는다. 넘치면 버리고
`retry_buffer_dropped_total`로 센다 — 무한히 쌓으면 메모리가 터진다. `--eps` 없이(제한 없음)
돌리면 대기 동안 생성기가 최대 속도로 돌아 버리는 수가 크게 나온다. 종료할 때 남은 줄은
최대 5초 동안 보내 보고, 그래도 남으면 `unsent_at_close_total`로 세고 오류로 끝낸다.

`--json` 요약의 `http` 객체:

| 필드 | 뜻 |
|---|---|
| `accepted_total`, `rejected_total`, `rejected_by_reason` | 대상의 응답 그대로. 받음은 Journal append이지 저장이 아니다 |
| `oversize_dropped_total` | 줄 길이 상한을 넘어 보내지 않은 줄 |
| `retry_buffer_dropped_total` | 재시도 버퍼가 넘쳐 버린 줄 |
| `not_retried_total` | 다시 보내지 않는 응답으로 버린 줄 |
| `unsent_at_close_total` | 종료 때까지 보내지 못한 줄 |
| `retries_total`, `backpressure_total` | 재전송 요청 수, 역압 응답(429·503·부분 처리) 수 |
| `bad_responses_total` | 200인데 본문을 읽지 못한 응답. 줄은 처리된 것으로 본다(다시 보내면 중복) |

`--http-body lines`(text/plain 줄)는 **계약 밖**이다. 계약을 따르는 대상(ingest, logsink)은
415로 거절한다. 계약 없는 수신기를 시험할 때만 쓴다.

### TCP·TLS 전송 — 느린 수신과 끊긴 연결

Syslog TCP에는 "받았다"는 응답이 없다(RFC 6587). loggen은 커널이 받아 간 바이트를 프레임
단위로 따라가 다음처럼 보낸다.

| 상황 | loggen이 하는 일 |
|---|---|
| 수신이 느리다(backpressure) | **나아가는 동안 기다린다.** 건수를 잃지 않는다. 쓰기 한 번이 5초를 넘으면 `slow_writes_total`로 센다(고치기 전에는 이때 배치 뒷부분을 버렸다) |
| `--stall-timeout`(기본 60초) 동안 쓰기 조각(64 KiB)이 다 나가지 않는다 | 연결이 죽었다고 보고 닫는다 → 다시 연결 |
| 쓰기 오류(연결 끊김) | 다시 연결한다. 간격 0.2초부터 최대 5초, 배치마다 `--max-reconnects`(기본 10)번까지 |
| 다시 연결했다 | **아직 다 나가지 않은 첫 프레임의 처음부터** 보낸다. 다 나간 프레임은 다시 보내지 않는다(중복 없음) |
| 끊긴 순간 프레임 하나가 앞부분만 나갔다 | 그 조각 뒤부터 이어 보내면 수신 쪽 프레임 경계가 깨지므로 그 프레임은 새 연결에서 처음부터 다시 보낸다. 옛 연결에는 잘린 조각 1개가 남는다 → `truncated_frames_total`. ingest-go는 연결이 프레임 중간에 끝나면 그 조각을 저장하지 않고 `truncated`로 센다. **건수는 새 연결의 온전한 1건으로만 센다** |
| 배치 하나가 `--batch-timeout`(기본 10분)이나 재연결 상한을 넘었다 | 남은 이벤트를 `failed_events_total`(건 단위)로 세고 다음 배치로 간다. 그 뒤로는 배치가 다시 하나 성공할 때까지 배치마다 연결을 **한 번만** 시도한다(대상이 아주 죽었을 때 끝없이 늘어지지 않게) |
| 정지(`--duration` 만료·Ctrl+C) | 보내던 배치를 최대 5초 마저 보내 보고 멈춘다. 못 보낸 것은 실패로 세지 않는다 |

**막지 못하는 것:** 대상이 강제로 끊기면(RST·프로세스 kill) 그 순간 송·수신 버퍼에 있던 프레임은
닿지 못하고 loggen은 알 수 없다. 그래서 "다 들어갔나"는 저장 건수를 목표 건수와 맞춰 본다.
**Windows에서는** 진척 없음·정지로 연결을 버릴 때 취소된 송신이 실제로 나간 바이트를 적게 알려
줄 수 있어 마지막 조각(최대 64 KiB) 안의 프레임이 한 번 더 갈 수 있다. Linux(측정 환경)에서는 없다.

`--json` 요약의 `stream` 객체(TCP·TLS가 아니면 `null`):

| 필드 | 뜻 |
|---|---|
| `slow_writes_total` | 수신이 밀려 쓰기 한 번이 5초를 넘긴 횟수. 잃은 것은 없다 |
| `retries_total` | 다시 연결을 시도한 횟수(실패 포함) |
| `reconnects_total` | 다시 연결에 성공한 횟수 |
| `truncated_frames_total` | 끊긴 연결에 앞부분만 나간 프레임 수(새 연결로 다시 보냈다) |
| `failed_events_total` | 상한을 넘겨 끝내 보내지 못한 이벤트 수 |

`generated_events_total`은 끝까지 나간 이벤트만 센다. `send_errors_total`은 포기한 **배치** 수다.

### 모듈 구성과 분포

```bash
loggen --module traffic_allow,dpxIps                       # 같은 비율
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

### 장비 여럿 흉내 — `--source-ip` (B7)

ingest는 장비를 **송신 주소**로 알아본다. 한 PC에서 장비 여럿을 흉내 내려면 장비마다 다른 루프백 주소로 보낸다(Windows·Linux 모두
127.0.0.0/8 어느 주소로든 묶을 수 있다). `counters`에도 같은 플래그가 있다. 실제 스택에 붙여 보는 절차는
[`e2e/real-stack/`](e2e/real-stack/)·[B7](../docs/plan/tasks/B7.md).

```bash
loggen --proto tcp --addr 127.0.0.1:5515 --source-ip 127.0.0.11 --mix traffic_allow=6,traffic_deny=3,security_ips=1 --eps 40
```

시간대가 없는 시각 칸(IPS `stime`, DPX 날짜·시각)은 기본으로 **UTC 벽시계**로 쓴다 — 실시간과 과거 구간이 같고, ingest 장비 시간대 기본(UTC)과 맞는다.
현지 시각으로 보내는 장비를 흉내 내려면 `--device-tz Asia/Seoul`(IANA 이름, `counters`에도 있다)을 주고 **ingest 장비 대장의 그 장비 시간대도 같게** 둔다(B8).
RFC 5424 헤더 시각은 시간대(`Z`)를 담으므로 늘 UTC다.

위협 정보 일치(콘텐츠 `security.threat_intel_matches`, 공통 칸 `threat_intel_type`)는 모듈이 정한다 — `security_cnc`(cnc)·`traffic_blacklist`·
`Aips_Blacklist`(blacklist)·`security_siteguard`(malicious_site)·`security_dns`(dns)·`security_webfilter`(web_category)를 `--mix`에 넣는다.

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

## loggen serve — 웹 화면이 있는 단독 도구 (B3)

작업 문서: [docs/plan/tasks/B3.md](../docs/plan/tasks/B3.md). API: [`spec/openapi/loadgen.yaml`](../spec/openapi/loadgen.yaml).
화면 소스: [`web/apps/loadgen-ui`](../web/apps/loadgen-ui).

어플라이언스 시험용이다. 바이너리 하나(화면·내장 스키마 포함)를 옮겨 바로 띄운다. **Windows 네이티브 빌드는 없다** —
WSL이나 Docker로 쓴다.

### 설치·빌드

```bash
tools/loggen/build.sh                       # bin/loggen-linux-amd64, bin/loggen-linux-arm64 (화면·스키마 내장)
ARCHS=amd64 SKIP_WEB=1 tools/loggen/build.sh

docker build -f tools/loggen/Dockerfile -t loggen .   # distroless static nonroot, /data 볼륨
docker run --rm -p 8090:8090 -v loggen-data:/data -e LOADGEN_TOKEN=... loggen \
  serve --listen 0.0.0.0:8090 --data-dir /data --allow-target 10.0.0.0/24
```

`go build ./tools/loggen`(build.sh 없이)도 되지만 화면 대신 안내 페이지가 나오고 스키마는 디스크에서 찾는다.

### 띄우기

```bash
loggen serve                                     # 127.0.0.1:8090, 루프백만
loggen serve --listen 0.0.0.0:8090 \
  --allow-target 10.0.0.0/24,ingest.lab:6514 \
  --query-url https://server.lab:8443 --query-token-file ~/q.token
```

시작하면 표준오류에 한 번 찍는다(토큰은 로그로 찍지 않는다):

```
  화면 주소(토큰 포함, 이번에만 찍는다):
    https://<이 기계의 주소>:8090/#token=…
```

| 항목 | 규칙 |
|---|---|
| 바인딩 | 기본 `127.0.0.1:8090`. 다른 PC에서 쓰려면 `--listen 0.0.0.0:8090` |
| 토큰 | **모든 API 요청에 필요하다(루프백 포함, DNS 리바인딩 방지).** 시작할 때 만들어 한 번 찍거나 `--token-file`·`LOADGEN_TOKEN`. 주소의 `#token=`(조각 — 서버 기록에 안 남는다)으로 들어오면 화면이 sessionStorage로 옮기고 주소에서 지운다. 쿠키를 쓰지 않는다 |
| TLS | 원격 수신은 **기본으로 켜진다.** 인증서가 없으면 자체 서명을 `<data-dir>/tls/`에 만들어 다음에도 다시 쓴다(브라우저 예외를 한 번만 승인). 시작할 때마다 SHA-256 지문을 찍는다. `--tls-cert/--tls-key`로 바꾸고, `--plain-http`로 끈다(경고) |
| 허용 대상 | `--allow-target`(CIDR, 호스트, 호스트:포트, CIDR:포트). **없으면 루프백만.** 화면은 바꿀 수 없다. 이름은 실행 시작 때 한 번 풀고 그 주소로 연결한다. 저장 건수 대조의 질의 주소도 같은 목록으로 검사한다 |
| 상한 | 요청 본문 1 MiB, 대상 16, 템플릿 구성 64, 단계 64, 템플릿 필드 256 |
| 인증 실패 | 출발지마다 분당 10회를 넘으면 429 |
| 데이터 디렉터리 | `--data-dir`(기본 `$XDG_CONFIG_HOME/loadgen`, 환경 변수 `LOADGEN_DATA_DIR`): `targets/`, `templates/`, `scenarios/`, `runs/`(최근 500개), `certs/`(대상 TLS CA), `tls/` |

### 화면

| 화면 | 하는 일 |
|---|---|
| 실행 | 시나리오 고르기·시작·정지, 1초마다 EPS(실측/목표)·누적·실패·밀림, 5분 추이, 대상별 연결 상태·재연결·재시도 버퍼, 템플릿별 수. 고정 속도면 실행 중 EPS 바꾸기 |
| 시나리오 | 대상(저장한 것 또는 직접), 템플릿 비율, 속도(고정·**단계**·제한 없음), 끝 조건, 과거 구간, 옵션, 저장 건수 대조 설정. 점검(= `loggen run --dry-run`), 저장, 가져오기·내보내기 |
| 템플릿 | 내장(log-schema.json, 읽기 전용 → 복제해서 고치기)과 사용자 템플릿. 형식 csv·leef·kv·json, syslog 헤더 5424·3164·없음, 필드별 생성기 13종, 미리보기(seed) |
| 대상 | 저장한 대상, 허용 여부, 연결 점검(로그는 보내지 않는다) |
| 이력 | 단계별 결과, 대상·템플릿별 수, **저장 건수 대조**, JSON·Markdown 리포트(bench와 같은 형식), 같은 설정으로 다시 실행 |

### 시나리오 파일을 CLI로 — 화면과 같은 형식

```bash
loggen run --scenario steps.json --allow-target 10.0.0.0/24            # 끝나면 요약
loggen run --scenario steps.json --dry-run                             # 점검만(화면의 "점검")
loggen run --scenario steps.json --data-dir ~/.config/loadgen --json   # 저장한 대상·템플릿을 쓰고 기록을 남긴다
```

화면의 "내보내기"는 쓰는 사용자 템플릿까지 넣은 파일 하나를 준다. 예:

```json
{
  "format_version": 1, "name": "5k → 10k → 20k", "seed": 42,
  "targets": [{ "name": "ingest", "protocol": "tcp", "host": "10.0.0.5", "port": 5515, "source_ip": "10.0.0.20" }],
  "mix": [{ "template": "builtin:traffic_allow", "weight": 3 }, { "template": "builtin:security_ips", "weight": 1 }],
  "rate": { "mode": "steps", "steps": [
    { "eps": 5000, "duration_seconds": 300 }, { "eps": 10000, "duration_seconds": 300 }, { "eps": 20000, "duration_seconds": 300 } ] },
  "verify": { "enabled": true, "device_ids": [9001] }
}
```

### 생성기

`fixed`, `enum`(가중치), `int_range`(균등·Zipf), `float_range`, `sequence`(워커별), `ip`(CIDR·카디널리티·Zipf, 기본은 예약 대역),
`port`, `timestamp`(이벤트 시각·구간·흔들림·레이아웃), `uuid`, `pattern`(`#` 숫자 `?` 소문자 `^` 대문자 `*` 영숫자 — **정규식 아님**),
`charset`(+길이), `dictionary`(schema/dictionaries), `ref`(앞 필드 복사). 같은 `group`의 필드는 한 이벤트 안에서 같은 색인을 쓴다
(출발지 IP와 국가가 맞게). 모든 템플릿은 시작 때 할당 없는 생성 계획으로 컴파일된다(0 allocs/op).

### 저장 건수 대조

실행이 끝난 뒤 제품 server의 `POST /api/v1/stats/query`로 저장 건수를 세어 보낸 수와 맞춘다. 실행은 **device_id + recv_time
구간 + module_id**로 가려낸다. ingest는 장비를 송신 주소로 알아보므로, 대상의 `source_ip`를 ingest 장비 대장에 실행 전용
device_id로 등록해 둔다(B3.md "어플라이언스 시험 안내"). 등록이 안 되어 셀 수 없으면 결과는 **`unverifiable`(셀 수 없음)이지
`loss`가 아니다** — 화면이 등록 단계를 보여 준다.

## loggen counters — 카운터·상태 로그를 주기적으로 (B5)

장비가 주기적으로 보내는 통계(존·인터페이스별 바이트·패킷, 장비 자원)를 **장비·존마다 구간(`--interval`)마다 한 줄**씩
만든다. 이벤트 생성처럼 EPS 비율로 섞지 않는다. Monitor의 DDoS·방화벽·IPS 화면(M-DD5~DD9, M-FW8, M-IPS8)을 장비 없이
채우는 용도다(docs/spec/security-content.md §5.4). 작업 문서: [B5](../docs/plan/tasks/B5.md).

```bash
# 칸 모양 확인: 한 구간만 표준출력으로
loggen counters --print-one --devices 1 --zones 2

# 과거 하루를 기다리지 않고 파일로 (구간 끝 시각이 줄 시각이다)
loggen counters --start 2026-12-08T00:00:00Z --end 2026-12-09T00:00:00Z --out counters.log

# 실시간: 10초마다 장비 2대 × 존 4개, TCP로. DDOS는 송신 주소로 장비를 알아보므로 --source-ip
loggen counters --devices 2 --zones 4 --proto tcp --addr 127.0.0.1:5514 --source-ip 127.0.0.2

# DDoS만, 공격을 자주(평균 5분 간격, 1~3분)
loggen counters --module Attack_Start,Attack_End,bridgePort,physicalPort,dpxStatus   --attack-every 5m --attack-min 1m --attack-max 3m
```

| 모듈 (장비) | 한 구간에 나오는 줄 |
|---|---|
| `Attack_Start`·`Attack_End` (DDOS) | 공격이 시작·끝난 구간에만. 끝 줄 `duration`은 ms |
| `bridgePort` (DDOS) | 존마다 1 + 합계 행 1(`TotalZone`·`bridgeall`, `summary_type=1`) |
| `physicalPort` (DDOS) | 포트(존)마다 1 + 합계 행 1 |
| `dpxStatus`·`NMS_Performance_Data` (DDOS) | 장비마다 1 |
| `stat_interface` (NGFW) | 인터페이스마다 1 |
| `stat_allow_deny_traffic`·`stat_system` (NGFW) | 장비마다 1 |
| `Aips_Interface` (IPS) | 인터페이스 × 프로토콜(TCP·UDP·ICMP·ETC) |
| `Aips_Securityzone` (IPS) | 보안 존 × 방향(EI·IE) × 프로토콜 |
| `Aips_System_Resource` (IPS) | 장비마다 1 |

칸끼리 맞춘다: `total` = 프로토콜 합, rx = tx + drop(통과 = 받음 − 차단), 합계 행 = 존 행 합, IPS rx = allow + block·detect ≥ block,
방화벽 허용 + 차단 = 인터페이스 수신 합, `*_bps`·`*_pps` = 구간 양 ÷ 구간 초. 공격 구간에는 그 존의 인바운드 트래픽이
`--attack-factor`배로 늘고 대부분 drop으로 간다. `delta_time`은 기본 초(`--delta-unit ms`로 바꿀 수 있다 — 로그 정의 예시가
서로 달라 어플라이언스에서 확인할 값). 같은 `--seed`·설정·구간이면 같은 바이트가 나온다.

### 시나리오·웹 화면에서 (B6)

시나리오 파일의 `counters`(spec `CounterPlan`)로 같은 생성기를 실행 안에서 돌린다. 화면은 시나리오 › "카운터·상태 로그" 카드.

```json
"counters": {
  "target_index": 0,
  "modules": ["bridgePort", "dpxStatus", "Attack_Start", "Attack_End"],
  "devices": 1, "zones": 4, "interval_seconds": 10,
  "attacks": { "every_seconds": 900, "min_seconds": 120, "max_seconds": 360, "factor": 8 }
}
```

- 생략한 칸은 위 CLI 기본값이다. 공격은 `attacks`를 적어야 생긴다(CLI는 기본 15분).
- 이벤트 부하와 **따로 연결 하나**로 `targets[target_index]`에 보낸다 — 목표 EPS·보낸 수(`totals`)에 들지 않고 `RunStatus.counters`에 따로 센다.
  100k+ EPS 이벤트 경로는 그대로다.
- 실시간이면 벽시계 구간 경계마다, 과거 구간(`time_range`)이면 시작할 때 그 구간의 카운터를 한 번에 보낸다.
- 저장 건수 대조는 카운터 모듈을 뺀다(카운터 한 줄은 수신에서 여러 레코드로 펼쳐진다).

---

## logsink

받아서 센다. loggen → logsink 왕복으로 **loggen 자체의 상한**을 먼저 잡는다.

```bash
logsink --proto udp  --addr 127.0.0.1:5514
logsink --proto tcp  --addr 127.0.0.1:5515 --tcp-framing auto   # 첫 바이트로 판별
logsink --proto http --addr 127.0.0.1:8080          # POST /api/v1/ingest/raw

# TLS: 인증서를 주지 않으면 자체 서명 인증서를 만든다. 보내는 쪽이 --tls-ca로 쓴다
logsink --proto tls --addr 127.0.0.1:6514 --tls-cert-out sink.pem

# forwarder 시험: 느린 대상·실패하는 대상 흉내
logsink --proto tcp --addr 127.0.0.1:5515 --delay 50ms --fail-rate 0.1

logsink --proto udp --addr 127.0.0.1:5514 --duration 30s --json
```

`--json` 요약에는 `frames_total`, `average_eps`, `lost_frames_total`,
`loss_ratio`, `latency_p50/p95/p99_ms`, `malformed_total`, `rejected_total`가
들어간다. 유실과 지연은 보내는 쪽이 `--probe-trailer`를 켰을 때만 나온다.

### HTTP 수신 — ingest(D·E)가 없을 때 loggen의 상대

[`spec/openapi/ingest.yaml`](../spec/openapi/ingest.yaml)과 같은 계약으로 받고 같은 모양으로
답한다: `Content-Type`·`Content-Encoding` 검사(415), 본문·줄 수 상한(413, 아무 줄도 세지
않는다), 깨진 gzip(400), 줄 단위 검사(`invalid_json`, `not_an_object`, `raw_missing`,
`raw_not_string`, `raw_empty`, `line_too_long`) 뒤 `200` + `IngestResult`. 받은 줄은
Journal 대신 카운터에 센다. 장비·테넌트 멤버는 계약대로 읽지 않는다.

역압은 흉내로 만든다:

```bash
# 처음 요청 3개에 429 + Retry-After: 2
logsink --proto http --addr 127.0.0.1:8080 --fail-first 3 --fail-status 429 --retry-after 2s
# 요청의 10%에 503 + Retry-After
logsink --proto http --addr 127.0.0.1:8080 --fail-rate 0.1
# 처음 200 응답 하나는 줄 절반만 처리하고 unprocessed_from_line을 준다
logsink --proto http --addr 127.0.0.1:8080 --partial-first 1
# 상한을 줄여 413·line_too_long을 만든다
logsink --proto http --addr 127.0.0.1:8080 --max-lines 100 --max-line-bytes 512
```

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
| 쿼리 세트 Q1~Q12 | `bench query`가 clips-server 질의 API로 잰다(I1). 아래 "I1 측정 패키지" |

`sink.enabled`를 false로 두면 수신기를 띄우지 않는다. ingest가 이미 그 포트를
받고 있을 때 쓴다.

### I1 측정 패키지 — D1·D3 판정 근거

[`bench/package/`](bench/package) 의 `package.sh`가 실행 파일·Java 배포본·ClickHouse·쿼리 세트를 묶고,
측정 기계에서 `run-bench.sh` 하나로 D1(ingest Go vs Java)·D3(ClickHouse vs Lucene)을 재서 리포트를 만든다.
실행 안내는 [docs/poc/appliance-guide.md](../docs/poc/appliance-guide.md).

| 하위 명령 | 하는 일 |
|---|---|
| `bench query` | Q1~Q12 변형(Q7.dev = 모듈 하나 범위의 장비 고유 필드 Top-10 포함)을 수신 부하 중에 재고, Q11은 사용자×위젯 동시 부하로 잰다. `client`(왕복)와 `took_ms`·`store_took_ms`를 따로 남긴다 |
| `bench freshness` | 수신 → 검색 가능 지연("지금 − 검색되는 최신 event_time") |
| `bench watch` | 측정 대상의 `/internal/metrics`, `/proc/<pid>` RSS·CPU, `/proc/diskstats` 쓰기 MB/s·IOPS |
| `bench env` | CPU·RAM·디스크·RAID·커널·파일 시스템 |
| `bench metric` | JSON에서 숫자 하나(스크립트용, jq 대신) |
| `bench report` | 결과 폴더(한두 개) → I1 리포트 Markdown. 두 개면 재현성 절 |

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
| `internal/gen` | 줄 생성. 생성 계획을 미리 세우고 이벤트마다 할당하지 않는다. `counter*.go`는 카운터·상태 로그 구간 생성 (B5) |
| `internal/send`, `internal/recv` | 전송·수신 (UDP/TCP/TLS/HTTP, 파일) |
| `internal/loadgen` | 생성+전송을 묶어 목표 EPS로 돌린다. 제어 API도 여기 있다 |
| `internal/opsapi` | `spec/openapi/ops-metrics.yaml`의 Loadgen* 스키마. **명세를 따라간다** |
| `internal/ingestapi` | `spec/openapi/ingest.yaml`(HTTP 수집)의 경로·상한·응답 형식. **명세를 따라간다** |
| `internal/metrics`, `internal/report` | 카운터·분위수, 리포트 형식 |
| `internal/cli`, `internal/safepath` | 두 도구가 함께 쓰는 설정 해석, 경로 검증 |
| `internal/queryset` | Q1~Q12 목록, IR 예제 시간 옮기기, 질의 API 클라이언트 (I1) |
| `internal/tmpl` | 로그 템플릿·생성기 모델과 할당 없는 생성 계획 컴파일러 (B3) |
| `internal/scenario`, `internal/runctl` | 시나리오 형식·점검·계획, 실행 컨트롤러(대상 여럿·단계 부하·1초 표본·실행 기록) (B3) |
| `internal/toolapi`, `internal/allow`, `internal/store`, `internal/library`, `internal/verify`, `internal/assets` | `loggen serve`의 API·보안, 허용 대상, 데이터 디렉터리, 내장 템플릿, 저장 건수 대조, 바이너리 내장 파일 (B3) |

## 아직 없는 것

| 항목 | 누가 |
|---|---|
| 공격 시나리오 생성기, `replay`, `diag` | B 후속 작업 |
| 흐름 A의 파서 정의·생성 코드와 연결 (`internal/logschema` 교체) | A1 병합 후 후속 작업 |
