# MVP 점검 A — 수신·저장·전송·롤업·시스템 (mvp-gap-a)

| 항목 | 값 |
|---|---|
| 기준 | [mvp-goals.md](../mvp-goals.md) 확정 v1 — §3.1 `MG-IN`, §3.2 `MG-ST`, §3.11 `MG-SY`, §3.12 `MG-FW`, §3.13 `MG-PA` |
| 기준 커밋 | develop `13ec7c3` (2026-12-21) |
| 방법 | 코드·화면 경로·기존 측정 리포트(docs/poc/)만 봤다. **새 부하 측정은 하지 않았다.** 코드는 고치지 않았다 |
| 판정 | **됨**(기준 충족) / **부족**(일부 있음) / **없음** / **확인 필요**(측정치가 없거나 조건이 다름). MVP 칸이 `–`인 번호는 세지 않았다 |

> **쉬운 요약.**
> - **장비를 붙이는 일**은 뼈대가 다 있다. 장비 등록, 미등록 장비 목록에서 바로 등록, 설정을 바꿔도 수신이 안 끊기는 구조가 있다. 그런데 "로그가 왜 안 들어오나"를 한곳에서 알려 주지 않고, 등록 직후 **그 장비의 로그만** 찾아볼 수 없다.
> - **새 로그 형식 정의**는 화면이 있지만 샘플을 **붙여넣는 칸이 없고**, 정확도를 잰 자동 매핑 엔진(A7)이 화면에 연결되지 않았다.
> - **저장 속도(2만 eps 24시간, 검색까지 10초)**는 기준 하드웨어(4코어/16GB)에서 잰 적이 없다. 개발 PC에서는 들쭉날쭉했다(WSL 정속 2만 → 1.2만에서 밀림, macOS 10코어 → 통과).
> - **잃지 않기·디스크**가 가장 약하다. DB가 8분 넘게 멈추면 저장이 **스스로 다시 시작하지 않고**, 디스크 상한에서 오래된 것을 지우는 장치가 ClickHouse 쪽에 없으며, Journal이 차면 **수신이 멈춘다**.
> - **선통계(롤업)**는 테이블 10개·MV 36개가 매 저장마다 함께 돈다. 왜 필요한지(K 번호)가 적혀 있지 않고, 롤업을 뺀 측정이 없어 수신 부하에 주는 몫을 모른다.
> - **로그 전송**은 구조(Journal을 각자 읽는 소비자)는 맞게 서 있으나 forwarder 코드는 없다. **설치 패키지·백업·업그레이드 되돌리기·기본 알람**도 아직 없다.

### 판정 개수

| 영역 | 됨 | 부족 | 없음 | 확인 필요 | 합 |
|---|---:|---:|---:|---:|---:|
| MG-IN 수신 정의 | 5 | 4 | 1 | 1 | 11 |
| MG-ST 저장 | 0 | 6 | 1 | 3 | 10 |
| MG-FW 로그 전송 | 1 | 0 | 4 | 0 | 5 |
| MG-PA 선통계 | 0 | 4 | 0 | 1 | 5 |
| MG-SY 시스템 운영 | 0 | 2 | 3 | 0 | 5 |
| **합** | **6** | **16** | **9** | **5** | **36** |

경로 약어: `ING` = `services/ingest/go/internal`, `OPS` = `services/server/app-visibility-ops/src/main/java/dev/clipsplatform/app/visibility/ops`, `UI` = `web/apps/poc-console/src`, `J` = `journal/go`.

---

## 1. MG-IN 수신 정의

