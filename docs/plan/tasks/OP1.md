# OP1: 설치 패키지 — RPM·오프라인 번들·clips-install·systemd·비밀 키 생성·공유 Journal 설정·콘솔 정적 파일

- 흐름: deploy (+ H·C·D 설정 로더 한 부분)
- 브랜치: `feat/deploy-install-bundle`
- 상태: 대기
- 입력: [operations.md](../../spec/operations.md) **확정 v1**(2026-12-25, lead — 사용자 위임) §4.1~§4.3·§5 작업 후보 **T1·T2·T8·T9**, 디렉터리 배치(`/opt/clips/releases/<판>` + `current`, `/etc/clips`, `/etc/clips/secrets` 0600, `/var/lib/clips`, 전용 tmpfs), 실행 계정 `clips`, systemd + cgroup 상한(forwarder 포함), 첫 관리자 1회용 비밀번호(AC-D10), 기준 OS RHEL 9 계열(Rocky·Alma), 폐쇄망
- 후행: OP2(업그레이드·되돌리기·백업·복원·상태 화면 보강), T10 어플라이언스 설치 측정(사람)

## 할 일

1. **T1·T2:** 우리 서비스 RPM(server·ingest·realtime·forwarder·console 정적 파일·도구)과 ClickHouse·PostgreSQL RPM을 묶은 **오프라인 번들 생성기**. RPM은 Linux 컨테이너(rockylinux:9)에서 만든다(이 PC는 Windows). CI에서 번들 생성이 도는 작업을 하나 더한다(만드는 것까지 — 배포는 하지 않음)
2. **clips-install:** 번들 하나로 처음부터 끝까지 — 계정·디렉터리·권한, tmpfs, DB 초기화(흐름 DB 아님, 제품 DB), **비밀 키 자동 생성**(`DATA_ALERTING_SECRET_KEY`, DB 서비스 계정 비밀번호 — 화면·로그에 내지 않음), systemd 단위·cgroup, 기본 프로파일(S) 값, 첫 관리자 1회용 비밀번호 파일, 설치 안내(HTTP 위험 — 관리망에서만)
3. **T8:** 공유 `/etc/clips/journal.json`을 ingest·realtime·forwarder가 자기 설정보다 먼저 읽게(설정 로더) + `clips-ctl journal set-mode`(읽는 쪽 정지 → ingest가 이전 → 재기동)
4. **T9:** server가 콘솔 정적 파일을 같은 출처로 내준다(CSRF Origin 검사와 맞게)
5. **시험:** rockylinux:9 컨테이너에서 번들 설치 → 서비스 기동 → 첫 로그인 API까지 자동 시험(systemd가 컨테이너에서 어려우면 대안과 근거를 적는다). 30분 측정은 어플라이언스(T10)

## 담당 디렉터리

`deploy/`(packaging·systemd·스크립트), `services/server/bootstrap`(정적 파일·설정 로더 부분만), `journal/`·`services/ingest/go`·`services/realtime`·`services/forwarder`(공유 Journal 설정 로더 부분만), `.github/workflows/`(번들 생성 작업만), 이 작업 문서

## 완료 기준

- [ ] 컨테이너 설치 시험 통과, 해당 모듈 build·test, CI 통과
- [ ] 새 의존성·외부 RPM의 라이선스와 버전 고정을 PR에

## 결과 (작업자가 작성)

-
