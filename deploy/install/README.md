# deploy/install — clips-install·clips-upgrade·clips-backup·clips-ctl·systemd 단위·프로파일 (`clips-deploy` RPM 내용)

장비에 설치되는 명령과 파일. 만드는 법은 [../packaging/README.md](../packaging/README.md). 계약 [operations.md](../../docs/spec/operations.md)
§2 S1~S3·§4.2·§4.4~§4.7, 작업 [OP1](../../docs/plan/tasks/OP1.md)·[OP2](../../docs/plan/tasks/OP2.md).

| 파일 | 설치 자리 | 내용 |
|---|---|---|
| `clips-install` | 번들 맨 위, `/usr/sbin` | 설치(아래) |
| `clips-ctl` | `/usr/sbin` | `status`·`version`(깔린 판·마지막 업그레이드)·`journal show`·`journal set-mode`·`rollup recompute`(롤업 재계산, H39) |
| `clips-upgrade` | `/usr/sbin` | 판 올리기·자동 되돌림·`--rollback`(§4 아래, OP2) |
| `clips-backup` | `/usr/sbin` | 설정 백업 `create`(백업 암호를 터미널에서 두 번)·`list`(OP2) |
| `lib.sh`, `journal-json.py`, `upgrade-helper.py` | `/usr/share/clips-deploy` | 명령들이 함께 쓰는 상수·함수, 공유 Journal 파일 계산, 업그레이드 도구(ClickHouse 추가형 검사·설정 이관·결과 파일) |
| `upgrade/config-changes.json` | 〃 | 판을 올릴 때 설정 파일에 더할 키·지울 키(판마다 고친다) |
| `journald/50-clips.conf` | `/usr/lib/systemd/journald@<단위>.conf.d/` | 프로세스별 로그 상한 100 MB × 5(T7) |
| `systemd/` | `/usr/lib/systemd/system` | `clips.target`, 서비스 4개, `run-clips-journal.mount` |
| `profiles/{S,M,L}.env` | `/usr/share/clips-deploy/profiles` | 프로파일 기본값(operations.md §3.3) |
| `templates/` | 〃 | 설정 파일 틀(server·ingest·realtime·forwarder) |
| `clickhouse/` | 〃 | ClickHouse 자원 상한·서비스 계정 틀. `02-insert-durability.xml`은 빌드 때 compose의 같은 파일을 복사한다 |

## 1. 설치 (`sudo ./clips-install`)

```bash
tar -xf clips-bundle-<판>.x86_64.tar && cd clips-bundle-<판>.x86_64
sudo ./clips-install [--profile S|M|L] [--address <관리망 IP>] [--yes] [--trusted-key <공개 키> | --allow-unsigned]
```

