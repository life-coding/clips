# 검색·통계 질의 목록과 직접 실행 안내 (I1)

ClickHouse와 Lucene의 검색·통계 속도를 **"어떤 화면 질의를, 어떤 조건으로, 얼마나 쌓인 데이터에서, 실시간 수신 중에"** 비교하기 위한 질의 목록이다.
어플라이언스에서 **사람이 직접** 돌리고 결과를 남길 수 있게 만들었다(docker·Go 없이 `bash`·`curl`·`awk`만 쓴다).

| 파일 | 뜻 |
|---|---|
| [tools/bench/catalog/queries.json](../../tools/bench/catalog/queries.json) | **질의 목록 원본(단일 출처).** bench와 사람이 같은 목록을 쓴다 |
| [tools/bench/catalog/queries.tsv](../../tools/bench/catalog/queries.tsv) | 위 목록을 셸이 읽기 쉽게 펼친 것. `bench catalog export`가 만든다. 손으로 고치지 않는다 |
| [tools/bench/catalog/run-catalog.sh](../../tools/bench/catalog/run-catalog.sh) | 목록을 돌려 결과를 CSV에 한 줄씩 적는 스크립트 |
| `bench catalog report` | 결과 CSV → 쉬운 설명이 붙은 마크다운 표 |

측정 패키지(`clips-bench.tar.gz`)에는 `catalog/` 폴더로 들어 있다(`catalog/README.md`가 이 문서다). 패키지 없이 쓰려면 저장소의 `tools/bench/catalog/` 폴더에서 `run-catalog.sh`와 `queries.tsv` 두 파일만 복사하면 된다.

---

## 1. 한눈에 보기

- 화면 하나가 서버에 보내는 질의를 **화면이 보내는 그대로**(같은 때에 보내는지, 몇 개를 보내는지) 재현해 **"화면 한 번이 다 뜨는 시간"** 을 잰다.
- 질의마다 **변형**이 있다: 기간(최근 15분·1시간·24시간·전체 적재 구간), 결과량(흔한 값·드문 값), 페이지 크기(100·1000건).
- 한 번 돌리면 CSV에 **회차마다 한 줄**(화면 줄 1개 + 호출 줄 여러 개)이 쌓인다. 엔진을 바꿔 같은 목록을 돌리고, 두 CSV를 `bench catalog report`에 함께 주면 엔진 비교 표가 나온다.
- 화면 목록 한 페이지는 기본 **100건, 최대 1000건**이다. 목록에서 1000건을 넘는 페이지 크기는 거절한다(대량 내보내기 Q6만 예외).

## 2. 질의 목록

모든 요청은 기존 API만 쓴다: 목록 `POST /api/v1/logs/search`, 건수·통계 `POST /api/v1/stats/query`(spec/openapi/data-query.yaml). 요청 본문은 `{"ir": <IR>, "engine": "<엔진>"}`이다.

