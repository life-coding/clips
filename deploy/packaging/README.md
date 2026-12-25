# deploy/packaging — RPM·오프라인 설치 번들

어플라이언스(RHEL 9 계열, 폐쇄망)에 까는 번들을 만든다. 작업 문서 [OP1](../../docs/plan/tasks/OP1.md),
계약 [docs/spec/operations.md](../../docs/spec/operations.md) 확정 v1 §4.1~§4.4·§4.7.
설치·제어 명령과 systemd 단위는 [../install/](../install/README.md)에 있다.

> 쉬운 요약: `deploy/packaging/build-bundle.sh` 하나로 `build/bundle/out/clips-bundle-<판>.x86_64.tar`가 나온다.
> 장비에서는 tar를 풀고 `sudo ./clips-install` 하나로 끝난다. 번들 파일은 저장소에 커밋하지 않는다.

## 1. 만들기

```bash
deploy/packaging/build-bundle.sh [--sign-key <GPG 키 ID>]
# → build/bundle/out/clips-bundle-0.1.0-0.<UTC 시각>.git<커밋>.x86_64.tar
```

| 단계 | 어디서 | 하는 일 |
|---|---|---|
| 1 | 호스트 | Go 바이너리(linux/amd64, `CGO_ENABLED=0`, `-trimpath`), Java `installDist` jar 묶음(server·realtime), 콘솔 `vite build`(소스맵 뺌), schema 콘텐츠(생성기·생성물·골든 뺌), `deploy/install` |
| 2 | `rockylinux:9` 컨테이너 ([rpm/container-build.sh](rpm/container-build.sh)) | ① 3rd-party RPM과 OS 의존성 내려받기(GPG 검사 켬) ② jlink 런타임(jdeps로 모듈 계산) ③ `rpmbuild`([rpm/clips.spec](rpm/clips.spec)) ④ `createrepo_c` ⑤ SBOM(SPDX 2.3)·`SHA256SUMS` ⑥ tar |

- 필요한 것: bash, git, go, java, docker, (있으면) node·pnpm — 버전은 `mise.toml`. 호스트 pnpm이 `mise.toml` 판이 아니면
  콘솔을 같은 판의 `node` 컨테이너에서 만든다(Windows에서 pnpm 판 전환이 깨지는 경우).
- 판: `gradle.properties`의 `projectVersion`. SNAPSHOT이면 RPM Release가 `0.<UTC 시각>.git<커밋 8자리>`라 빌드마다 다르다(개발 빌드).
  개발 빌드만 `BUNDLE_RELEASE=0.<…>`로 정해 줄 수 있다(업그레이드 시험).
- **서명(OP2):** `--sign-key`(또는 `BUNDLE_SIGN_KEY`)면 호스트 gpg로 `SHA256SUMS.asc`(분리 서명)를 tar에 더한다 — 비밀 키는 빌드 컨테이너에 넣지 않는다.
  **출시 빌드(SNAPSHOT 아님)는 서명 키 없이 만들지 않는다.** 장비의 `clips-install`·`clips-upgrade`도 출시 판에는 `--allow-unsigned`를 받지 않는다.
  키 관리는 사람이 할 일이다 — [RELEASE.md](RELEASE.md).
- `UPGRADE_FROM`([versions.env](versions.env)): 이 판으로 올릴 수 있는 지금 판 무늬. 번들 맨 위 `UPGRADE_FROM` 파일이 된다.
- 3rd-party RPM은 **빌드 도구를 깔기 전에** 내려받는다. dnf는 이미 깔린 패키지를 내려받지 않으므로, 순서를 바꾸면 빌드 도구의
  의존성이 번들에서 빠져 최소 설치 OS에서 설치가 막힌다.
- CI: `ci.yml`의 `bundle` 잡이 같은 명령으로 만들고 체크섬·패키지 목록만 확인한다(배포·업로드 없음).

### 번들 모양