| 번호 | 기준 요약 | 판정 | 근거 | 차이와 할 일 | 크기 |
|---|---|---|---|---|---|
| IN-G1 | 장비 등록 → syslog 대상 설정 → 첫 로그가 화면에 | 부족 | 등록: `OPS/DeviceEndpoints.java:41-125`, 화면 `/system/devices`(`UI/pages/DevicesPage.tsx:169,196`). 수신 확인: `/monitor/devices`(`UI/pages/MonitorDevicesPage.tsx`). 그 화면의 "로그" 링크는 **장비 유형**으로 15분 검색을 연다 — 장비 ID 검색은 P2로 남아 있다(`MonitorDevicesPage.tsx:1-7`) | 등록 화면 안에서 "첫 로그 대기 → 도착" 표시, 장비 하나로 좁힌 검색 링크 | M |
| IN-K1 | 화면 3개·5분, 파서를 고르지 않는다 | 부족 | 파서 미선택은 됨: `log_type_id: null`이면 장비 유형 기본값(`UI/devices/model.ts:80,261`, `services/server/device-registry/.../DeviceRegistry.java:349`). 화면은 Devices → Ingestion Status(리비전 적용 확인) → Monitor Devices → Search 로 4개. 5분은 잰 적 없다 | 등록 화면에서 적용·첫 수신까지 보여 주면 2~3개로 준다. 사용자 시나리오로 시간 측정 | M |
| IN-K2 | "미등록 장비 N대" + 거기서 바로 등록 | 됨 | `GET /api/v1/devices/unregistered`(`OPS/DeviceEndpoints.java:271-334`), 타일·표·"이 장비 등록" 버튼이 폼을 채운다(`DevicesPage.tsx:158,189-192,416-480`) | 짐작한 장비 유형(`guessed_device_type_code`)이 늘 null — 유형도 미리 채우면 좋다. 타일이 Devices 화면에만 있다(명세는 Status·Monitor에도) | S |
| IN-K3 | 안 들어오는 이유: 포트 미수신 / 미등록 / 파싱 실패 / 형식 불일치 | 부족 | 조각은 있다: 리스너 `error`와 이유(`UI/pages/ListenersPage.tsx:91-149`), 파싱 실패·모듈별 계수(`UI/pages/IngestionStatusPage.tsx:279-291,435`), 미등록 표. 장비 상태는 수신 중·끊김·받은 적 없음뿐이고 **이유가 없다**(`UI/devices/model.ts:29-34`) | 장비 행에 "왜"를 붙인다: 리스너 상태 + 그 IP의 미등록 계수 + 그 장비의 파싱 실패·격리 후보를 묶어 한 줄 진단 | M |
| IN-G2 | 샘플 붙여넣기 → 칸 분할 → 매핑 제안 → 확인 → 저장 | 부족 | 화면: Log types → `UI/onboarding/Workbench.tsx`. 샘플은 실시간 미매칭 스트림·격리분·후보에서 **고르기만** 된다(붙여넣기 칸 없음). 제안 `POST /api/v1/ingest/suggestion`, 저장·적용 `OPS/LogTypeEndpoints.java:32-113` | 붙여넣기 입력 추가(장비를 아직 못 붙인 경우를 위해). 칸 분할을 따로 보이는 단계 | M |
| IN-K4 | 30분 이내, 자동 매핑 제안 80% 이상(A7 엔진) | 확인 필요 | A7 엔진 정답 대조 일치율 **95.5%**(확정 47모듈, 표본 안), PoC 10개 95.9%(`schema/model/mappings-draft/REPORT.md:44-45`). 하지만 **화면은 A7이 아니라** 서버의 별도 `data.ingestconfig.mapping.MappingSuggester`(J5 목 포팅)를 쓴다. A7은 오프라인 Gradle 작업(`schema/generator/README.md:5-30`) | 화면 제안 엔진을 A7과 하나로 합치고, 매핑 안 한 모듈(표본 밖)로 일치율을 잰다. 30분은 사용자 시나리오로 잰다 | M |
| IN-K5 | 저장 전 미리보기, 실패 줄은 이유와 함께 | 됨 | `POST /api/v1/ingest/mapping-preview` 행별 `failed`와 이유("<형식> 형식으로 나눌 수 없다"), 칸별 오류(`services/server/data-ingest-config/.../mapping/MappingPreview.java:48-79`) | – | – |
| IN-G3 | 리스너·장비·형식을 바꿔도 수신이 안 끊긴다 | 됨 | confsync 롱폴링(`ING/confsync/snapshot.go:1-29`), 배치 경계 교체(`ING/pipeline/swap_test.go:77`), 리스너는 차이만 반영, 실패 시 앞판 유지(`ING/app/snapshot_test.go:293`) | 같은 포트 설정을 바꾸면 닫고 다시 열어 UDP가 잠깐 버려진다(ingest-config IC-N2 예외). 화면에 미리 알린다 | S |
| IN-K6 | 반영 10초 이내, 변경 중 유실 0 | 됨 | `TestSnapshotApplyAndSwap`: TCP 교체 중 유실 0, 반영 지연을 5초 목표로 잰다(`ING/app/snapshot_test.go:205-207`). 롱폴링 wait 30초지만 변경 즉시 응답 | 단위 테스트 수준이다. 2만 eps 부하 중 반영은 재지 않았다 — ST-K1 측정 때 함께 본다 | S |
| IN-G4 | UDP·TCP syslog | 됨 | UDP(RFC 5426)·TCP(RFC 6587)·HTTP(`ING/recv/*.go`, `ING/config/config.go:139,253-258`) | – | – |
| IN-G5 ○ | TLS 수신, 인증서 화면 | 없음 | TLS 리스너는 "단계 2"로 거절(`ING/config/config.go:255-256`, `ING/app/listeners.go:161-162`). `tls_profile` 칸만 있다 | ○ 항목. 하면 SY-G5 인증서 관리와 함께 | M |
| IN-G6 – | 회귀 테스트·팩 공유 | (MVP 밖) | log-onboarding-ops.md LO-R1·R5 | 아래 §6 | – |

## 2. MG-ST 저장

측정 리포트 요약(모두 **4코어/16GB가 아니다**):

