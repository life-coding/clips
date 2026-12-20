// Package verify는 spec/의 계약 파일이 스스로 일관된지 테스트로 확인한다.
//
// 이 패키지에는 런타임 코드가 없다. 테스트만 있다.
//
//	ir_test.go       spec/ir/examples/**가 해당 JSON Schema를 통과하는지, 금지 질의가 거절되는지
//	openapi_test.go  spec/openapi/*.yaml이 파싱되고 $ref가 모두 해석되는지
//	s1_contract_test.go  사전·검색 프리셋·HTTP 수집 API가 화면·송신자가 기대는 최소 모양을 지키는지
//	remote_query_test.go 원격 QueryEngine 프로토콜이 컨텍스트 필수·스트리밍·측정값 분리·내부 전용을 지키는지
//
// 실행:
//
//	go test ./spec/verify/...
//	go vet  ./spec/verify/...
package verify
