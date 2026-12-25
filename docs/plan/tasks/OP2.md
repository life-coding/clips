# OP2: 업그레이드·되돌리기·백업·복원·시스템 상태 보강·로그 상한

- 흐름: deploy + H(백업 모듈) + S(백업·시스템 정보 계약) + J(상태 화면·백업 화면)
- 브랜치: 계약 `spec/backup-system-info`, 구현 `feat/ops-upgrade-backup`
- 상태: 대기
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

- [ ] 계약 PR → 구현 PR, `./gradlew build`, 컨테이너 업그레이드 성공·되돌림 시험, 백업 → 복원 왕복 시험, web 테스트, CI 통과

## 결과 (작업자가 작성)

-
