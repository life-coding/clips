# I1 측정 패키지 실행 안내 (어플라이언스·VM 공통)

PoC 두 판정(D3 저장소: ClickHouse vs Lucene, D1 ingest 언어: Go vs Java)의 근거 숫자를 만드는 패키지다.
**명령 하나(`./run-bench.sh`)로 돌고, 결과 폴더 하나를 돌려주면 된다.** 인터넷이 필요 없다.

작업 문서: [docs/plan/tasks/I1.md](../plan/tasks/I1.md). 패키지 소스: [tools/bench/package/](../../tools/bench/package/).

## 1. 준비물

| 항목 | 조건 |
|---|---|
| OS | 리눅스 x86_64 (Journal이 리눅스 전용이다) |
| 명령 | `bash`(4 이상), `curl`, `awk`, `sha256sum`, `du`, `od`, `pkill`. 보통 기본 설치에 있다. `lsblk`가 있으면 환경 정보가 풍부해진다 |
| Java | 25. 패키지에 `jdk/`가 들어 있으면 그것을 쓴다(없으면 `PATH`의 java) |
| 포트 | 루프백만 쓴다: 15601~15604(수신), 9101·9102(ingest 지표), 18080(server), 19201(Lucene), 28123·29000(측정용 ClickHouse) |
| 권한 | 일반 사용자로 된다. 데이터 디렉터리에 쓰기 권한만 있으면 된다 |
| 디스크 | 아래 §2 |

**운영 중인 서비스와 같은 기계에서 돌리면 운영에 영향을 준다.** 측정은 CPU·디스크를 한계까지 쓴다(D1 최대 부하, D3 적재).
운영 서비스를 멈추거나, 운영하지 않는 시간에 돌린다. 측정용 ClickHouse는 패키지가 따로 띄우고(`CH_MODE=binary`),
기존 ClickHouse·DB를 건드리지 않는다. 측정 DB 이름은 `bench_`로 시작하는 것만 만들고 지운다.

## 2. 디스크 여유 계산

`DATA_DIR`은 **측정할 디스크(RAID 5 볼륨) 위**에 둔다. 엔진은 하나씩 돌고, 끝나면 데이터를 지운다.
그래서 필요한 공간은 가장 큰 단계 하나다.

```
필요 공간 ≈ EVENTS_PER_DAY × (D3_SPANS의 마지막 값) × 이벤트당 바이트 × 2 + 10 GB
```

- 이벤트당 바이트는 저장소·Journal을 합쳐 **보수적으로 1,000 B**로 잡는다(VM 1차 측정 리포트의 §3.1에 실제 값이 나온다).
- 1차 측정(WSL)은 `D3_SPANS="1"`(하루치)만 쓴다. 디스크 계산 예: 1,000,000 × 1 × 1,000 B × 2 + 10 GB ≈ 12 GB. 어플라이언스 기본값(`1 30 90`)은 바꾸지 않는다.
- 기본값(`EVENTS_PER_DAY=1000000`, 90일): 1,000,000 × 90 × 1,000 B × 2 + 10 GB ≈ **190 GB**
- 모자라면 `EVENTS_PER_DAY`를 줄인다. 같은 환경에서 두 엔진을 같은 값으로 재면 비교는 된다.

## 3. 실행

```bash
tar xzf clips-bench.tar.gz && cd clips-bench
vi bench.conf            # DATA_DIR, (필요하면) EVENTS_PER_DAY, STORE_MEM_MB
./run-bench.sh 2>&1 | tee run.out
```

- 끝나면 `$DATA_DIR/results/<시각>/` 폴더가 생긴다. **이 폴더를 통째로 압축해서 돌려준다.** 고객 로그는 들어 있지 않다(loggen이 만든 합성 데이터만 쓴다).
- 중간에 끊으면(Ctrl+C) 띄운 프로세스를 모두 내린다. 다시 돌리면 처음부터 다시 잰다.
- 디스크 장치를 자동으로 못 찾으면 `DISK=sdb`처럼 직접 준다(하드웨어 RAID면 RAID 볼륨 장치 이름).

### 주요 설정 (`bench.conf`)

| 키 | 기본값 | 뜻 |
|---|---|---|
| `DATA_DIR` | `/data/clips-bench` | 측정 데이터·결과. 측정 디스크 위 |
| `REPEAT` | 2 | 같은 측정을 몇 번. 2 이상이면 재현성(변동폭)이 리포트에 나온다 |
| `PHASES` | `d1 d3` | 돌릴 단계 |
| `STORE_MEM_MB` | 4096 | ClickHouse `max_server_memory_usage` = Lucene `-Xmx`. 두 엔진을 같은 상한으로 잰다. **2048 이상**(1024에서는 ClickHouse insert가 실패한다) |
| `D1_MAX_SECONDS` / `D1_STEADY_EPS` | 60 / 20000 | D1 최대 부하 시간, 정속 부하 eps |
| `D3_SPANS` / `EVENTS_PER_DAY` | `1 30 90` / 1,000,000 | 누적 데이터 기간(일)과 하루치 건수 |
| `D3_LOAD_EPS` | 2000 | 질의 측정 동안 걸어 두는 수신 부하 |
| `QUERY_ITERATIONS` | 20 | 질의 변형마다 측정 횟수 |