| ID | 화면 시나리오 | 화면이 보내는 호출 | 기간 | 결과량 | 페이지 | 이 질의로 보는 것 |
|---|---|---|---|---|---|---|
| Q1.entry | 검색 화면 첫 진입 — 목록 + 전체 건수 | 동시 4개: list(목록), count(건수), histogram(막대그래프), scope(범위 트리 건수) | 15m·1h·24h·all | – | 100·1000 | 사람이 검색 화면을 처음 열 때 기다리는 시간 |
| Q1.count | 건수만 | count | 15m·1h·24h·all | – | – | "총 N건"만 얼마나 빨리 나오나 |
| Q1.next | 다음 페이지(2쪽) | list(커서) | 1h·24h·all | – | 100·1000 | '다음'을 한 번 눌렀을 때 |
| Q1.deep | 깊은 페이지(10쪽) | list(커서) | 24h·all | – | 100·1000 | '다음'을 9번 눌렀을 때. 깊어질수록 느려지나 |
| Q2 | 조건 검색 — 필드 일치 + 건수 | 동시 3개: list, count, histogram | 15m·1h·24h·all | 흔한·드문 | 100 | action·dst_port가 같은 로그 |
| Q3 | 조건 검색 — IP 이력 + 건수 | 동시 3개 | 15m·1h·24h·all | 흔한·드문 | 100 | 출발지나 목적지가 그 IP인 로그 |
| Q4 | 조건 검색 — 부분 일치 + 건수 | 동시 3개 | 15m·1h·24h·all | 흔한·드문 | 100 | URL에 글자 일부가 들어간 로그(무거운 편) |
| Q5 | 조건 검색 — 복합 조건 + 건수 | 동시 3개 | 15m·1h·24h·all | 흔한·드문 | 100 | 장비·공격명·국가·심각도·필드 있음·부정을 섞은 위협 로그 검색(I3: 정책 조건을 공격명으로 — 정책은 트래픽에만, 심각도는 위협에만 있어 둘을 함께 걸면 늘 0건이었다) |
| Q12 | 조건 검색 — 세션 추적 + 건수 | 동시 3개 | 15m·1h·24h·all | 흔한·드문 | 100 | session_id 하나로 여러 장비 로그를 시간순으로 |
| Q6 | 대량 내보내기 | export 1개(최대 10만 건, 열 10개) | 24h·all | – | – | 큰 결과를 끝까지 받는 시간 |
| Q7.src | 통계 — 출발지 IP Top 10 | 1개 | 1h·24h·all | – | – | Top-N |
| Q7.sig | 통계 — 공격명 Top 10 | 1개 | 1h·24h·all | – | – | 조건 + Top-N |
| Q7.dev | 통계 — 모듈 하나의 장비 고유 필드 Top 10 | 1개 | 24h | – | – | 장비 고유 필드 저장 방식의 비용 |
| Q8.5m | 통계 — 시계열 5분(장비별 상위 5) | 1개 | 1h·24h | – | – | 시계열 + 계열 나누기 |
| Q8.1d | 통계 — 시계열 일별 차단 건수 | 1개 | all | – | – | 긴 기간 시계열 |
| Q9 | 통계 — 다차원(국가 × 공격명 × 장비) | 1개 | 24h·all | – | – | 여러 기준으로 묶기 |
| Q10 | 통계 — 고유 출발지 IP 수 | 1개 | 1h·24h·all | – | – | 고유값 개수(근사) |
| Q11 | 대시보드 동시 — 위젯 10개 × 사용자 5명 | 사람마다 동시 10개, 5명이 같은 때에 | 1h·24h | – | – | 여러 사람이 대시보드를 같이 열 때 |

변형 이름은 `<기간>[.<결과량>][.p<페이지 크기>]`이다. 예: `24h.rare`, `1h.p1000`. 전체 목록(134개)은 `./run-catalog.sh --list`로 본다.

### 2.0 검색 종류 행렬 (I3)

사용자 요청은 "검색 종류마다 두 엔진"이다. 목록 맨 위 `search_types`가 검색 종류 30개(행렬의 줄)를 정하고, 시나리오마다 `types`로 무엇을 재는지 적는다.
`status: gap`인 종류는 IR v0으로 쓸 수 없어 시나리오가 없다 — 리포트 행렬에 "IR v0에 없음 — 이유"로 남겨 비교에서 빠진 것을 숨기지 않는다.

