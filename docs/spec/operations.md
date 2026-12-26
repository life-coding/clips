# 설치·운영 (operations) — 패키지·업그레이드·백업·시스템 상태

| 항목 | 내용 |
|---|---|
| 상태 | **확정(위임) v1** (2026-12-25) — 사용자 위임으로 lead가 §7을 결정. Q6 기준 OS는 **RHEL 9 계열(Rocky·Alma 포함)을 기준으로 만들고 실제 어플라이언스 OS는 설치 시험 때 확인**한다 |
| 판 | v1.2 (판 이력 §끝) |
| 갱신 | 2026-12-26 (FX3 되돌림 잇기·원격 실행·번들 자리, FX5 감사 관리 계정·타이머, FX2 수신 키 — FX9) · 이전 2026-12-22 (S32, #353) |
| 접두어 | `OP` |
| 기준 | [mvp-goals.md](mvp-goals.md) 확정 v3 §3.11 `MG-SY`(SY-G1~G4 ●, G5 ○, G6 –), [mvp-gap/a-datapath.md](mvp-gap/a-datapath.md) §5 SY 행 |
| 관련 | [architecture.md](../architecture.md) §2·§4.3·§7.2·§9·§10·§11.1, [journal-mode-compare.md](../poc/journal-mode-compare.md) §5·§6(C8), 작업 [C10](../plan/tasks/C10.md)·[D7](../plan/tasks/D7.md)·[H30](../plan/tasks/H30.md)·[P3](../plan/tasks/P3.md)·[H32](../plan/tasks/H32.md), [access.md](access.md) 확정 v1(AC-D10·D11), [alerting.md](alerting.md) 확정 v2(시스템 장애 룰), [forwarding.md](forwarding.md) 확정 v1, [ingest-config.md](ingest-config.md) v2(IC-R12·IC-N10·IC-D17) |

> 쉬운 요약: 이 문서는 **제품을 장비에 깔고, 판을 올리고, 설정을 옮기고, 아픈 곳을 스스로 알리는 일**을 정한다.
> 기준 장비는 어플라이언스 S(4코어·16GB, SATA HDD RAID 5), 인터넷이 없는 망(폐쇄망)이다. Docker가 없을 수 있으므로
> **RPM + systemd**로 깐다. 설치(`clips-install`)·업그레이드(`clips-upgrade`)·설정 백업·복원·상태 화면은 구현됐다(작업 OP1 #392·OP2 #409, 판정은 [mvp-gap/final-2026-12.md](mvp-gap/final-2026-12.md) §2.5). **남은 것은 기준 장비에서 재는 일**(설치 30분·업그레이드 중 수신 정지 60초 — T10)이다. 아래 §5 표는 작성 시점(2026-12-22)의 기록이다.

---

## 1. 목적과 범위

> 쉬운 요약: MVP에서 "설치 30분, 판 올리기 실패해도 되돌림, 설정 백업·복원, 시스템 상태 한 화면"을 맞추는 데 필요한 것만 다룬다.

| 다룬다 (MVP ●) | 다음으로 넘긴다 |
|---|---|
| SY-G2 폐쇄망 RPM 설치, 첫 로그인까지 30분 | VM 이미지(OVA 등)·컨테이너 이미지·Helm (architecture.md §11.1) — 같은 바이너리를 쓰므로 이 문서의 디렉터리·설정 규칙을 그대로 따른다 |
| SY-G3 업그레이드: 데이터·설정 유지, 실패 시 되돌림 | 화면에서 업그레이드(`UpgradeManager`, architecture.md §7.2) — MVP는 **명령**으로 한다(OP-Q5) |
| SY-G4 설정 백업·복원 | NAS·S3·USB 백업 대상(`BackupProvider`), 예약 백업 — MVP는 로컬 파일 + 내려받기 |
| SY-G1 시스템 상태 화면 + 기본 알람 연결 | 하드웨어(RAID·SMART·팬) 감시(`HardwareMonitor`) |
| 설치 때 비밀 키 생성, 프로파일(S/M/L) 기본값 | 비밀 키 교체(rotation), KMS·HSM |
| 여러 프로세스가 같은 Journal 설정을 쓰는 방법(C10 남은 문제 3) | 로그 데이터(ClickHouse 원본) 백업 — 원본 아카이브는 `store.md`(예정) |
| | SY-G5 ○ NTP 상태·인증서 관리 — 표시만 작은 후보로 둔다(§5 T11). 콘솔 HTTPS는 **맨 마지막**(AC-D11, MG-D16) |
| | SY-G6 HA |

---

## 2. 사용자 시나리오

> 쉬운 요약: 네 가지 장면 — 처음 설치, 판 올리기가 실패했을 때, 설정을 새 장비로 옮길 때, 디스크가 차 오를 때.

### S1. 폐쇄망 어플라이언스에 처음 설치 → 첫 로그인 (목표 30분, SY-G2)

| # | 설치 담당 | 시스템 | 요구사항 |
|---|---|---|---|
| 1 | OS가 깔린 장비에 오프라인 번들(USB 등)을 꽂고 `clips-install` 하나를 root로 실행한다. 프로파일(S/M/L)은 CPU·메모리로 자동 추천, 확인만 받는다 | 번들 서명·체크섬 검사 → 번들 안 로컬 저장소에서 RPM 설치(ClickHouse·PostgreSQL 포함, 인터넷 없음) | OP-R1, OP-R2, OP-N1 |
| 2 | – | 실행 계정 `clips` 생성, 디렉터리·권한(§4.2), tmpfs 마운트, 프로파일 기본값으로 설정 파일 생성 | OP-R3, OP-R10 |
| 3 | – | **비밀 값 자동 생성**: `DATA_ALERTING_SECRET_KEY`(32바이트), PostgreSQL·ClickHouse 서비스 계정 비밀번호 → 0600 비밀 파일. 화면·로그에 내지 않는다 | OP-R9 |
| 4 | – | PostgreSQL·ClickHouse 기동 → DB·역할 생성 → server가 Flyway 이관, ClickHouse DDL 적용 → ingest·realtime·forwarder 기동 | OP-R4 |
| 5 | – | server 첫 기동이 최상위 관리자 `admin`의 1회용 비밀번호를 파일에 쓴다(AC-D10). 설치 스크립트가 **그 파일 경로와 콘솔 주소**를 화면에 출력한다(비밀번호 자체는 출력하지 않는다 — OP-Q8) | OP-R11 |
| 6 | 설치 끝 점검표를 본다 | 자가 점검: 프로세스 5개 `ready`, 리스너 UDP/TCP 514 열림, 디스크 여유, 시간 동기(있으면). **HTTP 경고** "콘솔은 관리망에서만 여세요"(access.md §4.7) | OP-R12 |
| 7 | 콘솔에 `admin` + 1회용 비밀번호로 로그인 → 비밀번호 변경 강제 | access.md S1 그대로 | AC-R1~R3 |

### S2. 업그레이드가 실패 → 이전 판으로 되돌리기 (SY-G3)

| # | 관리자 | 시스템 | 요구사항 |
|---|---|---|---|
| 1 | 새 번들을 올리고 `clips-upgrade <번들>` 실행 | 사전 점검: 서명, **올릴 수 있는 판**(지금 판 → 새 판 경로 허용 목록), 디스크 여유(번들 × 2 + PostgreSQL 덤프), 프로세스 상태 | OP-R5 |
| 2 | – | **자동 백업**: 설정 백업(§4.6) + PostgreSQL 전체 덤프 + 설정 파일 사본을 `/var/lib/clips/upgrade/<옛 판>-<시각>/`에 | OP-R6 |
| 3 | – | 새 판을 `/opt/clips/releases/<새 판>`에 풀고, 서비스 정지(§4.5 순서) → `current` 링크 교체 → 이관(PostgreSQL Flyway, ClickHouse 추가형 DDL) → 기동 | OP-R5 |
| 4 | – | **건강 확인**: 정해진 시간(기본 5분, 추정) 안에 모든 프로세스 `ready` + 수신·저장 지표가 움직이는지. 실패하면 자동 되돌림 | OP-R7 |
| 5 | (실패) 화면 대신 터미널에 "되돌렸다: 원인 …"을 본다 | 정지 → `current`를 옛 판으로 → PostgreSQL을 2의 덤프로 복원 → 옛 판 기동. ClickHouse는 추가만 했으므로 그대로 둔다 | OP-R7, OP-N4 |
| 6 | 나중에 원인을 고쳐 다시 올린다 | 되돌림 결과·로그 위치를 감사에 남긴다(주체 `system`) | OP-R8 |

수신 로그는 업그레이드 동안 Journal이 지킨다 — ingest가 멈춘 수십 초(추정) 동안 **UDP는 잃고 TCP 장비는 다시 보낸다**(architecture.md §9.1 "ingest 비정상 종료"와 같은 성질).

### S3. 설정 백업 → 새 장비에 복원 (SY-G4, IC-N10)

| # | 관리자 | 시스템 | 요구사항 |
|---|---|---|---|
| 1 | System › 백업에서 "설정 백업" → **백업 암호**를 두 번 입력 | 범위(§4.6.1)를 한 파일로 묶어 암호로 암호화, 내려받기 + 장비에 최근 N개 보관. 감사: 누가 언제 | OP-R13, OP-R14 |
| 2 | 새 장비에 S1로 설치하고 로그인 | – | – |
| 3 | System › 백업 › "복원" → 파일·암호 → **미리 보기**(장비 n대, 리스너 n개, 룰 n개, 계정 n개, 원본 판) | 판 호환 검사(새 판이 옛 백업을 읽는다. 반대는 거절) | OP-R15 |
| 4 | "덮어쓰고 복원" | 대상 범위를 **통째로 바꾼다**(합치기 아님). 비밀 값은 새 장비의 키로 다시 암호화. 계정은 그대로 넘어오고 모든 세션은 끊긴다 → 다시 로그인 | OP-R15, OP-R16 |
| 5 | 장비들이 새 장비 IP로 보내도록 바꾼다(또는 IP를 옛 장비에서 넘겨받는다) | 새 장비가 같은 장비 목록으로 식별 | – |

### S4. 디스크가 차 오를 때

| # | 시스템 | 관리자 | 근거 |
|---|---|---|---|
| 1 | 데이터 파티션 85% → 기본 알람 `sys.disk_low` 중간, 95% → 심각(메일·Webhook) | System 상태 화면에서 어느 파티션(ClickHouse·Journal spill·로그)이 찼는지, 남은 일수를 본다 | alerting.md §4 룰 2, [H32 `HealthEvaluator`](../../services/server/data-alerting/src/main/java/dev/clipsplatform/data/alerting/HealthEvaluator.java) |
| 2 | ClickHouse 사용률이 상한(`disk_max_used_ratio`, §3.3 기본 추천 0.90)에 닿으면 **오늘보다 오래된 가장 오래된 하루치 원본**을 지운다. 롤업은 남는다. 수신은 멈추지 않는다. 지운 날이 어느 원본 표의 **보관 기간 안**이었으면 ingest가 `io.store_retention_early_deleted_days_total`을 올리고 기본 알람 `sys.retention_early_delete`(높음, 자동 해결 없음)가 뜬다 | Monitor › System "원본 보관 기간" 카드에서 묶음마다 설정 일수와 **실제 보관 일수**를 본다. 보관 기간을 줄이거나(같은 카드 — 최상위 관리자, 지울 양 미리 보기 → 확인, 감사) 디스크를 늘린다 | D7 §2, system.yaml §7 (FX11) |
| 3 | Journal spill이 한도에 닿으면 필수 소비자가 지나간 것부터 지우고, 그래도 넘으면 뒤처진 소비자를 강제 삭제·경고 | 적체 원인(저장 멈춤 등)을 본다 | architecture.md §4.3 "삭제", journal README |
| 4 | 로그 파일(`/var/log/clips`)은 로테이션 상한 안 | – | OP-N6 |

---

## 3. 요구사항 (SRS)

> 쉬운 요약: 기능 요구사항 OP-R1~R20, 비기능 OP-N1~N8. "설치 30분"·"되돌림"·"비밀 값은 자동 생성하고 어디에도 찍지 않는다"가 중심이다.

### 3.1 기능 요구사항

| 번호 | 요구사항 | 근거 |
|---|---|---|
| OP-R1 | **오프라인 번들** 하나에 우리 RPM 전부 + ClickHouse·PostgreSQL RPM + OS 의존성(필요한 것만) + 로컬 저장소 메타데이터 + 서명·체크섬·SBOM이 들어 있다. 설치에 인터넷이 필요 없다 | SY-G2, architecture.md §11.1 |
| OP-R2 | 우리 RPM: `clips-server`(jar + jlink 런타임 + 콘솔 정적 파일), `clips-ingest`, `clips-realtime`, `clips-forwarder`, `clips-tools`(journal-cli 등, 선택), `clips-deploy`(설치·업그레이드·백업 명령, 공통 디렉터리·계정·systemd 단위) | §4.1 |
| OP-R3 | systemd 단위: 프로세스마다 하나 + 묶음 `clips.target`. cgroup 상한 `MemoryMax`·`CPUWeight`를 프로파일 값으로(§3.3). **forwarder 포함** | architecture.md §9·§9.2, task |
| OP-R4 | 설치가 DB·역할·스키마를 만든다: PostgreSQL 스키마 `platform`·`device`·`data`(Flyway, server 기동 때), ClickHouse DB + `create.sql` | [Flyway 원본](../../services/server/platform-iam/src/main/resources/db/platform), `data.store.clickhouse.apply-ddl` |
| OP-R5 | 업그레이드는 `releases/<판>` + `current` 링크 교체. 사전 점검(서명·경로·디스크) 뒤에만 시작 | architecture.md §11.1 |
| OP-R6 | 업그레이드 전 자동 백업: 설정 백업 + PostgreSQL 전체 덤프 + `/etc/clips` 사본 | SY-G3 |
| OP-R7 | 업그레이드 건강 확인 실패 시 **자동 되돌림**(옛 판 + PostgreSQL 덤프 복원). 수동 되돌림 명령 `clips-upgrade --rollback`도 둔다 | SY-G3 |
| OP-R8 | 업그레이드·되돌림·백업·복원은 감사 기록(주체 `system` 또는 사용자) | access.md 감사 범위(주요 설정 변경) |
| OP-R9 | 설치가 비밀 값을 **자동 생성**한다: `DATA_ALERTING_SECRET_KEY`(Base64 32B), PostgreSQL·ClickHouse 서비스 계정 비밀번호. 고정 기본값 없음. 업그레이드는 기존 값을 그대로 쓴다 | [ServerConfig `ALERTING_SECRET_KEY`](../../services/server/bootstrap/src/main/java/dev/clipsplatform/bootstrap/ServerConfig.java), bootstrap README §2(없으면 임시 키 → 재기동 뒤 채널 비밀 값을 잃는다) |
| OP-R10 | 프로파일(S/M/L)마다 기본값 파일: Journal 모드·tmpfs·spill 한도, ClickHouse 메모리·fsync·디스크 상한, cgroup 값 | §3.3 |
| OP-R11 | 첫 관리자: server 첫 기동이 1회용 비밀번호 파일을 쓴다(AC-D10, P3 `InitialPasswordFile`). 설치는 경로를 root 전용 위치로 정하고 안내만 한다 | access.md §4.3.5, bootstrap README `platform.iam.initial_password_file` |
| OP-R12 | 설치 끝 자가 점검(프로세스 ready·리스너·디스크·DB 연결)과 **HTTP 평문 경고** 출력 | access.md §4.7 |
| OP-R13 | 설정 백업: 화면 버튼 + 명령 `clips-backup create`. 범위는 §4.6.1 | SY-G4, IC-N10 |
| OP-R14 | 백업 파일은 **사용자가 정한 백업 암호**로 암호화. 암호 없이는 만들지 않는다 | 비밀 값이 들어 있다 |
| OP-R15 | 복원: 미리 보기 → 판 호환 검사 → **범위 통째 교체**(한 트랜잭션). 실패하면 아무것도 바꾸지 않는다 | SY-G4 |
| OP-R16 | 복원 뒤 비밀 값을 새 장비 키로 다시 암호화, 모든 세션 끊기, 설정 리비전을 올려 ingest·forwarder·realtime이 새 스냅샷을 받게 한다 | IC-D6(리비전·스냅샷), FW-D7 |
| OP-R17 | 시스템 상태 화면(SY-G1): 수신율·적체·저장 지연·디스크·프로세스 + **판·프로파일·Journal 모드·최근 백업 시각** | SY-G1, §4.8 |
| OP-R18 | 상태 이상은 **서버가 판정하는 기본 알람**으로 통지(브라우저 계산 아님) | AL-G1, H32 |
| OP-R19 | Journal 모드 바꾸기는 모든 Journal 사용자(ingest·realtime·forwarder)의 설정을 **한 번에** 바꾸고 순서대로 재시작하는 명령 하나로 한다 | C10 남은 문제 3, §4.4 |
| OP-R20 | 설정 화면은 Journal 모드를 **보여 준다**(바꾸기는 OP-Q4) | C10 남은 문제 2 |

### 3.2 비기능 요구사항

| 번호 | 분류 | 요구사항 | 확인 방법 |
|---|---|---|---|
| OP-N1 | 운영 | OS 설치가 끝난 장비에서 `clips-install` 시작 → 첫 로그인까지 **30분 이내**(S 프로파일, 기준 장비) | 어플라이언스에서 측정(작업 후보 T10) |
| OP-N2 | 보안 | 비밀 값(키·비밀번호)은 0600 파일에만 있고 로그·화면·설정 요약·백업 평문에 나오지 않는다 | 테스트: 설치·업그레이드 로그에 값 없음 |
| OP-N3 | 보안 | 서비스는 비권한 계정 `clips`로 돈다. 514 포트는 `CAP_NET_BIND_SERVICE`만. systemd hardening(`NoNewPrivileges`, `ProtectSystem=strict`, `ReadWritePaths`) | architecture.md §10 "프로세스" |
| OP-N4 | 가용성 | 업그레이드 실패 → 되돌림 뒤 **로그 유실은 정지 시간의 UDP분뿐**, 설정은 업그레이드 직전 상태 | 되돌림 시험(T6) |
| OP-N5 | 가용성 | 업그레이드 중 수신 정지 시간(ingest 정지 → 리스너 다시 열림) 목표 **60초 이내**(추정 값, 측정으로 정한다) | T10 |
| OP-N6 | 운영 | 로그 파일 로테이션: 프로세스당 상한(기본 100 MB × 5, 추정) — 디스크를 로그가 채우지 않는다 | 설정 검사 |
| OP-N7 | 보안 | 번들·RPM 서명 검사 실패면 설치·업그레이드를 시작하지 않는다 | architecture.md §10 "공급망" |
| OP-N8 | 운영 | 설치·업그레이드 명령은 다시 실행해도 안전하다(멱등). 중간에 끊겨도 다시 돌리면 이어서 끝난다 | 시험 |

### 3.3 프로파일별 기본값 (추천안 — OP-Q1·Q2·Q3에서 확정)

> 쉬운 요약: 장비 크기(S/M/L)에 따라 메모리 Journal 크기, 디스크 Journal 한도, ClickHouse 디스크 상한이 정해진다. 모드는 셋 다 성능 모드가 기본이다(사용자 결정 2026-12-22).

| 항목 | 설정 키 | S (4c/16G) | M (16c/64G) | L (32c/128G) | 근거 |
|---|---|---|---|---|---|
| Journal 모드 | `data.journal.mode` | `performance` | `performance` | `performance` | **결정** 2026-12-22(C8 §6.2, C10) |
| Journal tmpfs 크기 | 전용 tmpfs 마운트 `size=` | 1 GiB | 2 GiB | 4 GiB | architecture.md §4.3 표. C8은 `/dev/shm`(RAM 절반)을 썼다 — **전용 마운트로 상한을 고정**하길 권한다(OP-Q2) |
| Journal 위치 | `data.journal.root` / `spill_root` | `/run/clips/journal` (tmpfs) / `/var/lib/clips/journal` | 같음 | 같음 | §4.2 |
| Journal spill 한도 | `data.journal.spill_max_bytes` | 80 GiB | 200 GiB | 400 GiB | 계산: 목표 eps × 약 270 B(C8 §4.2) × 4시간. S 2만 eps → 약 78 GB, M 5만 → 약 194 GB, L 10만 → 약 389 GB. architecture.md "디스크 보관 4~12시간"의 아래 끝 |
| ClickHouse fsync | `config.d/02-insert-durability.xml` | 켬 | 켬 | 켬 | D7 §4. **HDD RAID 5 + 쓰기 캐시 없음이면 저장이 밀릴 수 있다** — 어플라이언스 측정 후 정한다(OP-Q3) |
| ClickHouse 디스크 상한 | `data.store.clickhouse.disk_max_used_ratio` | 0.90 | 0.90 | 0.90 | D7 §2(기본은 "상한 없음"). 알람 85%·95%(A24)보다 늦게, 95%보다 먼저 지우게 |
| ClickHouse 경고선 | `data.store.clickhouse.disk_warn_used_ratio` | 0.80 | 0.80 | 0.80 | D7 기본값 그대로 |
| ClickHouse 서버 메모리 | `max_server_memory_usage` | 7 GiB | 40 GiB (추정) | 90 GiB (추정) | architecture.md §9.2(S 7~8G). M·L은 추정 |
| PostgreSQL | `shared_buffers` 등 | 0.5 GiB 안 | 2 GiB (추정) | 4 GiB (추정) | architecture.md §9.2 |
| cgroup `MemoryMax` | systemd | ingest 1.5G, realtime 2G, forwarder 0.7G, server 1G(`-Xmx768m`) | 추정 ×3 | 추정 ×6 | architecture.md §9.2 |
| cgroup `CPUWeight` | systemd | ingest 1000 > ClickHouse 500 > realtime 300 > forwarder 200 > server 100 (추정 값) | 같음 | 같음 | architecture.md §9 "수신 > 저장 > 실시간 > 전송 > 검색" |

**수신 보호 키 (FX2, 프로파일과 무관 — 설치가 기본값을 그대로 둔다. 뜻은 [ingest-config.md](ingest-config.md) IC-N14·N15):** `data.ingest.tcp.max_connections` 1,024 · **`data.ingest.tcp.max_connections_per_source` 64**(출발지 하나가 리스너 하나에 여는 연결 상한) · **`data.ingest.tcp.idle_timeout` 5분 — 마지막으로 완성된 프레임을 받은 뒤 지난 시간**(바이트만 흘려 보내도 늘지 않는다) · 리스너 교체·종료 때 연결을 기다리는 닫기 시한 **30초**(상수, 키 아님) · **장비 시계 규칙** `data.ingest.event_time.max_past` 2160h(90일)·`max_future` 24h — 발생 시각이 수신 시각보다 이 폭을 벗어나면 수신 시각으로 저장하고(원래 값 보존) 지표 `event_time_out_of_range_total`로 센다.

---

## 4. 설계 (SDS)

### 4.1 패키지 구성

> 쉬운 요약: 우리 프로그램은 RPM 여섯 개, 남의 것(ClickHouse·PostgreSQL)은 버전을 고정해 번들에 같이 넣는다. 설치·업그레이드·백업 명령은 `clips-deploy` 한 RPM에 있다.

| RPM | 내용 | systemd 단위 | 실행 계정 |
|---|---|---|---|
| `clips-deploy` | `clips-install`·`clips-upgrade`·`clips-backup`·`clips-ctl`(상태·Journal 모드), 계정 `clips` 생성, 디렉터리, `clips.target`, tmpfs 마운트 단위, 프로파일 파일 | `clips.target`, `run-clips-journal.mount` | root(명령), – |
| `clips-server` | jar + jlink 런타임(Java 25, 바이트코드 21) + 콘솔 정적 파일(추정: server가 정적 파일을 내 주는 경로는 아직 없다 — [bootstrap README](../../services/server/bootstrap/README.md)는 개발 서버 프록시만 적는다) | `clips-server.service` | `clips` |
| `clips-ingest` | Go 바이너리 | `clips-ingest.service`(`AmbientCapabilities=CAP_NET_BIND_SERVICE`) | `clips` |
| `clips-realtime` | jar + 런타임(server와 런타임 공유, 추정) | `clips-realtime.service` | `clips` |
| `clips-forwarder` | Go 바이너리 | `clips-forwarder.service` | `clips` |
| `clips-tools` (선택) | journal-cli 등 진단 도구 | – | – |
| (3rd-party) ClickHouse 26.10.2.103, PostgreSQL 18.7 | 공식 RPM, 번들에 동봉 | 배포판 단위 + 우리 drop-in(`MemoryMax`, `After=`) | `clickhouse`, `postgres` |

- **root 단위(FX5):** `clips-audit-upkeep.service`·`clips-audit-upkeep.timer`(root, **1시간마다** `clips-ctl audit upkeep`) — 감사 표 만들기와 감사 보관 기간(TTL) 적용을 root가 한다. 보관 기간 하한 183일은 root가 강제한다. 실패하면 단위가 `failed`가 되고 `journalctl -u clips-audit-upkeep`에 남으며 다음 주기에 다시 한다. RPM `%files`에 들어 있고 `%preun`이 지울 때 타이머를 끈다. server는 감사 관리 계정 키·환경 변수가 설정돼 있으면 **기동을 거절**한다(server에는 표를 바꿀 권한이 없다).
- 버전 고정은 [deploy/compose/.env.example](../../deploy/compose/.env.example)과 같다(architecture.md §11.1 "3rd-party 버전").
- ClickHouse 설정 조각은 compose와 **같은 파일**을 RPM에 넣는다: [02-insert-durability.xml](../../deploy/compose/clickhouse/config/config.d/02-insert-durability.xml)(주석에 "어플라이언스 패키징도 같은 파일을 config.d에 둔다"). 메모리·캐시는 프로파일 값으로 새로 만든다([01-dev-limits.xml](../../deploy/compose/clickhouse/config/config.d/01-dev-limits.xml)은 개발용).
- **Lucene 저장(store-lucene)은 넣지 않는다**(PoC 비교용, 추정 — 엔진 비교 결과로 정한다).
- 이름: RPM·명령·디렉터리 `clips`는 배포물이라 허용, 설정 키·API 경로에는 쓰지 않는다(ADR-0008). `data.ingest.*`·`DATA_ALERTING_SECRET_KEY` 그대로.
- OS: RHEL 9 계열(Rocky/Alma)을 기준으로 가정한다 — **추정, OP-Q6**.

### 4.2 디렉터리 배치와 실행 계정

> 쉬운 요약: 프로그램은 `/opt/clips`, 설정은 `/etc/clips`, 데이터는 `/var/lib/clips`, 메모리 Journal은 `/run/clips/journal`, 로그는 `/var/log/clips`. 비밀 값은 `/etc/clips/secrets`(0600)에만.

| 경로 | 내용 | 소유·권한 | 업그레이드 때 |
|---|---|---|---|
| `/opt/clips/releases/<판>/` | 바이너리·jar·런타임·콘솔 파일·`create.sql`·schema 콘텐츠 | root, 0755(읽기 전용) | 새 판 추가, 옛 판 **2개** 남김(되돌림용) |
| `/opt/clips/current` → `releases/<판>` | systemd 단위가 가리키는 곳 | root | 링크 교체 |
| `/etc/clips/` | 설정 파일: `server.properties`, `ingest.json`, `realtime.properties`, `forwarder.json`, **`journal.json`(공유, §4.4)**, `profile`(S/M/L) | root:clips, 0640 | 유지(새 판의 새 키는 기본값) |
| `/etc/clips/secrets/` | `server.env`(`DATA_ALERTING_SECRET_KEY`, `PLATFORM_DB_POSTGRESQL_PASSWORD`, `DATA_STORE_CLICKHOUSE_PASSWORD`), `ingest.env` 등 — systemd `EnvironmentFile=`. **`audit-admin.env`**(감사 표 관리 계정 비밀번호)는 root 전용이라 **server가 읽지 못한다**(FX5) | root:root 0700 / 파일 0600(systemd가 root로 읽어 넘긴다) | 유지. 앞 판의 `server.env`에 있던 관리 비밀번호는 업그레이드가 같은 값으로 `audit-admin.env`로 옮긴다 |
| `/var/lib/clips/journal/` | Journal spill(디스크) | clips, 0750 | 유지 |
| `/run/clips/journal/` | Journal primary(tmpfs, 전용 마운트) | clips, 0750 | 유지(재부팅 때 비는 것은 성능 모드의 성질) |
| `/var/lib/clips/ingest/` | 설정 스냅샷(`data.ingest.config.dir`)·격리 보관(`data.ingest.quarantine.dir`) | clips | 유지 |
| `/var/lib/clips/realtime/`, `/var/lib/clips/forwarder/` | `data.realtime.state_dir`, `data.forwarding.config.dir` | clips | 유지 |
| `/var/lib/clips/server/` | 내보내기 파일, 1회용 비밀번호 파일(`initial-admin-password`, 0600) | clips, 0700 | 유지 |
| `/var/lib/clips/backup/`, `/var/lib/clips/upgrade/` | 설정 백업 최근 N개, 업그레이드 전 백업 | root:clips 0750 | 유지 |
| `/var/log/clips/` | 프로세스 로그(로테이션) | clips | 유지 |
| `/var/lib/clickhouse`, `/var/lib/pgsql` | 3rd-party 기본 위치 | 각 계정 | 유지 |

- 설정 키 기본값은 개발 경로다([ingest.example.json](../../services/ingest/go/ingest.example.json)의 `/var/lib/ingest/...`, `/dev/shm/ingest/journal`). 설치 파일이 위 경로로 덮는다.
- **1회용 비밀번호 파일 소유자:** P3 구현은 server 프로세스(`clips` 계정)가 0600으로 쓴다. access.md는 "root만 읽을 수 있는 파일"이라 적었다 — `clips`는 로그인 셸이 없는 서비스 계정이라 실질 차이는 작지만 문구가 어긋난다(OP-Q8).
- 디스크 배치(기준 장비 RAID 5 하나): 모두 같은 볼륨이다. XFS `su/sw`를 RAID에 맞추고 `data.journal.write_align_bytes`를 stripe 배수로(architecture.md §4.3 "디스크 고려사항", journal README) — 설치가 RAID stripe를 읽어 채운다(가능하면, 추정).

### 4.3 설정 파일과 DB 설정의 경계

> 쉬운 요약: **장비(하드웨어)에 묶인 값은 파일, 사람이 화면에서 바꾸는 값은 DB.** 백업·복원은 DB 쪽만 옮긴다 — 파일 쪽은 새 장비의 프로파일이 다시 만든다.

| 구분 | 어디 | 예 | 바꾸는 법 | 설정 백업에 |
|---|---|---|---|---|
| 부트스트랩·자원 | `/etc/clips/*.json\|properties` | 포트(HTTP·내부), 내부 주소, Journal 모드·경로·한도, ClickHouse 접속·디스크 상한, 프로세스 메모리, 운영 수집 대상 | `clips-ctl` 명령 또는 파일 + 재시작 | **참고 사본만**(복원하지 않는다, OP-Q7) |
| 비밀 | `/etc/clips/secrets/*.env` | `DATA_ALERTING_SECRET_KEY`, DB 비밀번호 | 설치가 생성. 교체는 MVP 다음 | **넣지 않는다**(§4.6.3) |
| 운영 설정(사람) | PostgreSQL `device`·`data`·`platform` | 장비·장비 유형·리스너·로그 유형, 알람 룰·덮어쓰기·채널·유지보수 창, 전송 규칙, 계정·보안 정책 | 화면·API | **넣는다**(§4.6.1) |
| 운영 상태(기계) | PostgreSQL | 세션, 알람·활동·통지 기록, 발동 멱등 표, 감사 아웃박스, 작업(job), 후보 장부 | – | 넣지 않는다 |
| 로그 데이터 | ClickHouse, Journal | 원본·롤업 | – | 넣지 않는다(아카이브는 store.md) |
| 원본 보관 기간 | ClickHouse 원본 표의 TTL(묶음마다) | 트래픽 90일, 위협 180일 | 화면(Monitor › System)·API `/api/v1/system/retention`(최상위 관리자, 감사). 기본값은 `storage.properties` | **넣지 않는다** — 디스크 크기에 묶인 값이라 새 장비의 프로파일·디스크로 다시 정한다(OP-Q7과 같은 이유). 표의 TTL이 단일 기준이라 따로 저장하지 않는다 |
| 빌드 콘텐츠 | `/opt/clips/current/schema` | 파서 정의·매핑·기본 알람 룰(`alert-rules.json`) | 판 올리기 | 넣지 않는다(판이 가져온다) |

- IC-R12(수신 설정의 단일 기준은 PostgreSQL, 파일은 부트스트랩 + 첫 기동 씨앗)와 같은 선을 전체로 넓힌 것이다.
- 설치는 ingest 설정 파일에 `listeners`·`devices` 씨앗을 넣지 않는다 — 기본 리스너(UDP/TCP 514, ingest-config S1)는 **server가 빈 DB에 만드는 기본값**으로 하길 권한다(추정: 지금 기본 리스너를 누가 만드는지는 구현에서 확인하지 못했다).

### 4.4 여러 프로세스가 같은 Journal 설정을 바꾸는 방법 (C10 남은 문제 3)

> 쉬운 요약: Journal을 쓰는 쪽(ingest)과 읽는 쪽(realtime·forwarder)이 **같은 파일 하나**(`/etc/clips/journal.json`)를 읽게 하고, 모드 바꾸기는 `clips-ctl journal set-mode` 한 명령이 "읽는 쪽 멈춤 → ingest가 파일 옮김 → 읽는 쪽 다시 시작" 순서로 한다.

**지금:** 같은 Journal 키를 프로세스마다 따로 가진다.

| 프로세스 | 읽는 Journal 키 | 근거 |
|---|---|---|
| ingest-go (writer) | `data.journal.mode`·`root`·`spill_root`·`previous_root`·`previous_spill_root`·한도 전부 | [journal README §설정](../../journal/README.md), C10 |
| forwarder (reader) | `data.journal.mode`·`root`·`spill_root` | [forwarder.example.json](../../services/forwarder/go/forwarder.example.json) |
| realtime (reader, Java) | `data.journal.root`·`spill_root` (`mode` 없음) | [RealtimeSettings.java](../../services/realtime/src/main/java/dev/clipsplatform/data/realtime/RealtimeSettings.java) 26-27행 |

C10이 적은 위험: ingest만 새 모드로 옮기면 옛 설정으로 읽던 쪽은 옛 tmpfs에서 세그먼트가 사라져 읽지 못한다.

**설계(추천):**

| 단계 | 내용 |
|---|---|
| 1. 한 파일 | `/etc/clips/journal.json`에 `data.journal.*`만 둔다. 세 프로세스가 자기 설정 파일 **앞에** 이 파일을 읽는다(같은 키가 자기 파일에 있으면 기동 거절 — 두 값이 갈라지지 않게). 각 프로세스의 설정 로더에 "추가 설정 파일" 하나를 받는 기능이 필요하다(작업 후보 T8, 추정: 지금은 파일 하나만 받는다) |
| 2. 명령 | `clips-ctl journal set-mode durable\|performance`: ① 새 파일 내용 계산(`previous_root`·`previous_spill_root`는 명령이 지금 값에서 채운다 — 사람이 쓰지 않는다) ② realtime·forwarder 정지 ③ ingest 정지(정상 종료 = 소켓 비우기, D7 §3) ④ 파일 교체(임시 → rename) ⑤ ingest 기동 → `MigrateMode`가 옮김(C10), 결과 로그 확인 ⑥ realtime·forwarder 기동 ⑦ 다음 기동에서 `previous_*` 키를 지운다 |
| 3. 실패 | ⑤가 "옛 모드로 열었다"(C10 실패 경로)면 명령이 파일을 **옛 내용으로 되돌리고** 읽는 쪽을 옛 설정으로 띄운다. `ErrOldSpillUnknown`이면 멈추고 원인을 출력한다 |
| 4. 순서 고정 | systemd: realtime·forwarder `After=clips-ingest.service`(Journal 디렉터리가 준비된 뒤 읽기). 의존은 `Wants=`로 — ingest가 죽어도 읽는 쪽은 남은 것을 계속 읽는다(architecture.md §9.1) |

대안: 읽는 쪽이 ingest 내부 포트에서 Journal 위치를 받아 가기 — 프로세스 사이 계약이 늘고 ingest가 없을 때 읽는 쪽이 못 뜬다. 공유 파일이 단순하다.

### 4.5 업그레이드 절차

> 쉬운 요약: 백업 → 멈춤 → 새 판으로 링크 바꿈 → DB 이관 → 띄움 → 5분 안에 건강하지 않으면 거꾸로. ClickHouse는 **되돌릴 필요가 없는 변경(추가)만** 허용해 되돌림을 단순하게 한다.

| # | 단계 | 실패하면 |
|---|---|---|
| 1 | 사전 점검: 서명, 허용 경로(새 판의 `upgrade-from` 목록에 지금 판), 디스크 여유, 모든 프로세스 ready, 진행 중인 업그레이드 잠금 | 아무것도 안 바꾸고 끝 |
| 2 | 백업: 설정 백업(장비 키로 암호화한 내부 백업 — 사용자 암호 없이, §4.6.3) + `pg_dump`(우리 스키마 3개) + `/etc/clips` tar | 끝 |
| 3 | `/opt/clips/releases/<새 판>`에 설치(RPM `--relocate` 또는 tar 풀기 — OP-Q9) | 새 디렉터리 지우고 끝 |
| 4 | 정지 순서: server → forwarder → realtime → **ingest 마지막**(가능한 오래 받는다). ClickHouse·PostgreSQL은 3rd-party 판이 바뀔 때만. **정지 단계에서 root가 감사 표를 이관한다**(FX5): 앞 판 `audit_event` → 새 표 `audit_event_v2`로 (순번, 해시)가 없는 것만 복사하고 빠진 수를 확인한다. 다시 실행해도 같은 결과이고, 앞 판 표·권한은 남겨 되돌림(옛 판)이 그대로 돈다 | 옛 판으로 다시 기동 |
| 5 | `current` 링크 교체. 설정 파일 이관(새 키는 기본값, 없어진 키는 주석 처리 — 모르는 키를 기동 거절하는 규칙 때문, [bootstrap README §2](../../services/server/bootstrap/README.md)) | 되돌림(7) |
| 6 | 기동 순서: PostgreSQL·ClickHouse → ingest(Journal 복구·ClickHouse DDL은 여기, 추정) → server(Flyway) → realtime → forwarder. 건강 확인: 5분 안에 모두 `ready` + ingest 수신·저장 지표 증가(수신이 원래 0이면 수신 조건 생략) | 되돌림(7) |
| 7 | 되돌림: **되돌림 시작을 먼저 기록**(`rolling-back` + 자동/수동 종류)하고, 정지 → 링크를 옛 판으로 → **PostgreSQL을 2의 덤프로 복원**(Flyway는 앞으로만 가므로) → `/etc/clips` 복원(`/etc/clips.restore`에 다 푼 뒤 바꿔 끼운다) → 옛 판 기동 → 건강 확인. 감사에 남김. **되돌림 도중 끊긴 뒤 다시 실행하면**(번들로든 `--rollback`으로든) 업그레이드를 처음부터 하지 않고 **되돌림부터 이어 간다**(FX3) | 사람에게 넘김(복구 절차서) |

**원격(ssh)으로 실행할 때 (FX3):** 연결이 끊겨도 설치·업그레이드가 죽지 않게 `systemd-run --unit=<이름> --collect`로 실행하고(`--pty`는 쓰지 않는다), 진행은 `journalctl -u <이름>`과 로그 파일로 본다. 끊기면 같은 명령을 다시 실행한다(설치·업그레이드·되돌림 모두 이어서 간다). `clips-install`·`clips-upgrade`는 SIGHUP을 무시한다. 자세한 명령은 [deploy/install/README.md](../../deploy/install/README.md) §1·§4.

**번들을 푸는 자리 (FX3, lead 결정 — 안내로 둔다):** 번들은 **root만 쓸 수 있는 자리**(예: `/root`, root 소유 0700 디렉터리)에 푼다. 번들 디렉터리를 검사하는 동안 일반 계정이 RPM을 바꾸지 못하게 root 전용 사본(`/var/tmp/clips-upgrade.*`, 0700)만 검사·설치하고 번들 안 링크를 거절하지만, `clips-install`의 번들 단계는 **번들 디렉터리의 스크립트 자체**로 돈다 — 번들 자리를 다른 계정이 쓸 수 있으면 사본 복사로 막을 수 없다. 서명 없는 번들(`--allow-unsigned`)도 `VERSION`이 없거나 모양이 다르면 거절한다.

**시험의 한계 (FX3):** 설치·업그레이드 컨테이너 시험(`deploy/packaging/test/`의 `install-test.sh`·`upgrade-test.sh` 등)은 **CI에서 돌지 않는다**(CI는 번들 생성까지). 릴리스 전에 사람이 돌린다. SELinux·RAID·재부팅이 있는 실제 장비는 T10이다.

**이관 규칙 (판마다 지킬 것):**

| 저장소 | 규칙 | 지금 |
|---|---|---|
| PostgreSQL | Flyway 버전 이관, 앞으로만. 되돌림은 덤프 복원 | [db/{platform,device,data,data-alerting,data-forwarding}/V*.sql](../../services/server/) — 이력 표가 모듈별로 나뉜다(H30·H32) |
| ClickHouse | **추가만**: 새 표, `ADD COLUMN IF NOT EXISTS`, 새 MV. 열 지우기·이름 바꾸기·형 바꾸기는 한 판에 하지 않는다(2판에 나눠: 새 열 추가 → 다음 판에서 옛 열 사용 중단 → 그다음 판에서 지움). 옛 판이 새 열을 무시해야 하므로 INSERT는 열 이름을 적는다(추정: 저장 런너가 열 이름을 적는지 확인 필요) | `CREATE … IF NOT EXISTS` 재적용(`data.store.clickhouse.apply-ddl`, `create_ddl`), 열 추가는 `ALTER … ADD COLUMN IF NOT EXISTS`(a-datapath SY-G3) |
| ClickHouse MV 바꿈 | 새 이름 MV + 새 대상 표를 만들고, 읽는 쪽을 옮긴 뒤 다음 판에서 옛 것을 지운다 | 없음 |
| Journal 세그먼트 형식 | 새 형식은 **읽기를 먼저 한 판 내보내고, 쓰기는 다음 판에서** 켠다(되돌린 옛 판이 새 세그먼트를 읽을 수 있게) | segment-format.md 판 칸(추정) |
| 설정 스냅샷(ingest·forwarder 캐시) | 새 칸은 옛 판이 무시해도 되는 것만 | IC-D6 |

### 4.6 설정 백업 형식·암호화

> 쉬운 요약: 백업은 **암호로 잠근 파일 하나**다. 안에는 DB의 설정 표를 JSON으로 담는다. 비밀 값(메일 비밀번호·전송 TLS 키)은 장비 키를 풀어 평문으로 넣되 파일 전체를 백업 암호로 잠근다 — 새 장비는 키가 달라도 복원할 수 있다.

#### 4.6.1 범위

| 넣는다 | 표(스키마) | 비밀 값 |
|---|---|---|
| 장비·장비 유형·사이트 | `device.*` | – |
| 리스너·로그 유형·형식 등록 | `data`의 수신 설정 표 | HTTP 수신 토큰은 해시만(추정) |
| 알람 룰·기본 룰 덮어쓰기·유지보수 창 | `data.alert_rule`·`alert_rule_override`·`maintenance_window` | – |
| 통지 채널 | `data.notification_channel` | SMTP 비밀번호·Webhook 서명 키(SecretBox) → 풀어서 넣음 |
| 전송 규칙 | `data-forwarding` 표 | 전송 TLS 클라이언트 개인 키(SecretBox, FW-D9) → 풀어서 넣음 |
| 계정·보안 정책 | `platform.user_account`·`password_history`·`security_settings` | 비밀번호는 **해시 그대로**(PBKDF2, 풀 수 없다) |
| 저장된 검색(개인·공유) — 범위 `saved-search` | `data.saved_search` | – (2026-12-26 J42 후속, lead 결정. 이 범위가 없는 옛 백업을 복원하면 저장된 검색은 그대로 둔다 — 백업에 든 범위만 바꾼다) |

| 넣지 않는다 | 이유 |
|---|---|
| 세션, 알람·활동·통지 기록, 발동 멱등 표, 후보 장부, 작업 | 기계 상태. 새 장비에서 의미 없다 |
| 감사 기록 | 감사는 지울 수 없는 기록이라 장비를 옮겨도 덮지 않는다. 옮기려면 감사 내보내기(access.md)로 따로(OP-Q10) |
| 설정 파일·비밀 파일 | §4.3. 새 장비 프로파일이 다시 만든다. 단 파일 설정은 **참고 사본**(`files/`)으로 넣어 사람이 비교할 수 있게 |

#### 4.6.2 파일 형식

```
<이름>.cbk = 머리(평문) + 본문(암호문)
머리:  magic "CFGBK1" | 형식 판 | 제품 판 | 만든 시각(UTC) | 장비 이름 | KDF 매개변수(솔트 16B, 반복 수) | 논스 12B
본문:  AES-256-GCM( zip{ manifest.json, tables/<스키마>.<표>.jsonl, files/*(참고 사본) } )
키:    PBKDF2-HMAC-SHA256(백업 암호, 솔트, 600,000회) — P3 비밀번호 해시와 같은 JDK 내장 방식
```

- `manifest.json`: 표마다 행 수·SHA-256, Flyway 판(모듈별 이력 표의 마지막 판). 복원은 **백업의 Flyway 판 ≤ 지금 판**일 때만 — 표를 옛 판 모양으로 넣고 남은 이관을 Flyway로 돌린다(복원 = 빈 스키마에 넣고 이관, 추정 구현 방식).
- 크기 상한: 본문 풀어서 256 MiB, 표 행 수 상한(장비 1만 등 spec 상한) — 복원 입력은 적대적이라고 본다(zip 폭탄·경로 조작 `../` 거절).
- GCM 태그 실패 = 암호 틀림 또는 파일 손상 → 아무것도 하지 않는다.

#### 4.6.3 비밀 값과 키

| 경우 | 처리 |
|---|---|
| 사용자 백업(화면·`clips-backup create`) | 사용자 백업 암호(정책: 12자 이상, 추정)로 잠근다. 비밀 값은 평문으로 안에. 암호는 저장하지 않는다 — 잃으면 못 연다 |
| 업그레이드 전 내부 백업 | 같은 장비에서만 쓰므로 `DATA_ALERTING_SECRET_KEY`에서 파생한 키로 잠근다(사람 암호 없이 자동) |
| 복원 | 비밀 값을 **새 장비의 `DATA_ALERTING_SECRET_KEY`로 다시 암호화**해 넣는다(OP-R16) |
| 장비 키를 잃음 | 채널·전송 비밀 값은 못 푼다 → 그 채널·규칙만 "비밀 값 다시 입력" 상태(지금도 임시 키 재기동 때 같은 동작 — bootstrap README) |

### 4.7 비밀 키 생성 (설치 때)

> 쉬운 요약: 설치 명령이 무작위 값을 만들어 root 전용 파일에 넣는다. 사람에게 보여 주지 않는다.

| 비밀 | 만드는 것 | 쓰는 곳 | 저장 |
|---|---|---|---|
| `DATA_ALERTING_SECRET_KEY` | 32바이트 `/dev/urandom` → Base64 | server(알람 채널·전송 TLS 키 SecretBox) | `/etc/clips/secrets/server.env` |
| PostgreSQL 서비스 계정 | 32자 무작위. 역할은 우리 스키마만 소유(슈퍼유저 아님) | server `PLATFORM_DB_POSTGRESQL_PASSWORD` | `server.env` |
| ClickHouse 서비스 계정 | 32자 무작위. `default` 사용자는 지우거나 루프백·비밀번호 필수로(compose가 하는 것과 같다 — [docker-compose.yml](../../deploy/compose/docker-compose.yml) 주석) | server `DATA_STORE_CLICKHOUSE_PASSWORD`, ingest `data.store.clickhouse.password_env`가 가리키는 변수 | `server.env`, `ingest.env` |
| **내부 API 공유 토큰**(`PLATFORM_INTERNAL_TOKEN`) | 32바이트 난수(64자). **설치가 만들고**(`lib.sh ensure_internal_token`), **업그레이드는 정지 단계에서** 토큰이 없는 앞 판 장비에 만든다(실패하면 되돌림, 다시 실행해도 같은 값, 끊긴 뒤 다시 하면 빠진 파일만 채운다) | server·ingest·realtime·forwarder의 내부 API 요청·검사(`X-Internal-Token`, access.md §4.5.2) | `/etc/clips/secrets/{server,ingest,realtime,forwarder}.env`에 **같은 값**(0600 root — `clips` 계정은 못 읽는다). 설치물 단위는 `PLATFORM_INTERNAL_TOKEN_REQUIRED=true`라 없거나 개발 기본값이면 기동을 거절한다. realtime·forwarder 단위는 `EnvironmentFile=-`라 되돌린 옛 판도 뜬다 |
| 최상위 관리자 1회용 비밀번호 | **server가** 첫 기동에 만든다(20자, P3) | 첫 로그인 | `/var/lib/clips/server/initial-admin-password` 0600 |

- 재설치·업그레이드는 있는 값을 **덮지 않는다**(OP-N8 멱등). 비밀 파일이 없을 때만 만든다.
- 설정 요약 로그에 비밀 값이 나오지 않는 것은 이미 server가 지킨다(bootstrap README §2 끝). 설치 스크립트도 `set +x`·값 마스킹.

### 4.8 시스템 상태 화면 (SY-G1)

> 쉬운 요약: 화면 `/monitor/system`은 이미 다섯 가지를 보여 준다. 알람도 H32에서 서버 판정으로 들어왔다. 남은 것은 판·Journal 모드·백업 시각 같은 "운영 정보" 칸과 디스크를 **파티션별**로 나누는 일이다.

| 보여 줄 것 | 지금 | 근거 |
|---|---|---|
| 수신·저장 eps, 저장 적체, 검색 가능 지연 p95, 디스크·남은 일수, 프로세스 | 있다 | [MonitorSystemPage.tsx](../../web/apps/poc-console/src/pages/MonitorSystemPage.tsx), API `/api/v1/ops/pipeline`(+SSE, [OpsApi.java](../../services/server/app-visibility-ops/src/main/java/dev/clipsplatform/app/visibility/ops/OpsApi.java)) |
| 이상 → 기본 알람(프로세스 중단·디스크·적체·실시간 지연·장비 끊김·전송) | **있다(H32)** — a-datapath SY-G1의 "알람 없음"은 H32 뒤로 바뀌었다 | [HealthEvaluator.java](../../services/server/data-alerting/src/main/java/dev/clipsplatform/data/alerting/HealthEvaluator.java), [schema/content/alerts/sys.*.json](../../schema/content/alerts/) |
| 화면의 "이상 신호" | 브라우저 계산([signals.ts](../../web/apps/poc-console/src/monitor/signals.ts)) — 서버 알람과 **판정이 둘** | 화면은 열린 알람을 보여 주는 쪽으로 바꾸길 권한다(T12) |
| 디스크를 파티션별(ClickHouse·Journal spill·Journal tmpfs·로그) | 일부(Journal 지표 `data.journal.tmpfs.used_ratio`·`disk.used_bytes`, ingest `io.store_disk_*`) | journal README 지표 표, D7 §2 |
| 판·프로파일·Journal 모드·최근 백업 시각·마지막 업그레이드 결과 | 없다 | 새 API 필요(`/api/v1/system/info` 추정 — spec PR) |
| NTP 상태 (○) | 없다 | SY-G5. 작게라도 권한다(a-datapath SY-G5) |

---

## 5. 현재 구현과의 차이와 작업 후보

> **2026-12-26 표시.** 이 절은 2026-12-22 작성 시점의 기록이다. 그 뒤 **T1~T9·T12는 구현됐다**(설치 번들·`clips-install`·`clips-upgrade`·백업·복원·콘솔 정적 파일·상태 화면 "운영 정보", OP1 #392·OP2 #409). **T10(기준 장비에서 설치·업그레이드 측정)은 장비 측정 대기**, **T11(NTP)은 ○라 하지 않았다**. 지금 판정은 [mvp-gap/final-2026-12.md](mvp-gap/final-2026-12.md) §2.5가 최신이다(추정 — 칸마다 코드를 다시 확인하지는 않았다).

> 쉬운 요약(작성 시점): 설치·업그레이드·백업은 **코드가 없다**. 상태 화면과 알람은 대부분 있다. 작업 후보 T1~T12.

| # | 현재 | 문제 | 영향 | 바꿀 것 | 작업 후보 |
|---|---|---|---|---|---|
| 1 | `deploy/`에 개발용 compose만. "packaging/·systemd/는 단계 2"([deploy/README.md](../../deploy/README.md)) | RPM·systemd·오프라인 번들 없음 | SY-G2 불가 | §4.1·§4.2 | **T1** packaging(nfpm RPM) + systemd 단위·cgroup + `clips-install` (deploy) |
| 2 | ClickHouse·PostgreSQL을 Docker 이미지로만 씀 | 3rd-party RPM 묶음·초기화 없음 | 폐쇄망 설치 불가 | 번들에 RPM + 로컬 저장소, DB·역할 생성 스크립트(compose init SQL 재사용) | **T2** 오프라인 번들 생성기 (deploy) |
| 3 | 비밀 값은 환경 변수로 받기만. 알람 키가 없으면 임시 키 | 설치가 만들지 않으면 재기동마다 채널 비밀 값을 잃는다 | 메일·Webhook·전송 TLS 깨짐 | §4.7 | T1에 포함 |
| 4 | Journal 키를 ingest·forwarder·realtime이 따로 가짐, realtime은 `mode`를 모름 | 모드 바꿀 때 갈라진다(C10 남은 문제 3) | 읽는 쪽이 세그먼트를 못 찾음 | §4.4 공유 파일 + `clips-ctl journal set-mode` | **T8** 설정 로더 "공유 Journal 파일"(C·D·forwarder·realtime) + `clips-ctl` (deploy) |
| 5 | 업그레이드 도구 없음. PostgreSQL은 Flyway, ClickHouse는 `IF NOT EXISTS` 재적용뿐, 되돌림 없음 | SY-G3 불가 | – | §4.5 | **T5** `clips-upgrade`(링크 교체·덤프·건강 확인·되돌림) (deploy) |
| 6 | ClickHouse 이관 규칙이 문서로 없음 | 어떤 판이 열을 지우면 되돌림이 깨진다 | 데이터 손상 | §4.5 규칙을 schema/ddl README에 + 검사(지우기·이름 바꾸기 DDL 거절) | **T6** ClickHouse 이관 규칙·검사 + 되돌림 시험 (F·deploy) |
| 7 | 설정 백업·복원 코드 없음(a-datapath SY-G4) | SY-G4 불가 | 장비 교체 때 손으로 다시 입력 | §4.6 | **T3** spec: 백업 API(`POST /api/v1/system/backups`, `GET …/{id}`, `POST /api/v1/system/restore` 미리 보기·실행) · **T4** server 모듈(`platform-backup` 추정 — 여러 계층 표를 읽어 ADR-0001 위치 결정 필요, OP-Q11) · **T7** 콘솔 System › 백업 (J) |
| 8 | 모르는 설정 키는 기동 거절(server·ingest) | 판 올릴 때 지운 키가 남으면 못 뜬다 | 업그레이드 실패 | 업그레이드가 키 목록을 비교해 이관 | T5에 포함 |
| 9 | ingest 내부 리스너 API는 포트 1024 미만을 거절([ingest README](../../services/ingest/go/README.md) 표). 기본 리스너는 514(ingest-config S1) | DB 스냅샷 경로가 514를 열 수 있는지 확인 못 함(추정) | 기본 리스너가 안 열릴 수 있음 | `CAP_NET_BIND_SERVICE` + 스냅샷 경로 확인 | T1에서 확인 |
| 10 | 설치 30분 측정 없음 | 목표 확인 불가 | – | 기준 장비에서 S1 시간 재기, ClickHouse fsync on/off 저장 지연(D7 대안) 함께 | **T10** 어플라이언스 설치·업그레이드 측정 (I) |
| 11 | NTP 상태 없음(SY-G5 ○) | 시각 어긋남을 모른다 | 검색 지연·시간대 혼동 | `chronyc tracking` 읽어 상태 API 한 칸 | **T11** (○, 작게) |
| 12 | 화면 이상 신호를 브라우저가 계산, 서버 알람과 별개 | 두 판정이 다를 수 있다 | 혼동 | 화면이 열린 시스템 알람을 보여 줌 + 판·모드·백업 칸 | **T12** 상태 화면 보강 (J + H: `/api/v1/system/info` spec) |
| 13 | 1회용 비밀번호 파일은 `clips` 소유 0600, access.md는 "root만" | 문구 어긋남 | 작다 | OP-Q8 | – |
| 14 | 콘솔 정적 파일을 내 주는 곳이 없다(개발 서버 프록시만) | 설치물에서 콘솔을 어디서 여나 | 첫 로그인 불가 | server가 정적 파일을 내 주기(추정 — 확인 필요) | **T9** server 정적 파일 + 같은 출처(CSRF `Origin` 검사와 맞음) (H) |

**순서 추천:** T3(spec) → T1·T2·T8·T9 병렬 → T4 → T5·T6 → T7·T12 → T10(어플라이언스) — T11은 여유 있을 때.

---

## 6. 결정 기록

> 쉬운 요약: 이 문서가 새로 정한 것은 없다. 다른 문서에서 이미 정해져 이 문서가 따르는 것만 모았다.

| 결정 | 내용 | 출처 |
|---|---|---|
| 기본 Journal 모드 | 성능(performance). 모드 전환 파일 이전은 ingest 시작 때 자동 | 사용자 2026-12-22, C8 §6.2, C10 |
| 모드 전환 때 옛 자리 | `data.journal.previous_root`·`previous_spill_root` | C10 |
| ClickHouse INSERT 확정 | 서버 설정 `fsync_after_insert=1`·`fsync_part_directory=1`, 꺼져 있으면 ingest 경고 | D7 §4 |
| ClickHouse 디스크 상한 동작 | 상한에서 오늘보다 오래된 가장 오래된 하루치 원본을 지움, 롤업 유지 | D7 §2 |
| 원본 보관 기간 설정 | 원본 묶음마다 화면·API로 바꾼다(1~3650일 — 기술 범위). 롤업 보관은 보기만. server가 저장소 계정으로 `MODIFY TTL`(권한을 넓히지 않는다). 감사를 먼저 쓰고 적용. 보관 기간 안의 날을 디스크 상한이 지우면 알람 | FX11 (lead 추천안, 2026-12-26). 최소 보관 일수·기본값은 사용자 결정 대기 |
| 첫 관리자 | 1회용 무작위 비밀번호 파일, 첫 로그인 변경 강제, root 복구 명령 `clips-server reset-admin-password` | AC-D10, P3 |
| 콘솔 HTTPS | **맨 마지막**에 한다. 지금 PoC 개발 단계는 HTTP만 고려한다. 그때까지는 설치 안내로 위험을 알린다 | AC-D11, MG-D16(사용자 2026-12-26) |
| 감사 관리 계정 | server에서 빼고 root 타이머로 옮겼다(키 해시·외부 체크포인트는 넣지 않음) | FX5 lead 결정 2026-12-26 |
| 번들 푸는 자리 | "root 전용 자리에 푼다"는 운영 안내로 둔다 | FX3 lead 결정 2026-12-26 |
| 설정 백업·복원은 MVP | IC-N10 단계 2 → MVP | IC-D17, MG SY-G4 |
| 업그레이드 형태 | `/opt/clips/releases/<판>` + `current` 링크, 실패 시 롤백 | architecture.md §11.1 |
| 시스템 장애 기본 알람 | `sys.process_down`·`disk_low`(85/95%)·`ingest_backlog`·`realtime_lag`·`device_log_gap`·`notify_failure` + 전송 4개 | alerting.md 확정 v2, A24, H32 |

---

## 7. 미결정

**결정 (2026-12-25, lead — 사용자 위임): 모두 추천안대로.** Q3 ClickHouse 디스크 확정은 켠 채 시작(장비 측정에서 밀리면 배치 대기 5초), Q4 Journal 모드 변경은 MVP에서 명령만(화면은 보기), Q5 업그레이드는 명령만, Q6 RHEL 9 계열 기준(실제 장비 OS는 설치 시험 때 확인).

> 쉬운 요약: 사용자에게 물을 것 11개. 모두 추천안이 있다. 특히 Q3(HDD RAID 5에서 ClickHouse fsync), Q4(Journal 모드를 화면에서 바꿀지), Q6(OS)이 일정에 영향이 크다.

| 번호 | 질문 | 선택지 | **추천안** (이유) |
|---|---|---|---|
| OP-Q1 | Journal 디스크 보관(spill 한도) 기본 | ① 4시간분(S 80 GiB) ② 12시간분(S 240 GiB) ③ 디스크의 고정 % | **①** — RAID 5 한 볼륨을 ClickHouse와 나눠 쓴다. 4시간이면 DB 점검·장애를 덮고, 길게 필요하면 전송 보류(`hold_max_age` 4h)와 맞다 |
| OP-Q2 | Journal tmpfs 크기 | ① 전용 tmpfs 마운트(S 1 GiB/M 2/L 4) ② `/dev/shm` 그대로(RAM 절반) | **①** — 16 GB 장비에서 RAM 절반을 Journal이 잡으면 ClickHouse 7~8G와 다툰다. 전원 장애 때 잃는 상한도 작아진다(C8 §4.2: `/dev/shm` 8 GiB면 최대 약 18분분) |
| OP-Q3 | ClickHouse INSERT fsync 기본(HDD RAID 5) | ① 켬(지금) ② 끔 + "전원 장애 때 최근 저장분 일부 유실" 안내 ③ 켬 + 배치 대기 1→5초 | **①로 시작, 어플라이언스 측정(T10)에서 저장 적체가 생기면 ③** — 유실 없는 쪽을 기본으로 두고 숫자로 바꾼다(D7 대안). 쓰기 캐시(BBU) 유무를 설치 점검에 넣는다 |
| OP-Q4 | Journal 모드를 MVP에서 화면으로 바꿀 수 있나 | ① 화면은 보기만, 바꾸기는 `clips-ctl` 명령 ② 화면에서 바꾸기(server가 sysagent로 명령 실행) | **①** — 바꾸면 수신이 잠시 멈추고 세 프로세스를 재시작해야 한다. 화면에서 하려면 권한 있는 대리 프로세스(sysagent, architecture.md §7.2)가 필요해 MVP 범위가 커진다 |
| OP-Q5 | 업그레이드를 화면에서 할 수 있나 | ① MVP는 명령만 ② 화면 업로드 + 실행 | **①** — 같은 이유(root 권한 작업). 화면에는 판과 마지막 업그레이드 결과만 |
| OP-Q6 | 기준 OS | ① RHEL 9 계열(Rocky/Alma 9) ② 지금 어플라이언스 OS(확인 필요) ③ 둘 다 | **① + 지금 OS 확인** — RPM·systemd·tmpfs·SELinux 정책이 OS에 기댄다. 어플라이언스 OS를 알려 주면 그것을 기준으로 바꾼다 |
| OP-Q7 | 백업에 파일 설정(포트·Journal·디스크 상한)도 복원하나 | ① 복원 안 함(참고 사본만) ② 고른 키만 복원 | **①** — 새 장비의 하드웨어·프로파일이 다를 수 있다. 사람이 사본을 보고 맞춘다 |
| OP-Q8 | 1회용 비밀번호 파일 소유 | ① `clips` 소유 0600(P3 그대로), access.md 문구를 "서비스 계정·root만"으로 ② 설치가 root 소유로 옮기고 server는 쓰기만 | **①** — `clips`는 로그인 셸이 없다. ②는 권한 분리가 복잡해지는 데 비해 얻는 것이 작다. 설치 끝에 "`sudo cat <경로>`"를 안내 |
| OP-Q9 | 판 나란히 두기(`releases/<판>`)를 RPM으로 어떻게 | ① RPM은 판 이름이 붙은 패키지(`clips-server-1.2`)로 나란히 설치 ② 번들 안 tar를 `clips-upgrade`가 풀고 RPM은 `clips-deploy`만 ③ RPM 한 판만, 되돌림은 옛 RPM 재설치 | **②** — 일반 RPM은 같은 이름의 옛 판을 지워 버려 링크 교체·즉시 되돌림이 어렵다. RPM 데이터베이스와 실제 파일이 어긋나는 단점은 `clips-ctl version`으로 보완. ①도 가능(검토 필요) |
| OP-Q10 | 감사 기록을 백업·복원에 넣나 | ① 넣지 않음(감사 내보내기로 따로) ② 넣되 새 장비에 "가져온 감사"로 따로 표시 | **①** — 감사는 장비의 기록이고 덮으면 무결성이 깨진다 |
| OP-Q11 | 백업 모듈 위치(ADR-0001) | ① `platform-backup`(각 모듈이 "내 표 내보내기·가져오기" 인터페이스를 구현, 플랫폼이 묶음) ② `app-*` 하나가 모든 표를 직접 읽음 | **①** — 플랫폼은 위 계층을 몰라야 하므로 각 모듈이 구현을 등록하고(bootstrap이 잇는다) 플랫폼은 형식·암호화만 맡는다. 계층 방향이 지켜진다 |

---

## 판 이력

| 판 | 날짜 | 내용 | 출처 |
|---|---|---|---|
| v0 | 2026-12-22 | 초안. 시나리오 4개, OP-R1~R20, OP-N1~N8, 프로파일 기본값, 패키지·디렉터리·설정 경계·공유 Journal 설정·업그레이드·백업 형식, 차이 14·작업 후보 T1~T12, 미결정 OP-Q1~Q11 | S32 (#353) |
| v1 | 2026-12-25 | 확정(사용자 위임, lead가 §7을 결정) | S32 이후 |
| v1.1 | 2026-12-26 | S4·§4.3·§6: 원본 보관 기간 설정(화면·API, 감사), 실제 보관 일수, 보관 기간보다 일찍 지움 알람 | FX11 |
| v1.2 | 2026-12-26 | §4.1 root 감사 타이머·`audit-admin.env`, §4.2 비밀 파일, §4.5 감사 표 이관·되돌림 잇기·원격 실행·번들 자리·시험 한계, §5·§1 표시, §6 결정 | FX3·FX5·FX9 |