| 리포트 | 환경 | 정속 2만 eps | 검색 가능 지연 p50 / p95 | 재시작 회복 |
|---|---|---|---|---|
| [engine-comparison-final.md](../../poc/engine-comparison-final.md) §2·§7 (I4) | WSL i7-8700K 12스레드 / 31 GiB | **11,756 eps에서 밀림**(5분, Journal fsync 정체 p99 최대 33.5초). 최대 지속 20,159 eps, 유실 0 | 1d 0.95 / 7.6초, 30d **1.90 / 15.7초**(병합 중) | kill -9 → 응답 1.5초, 지연 회복 24.1초 |
| [macos-2026-12-11.md](../../poc/macos-2026-12-11.md) §0·91-104행 | Apple M5 Docker VM 10코어 / 7.75 GiB, NVMe | **19,203 eps 통과**(120초, 밀림 5초), 유실 0, 최대 약 4만 | 0.93 / 1.25초 | 1.1초 |

두 측정 모두 `create.sql` 전체(롤업 MV 포함)를 깔고 쟀다(`tools/bench/package/run-bench.sh:174`).

| 번호 | 기준 요약 | 판정 | 근거 | 차이와 할 일 | 크기 |
|---|---|---|---|---|---|
| ST-G1 | 받은 로그가 곧바로 검색된다 | 확인 필요 | 위 표. 보통 1~2초, 병합 중 p95가 15초까지 | ST-K1·K2 측정으로 판정 | – |
| ST-K1 | 4c/16G에서 2만 eps **24시간** 밀림 없음 | 확인 필요 | 24시간 측정 없음. 최장 정속은 WSL 5분(실패)·macOS 120초(통과). 장비 조건이 다르다 | **어플라이언스 S(4c/16G, RAID 5)에서 2만 eps 24시간**: 적체(`lag_records`) 추이, 저장 eps, CPU·메모리, Journal fsync p99. 롤업 포함 그대로 | L |
| ST-K2 | 수신 → 검색 가능 p95 10초 | 확인 필요 | WSL 1d 7.6초(통과), 30d 15.7초(**초과**, 병합 중), macOS 1.25초 | ST-K1 측정 안에서 데이터가 쌓인 상태(30일 상당)의 p95. 넘으면 병합·배치 크기·커밋 간격(`J/store/config.go:37` 5초)을 본다 | M |
| ST-G2 | 장애에도 받은 로그를 잃지 않는다 | 부족 | 아래 K3·K4 | – | – |
| ST-K3 | 저장 프로세스·DB 재시작, **전원 차단**에서 수신 확인 로그 유실 0 | 부족 | 프로세스 장애는 됨: `TestRecoverAfterKill9`·CRC 꼬리 복구(`J/failure_test.go:50,255,313`), 최소 1회 전달(`J/journal_test.go:141`), 재전송은 `insert_deduplication_token` + MV 중복 제거(`ING/clickhouse/writer.go:475-476`). 측정에서도 유실 0. **그러나 Journal 기본 모드가 `performance`(tmpfs)**다 — 전원·OS 장애면 tmpfs 크기만큼 잃는다(`J/config.go:22-25,196-197`). 예시 설정은 `durable`(`services/ingest/go/ingest.example.json:4`). 전원 차단 시험 없음 | 제품 기본값을 `durable`로 정하거나 기준에 "performance 모드 예외"를 적는다(결정 필요). 전원 차단(VM 강제 종료) 시험을 측정 패키지에 넣는다 | M |
| ST-K4 | DB가 멈춰도 수신 계속, 돌아오면 **자동으로** 따라잡기 | 부족 | 수신·Journal은 계속된다(`ING/app/app.go:351-357`). 저장 소비자는 재시도 20번(약 8분, `J/store/config.go:39-48`) 뒤 **멈추고 다시 서지 않는다** — ingest를 재기동해야 offset부터 따라잡는다 | 저장 소비자 감독(멈추면 백오프 후 다시 띄움) + 화면·알람에 "저장 멈춤". 8분 넘는 DB 장애 시나리오 테스트 | S |
| ST-G3 | 보관 기간·디스크 상한을 정하면 알아서 지운다 | 부족 | 보관 기간: ClickHouse TTL(traffic 90일·metrics 30일·그 외 180일, `schema/ddl/clickhouse/create.sql:110,227`)과 일 파티션 삭제(`ClickHouseStoreWriter.java:264-288`). 디스크 상한: Journal만 있다 | K5 | – |
| ST-K5 | 디스크 상한에서 오래된 것부터 지우고 수신을 멈추지 않는다, 지우기 전 경고 | 부족 | Journal: spill 70%/50%, 상한 초과 시 강제 삭제 + 경고(`J/retention.go:109-153,392-411`). 하지만 tmpfs·디스크가 다 차면 **쓰기 실패 → 역압으로 수신이 멈춘다**(`TestWriteFailsWhenBothLocationsFull`, `J/failure_test.go:469`). ClickHouse 디스크 상한 삭제 없음. 지우기 **전** 경고 없음(Monitor › System의 "남은 일수 7일 미만" 색만, `UI/pages/MonitorSystemPage.tsx:41`). **추정:** `archive`가 필수 소비자인데(`J/config.go:98-103`) 구현이 없어(`J/archive.go:1`) 일반 삭제가 안 되고 늘 강제 삭제(경고 "유실 발생")로만 지워진다 | ClickHouse 디스크 상한 감시(가장 오래된 파티션부터 삭제), 상한 전 단계 경고(80%)와 기본 알람, Journal 가득 참은 수신을 멈추지 말고 가장 오래된 세그먼트를 지우는 쪽으로(결정 필요). archive 미구현이면 필수 소비자에서 뺀다 | L |
| ST-K6 | 원본 보존, 하루(17억 건) 디스크 사용량을 화면에서 | 부족 | 원본 보존 됨: 모든 카테고리 표에 `raw String CODEC(ZSTD(3))`(`create.sql:96-97` 등), 미매칭은 `log_raw`. 화면은 지금 Journal·저장소 디스크와 남은 일수뿐, **하루 사용량 이력 없음**(`MonitorSystemPage.tsx:100-127,182-188`). 참고(계산): I4의 이벤트당 180 B면 17억 건 ≈ 306 GB/일(저장소), Journal은 이벤트당 약 1.8 KiB라 같은 양이면 약 2.8 TiB/일 유입 | 일별 사용량(파티션 크기 합) 표시. 17억 건/일 기준 Journal 보관 시간과 디스크를 계획 값으로 다시 계산 | S |
| ST-G4 ○ | 원본 아카이브 | 없음 | `J/archive.go`는 인터페이스 자리만 | ○ 항목 | L |