| 묶음 | 검색 종류(id) | 재는 시나리오 |
|---|---|---|
| 목록 | 목록·페이지(`list_page`), 건수만(`count_only`), 대량 내보내기(`export`) | Q1.*, Q6, M.attacks.open |
| 조건 | 필드 일치(`exact`), AND(`and_combo`), OR(`or_combo`), NOT(`not_combo`), IP 이력(`ip_history`), IN 목록(`in_list`), IP 대역 CIDR(`cidr`), 수 범위(`numeric_range`) | Q2·Q3·Q5·Q12, M.in, M.cidr, M.numrange, M.or, M.not |
| 글자 | 부분 일치(`contains`), 시작 일치(`prefix`) | Q4, M.contains.sig, M.prefix |
| 글자 — IR에 없음 | 끝 일치(`suffix`), 와일드카드(`wildcard`), 정규식(`regex`), 원문 자유 검색(`free_text`) | 없음(gap) |
| 정렬 | 시각 아닌 칸 정렬(`sort_non_time`) | Q5, M.sort.bytes |
| 통계 | Top N, 시계열, 다차원 묶기, 고유 수, 조건 건 통계(`stats_filtered`), 대시보드 동시 | Q7~Q11, M.stats.filt |
| 긴 기간 | 30일(`long_range`), 되돌아보기(`lookback`, S12) | M.long, M.lookback (기간 축 `30d`) |
| S13 기능 | 집계 뒤 조건(`having`), 백분위(`percentile`) | M.having(q20), M.pct(q23), M.entities.new(q22) |
| 원천 | 공격 단위(`source_attacks`), 개체 단위(`source_entities`) | M.attacks·.ts·.open, M.entities.new·.rare — lucene은 이 원천을 알리지 않아 "미지원(예상)" |

**결과 확인(`expect`).** 시나리오에 `{"part", "field": rows|count, "min", "unsupported": [엔진]}`을 두면 리포트가 그 호출의 행 수·건수가 최소 이상인지 적는다.
빈 결과로 빨리 끝난 엔진이 "이긴" 것처럼 보이지 않게 하려는 것이다. `unsupported`에 적은 엔진의 `unsupported-capability` 오류는 실패가 아니라 "미지원(예상)"이다.
엔진이 둘 이상이면 같은 변형의 건수가 같은지(엔진 건수 일치)도 센다 — 다르면 한쪽이 틀린 답이다(근사 지표는 조금 다를 수 있다).

**값 고르기 추가.** `sigpre`(공격명 앞 6글자, 새 변환 `prefix`), `sigmid`(공격명 가운데 8글자, `middle`).

### 2.1 화면이 호출을 어떻게 보내나 (재현 근거)

`web/apps/poc-console`의 코드를 그대로 따랐다.

- **검색 화면 첫 진입**(`SearchPage.tsx`): 조건이 바뀌면 목록(`logs/search`)과 건수(`stats/query` count)를 **기다리지 않고 함께** 보낸다. 히스토그램(`time_series`)은 따로 같은 때에 보내고, 범위 트리 건수(`group_by device_type·category·module_id`)는 **기간이 바뀔 때만** 보낸다. 첫 진입은 기간이 새로 정해지는 때라 넷 다 나간다.
- **조건 검색**(Q2~Q5, Q12): 조건만 바뀌고 기간은 그대로라 목록·건수·히스토그램 셋이 나간다.
- **다음 페이지**: 목록 요청 하나만 다시 나간다(건수·히스토그램은 다시 보내지 않는다).
- **히스토그램 간격**: 기간 길이로 정한다 — 2시간 이하 1분, 12시간 이하 5분, 7일 이하 1시간, 그보다 길면 1일(`histogram.ts`).
- **통계 화면**(`StatsPage.tsx`): 설정 하나에 요청 하나.
- 화면은 필터를 DSL 문자열로 보내고 서버가 IR로 바꾼다. 이 목록은 같은 조건을 IR로 바로 보낸다(DSL을 IR로 바꾸는 시간은 엔진과 무관하고 작다).

### 2.2 "화면 한 번이 다 뜨는 시간"

**첫 요청을 보낸 때부터, 화면이 보낸 요청 가운데 마지막 응답의 본문을 끝까지 받은 때까지**다.