```
clips-bundle-<판>.x86_64/
  clips-install      설치 명령(번들 검사 → RPM 설치 → 설정)
  README.txt  VERSION
  repo/              로컬 dnf 저장소: 우리 RPM 6개 + ClickHouse·PostgreSQL + 최소 설치 OS에 없을 수 있는 의존성 + repodata
  sbom.spdx.json     RPM(이름·판·라이선스·SHA-256) + jar + Go 모듈
  UPGRADE_FROM       올릴 수 있는 지금 판 무늬(clips-upgrade)
  SHA256SUMS         번들 안 모든 파일. 서명은 SHA256SUMS.asc(출시 빌드 필수)
```

### 우리 RPM (OP-R2)

| RPM | 내용 | 설치 자리 |
|---|---|---|
| `clips-deploy` (noarch) | `clips-install`·`clips-ctl`, 계정 `clips`(`%pre`), 디렉터리, systemd 단위, 프로파일·설정 틀 | `/usr/sbin`, `/usr/share/clips-deploy`, `/usr/lib/systemd/system` |
| `clips-server` | server jar, **jlink 런타임**(realtime과 같이 씀), 콘솔 정적 파일 | `/opt/clips/releases/<판>/{server,runtime,console}` |
| `clips-ingest` | ingest-go, schema 콘텐츠(파서·매핑·`create.sql`) | `…/{ingest,schema}` |
| `clips-realtime` | realtime jar | `…/realtime` |
| `clips-forwarder` | forwarder | `…/forwarder` |
| `clips-tools` | journal-cli | `…/tools` (`/usr/bin/journal-cli` → `current` 링크는 clips-deploy) |

`/opt/clips/current` 링크는 RPM이 아니라 `clips-install`(처음)·`clips-upgrade`(OP2)가 다룬다.
**판 나란히 두기(OP2, 서비스별 RPM 유지):** 판 RPM은 파일이 모두 `releases/<판>` 아래라 `clips-upgrade`가 `rpm -i`로 옛 판 옆에 깔고 옛 판 2개까지 남긴다.
판 RPM은 `clips-deploy`의 판을 묶지 않는다(`Requires: clips-deploy`) — `clips-deploy`는 한 판만 두고 옛 판도 띄울 수 있어야 한다([install README §4](../install/README.md)).

## 2. 외부 RPM·런타임 (버전 고정: [versions.env](versions.env))

| 구성요소 | 판 | 출처 | 라이선스 | 검사 |
|---|---|---|---|---|
| ClickHouse (`clickhouse-server`·`-client`·`-common-static`) | **26.10.2.103-1** | packages.clickhouse.com/rpm/stable | Apache-2.0 | 저장소 메타데이터 GPG 서명(`repo_gpgcheck`, 키 `repomd.xml.key`) → 패키지 체크섬. 패키지 자체는 서명돼 있지 않다 |
| PostgreSQL (`postgresql18`·`-server`·`-libs`) | **18.7-1PGDG.rhel9.7** | download.postgresql.org PGDG EL-9 | PostgreSQL License | 패키지 GPG 서명(PGDG 키) |
| Amazon Corretto (jlink 원본, 번들에는 jlink 결과만) | **25.0.3.9.1** linux-x64 | corretto.aws | GPL-2.0 with Classpath Exception | 공식 릴리스 표의 SHA-256 고정 |
| OS 의존성(shadow-utils·iproute·gnupg2·python3·curl 및 위 패키지의 의존성 중 최소 이미지에 없는 것) | 빌드 때의 Rocky 9 판 | Rocky Linux BaseOS·AppStream | 각 패키지(SBOM에 기록) | 배포판 GPG 키 |

- ClickHouse·PostgreSQL 판은 `deploy/compose/.env.example`의 이미지 태그와 같다(architecture.md §11.1).
- PostgreSQL은 RHEL 9.7용 빌드를 고른다. 같은 18.7의 9.8·9.9 빌드도 있으나 낮은 마이너 OS에서도 깔리게 오래된 쪽을 쓴다(OS 판은 T10에서 확인).
- 새 빌드 도구 의존성은 없다(rpmbuild·createrepo_c는 빌드 컨테이너 안에서만 쓴다).

## 3. 설치 시험 (할 일 5)

```bash
deploy/packaging/test/install-test.sh build/bundle/out/clips-bundle-<판>.x86_64.tar [--keep]
```