## 3. MG-FW 로그 전송

| 번호 | 기준 요약 | 판정 | 근거 | 차이와 할 일 | 크기 |
|---|---|---|---|---|---|
| FW-G1 | 별도 프로세스가 Journal을 읽는다. 대상이 느리거나 죽어도 ST-K1·K2·K3 유지 | 됨 (설계) | **구조는 맞다.** 소비자마다 이름·offset 파일을 따로 둔다(`J/reader.go:25-49,133`). 필수 소비자는 `store`·`archive`뿐이라 `forward-*`가 뒤처져도 **Journal 삭제를 막지 않는다** — 수신·저장이 전송을 기다리지 않는다(`J/format/names.go:46-51`, `J/config.go:98-103`). `forward-*`는 기본으로 최신부터 읽는다. 레코드에 원본(`raw`)과 정규화 칸이 함께 있다(architecture.md §4.3). 설계: architecture.md §4.6(대상별 offset, 대상 장애 격리), 자원 우선순위 수신 > 저장 > … > 전송(§9). 코드: `services/forwarder/`는 README뿐(단계 3), 지금 유일한 Reader 사용처는 store(`J/store/runner.go:131`) | 설계상 남은 확인: ① 뒤처진 전송 소비자가 **spill된 디스크 세그먼트**를 읽을 때 RAID 5에서 Journal 쓰기 fsync와 다투는지(측정 필요), ② cgroup 가중치·CPU 상한이 아직 없다(설치 패키지와 함께), ③ 대상이 Journal 보관 범위보다 오래 죽으면 강제 삭제로 그 대상만 잃는다 — FW-K2 화면에 "잃은 구간"을 보여야 한다, ④ 알람 전송(FW-G3)용 `event` 스트림은 형식만 있고 쓰는 쪽이 없다. 같은 이름 reader 두 개는 못 띄운다(설계대로) | M |
| FW-G2 | 대상 + 무엇을 + 형식 3가지, 테스트 전송·미리 보기 | 없음 | 코드·화면 없음. MG-Q10 미결정 | MG-Q10이 (b)면: forwarder(Go) 최소판 — UDP·TCP 출력, 원본 그대로/정규화 JSON/syslog 형식, 장비·유형 필터(IR 재사용). 테스트 대상은 `tools/logsink` | L |
| FW-K1 | 설정 하나 화면 1개·2분 | 없음 | 같음 | 화면 시안부터(mvp-goals §5) | M |
| FW-K2 | 끊기면 쌓았다가 다시 보냄, 대상별 전송률·지연·적체가 상태 화면에, 끊기면 알람 | 없음 | 같음. Journal offset 재개는 구조로 보장된다(FW-G1) | 소비자 지표(`lag_records`·`lag_seconds`, `ING/metrics/types.go:198-199`와 같은 모양)를 forwarder도 내고 Monitor › System에 붙인다 | M |
| FW-G3 ○ | 알람·감사 등 자체 이벤트 전송 | 없음 | 알람 구현이 없다(alerting.md:3 "구현은 단계 2") | AL 구현 뒤 | M |
| FW-G4 – | 필드 편집·CEF·LEEF | (MVP 밖) | architecture.md §4.6의 ② Transform, CEF·LEEF | §6 | – |

## 4. MG-PA 선통계(롤업)

### 4.1 원칙별 판정

