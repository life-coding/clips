// Package ingest is the Go implementation of the log receiver used for the
// Go/Java language spike (docs/plan.md, stream D; docs/plan/tasks/D1.md).
//
// 구성 (docs/architecture.md §4.1):
//
//	cmd/ingest-go        실행 파일. -config <JSON>. SIGINT·SIGTERM에 정상 종료
//	internal/config      설정 파일(settings 맵 + listeners + devices) 읽기·검증
//	internal/catalog     스키마 생성물(schemagen)을 파서가 쓰는 표로 컴파일
//	internal/parse       프레이밍 → 칸 분할 → 정규화 → JournalRecord 바이트 (이벤트당 할당 0)
//	internal/recv        Syslog UDP(RFC 5426)·TCP(RFC 6587), HTTP 수집 API(spec/openapi/ingest.yaml)
//	internal/pipeline    배치 → 파싱 일꾼 N개 → Journal append 하나 (길이 있는 큐 = 역압)
//	internal/clickhouse  store 소비자의 StoreWriter "clickhouse" (F9 DDL, HTTP + RowBinary, 멱등 (stream, offset))
//	internal/metrics     GET /internal/metrics (spec/openapi/ops-metrics.yaml ProcessMetrics, instance "go")
//	internal/app         조립과 정상 종료(리스너 → 파이프라인 → Journal Close → store 소비자 순서),
//	                     리스너 관리 API /internal/listeners (루프백에서만, README.md)
//
// 설정 예는 ingest.example.json이다.
package ingest
