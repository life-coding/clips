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
go build ./journal/go/... ./ingest/go/... ./tools/...   # Go 모듈
```

## 디렉터리

| 디렉터리 | 내용 |
|---|---|
| `spec/` | 공통 계약 (Journal 포맷, IR, OpenAPI) |
| `schema/` | 로그 스키마 원천과 코드 생성기 (clips-schema) |
| `ingest/` · `journal/` · `realtime/` · `forwarder/` | 데이터 경로 |
| `server/` | 백엔드 (Java 멀티모듈) |
| `store-lucene/` | PoC: Lucene 저장소 비교용 |
| `web/` · `worker/` | 웹 UI, AI Assistant |
| `tools/` | 테스트·운영 도구 (clips-tools) |
| `deploy/` | 배포·패키징 (clips-deploy) |