| 번호 | 원칙 | 판정 | 근거 | 차이와 할 일 | 크기 |
|---|---|---|---|---|---|
| PA-1 | 원본 질의가 기준을 맞추면 선통계를 만들지 않는다 | 부족 | 질의 엔진은 롤업이 못 답하면 **자동으로 원본**으로 간다(`services/server/data-store-clickhouse/.../query/ClickHouseEngine.java:504-509,1227-1306`) — 롤업을 빼도 기능은 남는다. 그러나 설계 문서는 아직 "통계와 대시보드는 롤업만"(architecture.md §5.1, §9.2, `storage.properties:70`) | 아래 4.2 표의 후보를 원본만으로 재 보고 뺀다(측정 필요) | M |
| PA-2 | 롤업마다 어느 K 때문에 필요한지 적는다 | 부족 | `storage.properties:66-120` 주석은 "어느 화면·질의(Q7·Q8·M-DD5…)"용인지만 적었다. K 번호 근거 없음 | 4.2 표를 `storage.properties` 주석·schema/ddl/clickhouse/README.md에 옮긴다 | S |
| PA-3 | 롤업이 있어도 ST-K1·K2·K3, 2만 eps 롤업 포함 측정 | 확인 필요 | I4·macOS 측정은 MV를 포함했다(위 §2). 4c/16G 측정 없음, **롤업을 끈 대조 측정이 없어** 롤업 몫을 모른다. WSL 정속 2만 실패는 Journal fsync 몫이 크다고 적혀 있다 | ST-K1 측정을 **롤업 켬/끔 두 번**(같은 장비, 30분 이상): 저장 eps, ClickHouse CPU, 파트 수·병합 대기, 검색 가능 p95 | M |
| PA-4 | 롤업이 실패·지연돼도 원본 저장 무관, 원본에서 다시 계산 가능 | 부족 | MV는 INSERT 안에서 같이 돈다. **추정:** ClickHouse 기본값(`materialized_views_ignore_errors` 미설정 — 저장소에 설정 없음)에서는 MV 오류가 INSERT를 실패시키고, 저장 소비자는 20번 재시도 뒤 멈춘다(ST-K4) → 롤업 오류가 원본 저장을 멈춘다. 재전송 중복은 `deduplicate_blocks_in_dependent_materialized_views=1`로 막았다(`ING/clickhouse/writer.go:476`). **다시 계산하는 도구 없음** — `entity_seen`만 백필 SQL이 있다(`ClickHouseDdl.java:59,628-640`) | MV 오류 시나리오 테스트. 롤업 재계산 명령(기간 지정 `INSERT … SELECT … FROM log_*`) 생성기 산출물로. 롤업이 원본 저장을 멈추지 않게 할지(오류 무시 + 지표) 결정 | M |
| PA-5 | 숫자가 롤업인지 원본인지, 롤업이면 최대 지연 표시 | 부족 | 응답 meta `from_rollup`·`rollup_interval`(`ResponseMeta.java:100-102`), 화면 `web/design-system/src/QueryMetaBar.tsx:30-37,73`("원본 테이블"·"롤업 1h"), 위젯 "· 롤업"(`UI/content/WidgetView.tsx:314`). **지연(신선도) 표시 없음** — 끝나지 않은 마지막 구간을 null로 그릴 뿐(`UI/content/shape.ts:170`) | 응답에 "자료 기준 시각"(저장 소비자 committed 시각과 롤업 구간 끝 중 이른 것)을 넣고 표시 | S |

### 4.2 롤업 하나씩

공통 사실: 롤업 테이블 10개 + MV 36개(`create.sql:776-1905`). 질의는 이름을 지정하지 않고 엔진이 고른다(간격 큰 것 → 원천 적은 것 → 키 적은 것, `ClickHouseEngine.java:1237`). 정의는 `storage.properties` → 생성기(`ClickHouseDdl.java:80-85,237-264`, Gradle `generateDdl`).
그 밖의 선계산 표 `ddos_attack_state`(MV 2개)·`entity_seen_daily`(MV 6개)도 같은 방식이다(`create.sql:1975-2163`) — 이 점검 범위(`rollup_*`) 밖이지만 PA 원칙을 같이 적용해야 한다(B 점검과 맞춘다).

원천 표 하나에 INSERT할 때 함께 도는 MV 수(계산, `create.sql`): `log_threat` 11개(stats 3 + threat 3 + device_types 1 + ddos_attack_state 1 + entity_seen 3), `log_traffic` 7개(stats 3 + device_types 1 + entity_seen 3), `log_ddos`·`log_auth_vpn`·`log_system`·`log_file_malware`·`log_raw` 각 4개, `log_metrics` 3개.

