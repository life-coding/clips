// Package ingest is the Go implementation of the log receiver used for the
// Go/Java language spike (docs/plan.md, stream D; docs/plan/tasks/D1.md).
//
// 구성 (docs/architecture.md §4.1):
//
//	cmd/ingest-go        실행 파일. -config <JSON>. SIGINT·SIGTERM에 정상 종료
//	internal/config      설정 파일(부트스트랩 settings + 첫 기동 씨앗 listeners·devices) 읽기·검증 (IC-R12·D10)
//	internal/confsync    server 설정 스냅샷 long-poll·검증(digest RFC 8785)·컴파일·교체·로컬 저장·적용 보고, 기동 복원 (D4)
//	internal/live        데이터 경로가 쓰는 설정 한 판(로그 유형 표 + 장비 표)의 참조. 배치마다 한 번 읽는다
//	internal/devtable    장비 식별 표(호스트 이름 → 출발지 IP → 미등록, HTTP 토큰), 파서·시간대 선택 (§4.2·§4.3)
//	internal/catalog     스키마 생성물(schemagen)을 파서가 쓰는 표로 컴파일
//	internal/mapcompile  등록 매핑(schema/와 같은 형식) → 같은 모양의 불변 표, 검사·적용(D3, ADR-0011 §9)
//	internal/unmatched   처음 보는 로그 종류 후보 카운터(키 = 장비·로그 유형·모듈 칸 값, 상한 1,000, 결정적 ID)
//	internal/tally       미등록 출발지 표(상한 65,536)와 장비별 수신
//	internal/quarantine  처음 보는 로그 종류의 원본 격리 보관(7일·1 GiB)과 재처리 (§4.10)
//	internal/parse       프레이밍 → 칸 분할 → 정규화 → JournalRecord 바이트 (이벤트당 할당 0)
//	internal/recv        Syslog UDP(RFC 5426)·TCP(RFC 6587), HTTP 수집 API(spec/openapi/ingest.yaml)
//	internal/pipeline    배치 → 파싱 일꾼 N개 → Journal append 하나 (길이 있는 큐 = 역압). 표는 배치마다 한 번 읽는다
//	internal/clickhouse  store 소비자의 StoreWriter "clickhouse" (F9 DDL, HTTP + RowBinary, 멱등 (stream, offset))
//	internal/metrics     GET /internal/metrics (spec/openapi/ops-metrics.yaml ProcessMetrics, instance "go")
//	internal/app         조립과 정상 종료(설정 따라가기 → 리스너 → 파이프라인 → 격리 → Journal Close → store 소비자 순서),
//	                     /internal/listeners(조회만)·/internal/quarantine* (루프백에서만, 내부 토큰 필요)
//	internal/internaltoken 내부 API 공유 토큰(FX10, 환경 변수 PLATFORM_INTERNAL_TOKEN)
//
// 설정 예는 ingest.example.json이다.
package ingest