- 호출이 여럿인 화면(같은 때에 보내는 화면): 가장 늦게 끝난 호출까지.
- 호출이 하나인 화면: 그 호출의 시간(curl이 잰 값).
- 페이지 이동: 앞 페이지를 읽어 커서를 얻는 시간은 넣지 않는다. 마지막 페이지 요청만 잰다.
- 브라우저가 그리는 시간은 들어가지 않는다(엔진 비교에는 상관없다).
- 동시 화면의 시간에는 스크립트가 curl을 띄우는 비용이 조금(보통 수 ms) 들어간다. 두 엔진에 똑같이 들어가므로 비교에는 문제없다. 호출별 줄의 `client_ms`는 curl이 잰 값이라 이 비용이 없다.

### 2.3 기간 축

| 값 | 뜻 |
|---|---|
| `15m`, `1h`, `24h` | 기준 시각에서 그만큼 앞까지 |
| `all` | 적재한 전체 구간(가장 오래된 이벤트 ~ 가장 최근 이벤트) |

**기준 시각**(`--anchor`): `auto`(기본)는 시작할 때 가장 최근 이벤트의 시각에 고정한다. 과거 날짜로 채운 데이터에도 "최근 15분"에 데이터가 있게 하려는 것이다.
실시간 수신 중에 "지금부터 15분"을 재고 싶으면 `--anchor now`를 준다(회차마다 지금으로 다시 잡는다). 대시보드의 `recv_time` 위젯은 언제나 지금 기준이다.

### 2.4 결과량 축 — 값 고르는 방법

조건 검색(Q2·Q3·Q4·Q5·Q12)의 값은 **그 변형의 기간 안 데이터에서** 고른다. 예제 값을 그대로 쓰면 생성 데이터에 없어 0건이 나오고, 0건으로 잰 시간은 엔진이 일을 덜 해 빠르게 보이기 때문이다.

| 결과량 | 고르는 방법 |
|---|---|
| 흔한 값(`common`) | 고를 필드로 묶어 건수가 **가장 많은** 값 |
| 드문 값(`rare`) | 고를 필드로 묶어 건수가 **가장 적은**(1건 이상) 값 |

| 질의 | 고르는 필드 | 덧붙임 |
|---|---|---|
| Q2 | (action, dst_port) 짝 | 짝으로 골라야 두 조건을 AND로 묶어도 결과가 있다 |
| Q3 | src_ip | 출발지·목적지 어느 쪽이든 그 IP |
| Q4 | url | 고른 URL의 **가운데 일부**(앞 1글자를 빼고 최대 8글자)를 부분 일치 값으로 쓴다 |
| Q5 | (device_id, signature, src_country) | 나머지 조건(심각도 4 이상, user 있음, 허용 아님)을 건 채로 고른다 |
| Q12 | session_id | |

- 고르는 질의는 `stats/query`의 `group_by`(건수 순 정렬, 1줄)다. 고르는 시간은 측정에 넣지 않는다.
- 고르지 못하면(그 기간에 값이 없거나 오류) 목록의 기본값을 쓴다. 고른 값과 실패는 `<결과>.csv.notes`에 남는다. 다시 잴 때 같은 값을 확인할 수 있다.
- 드문 값은 짧은 기간(15분)에 결과가 0건일 수 있다. 그 줄은 `empty=yes`로 표시하고 리포트에 ⚠️로 나온다. **엔진 비교에서 뺀다.**

---

## 3. 실행

### 3.1 준비

| 항목 | 내용 |
|---|---|
| 명령 | `bash`(4 이상, 5 권장), `curl`, `awk`, `grep`, `sed`, GNU `date` |
| clips-server | 비교할 엔진이 설정돼 있고, 엔진마다 **같은 데이터**가 적재돼 있다 |
| 수신 부하 | 실시간 수신 중에 재려면 **외부 기계의 loggen**으로 보낸다. 보내는 eps를 적어 두었다가 `--eps`로 준다 |
| 다른 작업 | 측정 중에는 다른 부하를 멈춘다. 두 엔진을 같은 때에 재지 않는다 |

### 3.2 기본 실행