| # | 단계 | 다시 실행하면(OP-N8) |
|---|---|---|
| 1 | 번들 서명(`SHA256SUMS.asc`, 없으면 `--allow-unsigned` 필요) → `SHA256SUMS` → 목록에 없는 RPM 거절 | 같음 |
| 2 | 번들 안 로컬 저장소에서만 `dnf install`(다른 저장소 끔) → 설치된 `/usr/sbin/clips-install`로 넘긴다 | 이미 깔렸으면 그대로 |
| 3 | 계정 `clips`(로그인 셸 없음), 디렉터리·권한(§4.2) | 같음 |
| 4 | 프로파일: CPU·메모리로 추천 → 확인(`--yes`면 생략) → `/etc/clips/profile`, `profile.env` | 있으면 그대로, 바꾸려면 `--profile X --yes` |
| 5 | **비밀 값 생성**: `DATA_ALERTING_SECRET_KEY`(32 B Base64), PostgreSQL·ClickHouse 서비스 계정 비밀번호(16 B → 32자), 감사 계정 2개 비밀번호(P5), 내부 API 공유 토큰(FX10, 32 B → 64자) → `/etc/clips/secrets/server.env`·`ingest.env`·`realtime.env`·`forwarder.env`(0600 root, 토큰은 네 파일에 같은 값 — systemd가 환경 변수로 넘긴다). 감사 관리 계정 비밀번호는 root 전용 `audit-admin.env`(0600 root)에만 둔다 — server는 갖지 않는다(FX5). 화면·로그에 내지 않는다 | **덮지 않는다**. 내부 토큰이 없는 옛 장비는 업그레이드가 만들어 네 파일에 넣는다(있으면 그대로, 끊겨도 다시 실행하면 채운다). 감사 계정 값이 없는 옛 `server.env`에는 일반 계정 줄만 덧붙이고, 관리 계정 줄이 있으면 같은 값으로 `audit-admin.env`로 옮긴다 |
| 6 | 설정 파일 `/etc/clips/{server.properties,ingest.json,realtime.properties,forwarder.json,journal.json}`(0640 root:clips) | **덮지 않는다** |
| 7 | systemd drop-in(`*.d/50-clips-profile.conf`): `MemoryMax`·`CPUWeight`(우리 4개 + ClickHouse·PostgreSQL), tmpfs 크기·소유 | 프로파일 값으로 다시 쓴다 |
| 8 | Journal tmpfs 마운트(`/run/clips/journal`) | 마운트돼 있으면 건드리지 않는다(메모리 Journal을 잃지 않게) |
| 9 | PostgreSQL 18: `initdb`(UTF-8, 로컬 peer·TCP SCRAM) → `shared_buffers` → 역할 `config_svc`(슈퍼유저 아님) → DB `config`. 스키마는 server가 Flyway로 | 없을 때만 만든다, 비밀번호는 `server.env` 값으로 맞춘다 |
| 10 | ClickHouse: 자원 상한·INSERT 확정(fsync)·서비스 계정 `logs_svc`(SHA-256만, 루프백만, `default` 사용자 지움) → DB `logs`. 표는 ingest가 `create.sql`로. **감사 계정(P5)**: `audit_writer`(감사 표 `audit.audit_event_v2`의 `INSERT`·`SELECT`만 — 지우기·고치기 없음, AC-N9)·`audit_admin`(감사 DB·표 만들기, 보관 기간 TTL, 앞 판 표 옮기기만 — root만 쓴다) → DB `audit`(로그 DB와 따로 — `logs_svc`의 `GRANT ALL ON logs.*`가 닿지 않게). 표(MergeTree)는 판 링크를 만든 뒤 root가 `audit_admin`으로 만들고, 보관 기간은 `clips-audit-upkeep.timer`(시간마다 `clips-ctl audit upkeep`, 하한 183일)가 맞춘다(FX5) | 설정이 바뀌었을 때만 재시작. 옛 `server.properties`에 감사 키가 없으면 덧붙인다 |
| 11 | `/opt/clips/current` → `releases/<판>` | 있으면 옮기지 않는다(판 바꾸기는 OP2) |
| 12 | firewalld가 돌면 514/udp·514/tcp·8080/tcp | 같음 |
| 13 | `clips.target` 기동 → **자가 점검**: 프로세스 6개 실행, 지표 포트 4개 응답, UDP/TCP 514 열림, 1회용 비밀번호 파일, 디스크 사용률, 시간 동기 | 같음 |
| 14 | 콘솔 주소와 `sudo cat /var/lib/clips/server/initial-admin-password` 안내, **HTTP 경고**(관리망에서만) | – |

설치 로그는 `/var/log/clips-install.log`(0600 root). 비밀 값은 들어가지 않는다 — 비밀 값은 셸 변수와 0600 파일에만 있고,
명령 인자(argv)로도 넘기지 않는다(PostgreSQL은 표준 입력, ClickHouse는 0600 임시 헤더 파일).

### 원격(ssh)으로 설치·업그레이드할 때

설치(수 분)·업그레이드(건강 확인까지 5~10분) 도중 ssh가 끊기면 단계 중간에서 멈출 수 있다. 명령은 터미널 끊김(SIGHUP)을 무시하고
화면에 못 쓰게 돼도 로그 파일에는 계속 쓰지만, 로그인 세션 정리(logind) 등으로 같이 끝날 수 있다. **원격에서는 systemd 단위로 돌린다** —
접속과 무관하게 끝까지 가고, 진행은 저널·로그 파일로 본다. 묻는 단계가 없게 `--yes`를 준다.

