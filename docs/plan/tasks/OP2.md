# OP2: 업그레이드·되돌리기·백업·복원·시스템 상태 보강·로그 상한

- 흐름: deploy + H(백업 모듈) + S(백업·시스템 정보 계약) + J(상태 화면·백업 화면)
- 브랜치: 계약 `spec/backup-system-info`, 구현 `feat/ops-upgrade-backup`
- 상태: **검토 대기**(계약 PR #401 → 구현 PR, 2026-12-25)
- 입력: [operations.md](../../spec/operations.md) **확정 v1** §4·§5 작업 후보 **T3·T4·T5·T6·T7·T12**, OP1 #392(번들·clips-install·서비스별 RPM·`/opt/clips/releases/<판>` + `current`·journal.json·`clips-ctl`), OP1 남은 것(lead 결정 2026-12-25: 서비스별 RPM 유지 — 옛 판 나란히 두기는 이 작업에서 releases 디렉터리 방식으로, **로그 상한 프로세스당 100 MB × 5**, 출시 빌드는 서명 필수·개발 빌드만 `--allow-unsigned`), [mvp-goals.md](../../spec/mvp-goals.md) SY-G1·G3·G4
- 후행: T10 어플라이언스 설치·업그레이드 측정(사람 — 장비)

## 할 일

1. **T3 계약(spec PR 먼저):** 백업 API(`POST /api/v1/system/backups`, `GET …/{id}`, `POST /api/v1/system/restore` 미리 보기·실행), `/api/v1/system/info`(판·프로파일·시간대 — **J40이 요청한 시스템 시간대를 화면에 알려 주는 칸 포함**)
2. **T4 server:** `platform-backup` + 모듈마다 내보내기 등록(장비·리스너·로그 유형·알람 룰·채널·전송 규칙·계정·보고서 예약 — 감사 기록 제외 OP-D10), 암호화(AES-256-GCM + PBKDF2, 사용자 백업 암호), 복원 시 비밀 값은 새 장비 키로 다시 암호화, 파일 설정은 복원하지 않음(참고 사본만)
3. **T5·T6 `clips-upgrade`:** 자동 백업(PostgreSQL 덤프 포함) → 정지 → `current` 링크 교체 → 이관 → 기동 → 5분 건강 확인 → 실패 시 옛 판·덤프로 자동 되돌림. ClickHouse 이관은 **추가만** 허용하는 검사. 컨테이너에서 성공·실패(되돌림) 시험
4. **T7:** 로그 상한(프로세스당 100 MB × 5) — journald 또는 파일 로테이션
5. **T12 상태 화면 보강(J):** System 상태에 판·프로파일·백업 마지막 시각, 백업 만들기·내려받기·복원(미리 보기 → 실행) 화면(목록 + 오른쪽 상세)
6. 출시 빌드 서명 필수 플래그(빌드 스크립트 옵션) — 키 관리는 출시 절차 문서에 "사람이 할 일"로

## 담당 디렉터리

`deploy/`, `services/server/`(platform-backup + 모듈 내보내기 등록 + bootstrap), `spec/openapi/`(별도 PR), `web/`(System 상태·백업 화면만), CI(새 테스트만), 이 작업 문서

## 완료 기준

- [x] 계약 PR → 구현 PR, `./gradlew build`, 컨테이너 업그레이드 성공·되돌림 시험, 백업 → 복원 왕복 시험, web 테스트, CI 통과

## 결과 (작업자가 작성)

| 할 일 | 결과 |
|---|---|
| 1 T3 계약 | PR #401 `spec/openapi/system.yaml`: `GET /api/v1/system/info`(판·프로파일·Journal 모드·**시스템 시간대 `time_zone{id,utc_offset}`**·서버 시각·최근 백업·마지막 업그레이드), `/api/v1/system/backups{,/uploads,/{id},/{id}/file}`, `POST /api/v1/system/restore`(preview·apply). 백업 경로는 전부 `account`. 문제 유형 `platform.backup.*` 4개, spec/verify OP2 검사 |
| 2 T4 server | 새 모듈 `platform-backup`(형식 `CFGBK1` + AES-256-GCM, PBKDF2-HMAC-SHA256 600,000회, 머리 = AAD, zip 상한·경로 검사, 카탈로그로 칸을 읽는 표 복사, 보관 디렉터리·회전, 감사). 모듈마다 `BackupSection`: iam(계정·비밀번호 이력·보안 정책, 세션 비움)·device(시퀀스)·ingest-config(설정 리비전 올림)·alerting(채널 비밀 값, 룰 리비전)·forwarding(TLS 키, 전송 리비전)·report(예약). 감사 기록 제외. 복원 = 한 트랜잭션 통째 교체, 비밀 값은 새 장비 키로 다시 잠금, 파일 설정은 참고 사본만. bootstrap `SystemApi`·`SystemInfoReader`·`BackupAssembly`, 명령 `clips-server backup create\|internal`, `record-upgrade` |
| 3 T5·T6 `clips-upgrade` | 사전 점검(잠금·서명·`UPGRADE_FROM`·판 높이·3rd-party 판·**ClickHouse 추가형 검사**·디스크·프로세스) → 백업(내부 설정 백업·`pg_dump -Fc`·`/etc/clips` tar, root 0700) → `rpm -i`로 새 판 나란히 → 정지 → `current` 교체 + 설정 이관(`config-changes.json`) → 기동 → 건강 확인(300초: 실행·지표 포트·30초 재시작 없음·받던 로그면 수신·저장) → 실패 시 자동 되돌림(옛 링크·덤프 재생성·`/etc/clips` 복원·실패 판 RPM 지움). `--rollback`(수동), 단계 기록으로 이어 하기, 판 3개·백업 3개 남김, 결과 파일 + 감사 |
| 4 T7 로그 상한 | 서비스 4개 `LogNamespace=<단위>` + `journald@<단위>.conf.d/50-clips.conf`(SystemMaxFileSize=100M, SystemMaxFiles=5, SystemMaxUse=500M) |
| 5 T12 화면 | Monitor › System "운영 정보" 카드(판·프로파일·Journal·시스템 시간대 — 브라우저와 다르면 둘 다·서버 시계 어긋남·최근 백업·마지막 업그레이드). System › Backup(최상위 관리자 메뉴): 목록 + 옆 패널, 만들기(암호 두 번)·올리기·받기·지우기·복원(미리 보기 → 확인 → 실행 → 다시 로그인) |
| 6 서명 | `build-bundle.sh --sign-key`(호스트 gpg, `SHA256SUMS.asc`), **출시 빌드는 키 없이 멈춤**. `clips-install`·`clips-upgrade`는 출시 판에 `--allow-unsigned` 거절. 키 관리 = [RELEASE.md](../../../deploy/packaging/RELEASE.md) "사람이 할 일" |

시험:
| 시험 | 결과 |
|---|---|
| `./gradlew build`(SpotBugs 포함) | 통과 |
| platform-backup 단위 15개 | 형식 왕복·틀린 암호 = 깨진 파일·머리 변조·적대적 머리(반복 수)·zip 경로 조작·체크섬·폭탄·보관 회전 — 통과 |
| `BackupRoundTripIT`(DB `clips_op2`, 13초) | 장비 A(키 K1) → 백업·받기 → 장비 B(키 K2) 새로 → 올리기 → 틀린 암호 422 → 미리 보기 → 실행: ID·시퀀스·계정 그대로, 채널·전송 비밀 값이 K2로만 풀림, 세션 비움, 리비전 증가, 감사, 파일·로그에 비밀 없음 — 통과 |
| 컨테이너 업그레이드 시험(`upgrade-test.sh`, rockylinux:9 + systemd, **네트워크 끊음**, 232초) | b1 설치 → 백업(API·명령) → b2(서명) 업그레이드 성공·옛 판 나란히·설정 유지·감사 → 서명 번들 키 없이 거절 → b3(server 못 뜸) 실패 → **자동 되돌림**(판·DB·설정 그대로, 실패 판 RPM 지움) → **수동 되돌림** b2 → b1(덤프 복원, 두 번 거절) → **백업 복원**(미리 보기 → 실행 → 세션 끊김 → 재로그인) → 로그 상한 → 비밀 값 노출 없음 — 통과 |
| OP1 설치 시험(`install-test.sh`, OP2 번들) | 통과(이름 공간 저널로 바꾼 비밀 값 검사 포함) |
| web | api-client 44·design-system 70·shell 2·mock-server 291·poc-console 416(OP2 7개 포함) 통과, lint·typecheck 통과. `pages.test.tsx` 1건은 이 PC Node의 `localStorage.clear` 문제(아래) |
| `go test ./spec/verify/...`, gitleaks | 통과, no leaks |

시험이 잡은 결함: 3rd-party 판 검사가 RPM 파일 이름에 릴리스가 있다고 가정했다(ClickHouse 파일은 `clickhouse-server-26.10.2.103.x86_64.rpm`) — RPM 머리(`rpm -qp`)로 비교하게 고쳤다.

결정(operations.md 결정 범위 안):
- 판 나란히 두기: 서비스별 RPM 유지(lead 결정) + `rpm -i`로 판마다 따로 설치, 판 RPM은 `clips-deploy`의 판을 묶지 않는다. `/usr/bin/journal-cli`는 `current` 링크로 `clips-deploy`가 갖는다.
- 백업 보관 개수 10(§4.6 "최근 N개" 추정 값, `platform.backup.keep`). 업로드는 따로 경로(이진 64 MiB) — 미리 보기·실행 때 다시 올리지 않게.
- 로그 상한은 journald 이름 공간(파일 로테이션보다 상한을 늘 지킨다). `journalctl --namespace=<단위>`로 본다.

남은 문제:
- 3rd-party(ClickHouse·PostgreSQL) 판이 바뀌는 번들은 `clips-upgrade`가 거절한다 — 주 판 이관·ClickHouse 되돌림 절차는 다음 작업.
- `clips-deploy`(명령·단위)는 되돌려도 새 판이 남는다 — 새 판의 단위가 옛 판 2개를 띄울 수 있어야 한다(install README §4 규칙, 기계 검사 없음).
- §4.5 이관 규칙을 `schema/ddl` README에 적는 일은 담당 디렉터리 밖(schema/) — A 흐름에 넘긴다. 검사는 `clips-upgrade`·CI가 한다.
- 서명 키 관리(누가·어디서)는 사람이 정한다(RELEASE.md §2).
- 컨테이너 시험은 SELinux·firewalld·RAID HDD·재부팅이 없다. 업그레이드 정지 시간(OP-N5)·실제 장비는 T10.
- web `pages.test.tsx` 하나가 이 PC에서 `localStorage.clear is not a function`(Node 전역 localStorage)로 실패한다 — OP2 변경과 무관, CI 결과로 확인.