```bash
cd clips-bench/catalog        # 또는 tools/bench/catalog
SERVER=http://127.0.0.1:18080 # clips-server 주소

# 목록 보기 (서버 없이 된다)
./run-catalog.sh --list

# ClickHouse 전체 목록: 변형마다 워밍업 1회 + 5회
./run-catalog.sh --server "$SERVER" --engine clickhouse --env appliance-raid5 \
  --eps 2000 --out results/catalog-$(date +%Y%m%d).csv

# 같은 조건으로 Lucene
./run-catalog.sh --server "$SERVER" --engine lucene --env appliance-raid5 \
  --eps 2000 --out results/catalog-$(date +%Y%m%d).csv
```

자주 쓰는 인자:

| 인자 | 뜻 | 기본 |
|---|---|---|
| `--repeat N` | 변형마다 잴 횟수 | 5 |
| `--warmup N` | 먼저 돌리고 `w1`..로 적는 횟수(통계에서 뺀다) | 1 |
| `--only Q1.entry,Q2` | 돌릴 시나리오만 | 전부 |
| `--periods 1h,24h` | 돌릴 기간만 | 전부 |
| `--volumes common` | 돌릴 결과량만 | 전부 |
| `--anchor auto\|now\|시각` | 기간의 끝(§2.3) | auto |
| `--loaded N` | 적재 건수를 직접 적는다. 비우면 시작할 때 서버에 센다 | 자동 |
| `--cold-cmd '명령'` | 변형마다 첫 실행 직전에 돌릴 명령(§4) | 없음 |
| `--timeout 초` | 요청 하나의 제한 시간 | 300 |

**소요 시간**: 전체 목록(81개 변형 × 6회)은 질의 속도에 따라 수십 분~몇 시간이다. 처음에는 `--only Q1.entry,Q2,Q7.src --repeat 3`처럼 좁혀 돌려 본다.

### 3.3 curl로 직접 실행

스크립트가 고른 값과 기간을 채운 **그대로 복사해 쓰는 curl 명령**을 보여 준다.

```bash
./run-catalog.sh --server "$SERVER" --engine clickhouse --print-curl Q2 24h.common
```

손으로 쓸 때의 기본 모양(기간은 직접 바꾼다). `-w`가 HTTP 상태와 client 시간(초)을 찍는다:

```bash
SERVER=http://127.0.0.1:18080
ENGINE=clickhouse
FROM=2026-12-02T00:00:00Z
TO=2026-12-03T00:00:00Z

# Q1.entry 24h.p100 — 화면 첫 진입: 아래 네 요청을 같은 때에 보낸다
start=$(date +%s%N)
curl -sS -o list.json -w 'list %{http_code} %{time_total}s\n' -X POST "$SERVER/api/v1/logs/search" \
  -H 'Content-Type: application/json' --data-binary '{"ir":{"version":"v0","time_range":{"field":"event_time","from":"'$FROM'","to":"'$TO'"},"sort":[{"field":"event_time","order":"desc"}],"limit":100},"engine":"'$ENGINE'"}' &
curl -sS -o count.json -w 'count %{http_code} %{time_total}s\n' -X POST "$SERVER/api/v1/stats/query" \
  -H 'Content-Type: application/json' --data-binary '{"ir":{"version":"v0","time_range":{"field":"event_time","from":"'$FROM'","to":"'$TO'"},"aggregation":{"kind":"count"}},"engine":"'$ENGINE'"}' &
curl -sS -o hist.json -w 'histogram %{http_code} %{time_total}s\n' -X POST "$SERVER/api/v1/stats/query" \
  -H 'Content-Type: application/json' --data-binary '{"ir":{"version":"v0","time_range":{"field":"event_time","from":"'$FROM'","to":"'$TO'"},"aggregation":{"kind":"time_series","interval":"1h","metrics":[{"op":"count"}]}},"engine":"'$ENGINE'"}' &
curl -sS -o scope.json -w 'scope %{http_code} %{time_total}s\n' -X POST "$SERVER/api/v1/stats/query" \
  -H 'Content-Type: application/json' --data-binary '{"ir":{"version":"v0","time_range":{"field":"event_time","from":"'$FROM'","to":"'$TO'"},"aggregation":{"kind":"group_by","fields":["device_type","category","module_id"],"metrics":[{"op":"count"}],"limit":2000}},"engine":"'$ENGINE'"}' &
wait; echo "화면 시간: $(( ($(date +%s%N) - start) / 1000000 )) ms"

# Q1.count 24h — 건수만
curl -sS -w '%{http_code} %{time_total}s\n' -X POST "$SERVER/api/v1/stats/query" \
  -H 'Content-Type: application/json' --data-binary '{"ir":{"version":"v0","time_range":{"field":"event_time","from":"'$FROM'","to":"'$TO'"},"aggregation":{"kind":"count"}},"engine":"'$ENGINE'"}'

# Q7.src 24h — 출발지 IP Top 10
curl -sS -w '%{http_code} %{time_total}s\n' -X POST "$SERVER/api/v1/stats/query" \
  -H 'Content-Type: application/json' --data-binary '{"ir":{"version":"v0","time_range":{"field":"event_time","from":"'$FROM'","to":"'$TO'"},"aggregation":{"kind":"top_n","field":"src_ip","metric":{"op":"count","alias":"events"},"order":"desc","limit":10}},"engine":"'$ENGINE'"}'
```

