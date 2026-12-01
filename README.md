# clips

보안 장비 로그를 수신·저장하고 검색, 통계·분석, 실시간 모니터링, 알람, 보고서, 로그 전송, 연동 API, AI Assistant를 제공하는 보안 로그 분석 시스템.

## 문서

- [목표 아키텍처](docs/target-architecture.md) · [상세 아키텍처](docs/architecture.md) · [ADR](docs/adr/README.md)
- [개발 계획](docs/plan.md) · [작업 문서](docs/plan/tasks/README.md)
- [작업 규칙 (에이전트·개발자 공통)](AGENTS.md)

## 시작하기

```bash
mise install          # 도구 설치 (Java, Gradle, Go, ClickHouse)
./gradlew build       # Java 모듈
go build ./journal/go/... ./schema/gen/go/... ./services/ingest/go/... ./spec/verify/... ./tools/...
```

> Go 경로 목록은 `AGENTS.md` §3이 기준이고 CI·`paseo.json`과 같아야 한다.
> `.github/scripts/check-tool-versions.sh`가 어긋나면 실패시킨다.

```bash
pnpm -C web install && pnpm -C web dev    # web (목 서버: pnpm -C web mock)
```

## 디렉터리

**종류**가 그 디렉터리의 성격이고, **배포물**이 고객에게 전달되는 이름이다.
배포물 이름에만 제품명 `clips`를 쓴다 ([ADR-0008](docs/adr/0008-api-and-naming-conventions.md)).

| 디렉터리 | 종류 | 배포물 | 내용 |
|---|---|---|---|
| `services/ingest/` | **프로세스** | `clips-ingest` | 수신 → 파싱·정규화 → Journal → 저장 |
| `services/realtime/` | **프로세스** | `clips-realtime` | 실시간 탐지·통계·상태, Live Tail (단계 2) |
| `services/forwarder/` | **프로세스** | `clips-forwarder` | 필터 → 변환 → 외부 전송 (단계 2) |
| `services/server/` | **프로세스** | `clips-server` | REST/WebSocket API. Java 멀티모듈 (`platform-*`, `device-*`, `data-*`, `app-*`) |
| `services/worker/` | **프로세스** | `clips-worker` | AI Assistant (이관 예정) |
| `services/store-lucene/` | **프로세스** | – (PoC) | Lucene 저장·조회. ClickHouse와 비교용 |
| `web/` | **정적 파일** | `clips-web` | 웹 UI. server 또는 nginx가 서빙한다 |
| `journal/` | 라이브러리 | – | ingest·realtime·forwarder·store-*가 링크한다 (`go/`, `java/`) |
| `schema/` | 콘텐츠·생성기 | 콘텐츠 팩 | 로그 스키마 원천, 공통 모델, 파서 정의, Go·Java 코드 생성 |
| `spec/` | 계약 | – | Journal 레코드·세그먼트, 필터·집계 IR, OpenAPI. **별도 PR로만 변경** |
| `tools/` | 개발 도구 | – | loggen, logsink, bench, journal-cli |
| `deploy/` | 패키징·인프라 | RPM·DEB·이미지 | compose, systemd, 프로파일 |
| `docs/` | 설계 문서 | – | 아키텍처, ADR, 개발 계획, 작업 문서 |

구성요소의 역할과 프로세스 간 인터페이스는 [architecture.md §3](docs/architecture.md)에,
계층과 의존 방향은 [target-architecture.md §2](docs/target-architecture.md)에 있다.
