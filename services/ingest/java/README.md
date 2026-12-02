# ingest/java

ingest의 Java 구현. Go 구현(`services/ingest/go`)과 같은 범위·같은 입력·같은 출력을 구현해 언어를 비교한다
(docs/architecture.md §12 D1, §13 P3, 작업 문서 [E1](../../../docs/plan/tasks/E1.md)). PoC 결과에 따라 한쪽을 남긴다.

수신(Syslog UDP·TCP, HTTP `POST /api/v1/ingest/raw`) → 파서 선택 → CSV·LEEF 파싱 → 정규화 → Journal `received` append,
그리고 store 소비자(C3 런너 + F9 `ClickHouseStoreWriter`)로 ClickHouse 저장.

| 패키지 (`dev.clipsplatform.data.ingest.`) | 내용 |
|---|---|
| `parse` | `Catalog`(생성물 → 핫패스 표), `LineParser`(가르기·정규화·protobuf 직접 인코딩, 이벤트당 할당 0), `Convert` |
| `pipeline` | 배치 → 파싱 스레드 N개 → append 스레드 1개 → `JournalWriter`. 길이 있는 큐 = 역압. HTTP는 Commit까지 기다린다 |
| `recv` | `UdpReceiver`, `TcpReceiver`(RFC 6587, 연결마다 가상 스레드), `HttpReceiver`(jdk.httpserver), `NdjsonRaw` |
| `metrics` | `GET /internal/metrics`(ops-metrics.yaml `ProcessMetrics`, runtime `jvm`, GC 멈춤 p99) |
| `config` | 설정 파일(JSON, Go 구현과 같은 형식) |
| `app` | 조립·정상 종료(`IngestApp`), 실행(`IngestMain`), 리스너 여닫기(`Listeners`), 내부 리스너 API(`ListenerApi`) |

## 내부 API (지표 포트, 기본 `127.0.0.1:9102`)

| 경로 | 내용 |
|---|---|
| `GET /internal/metrics` | `ProcessMetrics`. `process: ingest`, `instance: java`(ingest-go와 함께 띄울 때 행을 가른다) |
| `GET·POST /internal/listeners`, `GET·DELETE /internal/listeners/{id}` | 리스너 목록·추가·조회·중지 (ops-metrics.yaml, S4). 설정 파일 리스너와 API 리스너 모두. API로 연 리스너는 저장하지 않는다 |

기본 포트가 9102인 이유: ingest-go(9101)와 같은 호스트에 함께 띄운다(ops-metrics.yaml "프로세스 구분과 지표 포트").
리스너 API는 `data.ingest.metrics_addr`가 **루프백일 때만** 연다(아니면 404) — 인증을 전송 계층에 맡기기 때문이다.

리스너 추가 규칙(ingest-go D2와 같다): 바인드가 끝난 뒤 `201`, 열지 못하면 흔적을 남기지 않는다. id는 `<protocol>-<port>`.

| 경우 | 응답 |
|---|---|
| 본문이 ListenerSpec과 다르다(모르는 칸, `device_type`이 null·pattern 밖, `format_version` 32자 초과), `enabled: false` | `400 common.bad-request` |
| 본문 64 KiB 초과(끝까지 읽지 않는다) | `413 common.payload-too-large` |
| 같은 protocol·port가 이미 있다(bind가 달라도), OS가 주소 사용 중 | `409 data.ops.listener-port-in-use` |
| 1024 미만 포트, bind가 IP 리터럴이 아니거나 이 호스트 주소가 아니다, `tls`, `tls_profile`, `device_type` 없음·모름, 파서를 하나로 고를 수 없음, 상한 `data.ingest.listeners.max`(기본 32, 설정 + API 합산) | `422 data.ingest.listener-rejected` |

## 실행

```bash
./gradlew :services:ingest:java:installDist
services/ingest/java/build/install/ingest-java/bin/ingest-java -config services/ingest/java/ingest.example.json
```

설정 예: [ingest.example.json](ingest.example.json). `data.ingest.*`·`data.journal.*` 키는 Go와 같다. 저장은 F9의 키
(`data.store.clickhouse.*`·`data.store.runner.*`, 그 모듈 README §1)를 그대로 쓰고 `data.store.clickhouse.database`가 있을 때만
띄운다. 비밀번호는 `data.store.clickhouse.password_env`에 환경 변수 이름만 적는다(ingest가 읽어 넘긴다). 테이블은 배포가
`schema/ddl/clickhouse/create.sql`로 만든다(F9 README §1).

## 테스트

```bash
./gradlew :services:ingest:java:test              # 골든·적대적·할당·프로세스 안 왕복 (외부 서비스 없음)
./gradlew :services:ingest:java:integrationTest   # loggen(Go) → ingest-java → Journal → ClickHouse(clips_e)
```

통합 테스트는 PATH의 `go`(또는 `GO`)로 loggen을 빌드하고, ClickHouse는 `CLICKHOUSE_URL`·`CLICKHOUSE_USER`·`CLICKHOUSE_PASSWORD`
(기본은 deploy/compose의 개발용 가짜 값)로 붙는다. **리눅스에서 돌린다** — Windows에서는 Journal writer가 reader가 연 `head`를
바꿔치지 못한다(E1 결과 절 남은 문제).