- **다음 페이지**: 앞 응답의 `"next_cursor":"..."` 값을 IR 안에 `"page":{"cursor":"..."}`로 넣어 같은 요청을 다시 보낸다. 10쪽은 이것을 9번 되풀이한 뒤 마지막 요청만 잰다.
- 조건 검색의 값(IP, session_id 등)은 `--print-curl`이 고른 값을 쓰거나, 아래 고르는 질의를 직접 보내 첫 줄을 쓴다(흔한 값은 `desc`, 드문 값은 `asc`):

```bash
curl -sS -X POST "$SERVER/api/v1/stats/query" -H 'Content-Type: application/json' --data-binary \
  '{"ir":{"version":"v0","time_range":{"field":"event_time","from":"'$FROM'","to":"'$TO'"},"filter":{"field":"src_ip","op":"exists"},"aggregation":{"kind":"group_by","fields":["src_ip"],"metrics":[{"op":"count","alias":"n"}],"sort":[{"key":"n","order":"desc"}],"limit":1}},"engine":"'$ENGINE'"}'
```

### 3.4 응답에서 읽는 것

| 값 | 어디에 | 뜻 |
|---|---|---|
| client 시간 | curl `-w %{time_total}` | 요청을 보내고 본문을 끝까지 받은 시간. 사람이 느끼는 시간에 가장 가깝다 |
| `took_ms` | 응답 `meta.took_ms` | 서버가 잰 엔진 실행 시간. 네트워크·브라우저 시간은 빠진다 |
| `store_took_ms` | 응답 `meta.store_took_ms` | 저장소 프로세스 안에서 잰 시간. 엔진이 모르면 `null` |
| rows | 응답 `meta.returned_rows` | 이 응답에 담긴 행 수 |
| 건수 | 건수 요청 응답 `result.rows[0][0]` | 같은 조건의 전체 건수 |

client 시간 − `took_ms` ≈ 전송·직렬화 시간. `took_ms` − `store_took_ms` ≈ server ↔ 저장소 사이 비용.

---

## 4. 첫 실행(캐시 없음)과 반복 실행 구분

같은 질의를 되풀이하면 OS 페이지 캐시와 엔진 캐시 덕에 빨라진다. 어플라이언스(HDD RAID 5)에서는 **처음 한 번**의 차이가 크다.

- 결과 CSV의 `cache` 칸: `cold`(`--cold-cmd`를 돌린 직후), `first`(캐시를 비우지 않은 채 그 변형을 처음 돌림), `warm`(그 뒤).
- 리포트의 **첫 실행** 칸이 cold/first 회차의 화면 시간이고, **p50/p95**는 워밍업을 뺀 반복 회차다.

