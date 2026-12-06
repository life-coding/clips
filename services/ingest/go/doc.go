// Package ingest is the Go implementation of the log receiver used for the
// Go/Java language spike (docs/plan.md, stream D; docs/plan/tasks/D1.md).
//
// 구성 (docs/architecture.md §4.1):
//
//	cmd/ingest-go        실행 파일. -config <JSON>. SIGINT·SIGTERM에 정상 종료
//	internal/config      설정 파일(settings 맵 + listeners + devices) 읽기·검증
//	internal/catalog     스키마 생성물(schemagen)을 파서가 쓰는 표로 컴파일. catalog.Active = 배치 경계에서 바꾸는 참조
//	internal/mapcompile  등록 매핑(schema/와 같은 형식) → 같은 모양의 불변 표, 검사·적용(D3, ADR-0011 §9)
//	internal/unmatched   미등록 로그 후보 카운터(원본 비저장, 상한 있는 표, ADR-0011 미결정 8)
//	internal/parse       프레이밍 → 칸 분할 → 정규화 → JournalRecord 바이트 (이벤트당 할당 0)
//	internal/recv        Syslog UDP(RFC 5426)·TCP(RFC 6587), HTTP 수집 API(spec/openapi/ingest.yaml)
//	internal/pipeline    배치 → 파싱 일꾼 N개 → Journal append 하나 (길이 있는 큐 = 역압). 표는 배치마다 한 번 읽는다
//	internal/clickhouse  store 소비자의 StoreWriter "clickhouse" (F9 DDL, HTTP + RowBinary, 멱등 (stream, offset))
//	internal/metrics     GET /internal/metrics (spec/openapi/ops-metrics.yaml ProcessMetrics, instance "go")
//	internal/app         조립과 정상 종료(리스너 → 파이프라인 → Journal Close → store 소비자 순서),
//	                     리스너 관리 API /internal/listeners (루프백에서만, README.md)
//
// 설정 예는 ingest.example.json이다.
package ingest
