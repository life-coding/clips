// Package mapcompile은 등록 매핑(파서 정의 + 모듈 매핑)을 실행 중에 불변 정수 표로 컴파일하고, 배치 경계에서
// 바꿔 끼운다(작업 D3, ADR-0011 §9).
//
// 입력은 schema/의 콘텐츠와 **같은 JSON 형식**이다: 파서 정의(schema/parsers/*.json), 원천 칸 목록(log-schema.json의
// 모듈 항목), 모듈 매핑(schema/model/mappings/*.json, ocsf 블록 포함), 코드값 사전(schema/dictionaries/*.json),
// 번호 대장(field-ids.json·module-id.json 모양). 출력은 catalog.Tables 조각이다 — 생성 코드(schemagen)의 표와 같은
// 모양이고, catalog.BuildFrom이 그것을 파서가 쓰는 Catalog로 바꾼다. 그래서 이벤트 처리 경로는 생성 코드 경로와
// 같은 코드다(같은 parse.Parser, 같은 catalog.Rule). 이벤트당 비용·할당이 같다는 것을 테스트·벤치마크가 보인다.
//
// 검사는 schema/generator(Java)의 빌드 시 검사와 같은 규칙이다: Registry(칸·매핑·번호), MappingTable(표로 옮기기),
// OcsfClassification(분류 필드 풀기), ParserDef(파서 정의), OcsfSchema(클래스·경로). 같은 컴파일러를 schema/ 콘텐츠
// 전체에 돌리면 생성물과 같은 표가 나와야 한다(TestContentMatchesGenerated).
//
// 입력은 적대적이다(docs/coding-rules.md §3.1). 크기·칸 수·사전 크기·이름 길이에 코드 상수 상한이 있다(limits.go).
// 실패하면 이유 목록(*Error)을 돌려주고 아무것도 바꾸지 않는다.
//
// 장비 분기는 없다(ADR-0009). 장비별 차이는 전부 입력 콘텐츠의 값이다.
package mapcompile