## 4. 소요 시간

한 번(REPEAT 1회)에 대략:

| 단계 | 시간 |
|---|---|
| D1 (Go·Java) | 언어마다 약 3분 + 밀림 해소 |
| D3 적재 | 엔진마다 `EVENTS_PER_DAY × 90 / 적재 eps`. 적재 eps가 3만이면 9천만 건에 약 50분 |
| D3 질의 | 엔진·기간마다 수 분~수십 분(90일 데이터의 30일 질의가 가장 길다) |
| 재시작 회복 | 엔진마다 약 4분 |

기본 설정으로 **한 번에 3~5시간, `REPEAT=2`면 6~10시간**을 잡는다. VM 1차 측정의 `run.log`에 단계별 실제 시간이 남는다.

## 5. 무엇을 재나

| 판정 | 지표 | 방법 |
|---|---|---|
| D1 | 지속 최대 eps | 제한 없는 부하(TCP, 장비 종류별 리스너 4개)를 `D1_MAX_SECONDS` 건 뒤, **저장소에 다 들어갈 때까지의 시간까지 포함한** 저장 건수/시간 |
| D1 | 코어당 eps | 지속 최대 eps / (ingest CPU% / 100). CPU는 `/proc/<pid>`에서 잰다 |
| D1 | RSS, GC 멈춤 p99 | `/proc/<pid>` RSS 최대, ingest 지표 API의 GC p99 최대 |
| D1 | 처리 지연 p99 | 정속 부하에서 ingest 지표 API의 단계별 p99(parse·journal_append·store_insert) 중앙값 |
| D1 | 유실률 | 1 − 저장 건수 / 보낸 건수 |
| D3 | 적재 eps, 디스크 | 과거 구간 채우기 단계의 저장 완료 eps, 저장소·Journal 디스크 사용량, 이벤트당 바이트 |
| D3 | Q1~Q12 p50/p95 | 수신 부하 중, 데이터 1·30·90일에서. bench가 잰 왕복(`client`)과 서버의 `store_took_ms`를 구분 |
| D3 | 수신 → 검색 가능 지연 | 수신 부하 중 "지금 − 검색되는 최신 event_time" |
| D3 | 쓰기 MB/s·IOPS | `/proc/diskstats`(측정 디스크) |
| D3 | 저장 비용 RSS 최대·CPU % 중앙값 | 수신 부하 중 `/proc/<pid>`(자손 포함). (a) 저장소 — ClickHouse는 clickhouse 서버(watchdog 끔), Lucene은 store-lucene(Journal 소비 포함), (b) ingest-go — ClickHouse 쪽은 저장 소비자가 이 안에 있다, (c) (a)+(b)를 표본마다 더한 합계 |
| D3 | 재시작 회복 | 저장 프로세스 `kill -9` → 재기동 → 검색 지연이 5초 이하로 돌아올 때까지 |

### 결과 리포트 읽는 법

`bench report`가 만드는 리포트(`report.md`)는 벤치마크 용어를 몰라도 읽을 수 있게 쓴다.

- **0절**에 데이터가 지나는 길(loggen → 수신·파싱 → Journal → 저장 → 검색) 그림과 자주 나오는 말(eps, p50/p95 등)이 있다.
- **결과 표마다 바로 아래**에 **한눈에 보기**(측정값에서 계산한 2~4줄 요약)와 **지표 설명**(지표 | 구간 | 뜻 | 읽는 법)이 있다. 먼저 한눈에 보기를 읽는다.
- 한눈에 보기는 차이가 10% 안이면 "비슷하다"로 적고, 숫자로 단정할 수 없는 해석은 "~일 수 있다"로 적는다. 값이 없으면 그 문장을 내지 않는다.
- 설명 문구는 `tools/bench/explain.go`의 `metricDocs` 한 곳에 있다. 지표를 더하면 여기에도 설명을 넣는다(테스트가 빠진 설명을 잡는다).

## 6. RAID rebuild 중 측정 (어플라이언스만, 선택)

패키지는 rebuild를 자동으로 걸지 않는다. 사람이 디스크 하나를 빼고 rebuild를 시작한 상태에서
`PHASES=d3 REPEAT=1`로 한 번 더 돌리고, 결과 폴더 이름에 `rebuild`를 붙여 함께 돌려준다.
rebuild가 측정 도중에 끝나면 그 사실을 적어 준다.

## 7. 문제가 생기면

- `logs/` 아래 프로세스 로그를 본다(`ingest-*.log`, `server-*.log`, `store-lucene-*.log`, `clickhouse.log`).
- 포트가 겹치면 `bench.conf`의 `CH_HTTP_PORT`·`CH_NATIVE_PORT`를 바꾼다. 나머지 포트는 `run-bench.sh` 머리의 상수다.
- 결과 폴더와 `run.out`을 그대로 돌려주면 lead가 원인을 본다.