캐시를 비우는 확실한 방법은 리눅스 페이지 캐시를 버리는 것인데 **root가 필요하다**:

```bash
./run-catalog.sh ... --cold-cmd 'sync; echo 3 | sudo tee /proc/sys/vm/drop_caches >/dev/null'
```

root를 쓸 수 없으면 아래 중 하나를 쓰고, 무엇을 썼는지 기록 양식에 적는다.

| 방법 | 지우는 것 | 주의 |
|---|---|---|
| 엔진 프로세스 재시작(ClickHouse, store-lucene) | 엔진 안 캐시(마크·쿼리 캐시, Lucene 필드 캐시 등) | 페이지 캐시는 남는다. 재시작 뒤 준비될 때까지 기다리는 명령을 함께 넣는다 |
| 큰 파일 읽기로 페이지 캐시 밀어내기 | 페이지 캐시 대부분 | 메모리보다 큰 파일이 필요하다. 예: `--cold-cmd 'cat /data/big-dummy.bin >/dev/null'`(메모리의 1.5배 크기 파일을 미리 만든다) |
| 변형마다 첫 실행만 비교 | 없음(`first`) | 앞 변형이 같은 데이터를 읽었으면 이미 캐시에 있다. 기간이 다른 변형을 번갈아 볼 때만 의미가 있다 |
| 측정 전 기계 재부팅 후 한 번만 돌리기 | 전부 | 가장 확실하지만 오래 걸린다. `--repeat 1 --warmup 0`으로 첫 실행 줄만 얻는다 |

`--cold-cmd`가 실패해도 측정은 계속되고 경고만 남는다(`cache=cold`는 그대로 적힌다). 명령이 제대로 도는지 먼저 손으로 확인한다.

---

## 5. 결과 CSV (기록 양식)

머리글은 고정이다. 손으로 기록할 때도 같은 열을 쓰면 `bench catalog report`로 표를 만들 수 있다.

```
ts,env,engine,loaded_events,ingest_eps,scenario,variant,round,user,part,client_ms,took_ms,store_took_ms,rows,count,empty,cache,error
```

| 열 | 뜻 |
|---|---|
| `ts` | 그 회차를 시작한 시각(UTC) |
| `env` | 환경 이름(`--env`). 다른 환경의 숫자는 리포트에서 섞지 않는다 |
| `engine` | 엔진 |
| `loaded_events` | 적재 건수(시작할 때 센 값 또는 `--loaded`) |
| `ingest_eps` | 그때 걸린 수신 부하(사람이 적은 값). 비면 적지 않았다 |
| `scenario`, `variant` | 시나리오 ID와 변형(§2) |
| `round` | 회차. `w1`..은 워밍업(통계에서 뺀다), `1`..은 측정 |
| `user` | 사용자 번호. Q11만 1~5, 나머지는 1 |
| `part` | `screen`(화면 전체) 또는 호출 이름(`list`, `count`, `histogram`, `scope`, `export`, `stats`, `w1`..`w10`) |
| `client_ms` | screen 줄은 화면 한 번이 다 뜬 시간, 호출 줄은 curl이 잰 시간(ms) |
| `took_ms`, `store_took_ms` | 응답의 값. screen 줄은 가장 느린 호출의 값. 비면 엔진이 모른다(0이 아니다) |
| `rows` | 담긴 행 수. screen 줄은 목록의 값 |
| `count` | 건수(Q10은 고유값 개수) |
| `empty` | 0건이면 `yes`. screen 줄은 어느 호출이든 0건이면 `yes` |
| `cache` | `cold` / `first` / `warm`(§4) |
| `error` | 실패했으면 이유(HTTP 상태와 응답 앞부분, curl 종료 코드). 이 회차의 시간은 통계에서 뺀다 |

자주 보는 오류: `curl 28`(제한 시간), `curl 18`(본문이 끝나기 전에 끊김 — 서버가 스트리밍 중 실패를 알리는 방법), `HTTP 422`(엔진이 그 질의를 못 하거나 상한을 넘음).