```bash
# 설치: 번들을 푼 디렉터리에서
sudo systemd-run --unit=clips-install --collect "$PWD/clips-install" --yes --trusted-key <공개 키의 절대 경로>
# 업그레이드·수동 되돌림
sudo systemd-run --unit=clips-upgrade --collect /usr/sbin/clips-upgrade "$PWD/clips-bundle-<새 판>.x86_64.tar" --trusted-key <공개 키> --yes
sudo systemd-run --unit=clips-upgrade --collect /usr/sbin/clips-upgrade --rollback --yes

sudo journalctl -u clips-upgrade -f          # 진행 보기(끊겨도 다시 붙어 본다). 끝나면 systemctl status clips-upgrade의 결과 코드
sudo tail -f /var/log/clips-upgrade.log      # 같은 내용(설치는 /var/log/clips-install.log)
```

경로는 절대 경로로 준다(단위는 `/`에서 돈다). `--pty`는 쓰지 않는다 — 터미널을 이어 붙이면 접속이 끊길 때 같이 끝난다.
`systemd-run`을 쓸 수 없으면 `tmux`·`screen` 안에서 돌린다. 그래도 끊겼다면 같은 명령을 다시 실행한다 — 설치는 처음부터 다시 돌아도 안전하고,
업그레이드는 `state.env`의 단계부터 이어서 한다(되돌림 도중이었으면 되돌림부터, §4).

### 이름

제품 DB 이름에 제품명을 쓰지 않는다(ADR-0008): PostgreSQL DB `config`·역할 `config_svc`, ClickHouse DB `logs`·사용자 `logs_svc`, 감사 DB `audit`·사용자 `audit_writer`·`audit_admin`.
개발용 흐름별 DB(`clips_<흐름>`, deploy/compose)와 다르다. 배포물(RPM·명령·디렉터리·계정 `clips`)에는 제품명을 쓴다.

## 2. 프로세스와 systemd

| 단위 | 실행 | 계정 | 비고 |
|---|---|---|---|
| `clips-ingest` | `ingest-go -config /etc/clips/ingest.json -journal-config /etc/clips/journal.json` | clips | `AmbientCapabilities=CAP_NET_BIND_SERVICE`(514) 하나만 |
| `clips-server` | `runtime/bin/java $SERVER_JAVA_OPTS -cp server/lib/* …ServerMain --config /etc/clips/server.properties` | clips | 콘솔 정적 파일을 8080에서 함께 낸다(`platform.http.static_dir`) |
| `clips-realtime` | `runtime/bin/java … RealtimeMain --journal-config /etc/clips/journal.json /etc/clips/realtime.properties` | clips | `After=clips-ingest`, `Wants=`(ingest가 죽어도 남은 것을 읽는다) |
| `clips-forwarder` | `forwarder -config /etc/clips/forwarder.json -journal-config /etc/clips/journal.json` | clips | 〃 |

모든 서비스: `NoNewPrivileges`, `ProtectSystem=strict` + 필요한 자리만 `ReadWritePaths`, `PrivateTmp`, `ProtectHome` 등(OP-N3).
로그는 표준 오류 → 프로세스별 journald 이름 공간(`journalctl --namespace=clips-ingest -u clips-ingest`), 상한 100 MB × 5 — §6.

## 2b. 롤업 재계산 (H39)

원본 저장이 롤업보다 우선이다 — 롤업(MV)이 오류를 내도 저장 소비자는 원본을 넣고(`materialized_views_ignore_errors=1`) 그 블록만
롤업에서 빠진다. 빠지면 ingest 지표 `io.store_rollup_errors_total`이 늘고 기본 알람 `sys.rollup_error`가 뜬다. 그 무렵 날을 원본에서
다시 만든다:

```bash
sudo clips-ctl rollup recompute --from 2026-12-20 --to 2026-12-22          # 계획만 보인다
sudo clips-ctl rollup recompute --from 2026-12-20 --to 2026-12-22 --yes    # 날마다·롤업 테이블마다 지우고 다시 넣는다
```

- 기간은 UTC 날짜 `[from, to)`, 한 번에 31일까지. 원본이 남은 날만(보관 기간·디스크 상한이 지운 날은 거절 — 지우면 롤업이 줄어든다).
- 끝나지 않은 구간(지금 − 5분 이후가 걸친 버킷, 예: 오늘의 1d)은 건너뛴다 — 다음 날 다시 돌린다.
- 멱등이다: 중간에 실패하면 같은 명령을 다시 돌린다. 저장 지연이 작을 때 돌린다(지우기와 다시 넣기 사이에 늦게 온 그 날 로그는 두 번 셀 수 있다).
- `--table rollup_stats_1h,rollup_threat_1h`로 테이블을 좁힐 수 있다.

