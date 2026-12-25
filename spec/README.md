# spec — 공통 계약 v0

흐름 사이에서 주고받는 형식을 정의한다. **구현보다 먼저, 별도 PR로** 변경한다 (docs/plan.md §6.2).

> 상태: **v0** (작업 F4). A·B·C·H·J 흐름이 이것을 보고 단계 1을 시작한다.

| 디렉터리 | 내용 | 사용처 |
|---|---|---|
| [`journal/`](journal/README.md) | Journal 레코드(protobuf), 세그먼트·블록·offset 파일 형식, 스트림·소비자 | ingest, journal, realtime, forwarder, store-* |
| [`ir/`](ir/README.md) | 필터·집계 IR(JSON Schema). 검색 DSL, 탐지 룰, 전송 필터가 공유 | server, realtime, forwarder |
| [`dsl/`](dsl/README.md) | 검색 DSL 문법(검색창 글 → 필터 IR), 오류 위치 규칙 (S17), 맨 값 규칙 표·골든 (J42) | server(H), web 목·검색창(J) |
| [`content/`](content/README.md) | 보안 콘텐츠 팩 형식(위젯·화면·상수 JSON Schema, IR을 그대로 품는다), 조립·검사 규칙 (S6) | schema/content(A), server(H), web(J) |
| [`openapi/`](openapi/README.md) | 외부·화면 API 명세 (ADR-0008), 프로세스 간 내부 API(`/internal/...`) | server, web, worker, bench, 외부 연동, store-* |
| [`interfaces/`](interfaces/README.md) | `StoreWriter`·`QueryEngine` 시그니처와 규약 | services/server/data-query, store-clickhouse, store-lucene |
| [`verify/`](verify/doc.go) | 계약 파일이 스스로 일관된지 확인하는 Go 테스트 | CI, 사람 |

## 버전과 변경 규칙

- 지금은 전부 **v0**다. 같은 메이저 버전 안에서는 **추가만 허용**한다 (ADR-0008).
- 바꿔야 하면 **구현을 멈추고** `spec/` 단독 PR로 먼저 제안한다 (AGENTS.md §5.4).
- 각 디렉터리의 README에 그 계약의 버전 규칙과 **미결정 항목**이 있다. 구현 중 미결정에
  걸리면 추측하지 말고 보고한다 (AGENTS.md §1).

| 디렉터리 | 버전 규칙 | 미결정 |
|---|---|---|
| `journal/` | [README.md §1](journal/README.md) (레코드·세그먼트·콘텐츠 버전을 구분한다) | segment-format.md §11 (J1~J4), streams.md §5 (S1~S4) |
| `ir/` | [README.md §9](ir/README.md) | README.md §10 (I1~I10) |
| `dsl/` | [README.md §10](dsl/README.md) | README.md §10 |
| `content/` | [README.md §8](content/README.md) | README.md §9 (CT-Q1~Q2) |
| `openapi/` | [README.md §2](openapi/README.md) | README.md §5 (O1~O9) |
| `interfaces/` | store-writer.md §8, query-engine.md §7 | store-writer.md §9 (W1~W5), query-engine.md §8 (Q1~Q6) |

## 검증

```bash
mise install
buf lint  spec/journal
buf build spec/journal -o /dev/null
go test ./spec/verify/...
go vet  ./spec/verify/...
```

`spec/verify`는 IR 예제가 스키마를 통과하는지, 금지 질의(시간 범위 없음, 질의에 `tenant_id`)가
거절되는지, OpenAPI가 파싱되고 `$ref`가 모두 해석되는지, 경로에 제품명 `clips`가 없는지를 본다.