| 롤업 | 쓰는 곳 | 필요한 기준(K) | 원본으로 대체 가능? | 수신 부하 근거 | 제안 |
|---|---|---|---|---|---|
| `rollup_stats_1m` (원천 7, 보관 30일) | `POST /api/v1/stats/query` — 통계 화면·대시보드 위젯·장비별 추이(`storage.properties:78-80`), 검색 히스토그램(`UI/search/histogram.ts:24`) | DB-K1(3초·60초 갱신), SS-K1(24시간 3초), MO-K1(10초) | **추정: 일부 가능.** 24시간 원본 = 2만 eps × 86,400 ≈ 17억 행. 4코어에서 이걸 3초 안에 훑는 것은 어렵다(추정) → 24시간 추이엔 1h + 최근 1시간 원본 조합도 후보. 측정치: 300만 건 원본 통계 p50 32 ms(macOS), 3,000만 건 화면 p50 0.6초(I4) — 17억 건 원본 측정 없음 | 원천마다 MV 1개 × 7. 차원 9개 + `uniqState` 2개라 키 조합이 많다. 단독 부하 측정 없음 | 유지 후보. 1h로 대체해 DB-K1·SS-K1을 맞추는지 4c/16G에서 재 보고 정한다 |
| `rollup_stats_1h` (400일) | 같음 | SS-K1(30일 10초), RP-K1(월 보고서 1분), DB-K1 | **불가(추정).** 30일 원본 ≈ 518억 행 — 10초·1분 안 불가능 | MV 7개. 1m보다 행이 적다 | **유지** |
| `rollup_stats_1d` (1,830일) | 같음 | RP-K1(월·연 추이), 장기 대시보드 | 1h로 대체 가능(30일 = 720구간 × 키). 400일 넘는 추이만 1d가 필요 | MV 7개 | **빼는 후보** — 1h 보관을 늘리거나 1h에서 주기 작업으로 만든다(INSERT 경로 밖) |
| `rollup_threat_1m` (30일) | 같은 API — 공격명 Top-N(Q7)·국가×공격×장비(Q9)·`ddos.zone_detections`(`storage.properties:87-91`) | SS-K1(IPS 공격 Top-N 24시간), AN-G1(IPS·DDoS 분석), MO-K1 | **추정: 가능.** threat는 전체의 일부다. 키에 `signature`·`threat_zone`(문자열, 카디널리티 높음)과 국가 2개가 있어 1분 구간에서는 행이 원본에 가깝게 늘 수 있다(추정) — 그러면 롤업 이득이 작다 | MV 3개가 `log_threat` INSERT마다. IP Top-N은 원래 원본으로 간다(README:223) | **빼는 후보** — threat 원본 24시간 Top-N을 재 보고 3초 안이면 뺀다 |
| `rollup_threat_1h`·`_1d` | 같음 | SS-K1(30일), RP-K1(상위 공격) | 30일은 원본 불가(추정) | MV 2개 | 1h 유지, 1d는 stats와 같이 정리 |
| `rollup_device_types_1d` (1,830일) | `GET /api/v1/logs/device-types`(검색 장비 유형 필터, `DeviceTypePresence.java:3-9`), 장비 `last_received_date`(`DeviceHistory.java:3-8`, 31일 되돌아봄) | IN-K1·MO-G1(장비 마지막 수신 표시), SR-G1(필터) | **가능(추정).** 차원(device_type, device_id)이 `rollup_stats_1d` 키의 부분집합이라 거기서 GROUP BY로 같은 답을 낸다. 마지막 수신 시각은 ingest 장비별 지표(IC-R10)·PostgreSQL에 둘 수도 있다 | **MV 7개**(원천마다)가 모든 INSERT에 붙는다 — 표는 작지만 MV 수가 가장 많다 | **빼는 후보** — stats_1d(또는 1h)로 질의를 돌리고 MV 7개를 없앤다 |
| `rollup_counter_1m`·`_1h`·`_1d` | 카운터·자원 위젯(DDoS 인/아웃·존별, CPU·메모리·디스크·세션, `storage.properties:104-120`) | MO-K1(DDoS 트래픽 5초), MO-G4(로그로 상태), DB-K1 | **1m은 가능(추정).** metrics는 장비당 주기 로그라 양이 작다(I4 30일 약 120만 줄, `engine-comparison-final.md` §1.2). 원본 24시간도 작다. 1h·1d는 장기 추이·보고서용 | `log_metrics`에만 MV 3개, 양이 작아 부하는 작다(추정) | 1m 빼는 후보, 1h 유지, 1d 정리 |

**정리:** 확실히 필요한 것은 30일 이상을 보는 **1h 계열(stats·threat·counter)**이다. 1m 계열과 `device_types_1d`, 1d 계열은 원본·다른 롤업으로 대체할 수 있어 보인다(추정). 빼면 `log_threat` INSERT당 MV가 11개 → 최소 5개(stats 1h·threat 1h·attack_state·entity 2~3)로 준다. **결정은 PA-3 측정(롤업 켬/끔, 원본 24시간 Top-N) 뒤에 한다.**

## 5. MG-SY 시스템 운영

