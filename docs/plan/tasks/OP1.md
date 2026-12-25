# OP1: 설치 패키지 — RPM·오프라인 번들·clips-install·systemd·비밀 키 생성·공유 Journal 설정·콘솔 정적 파일

- 흐름: deploy (+ H·C·D 설정 로더 한 부분)
- 브랜치: `feat/deploy-install-bundle`
- 상태: **검토 대기**(PR, 2026-12-25)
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

- [x] 컨테이너 설치 시험 통과, 해당 모듈 build·test (CI는 PR에서 확인)
- [x] 새 의존성·외부 RPM의 라이선스와 버전 고정을 PR에

## 결과 (작업자가 작성)

| 할 일 | 결과 |
|---|---|
| 1 T1·T2 | `deploy/packaging/build-bundle.sh` → `rockylinux:9`에서 rpmbuild·jlink·3rd-party 내려받기·createrepo·SBOM·SHA256SUMS. 우리 RPM 6개 + ClickHouse 26.10.2.103·PostgreSQL 18.7 + OS 의존성 = RPM 33개, 번들 약 370 MB. CI `bundle` 잡(만들기·체크섬 확인만) |
| 2 clips-install | 번들 검사(서명·체크섬·목록) → 로컬 저장소만으로 dnf → 계정·디렉터리·프로파일(S/M/L 추천)·비밀 값 생성(0600, 출력 없음)·설정·cgroup drop-in·전용 tmpfs·PostgreSQL(`config`/`config_svc`)·ClickHouse(`logs`/`logs_svc`, default 제거)·`current` 링크·방화벽·자가 점검·HTTP 경고. 다시 실행해도 안전 |
| 3 T8 | `journal/go/shared.go`(`LoadSharedSettings`·`MergeSharedSettings`), ingest·forwarder `-journal-config`, realtime `--journal-config`(`SharedJournalSettings`). 같은 키가 두 파일에 있으면 기동 거절. `clips-ctl journal set-mode` |
| 4 T9 | server `platform.http.static_dir` — `StaticFiles`가 인증 필터 앞에서 `/api`·`/internal` 밖 GET·HEAD를 같은 포트로(SPA 주소는 index.html, 경로 조작 404) |
| 5 시험 | `deploy/packaging/test/install-test.sh`: systemd PID 1 컨테이너, **네트워크 끊고** 설치 27~32초 → 6개 프로세스·지표 포트·UDP/TCP 514 → 1회용 비밀번호 로그인 200·`must_change_password`·다른 Origin 403 → 비밀 값이 로그·저널·설정에 없음 → cgroup·계정·tmpfs → UDP 수신 → 모드 전환 왕복 → 재실행 멱등. 모두 통과 |

남은 문제:
- 번들 서명: 검증(`--trusted-key`, 없으면 `--allow-unsigned` 필요)은 있으나 서명 키 관리가 정해지지 않아 빌드는 서명하지 않는다.
- OP-Q9(②: tar + clips-deploy만 RPM)와 이 작업 문서(서비스별 RPM)가 어긋난다 — 서비스별 RPM으로 만들었다. 판 나란히 두기는 OP2에서 정한다.
- 컨테이너 시험은 SELinux·firewalld·RAID HDD·재부팅이 없다. 30분 측정·실제 OS 판은 T10.
- 로그 상한: 우리 프로세스는 journald(기본 상한)로 간다. OP-N6의 프로세스당 100 MB × 5는 journald 설정으로 따로 정해야 한다.
- 번들의 OS 의존성은 빌드 때 Rocky 9 최신 마이너 기준이다. 오래된 마이너 OS에서의 설치는 T10에서 본다.