[test/install-test.sh](test/install-test.sh)가 `rockylinux:9` + systemd(PID 1) 컨테이너를 띄우고 **네트워크를 끊은 뒤** 번들을 넣어
`clips-install --allow-unsigned --yes`를 돌린다. 그다음 [test/in-container-check.sh](test/in-container-check.sh)가 확인한다.

| 확인 | 내용 |
|---|---|
| 설치 | 번들 체크섬 → 로컬 저장소 RPM 설치(인터넷 없음) → 계정·디렉터리·tmpfs·DB·비밀 값·설정·systemd → 자가 점검(프로세스·지표 포트·UDP/TCP 514) |
| 콘솔 | `GET /`, 화면 주소(`/monitor/system`)가 같은 포트(8080)에서 index.html |
| 첫 로그인 | 1회용 비밀번호 파일(0600 clips) → `POST /api/v1/session` 200 → `must_change_password: true`, 바꾸기 전 다른 API 403, 다른 `Origin`의 상태 변경 403 |
| 비밀 값 | `server.env`의 값이 설치 로그·systemd 저널·`/etc/clips` 설정 파일에 없다. 비밀 파일 0600 root, 디렉터리 0700 |
| cgroup | `MemoryMax`·`CPUWeight`가 프로파일 S 값, 네 프로세스가 `clips` 계정, Journal tmpfs 1 GiB |
| 수신 | UDP 514 → Journal head(tmpfs) |
| 모드 전환 | `clips-ctl journal set-mode durable` → head가 디스크로, `previous_*` 지움, 세 프로세스 실행 중 → `performance`로 되돌림 |
| 멱등 | `clips-install` 다시 실행 → 비밀 값·설정 파일 그대로 |

**컨테이너와 실제 장비의 차이**: systemd는 `--privileged --cgroupns=private`(cgroup v2)로 실제와 같게 돈다. 다르다:
SELinux가 없다(실제 RHEL은 enforcing — T10에서 확인), firewalld가 없다(열기 단계를 건너뛴다), 디스크가 RAID 5 HDD가 아니다
(fsync 지연은 T10에서 잰다), 부팅이 아니라 컨테이너 시작이다(재부팅 뒤 tmpfs가 비는 것은 실제 장비에서 본다).
30분 측정(OP-N1)은 어플라이언스에서 한다(T10).

## 4. 업그레이드·되돌림·백업 시험 (OP2)

```bash
deploy/packaging/test/make-upgrade-bundles.sh       # build/upgrade-test/{b1,b2,b3}.tar — b2는 시험용 키로 서명, b3는 server가 뜨지 못하는 판
deploy/packaging/test/upgrade-test.sh               # 네트워크를 끊은 rockylinux:9 + systemd 컨테이너
```

[test/in-container-upgrade-check.sh](test/in-container-upgrade-check.sh): b1 설치 → 관리자 로그인 → 시스템 정보 → 설정 백업(API·명령) →
b2 업그레이드(서명 검사, 옛 판 나란히, 설정 유지, 결과·감사) → 서명된 번들을 키 없이 거절 → b3 업그레이드 실패 → **자동 되돌림**(판·DB·설정 그대로,
실패 판 RPM 지움) → **수동 되돌림** b2 → b1(PostgreSQL 덤프 복원, 두 번 거절) → **백업 복원**(미리 보기 → 실행 → 세션 끊김 → 다시 로그인) →
로그 상한 → 비밀 값이 업그레이드·설치 로그와 모든 저널 이름 공간에 없음.

## 5. 남은 일

| 항목 | 상태 |
|---|---|
| 서명 키 관리 | 빌드·검사는 있다(OP2). 키를 누가 어디에 두고 언제 바꾸나는 사람이 정한다 — [RELEASE.md](RELEASE.md) |
| 3rd-party 판 바꾸기 | ClickHouse·PostgreSQL 판이 바뀌는 번들은 `clips-upgrade`가 받지 않는다(PostgreSQL 주 판 이관·ClickHouse 되돌림 절차가 없다) |
| 실제 장비 | 컨테이너 시험은 SELinux·firewalld·RAID HDD·재부팅이 없다. 업그레이드 정지 시간(OP-N5 60초)·30분 설치는 T10 |