| 번호 | 기준 요약 | 판정 | 근거 | 차이와 할 일 | 크기 |
|---|---|---|---|---|---|
| SY-G1 | 수신율·적체·저장 지연·디스크·프로세스 상태를 한 화면에, 이상이면 기본 알람 | 부족 | 화면 `/monitor/system`(`web/shell/src/nav.ts:59`, `UI/pages/MonitorSystemPage.tsx`)이 다섯 가지를 다 보인다: 수신·저장 eps(:149-150), 저장 적체(:139,152), 검색 가능 p95(:151), 디스크·남은 일수(:96-115,166-190), 프로세스(:52,91-94). API `/api/v1/ops/pipeline`(+SSE, `OPS/OpsApi.java:51-54`). **알람 없음** — "이상 신호"는 브라우저에서만 계산(`UI/monitor/signals.ts:60-136`), 저장·확인·메일 없음. 디스크 부족 신호 없음 | AL-G1 기본 알람(로그 끊김·디스크·적체·저장 멈춤)을 서버에서 판정. 알람 구현(C 영역)에 기댄다 | M |
| SY-G2 | 폐쇄망 RPM 설치, 첫 로그인까지 30분 | 없음 | RPM spec·nfpm·systemd 없음. `deploy/`는 개발용 compose뿐(`deploy/README.md` "packaging/·systemd/는 단계 2"). `docs/poc/appliance-guide.md`는 측정 패키지 안내다 | RPM(server·ingest·ClickHouse·PostgreSQL 묶음), systemd 유닛·cgroup 가중치(architecture.md §9), 오프라인 의존성, 설치 시간 측정 | L |
| SY-G3 | 업그레이드: 데이터·설정 유지, 실패 시 되돌림 | 부족 | PostgreSQL은 Flyway 버전 이관(`.../db/{data,device,platform}/V*__*.sql`). ClickHouse는 이관 도구 없음 — `CREATE … IF NOT EXISTS` 재적용(`data.store.clickhouse.apply-ddl`), 열 추가는 `ALTER … ADD COLUMN IF NOT EXISTS`(`create.sql:760-774`). 되돌림 없음(`UpgradeManager`는 architecture.md:591 설계뿐) | ClickHouse 이관 규칙(되돌릴 수 있는 변경만, MV 바꿈 절차), 업그레이드 전 설정 백업 → 실패 시 이전 RPM + 백업 복원 | L |
| SY-G4 | 설정 백업·복원(장비·리스너·룰·사용자) | 없음 | 코드 없음. ingest-config IC-N10은 "단계 2", ADR-0010:36 pg_dump 언급뿐 | PostgreSQL 설정 스키마 내보내기·가져오기(API + 화면), 비밀정보(토큰 해시·인증서) 처리 규칙 | M |
| SY-G5 ○ | NTP 상태, 인증서 관리 | 없음 | 둘 다 코드 없음 | ○ 항목. 장비 시각 어긋남은 검색 지연·시간대(IC-R8)와 얽혀 있어 NTP 표시는 작게라도 권한다 | S |
| SY-G6 – | HA | (MVP 밖) | – | – | – |

---

## 6. 기존 영역 명세와의 관계

### 6.1 MVP 기준을 넘는 부분 (MVP 밖으로 표시할 후보)

| 명세·절 | 내용 | 이유 |
|---|---|---|
| ingest-config IC-R16 | 리스너 테스트 로그 보내기(server 강제 상한) | IN 기준에 없다. 첫 로그 확인(IN-K1)은 실제 장비로 한다. 유지하려면 ○ |
| ingest-config IC-R17 · HTTP 수집 | 장비별 토큰 HTTP 수집 | IN-G4는 UDP·TCP syslog만. 이미 구현돼 있으면 남기되 MVP 판정 대상은 아니다 |
| ingest-config IC-R18 · §4.10 일부 | 격리분 **재처리** | IN-G2는 정의·저장까지. 격리 보관(IC-R9)은 유실 방지라 남기고 재처리는 ○ |
| ingest-config IC-R21 | 한 로그 유형 안 여러 형식(줄 머리 비교) | 구현돼 있으면 그대로. 새 작업이면 ○ |
| ingest-config IC-R11 일부 | 수신 단계 지연 p99·모듈별 `by_module`·격리 사용량 등 세부 지표 | SY-G1은 다섯 가지. 나머지는 상세 화면(Ingestion Status) 몫 — MVP 판정 대상 아님 |
| log-onboarding-ops LO-R1·R5 | 회귀 테스트·팩 내보내기/가져오기 | mvp-goals IN-G6 `–`로 이미 MVP 밖 |
| log-onboarding-ops LO-R2·R3·R4·R6 | 커버리지 화면, 사전 오버라이드, 칸 표 편집, 후보 서명 묶기 | IN 기준에 없다. LO-R7(제안 품질)만 IN-K4(80%)와 직결 — 남긴다 |
| architecture.md §4.6 | forwarder의 Transform·CEF·LEEF·Kafka·S3·HEC·Elasticsearch 출력, 대상별 디스크 spill | FW-G4 `–`. MVP는 UDP·TCP(·TLS) + 3형식 |
| architecture.md §4.3 | Journal 재처리(시간 기준 재전송), archive 소비자 | ST-G4 ○. 단 archive를 필수 소비자로 둔 기본값은 지금 동작에 영향(§2 ST-K5 추정) — 정리 필요 |
| storage.properties 롤업 1d 보관 1,830일 | 5년 통계 | MVP 기준에 5년 추이가 없다(RP는 일·주·월) |