## 3. 공유 Journal 설정과 모드 바꾸기 (§4.4, T8)

`/etc/clips/journal.json`에는 `data.journal.*`만 있다. ingest·realtime·forwarder가 **자기 설정 파일보다 먼저** 읽고, 같은 키가 자기
설정 파일에 있으면 기동을 거절한다(로더: [journal/go/shared.go](../../journal/go/shared.go), realtime `SharedJournalSettings`).

```bash
sudo clips-ctl journal set-mode durable      # 또는 performance. --yes면 확인을 묻지 않는다
```

순서: 새 내용 계산(`previous_root`·`previous_spill_root`를 지금 값에서 채움) → realtime·forwarder 정지 → ingest 정지 → 파일 교체 →
ingest 기동(`MigrateMode`가 옮김, C10) → **새 자리에 head가 생기고 옛 자리 head가 지워졌는지 확인** → realtime·forwarder 기동 →
`previous_*` 지움. 옮기지 못하고 옛 모드로 열렸으면 파일을 되돌리고 읽는 쪽을 옛 설정으로 띄운다. ingest가 뜨지 못하면(옛 spill을
모름 등) 멈추고 로그를 보여 준다 — 옛 파일은 `/etc/clips/journal.json.before-set-mode`.

| 모드 | `root` | `spill_root` | 디스크 한도 |
|---|---|---|---|
| performance(기본) | `/run/clips/journal`(전용 tmpfs) | `/var/lib/clips/journal` | `spill_max_bytes`(S 80 GiB) |
| durable | `/var/lib/clips/journal` | – | `primary_max_bytes`(같은 값) |

## 4. 판 올리기와 되돌리기 (`sudo clips-upgrade`, OP2 T5·T6)

```bash
sudo clips-upgrade clips-bundle-<새 판>.x86_64.tar --trusted-key <공개 키>   # 개발 번들은 --allow-unsigned (출시 판은 받지 않는다)
sudo clips-upgrade --rollback                                               # 마지막으로 올린 판을 업그레이드 직전 상태로
```

| # | 단계 | 실패하면 |
|---|---|---|
| 1 | 사전 점검: 잠금, 서명·체크섬, `UPGRADE_FROM`(지금 판이 올릴 수 있는 판인가)·새 판이 더 높은가, ClickHouse·PostgreSQL 판 같음, **ClickHouse DDL 추가형 검사**(새 clips-ingest RPM에서 `create.sql`을 꺼내 지금 판과 비교 — 표·칸·MV 지우기·이름 바꾸기·형 바꾸기·`MODIFY COLUMN`·`DROP` 거절), 디스크, 모든 프로세스 실행 중. 받던 로그가 있는지 10초 잰다 | 아무것도 안 바꾸고 끝 |
| 2 | 백업 → `/var/lib/clips/upgrade/<옛 판>-<시각>/`(root 0700): 내부 설정 백업(장비 키), `pg_dump -Fc`(DB `config` 전체), `/etc/clips` tar | 끝 |
| 3 | 새 판 RPM을 `rpm -i`로 옛 판 **옆에** 깐다(`/opt/clips/releases/<새 판>`), `clips-deploy`만 `rpm -U` | – |
| 4 | 정지: server → forwarder → realtime → ingest | – |
| 5 | `current` 링크 교체 + 설정 이관(`config-changes.json`: 새 키는 장비 값으로 추가, 없어진 키는 주석) | 되돌림 |
| 6 | 기동: ingest → server(Flyway) → realtime → forwarder. **건강 확인**(기본 300초 `--health-timeout`): 네 단위 실행 + 지표 포트 4개 응답 → 30초 더 지켜봐 재시작(`NRestarts`)이 늘지 않음 → 받던 로그가 있었으면 수신·저장 건수 > 0 | 되돌림 |
| 7 | 되돌림: **먼저 `state.env`에 `rolling-back`을 적는다** → 정지 → 옛 판 링크 → PostgreSQL을 2의 덤프로 다시 만들기(Flyway는 앞으로만 간다) → `/etc/clips` 복원(사본을 `/etc/clips.restore`에 다 푼 뒤 바꿔 끼운다. 새 판이 고친 것은 백업 디렉터리로 옮겨 둔다) → 기동 → 건강 확인 → 실패한 새 판 RPM 지움 | 옛 판도 건강하지 않으면 결과 `failed` — 사람이 복구 절차서로 |