### 5.1 사람이 함께 적는 것

CSV 옆에 아래를 적어 결과 폴더에 같이 둔다.

| 항목 | 예 |
|---|---|
| 환경 이름 / 날짜 | appliance-raid5 / 2026-12-10 |
| 기계 | CPU, RAM, 디스크(RAID 구성), OS |
| 적재 방법과 양 | loggen 명령, 며칠치, 엔진별 적재 건수 |
| 수신 부하 | loggen 명령과 eps(없으면 "수신 없음") |
| 엔진 설정 | 메모리 상한(`STORE_MEM_MB` 등) |
| 캐시 비우기 방법 | drop_caches / 재시작 / 없음 |
| 특이사항 | 오류, 중간에 멈춘 일, 다른 부하 |

## 6. 결과를 표로 만들기

```bash
bin/bench catalog report -in results/catalog-20261210.csv -out results/catalog-20261210.md
# 엔진별로 파일을 나눴다면 -in을 여러 번 준다
```

리포트에는 **한눈에 보기**(변형마다 화면이 더 빨리 뜬 엔진 수, 오류·빈 결과 수), **검색 종류 행렬**(I3 — 줄 = 검색 종류, 칸 = 뜻·읽는 법·시나리오·엔진별 화면 p50·결과 확인·엔진 건수 일치, IR에 없는 종류는 이유와 함께),
**지표 설명**(칸마다 뜻과 읽는 법), 환경별 **측정 조건**, 시나리오별 표(화면 p50/p95, 첫 실행, took, store, rows, 건수, 호출별 p50, 빈 결과, 오류, 결과 확인)가 나온다.
빈 결과나 오류가 난 변형은 엔진 비교 수에서 뺀다.

## 7. 목록 고치기와 확장

- 목록을 고칠 때는 `queries.json`만 고치고 `bench catalog export -out tools/bench/catalog/queries.tsv`로 셸 목록을 다시 만든다. `go test ./tools/bench/`가 ID 중복, 모든 요청 본문이 spec(`data-query.yaml`의 요청 스키마 + `spec/ir` JSON Schema)에 맞는지, TSV가 최신인지 검사한다.
- 목록의 모르는 칸은 거절한다(조건이 빠진 채 조용히 돌지 않게).
- **다음 작업에서 넣을 자리**(이번 범위 밖): 질의별 자원 사용량은 시나리오에 `measure`(예: `{"resources": ["cpu","rss","disk_read"]}`)를 더하고 실행기가 회차 앞뒤로 `/proc`·지표 API를 읽어 CSV 열을 늘린다. 적재량 확대·수신 부하 단계는 목록 맨 위에 `stages`(예: `[{"id":"30d-2k","loaded_days":30,"ingest_eps":2000}]`)를 더해 변형 축 하나로 펼친다. 지금 CSV의 `loaded_events`·`ingest_eps` 열이 그 단계를 구분하는 열이다.

## 8. 알려진 한계

- 동시 화면의 시간에는 curl을 띄우는 비용(보통 수 ms)이 들어 있다(§2.2). 아주 빠른 질의(수 ms)끼리의 비교는 호출별 줄을 본다.
- 적재 건수는 시작할 때 한 번 센다. 실시간 수신 중에는 측정하는 동안 늘어난다.
- 고르는 질의 자체가 엔진마다 다른 값을 고를 수 있다(같은 건수의 값이 여럿일 때). 두 엔진의 `.notes`에서 고른 값을 확인한다.
- `store_took_ms`는 엔진이 모르면 비어 있다(WSL 1차 측정 때 ClickHouse가 null이었다, [wsl-2026-12-03.md](wsl-2026-12-03.md)).
- 기존 `bench query`(Q1~Q12, `run-bench.sh` 자동 측정)는 그대로 둔다. 이 목록은 사람이 직접 돌리는 화면 단위 측정이고, 자동 패키지에 연결하는 일은 다음 작업이다.