### 6.2 MVP 기준과 어긋나는 부분

| 명세·절 | 지금 적힌 것 | MVP 기준 | 할 일 |
|---|---|---|---|
| architecture.md §5.1, §9.2 · `storage.properties:70` | "통계와 대시보드는 **롤업만**", 1m·1h·1d 전부 | MG-PA-1: 원본으로 되면 롤업을 만들지 않는다 | "롤업 우선, 없으면 원본"으로 고치고 롤업마다 K 근거(§4.2) |
| log-onboarding-ops LO-N3 | 커버리지 집계는 **롤업에서** 읽는다 | PA-1·PA-2 | 커버리지가 MVP 밖이면 함께 정리, 아니면 롤업 근거를 적는다 |
| architecture.md §4.3 · `J/config.go` 기본 `performance`(tmpfs) | 전원·OS 장애면 tmpfs 크기만큼 유실 허용 | ST-K3: 전원 차단에도 수신 확인 로그 유실 0 | 기본 모드 결정(durable 기본 또는 기준에 예외 명시) |
| journal 강제 삭제·역압 (`J/failure_test.go:469`) | 두 위치가 다 차면 쓰기 실패 → 수신 멈춤 | ST-K5: 수신을 멈추지 않는다 | 가득 참 정책 결정(가장 오래된 것 삭제 + 경고) |
| store 재시도 상한(`J/store/config.go:43-47`) | 약 8분 뒤 저장 소비자 멈춤, "운영자가 알아야 한다" | ST-K4: **자동으로** 따라잡는다 | 멈춤 대신 감독·재시작 + 알람 |
| ingest-config IC-N8 | 설정 반영 5초 목표 | IN-K6 10초 | 더 엄격하므로 충돌은 없다. 판정은 10초 기준 |
| ingest-config §2.1 | 장비 등록 흐름 6단계(Listeners → Devices → 저장 → 장비 설정 → Monitor › Devices → Search) | IN-K1: 화면 3개·5분 | 등록 화면 안에서 적용·첫 수신을 보여 단계 축소 |
| ingest-config IC-R5 · §2.3 | 미등록 장비 "알림"을 낸다 | IN-K2(목록·바로 등록)는 됨. 알림은 AL 미구현 | 알람 구현 때 기본 알람에 포함 |
| ingest-config IC-N10 · §4.5 | 설정 내보내기·가져오기는 **단계 2** | SY-G4 ● MVP | 단계 표기 고침 |
| ingest-config IC-D9 · `ING/config/config.go:255` | TLS 수신은 단계 2 | IN-G5 ○ | 충돌 없음(○). FW-G2는 TLS **출력**을 요구 — forwarder 쪽은 별도 |
| `services/forwarder/README.md` | "단계 3에서 시작" | FW-G1 ● (설계), FW-G2·K1·K2는 MG-Q10 | MG-Q10 답에 맞춰 README·plan 단계 표기 고침 |
| log-onboarding 화면(J5) · 서버 `MappingSuggester` | 서버 제안 엔진은 J5 목 포팅 | IN-K4: A7 엔진, 80% | 한 엔진으로 합친다(A7 작업 문서도 "제안 엔진은 하나"라고 적었다) |

## 7. 측정이 필요한 것 (모아 보기)

새 부하 측정은 이 점검에서 하지 않았다. 다음 측정 한 번(어플라이언스 S, 4코어/16 GiB, RAID 5, 외부 loggen)에 묶으면 IN·ST·PA·FW의 "확인 필요"를 함께 푼다.

| 무엇 | 푸는 번호 |
|---|---|
| 정속 2만 eps **24시간**: 적체 추이, 저장 eps, 검색 가능 p50/p95(데이터 30일 상당 쌓인 상태), CPU·메모리, Journal fsync p99 | ST-K1, ST-K2, ST-G1 |
| 같은 측정을 **롤업 켬/끔**으로 30분 이상씩 | PA-3, PA-1 |
| 원본 질의만으로 24시간 Top-N·추이, threat 24시간 Top-N, 30일 Top-N | PA-1, §4.2 빼는 후보 |
| ClickHouse 정지 10분(재시도 상한 8분 넘김) → 복구 | ST-K4 |
| VM 강제 종료(전원 차단 모사), performance·durable 두 모드 | ST-K3 |
| 부하 중 설정 변경(장비·로그 유형·리스너) 반영 시간·유실 | IN-K6 |
| (forwarder 최소판이 생긴 뒤) 전송 대상 정지·지연 중 수신·저장 지표 | FW-G1 |