결과는 `/var/lib/clips/upgrade/last-result.json`(System 상태 화면의 "마지막 업그레이드")과 감사(`platform:system:upgrade`, 주체 `clips-upgrade`)에 남는다.
업그레이드 로그는 `/var/log/clips-upgrade.log`(root 0600, 비밀 값 없음). 단계는 `state.env`에 적혀 끊겨도 같은 번들로 다시 돌리면 이어서 한다(OP-N8).
되돌림 도중 끊겼으면 다시 실행(`clips-upgrade <번들>`이든 `clips-upgrade --rollback`이든)이 번들을 보지 않고 **되돌림부터 처음부터** 다시 한다 —
DB는 덤프로 다시 만들고 `/etc/clips`는 사본으로 다시 바꿔 끼우므로 반쯤 복원된 상태(DB를 지운 뒤, `/etc/clips`를 옮긴 뒤)에서도 끝까지 간다.
원격에서는 접속이 끊겨도 이어지게 `systemd-run`으로 돌린다(§1 "원격(ssh)으로 설치·업그레이드할 때").
번들은 tar든 디렉터리든 root 전용 임시 자리(`/var/tmp/clips-upgrade.*`, 0700)에 복사한 사본으로 검사하고 깐다. 번들 안 링크는 거절한다.
판은 지금 판 + 옛 판 2개를 남기고, 업그레이드 전 백업은 최근 3개를 남긴다. 정지 동안 UDP는 잃고 TCP 장비는 다시 보낸다(S2).

**ClickHouse는 되돌리지 않는다** — 추가만 허용했으므로 옛 판이 새 표·칸을 무시한다(§4.5 이관 규칙). 3rd-party 판이 바뀌는 번들은 받지 않는다(다음 작업).

**`clips-deploy` 규칙:** 명령·systemd 단위는 한 판만 둔다(되돌려도 새 것이 남는다). 그래서 새 `clips-deploy`는 **옛 판(지금 + 옛 2개)도 띄울 수 있어야 한다** —
단위의 실행 경로(`/opt/clips/current/...`)·인자를 판 사이에 바꾸려면 옛 판이 장비에서 다 빠진 뒤에 한다. RPM 데이터베이스에 `clips-server` 등이 판마다 따로 보이는 것은
의도다(`dnf check`가 중복으로 보인다 — `clips-ctl version`이 판 목록을 보여 준다).

## 5. 설정 백업 (`sudo clips-backup`, OP2)

```bash
sudo clips-backup create [--out <파일>]   # 백업 암호 두 번(12자 이상, 화면에 보이지 않는다). /var/lib/clips/backup에도 넣는다
sudo clips-backup list
```

화면 System › Backup과 같은 파일이다(만들기·받기·올리기·복원 — 복원은 화면에서만, 미리 보기 → 실행 → 모든 세션 끊김). 암호는 표준 입력으로 server 명령에 넘긴다 —
명령 인자·환경 변수·로그에 남지 않는다. 범위·형식은 [platform-backup README](../../services/server/platform-backup/README.md).

## 6. 로그 상한 (T7, OP-N6)

우리 서비스 네 개는 `LogNamespace=<단위 이름>`으로 **프로세스마다 journald 이름 공간**에 쓴다. 상한은 `journald@<단위>.conf.d/50-clips.conf`:
파일 100 MB(`SystemMaxFileSize`) × 보관 5개(`SystemMaxFiles`), 합계 500 MB(`SystemMaxUse`). 한 프로세스가 로그를 쏟아도 다른 프로세스·OS 저널을 밀어내지 않는다.

```bash
journalctl --namespace=clips-server -u clips-server -n 100     # 프로세스 하나
journalctl --namespace='*' -u clips-ingest                    # 모든 이름 공간
```

ingest의 비정상 종료 기록(`/var/log/clips/ingest-crash.log`)은 죽을 때만 쓰는 작은 파일이라 따로 돌리지 않는다.
